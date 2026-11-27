/*
 * Xenon Launcher
 * Copyright (C) 2026  Xenon contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */
package determination.xenon.mindustry.download;

import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/// Reclaims download leftovers that a killed launcher never cleaned up.
///
/// <p>Every interrupted transfer leaves a `<name>.part` payload and a
/// `<name>.part.meta` sidecar next to the target, and a platform-archive
/// download additionally keeps a whole `_xenon_mindustry_archive` staging
/// directory. Cancelling cleans those up, but a crash, a forced shutdown or a
/// Windows "end task" does not, so the files stay forever and quietly consume
/// the game directory.</p>
///
/// <p>Cleanup is deliberately conservative: only files older than
/// [DEFAULT_MIN_AGE] are eligible, so a download that is still writing its
/// part file in another thread or process is never deleted. The size budget is
/// applied oldest-first on top of that age gate, and anything older than
/// [DEFAULT_HARD_TTL] is removed regardless of the budget.</p>
@NotNullByDefault
public final class DownloadScratchCleaner {

    /// Scratch younger than this is treated as a live transfer.
    public static final Duration DEFAULT_MIN_AGE = Duration.ofHours(1);

    /// Scratch older than this is always removed, even under the size budget.
    public static final Duration DEFAULT_HARD_TTL = Duration.ofDays(7);

    /// Maximum bytes of scratch kept after cleanup.
    public static final long DEFAULT_MAX_BYTES = 512L * 1024L * 1024L;

    /// Suffix of the resumable payload written by [ResumableDownloader].
    public static final String PART_SUFFIX = ResumableDownloader.PART_SUFFIX;

    /// Suffix of the resumable metadata sidecar written by [ResumableDownloader].
    public static final String META_SUFFIX = ResumableDownloader.META_SUFFIX;

    /// Outcome of one cleanup pass.
    ///
    /// @param deletedFiles number of files removed
    /// @param freedBytes   total size of the removed files
    /// @param removedDirs  number of now-empty staging directories removed
    public record Report(int deletedFiles, long freedBytes, int removedDirs) {

        /// Whether the pass changed anything on disk.
        ///
        /// @return {@code true} when at least one file or directory was removed
        public boolean changed() {
            return deletedFiles > 0 || removedDirs > 0;
        }
    }

    private DownloadScratchCleaner() {
    }

    /// One cleanup pass with the default age gate, hard TTL and size budget.
    ///
    /// @param versionsRoot root that holds one directory per installed instance
    /// @return what was removed; never {@code null}
    public static Report clean(Path versionsRoot) {
        return clean(versionsRoot, DEFAULT_MIN_AGE, DEFAULT_HARD_TTL, DEFAULT_MAX_BYTES);
    }

