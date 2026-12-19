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
import determination.xenon.mindustry.DataLease;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/// Reclaim only Xenon-owned download slots in the cache. Never traverse instances.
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

    private DownloadScratchCleaner() {}

    /// The URL and destination jointly identify one resumable transfer.
    static Path workspace(Path cache, Path target, String url) {
        var key = target.toAbsolutePath().normalize() + "\n" + url;
        return cache.resolve(MindustryDownloadPolicy.STAGING_DIR_NAME)
                .resolve(UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString());
    }

    /// Reject symlinks and Windows junctions including at the staging root.
    static boolean plainDirectory(Path path) throws IOException {
        return Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                && path.toRealPath().equals(path.getParent().toRealPath().resolve(path.getFileName()));
    }

    /// Caller must hold the slot lease. Restrict writes to this one directory.
    static void prepare(Path slot) throws IOException {
        Files.createDirectories(slot.getParent());
        if (!plainDirectory(slot.getParent())) throw new IOException("Unsafe cache: " + slot);
        Files.createDirectories(slot);
        if (!plainDirectory(slot)) throw new IOException("Unsafe download slot: " + slot);
        for (String name : payloads()) {
            Path path = slot.resolve(name);
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)
                    && !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Unsafe cache entry: " + path);
        }
    }

    /// Only these files belong to the downloader.
    private static List<String> payloads() {
        return List.of("client.jar", "client.jar" + PART_SUFFIX, "client.jar" + META_SUFFIX,
                "bundle.zip", "bundle.zip" + PART_SUFFIX, "bundle.zip" + META_SUFFIX);
    }

    /// Apply normal cache retention.
    public static Report clean(Path cachesRoot) {
        return clean(cachesRoot, DEFAULT_MIN_AGE, DEFAULT_HARD_TTL, DEFAULT_MAX_BYTES);
    }

    /// A slot expires as a unit so sidecars and partial bodies cannot diverge.
    public static Report clean(Path cachesRoot, Duration minAge, Duration hardTtl, long maxBytes) {
        List<Candidate> candidates = new ArrayList<>();
        Path root = cachesRoot.resolve(MindustryDownloadPolicy.STAGING_DIR_NAME);
        try {
            if (!plainDirectory(root)) return new Report(0, 0L, 0);
            try (var slots = Files.newDirectoryStream(root)) {
                for (Path slot : slots) {
                    if (!slot.getFileName().toString().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) continue;
                    try {
                        if (plainDirectory(slot)) candidates.add(inspect(slot));
                    } catch (IOException ignored) {
                        // Concurrent completion.
                    }
                }
            }
        } catch (IOException | java.nio.file.DirectoryIteratorException ignored) {
            return new Report(0, 0L, 0);
        }
        candidates.sort(Comparator.comparingLong(Candidate::lastModified));
        long remaining = candidates.stream().mapToLong(Candidate::size).sum();
        int files = 0, dirs = 0;
        long freed = 0;
        for (Candidate candidate : candidates) {
            long age = System.currentTimeMillis() - candidate.lastModified();
            if (age < minAge.toMillis() || (candidate.resumable() && age < hardTtl.toMillis()
                    && remaining <= maxBytes)) continue;
            Path slot = candidate.slot();
            try (var ignored = DataLease.acquire(slot)) {
                if (!plainDirectory(root) || !plainDirectory(slot) || !candidate.equals(inspect(slot))) continue;
                for (String name : payloads()) {
                    Path path = slot.resolve(name);
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                    long bytes = Files.size(path);
                    if (Files.deleteIfExists(path)) {
                        files++;
                        remaining -= bytes;
                        freed += bytes;
                    }
                }
                if (Files.deleteIfExists(slot)) dirs++;
            } catch (IOException ignored) {
                // Busy, changed or contains an unrelated file.
            }
        }
        return new Report(files, freed, dirs);
    }

    /// Recheck age and size after acquiring the writer's lease.
    private static Candidate inspect(Path slot) throws IOException {
        long size = 0, modified = 0;
        boolean resumable = false;
        for (String name : payloads()) {
            Path path = slot.resolve(name);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
            size += Files.size(path);
            modified = Math.max(modified, Files.getLastModifiedTime(path).toMillis());
            resumable |= name.endsWith(PART_SUFFIX) || name.endsWith(META_SUFFIX);
        }
        return new Candidate(slot, size, modified, resumable);
    }

    private record Candidate(Path slot, long size, long lastModified, boolean resumable) {}
}