    /// One cleanup pass with explicit limits.
    ///
    /// <p>Never follows symbolic links and never throws for an unreadable
    /// directory: a missing or locked directory simply yields fewer
    /// candidates.</p>
    ///
    /// @param versionsRoot root that holds one directory per installed instance
    /// @param minAge       scratch younger than this is left alone
    /// @param hardTtl      scratch older than this is always removed
    /// @param maxBytes     maximum scratch bytes kept after the pass
    /// @return what was removed; never {@code null}
    public static Report clean(Path versionsRoot,
                               Duration minAge,
                               Duration hardTtl,
                               long maxBytes) {
        if (versionsRoot == null || !Files.isDirectory(versionsRoot)) {
            return new Report(0, 0L, 0);
        }
        List<Candidate> candidates = collect(versionsRoot);
        candidates.sort(Comparator.comparingLong(Candidate::lastModified));

        long now = System.currentTimeMillis();
        long minAgeMillis = Math.max(0L, minAge.toMillis());
        long hardTtlMillis = Math.max(minAgeMillis, hardTtl.toMillis());

        int deletedFiles = 0;
        long freedBytes = 0L;
        long remainingBytes = 0L;
        for (Candidate candidate : candidates) {
            remainingBytes += candidate.size();
        }

        List<Path> stagingDirs = new ArrayList<>();
        for (Candidate candidate : candidates) {
            long age = now - candidate.lastModified();
            // A staging archive is purely transient: the next attempt downloads
            // it again, so a folder left by a crash is reclaimed after the age
            // gate. A `.part` sidecar can still be resumed across restarts, so
            // it is kept until the hard TTL or the size budget pushes it out.
            boolean expired = age >= (candidate.inStaging() ? minAgeMillis : hardTtlMillis);
            boolean overBudget = remainingBytes > maxBytes && age >= minAgeMillis;
            if (!expired && !overBudget) continue;
            try {
                Files.deleteIfExists(candidate.path());
                deletedFiles++;
                freedBytes += candidate.size();
                remainingBytes -= candidate.size();
            } catch (IOException ignored) {
                // Locked by a live download or a scanner; the next pass retries.
                continue;
            }
            if (candidate.inStaging() && !stagingDirs.contains(candidate.stagingDir())) {
                stagingDirs.add(candidate.stagingDir());
            }
        }

        int removedDirs = 0;
        for (Path staging : stagingDirs) {
            if (deleteIfEmpty(staging)) {
                removedDirs++;
            }
        }
        return new Report(deletedFiles, freedBytes, removedDirs);
    }

    /// Lists every scratch file under the versions root.
    ///
    /// @param versionsRoot root to walk
    /// @return candidates sorted nowhere yet; callers sort by age
    private static List<Candidate> collect(Path versionsRoot) {
        List<Candidate> out = new ArrayList<>();
        try {
            Files.walkFileTree(versionsRoot, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (!attrs.isRegularFile()) {
                        return FileVisitResult.CONTINUE;
                    }
                    Path staging = stagingDirOf(file);
                    if (staging == null && !hasScratchSuffix(file)) {
                        return FileVisitResult.CONTINUE;
                    }
                    out.add(new Candidate(file, staging, attrs.size(), attrs.lastModifiedTime().toMillis()));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    // A locked or vanishing directory must not abort the pass.
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // Unreadable root: report whatever was collected so far.
        }
        return out;
    }

    /// Returns the staging directory that owns {@code file}, or `null`.
    ///
    /// @param file file below the versions root
    /// @return containing `_xenon_mindustry_archive` directory, or `null`
    private static Path stagingDirOf(Path file) {
        for (Path part : file) {
            if (MindustryDownloadPolicy.STAGING_DIR_NAME.equals(part.toString())) {
                return file.getParent();
            }
        }
        return null;
    }

    /// Whether the file name is one of the resumable download sidecars.
    ///
    /// @param file file to test
    /// @return whether it ends with `.part` or `.part.meta`
    private static boolean hasScratchSuffix(Path file) {
        String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        return name.endsWith(PART_SUFFIX) || name.endsWith(META_SUFFIX);
    }

    /// Removes a directory when it no longer has any entry.
    ///
    /// @param directory staging directory to test
    /// @return whether it was removed
    private static boolean deleteIfEmpty(Path directory) {
        try {
            Files.deleteIfExists(directory);
            return true;
        } catch (IOException ignored) {
            // Non-empty (a live transfer still owns a file) or locked.
            return false;
        }
    }

    /// One scratch file plus the metadata the pass needs.
    ///
    /// @param path         file on disk
    /// @param stagingDir   owning staging directory, or `null` for a sidecar
    /// @param size         file size in bytes
    /// @param lastModified last-modified timestamp in epoch milliseconds
    private record Candidate(Path path,
                             Path stagingDir,
                             long size,
                             long lastModified) {

        /// Whether this file lives in a platform-archive staging directory.
        ///
        /// @return whether a staging directory owns it
        private boolean inStaging() {
            return stagingDir != null;
        }
    }
}
