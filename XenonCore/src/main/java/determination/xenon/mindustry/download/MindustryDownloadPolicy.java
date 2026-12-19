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

import determination.xenon.util.io.CompressingUtils;
import determination.xenon.util.logging.Logger;
import kala.compress.archivers.zip.ZipArchiveEntry;
import kala.compress.archivers.zip.ZipArchiveReader;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import determination.xenon.mindustry.DataLease;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/// Manifest-driven download policy: verify, retry, then switch source families.
///
/// When the source feed published a size or a hash, the finished file is
/// checked against it before the download is reported as successful. A
/// mismatch is not a transfer failure — the bytes are all there but wrong — so
/// the artifact is deleted, the same source is retried once, and the other
/// source family is tried last. A pause or cancel never switches sides.
///
/// Kept separate from [MindustryDownloadTask] on purpose: the task only adds
/// HMCL's progress reporting and task state, while every decision here follows
/// from the source tier and the manifest metadata alone. That makes the whole
/// policy exercisable against a local HTTP server, with no JavaFX toolkit — the
/// CI runner is headless, so a policy living inside a `Task` could not be
/// covered there at all.
@NotNullByDefault
public final class MindustryDownloadPolicy {

    /// Staging folder created next to a version jar while a platform archive
    /// is downloaded and unpacked. Leftovers from a crashed launch are removed
    /// by [determination.xenon.mindustry.download.DownloadScratchCleaner].
    public static final String STAGING_DIR_NAME = "_xenon_mindustry_archive";

    /// Thrown when a completed file does not match the source manifest.
    ///
    /// Distinct from a transfer failure: every byte arrived, but they are not
    /// the bytes the manifest describes, so the partial file is discarded
    /// instead of being resumed from.
    static final class ArtifactIntegrityException extends IOException {
        /// Creates the exception with the given detail message.
        ///
        /// @param message description of the mismatch
        ArtifactIntegrityException(String message) {
            super(message);
        }
    }

    /// One download attempt in the retry chain.
    ///
    /// @param url      URL to fetch
    /// @param failover whether this attempt switched to the other source family
    private record Attempt(String url, boolean failover) {
    }

    /// Runs the whole attempt chain for one artifact.
    ///
    /// @param sourceUrl    direct jar URL, or a platform zip URL when {@code archive} is true
    /// @param target       destination file
    /// @param expectedSize expected size in bytes from the manifest, or 0 when unknown
    /// @param cachesRoot   launcher caches dir (used for the preferred-mirror cache)
    /// @param archive      whether {@code sourceUrl} is a zip that must be unpacked
    /// @param fallbackUrl  alternate URL on the other source family, or `null`
    /// @param expectedHash expected lowercase-hex SHA-256, or `null` when the feed omitted it
    /// @param control      pause/cancel state, or `null` for a plain download
    /// @param progress     optional progress callback
    /// @throws IOException when every allowed attempt failed
    public static void download(String sourceUrl, Path target, long expectedSize,
                                Path cachesRoot, boolean archive,
                                @Nullable String fallbackUrl, @Nullable String expectedHash,
                                @Nullable DownloadControl control,
                                @Nullable ProgressCallback progress) throws IOException {
        @Nullable String fallback = fallbackUrl == null || fallbackUrl.isBlank()
                ? null : fallbackUrl;
        @Nullable String hash = expectedHash == null || expectedHash.isBlank()
                ? null : expectedHash.toLowerCase(Locale.ROOT);

        MindustryDownloadSource source = MindustryDownloadSource.current();
        List<Attempt> attempts = buildAttempts(sourceUrl, fallback, source);
        if (attempts.isEmpty()) {
            throw new IOException("No download route is allowed for " + sourceUrl
                    + " under " + source);
        }
        Logger.LOG.info("Mindustry download " + target.getFileName() + " from " + source
                + ": " + attempts.size() + " allowed attempt(s)");

        @Nullable IOException lastError = null;
        for (int index = 0; index < attempts.size(); index++) {
            Attempt attempt = attempts.get(index);
            if (attempt.failover()) {
                Logger.LOG.warning("Switching to the " + (MindustryDownloadSource
                        .isFileStationUrl(attempt.url()) ? "domestic" : "official")
                        + " source for " + target.getFileName() + " after: " + messageOf(lastError));
            }
            try {
                attemptDownload(attempt.url(), target, expectedSize, cachesRoot, archive, source,
                        hash, control, progress);
                return;
            } catch (ResumableDownloader.DownloadCancelledException cancelled) {
                // A pause or cancel is the user's decision, never a route problem.
                throw cancelled;
            } catch (IOException e) {
                lastError = e;
                Logger.LOG.warning("Mindustry download attempt " + (index + 1) + "/"
                        + attempts.size() + " failed for " + attempt.url()
                        + ": " + e.getMessage());
            }
        }
        throw new IOException("Mindustry download failed after " + attempts.size()
                + " attempt(s) for " + target.getFileName() + ": " + messageOf(lastError),
                lastError);
    }

    /// Builds the ordered attempt chain for the tier in effect.
    ///
    /// The primary URL is tried twice: a truncated transfer is usually a flaky
    /// connection or a stale mirror cache, and the second attempt resumes the
    /// partial file. The other source family is appended only when the tier
    /// allows switching sides and the fallback URL belongs to an allowed route.
    ///
    /// @param sourceUrl primary URL
    /// @param fallback  alternate URL, or `null`
    /// @param source    tier captured for the whole download
    /// @return the attempts to run, empty when no route is allowed
    private static List<Attempt> buildAttempts(String sourceUrl, @Nullable String fallback,
                                              MindustryDownloadSource source) {
        List<Attempt> attempts = new ArrayList<>(3);
        if (source.allowsArtifactUrl(sourceUrl)) {
            attempts.add(new Attempt(sourceUrl, false));
            attempts.add(new Attempt(sourceUrl, false));
        }
        if (fallback != null
                && !fallback.equals(sourceUrl)
                && source.shouldFailover(MindustryDownloadSource.AttemptOutcome.TRANSFER_FAILED)
                && source.allowsArtifactUrl(fallback)) {
            attempts.add(new Attempt(fallback, true));
        }
        return attempts;
    }

    /// Downloads one URL and verifies the resulting artifact.
    ///
    /// @param url          URL to fetch
    /// @param target       destination file
    /// @param expectedSize expected size in bytes, or 0 when unknown
    /// @param cachesRoot   launcher caches dir
    /// @param archive      whether {@code url} is a zip that must be unpacked
    /// @param hash         expected SHA-256, or `null`
    /// @param control      pause/cancel state, or `null`
    /// @param progress     optional progress callback
    /// @throws IOException when the transfer or the integrity check fails
    private static void attemptDownload(String url, Path target, long expectedSize,
                                        Path cachesRoot, boolean archive, MindustryDownloadSource source,
                                        @Nullable String hash,
                                        @Nullable DownloadControl control,
                                        @Nullable ProgressCallback progress) throws IOException {
        Path slot = DownloadScratchCleaner.workspace(cachesRoot, target, url);
        try (var lease = DataLease.acquire(slot)) {
            DownloadScratchCleaner.prepare(slot);
            Path candidate = slot.resolve("client.jar");
            Path payload = archive ? slot.resolve("bundle.zip") : candidate;
            try {
                checkCancelled(control);
                if (source == MindustryDownloadSource.OFFICIAL_ONLY ||
                        MindustryDownloadSource.current() == MindustryDownloadSource.OFFICIAL_ONLY) {
                    ResumableDownloader.official().download(url, payload, expectedSize, hash, progress, control);
                } else if (archive) {
                    new ResumableDownloader().download(url, payload, expectedSize, hash, progress, control);
                } else {
                    new MirrorDownloader(cachesRoot).download(url, payload, expectedSize, hash, progress, control);
                }
                checkCancelled(control);
                verify(payload, url, expectedSize, hash);
                if (archive) extractMindustryJar(payload, candidate);
                validateClient(candidate);
                Path parent = Files.createDirectories(target.toAbsolutePath().getParent());
                Path tmp = Files.createTempFile(parent, ".xenon-game-", ".tmp");
                try {
                    Files.copy(candidate, tmp, StandardCopyOption.REPLACE_EXISTING);
                    checkCancelled(control);
                    publish(tmp, target);
                } finally {
                    Files.deleteIfExists(tmp);
                }
            } catch (IOException failure) {
                if (hasCause(failure, ArtifactIntegrityException.class)) discardArtifact(payload);
                if (control != null && control.isCancelled()) {
                    discardArtifact(payload);
                    checkCancelled(control);
                }
                throw failure;
            } finally {
                try {
                    Files.deleteIfExists(candidate);
                    if (archive) Files.deleteIfExists(payload);
                    Files.deleteIfExists(slot);
                } catch (IOException ignored) {
                    // A resumable payload may remain for the next attempt.
                }
            }
        }
    }

    /// Never opt into a non-atomic replacement of an existing client.
    static void publish(Path candidate, Path target) throws IOException {
        try {
            Files.move(candidate, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(candidate, target);
        }
    }

    /// A hash-less manifest still needs a runnable client.
    private static void validateClient(Path path) throws IOException {
        try {
            GameJar.inspect(path);
        } catch (IOException invalid) {
            throw new ArtifactIntegrityException("Invalid Mindustry JAR: " + invalid.getMessage());
        }
    }

    private static void checkCancelled(@Nullable DownloadControl control) throws IOException {
        if ((control != null && control.isCancelled()) || Thread.currentThread().isInterrupted())
            throw new ResumableDownloader.DownloadCancelledException("Game download cancelled");
    }

    /// Verifies a finished file against the source manifest.
    ///
    /// @param file         downloaded artifact
    /// @param url          URL it came from, used in the error message
    /// @param expectedSize expected size in bytes, or 0 when unknown
    /// @param hash         expected SHA-256, or `null` when the feed omitted it
    /// @throws IOException when the size or the hash does not match
    private static void verify(Path file, String url, long expectedSize,
                               @Nullable String hash) throws IOException {
        long actualSize = Files.size(file);
        if (actualSize <= 0L) {
            throw new ArtifactIntegrityException("Downloaded artifact is empty: " + url);
        }
        if (expectedSize > 0L && actualSize != expectedSize) {
            throw new ArtifactIntegrityException(
                    "Downloaded file size does not match the source manifest: got "
                            + actualSize + " bytes, expected " + expectedSize + " for " + url);
        }
        verifySha256(file, hash, url);
    }

    /// Reuses a local game jar only if the feed identifies its exact bytes.
    /// An archive digest cannot be used for an extracted jar. Verify the
    /// staged copy so concurrent changes to the source cannot bypass checks.
    public static boolean tryReuseJar(Path source, Path target, MindustryRemoteVersion.Artifact artifact)
            throws IOException {
        String digest = artifact.getHash();
        if (artifact.isArchive() || digest == null || !Files.isRegularFile(source)) return false;
        long size = Files.size(source);
        if (size == 0 || (artifact.getSize() > 0 && size != artifact.getSize())) return false;
        Path tmp = Files.createTempFile(target.toAbsolutePath().getParent(), "reuse-", ".tmp");
        try {
            Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING);
            verify(tmp, "local game jar", artifact.getSize(), digest);
            validateClient(tmp);
            publish(tmp, target);
            return true;
        } catch (ArtifactIntegrityException mismatch) {
            return false;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /// Deletes a completed artifact that failed verification.
    ///
    /// Also drops any `.part`/`.part.meta` siblings so the next attempt starts
    /// from zero instead of resuming bytes that are known to be wrong.
    ///
    /// @param target artifact to remove
    private static void discardArtifact(Path target) {
        try {
            ResumableDownloader.discardPartial(target);
            Files.deleteIfExists(target);
        } catch (IOException e) {
            Logger.LOG.warning("Cannot clean up the rejected artifact " + target
                    + ": " + e.getMessage());
        }
    }

    /// Unpacks `Mindustry.jar` from a downloaded platform archive.
    ///
    /// @param zip    downloaded archive
    /// @param target destination jar
    /// @throws IOException when the archive cannot be read or holds no jar
    private static void extractMindustryJar(Path zip, Path target) throws IOException {
        try (ZipArchiveReader reader = CompressingUtils.openZipFileWithPossibleEncoding(
                zip, java.nio.charset.StandardCharsets.UTF_8)) {
            for (ZipArchiveEntry entry : reader.getEntries()) {
                if (entry.isDirectory()) continue;
                String name = entry.getName().replace('\\', '/');
                int slash = name.lastIndexOf('/');
                if (!"mindustry.jar".equalsIgnoreCase(slash >= 0
                        ? name.substring(slash + 1) : name)) continue;
                Files.createDirectories(target.getParent());
                try (var input = reader.getInputStream(entry)) {
                    Files.copy(input, target, StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            }
        }
        throw new IOException("MDTbbs archive does not contain Mindustry.jar");
    }

    /// Computes the lowercase-hex SHA-256 of a file.
    ///
    /// @param file file to hash
    /// @return the digest as lowercase hex
    /// @throws IOException when the file cannot be read or SHA-256 is missing
    static String sha256Hex(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is not available", e);
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    /// Verifies that `file` matches `expectedSha256` (when non-blank).
    ///
    /// Intended for pre-rename verification on `.part`/`.tmp` files so a corrupt
    /// download never replaces an existing destination file.
    ///
    /// @param file           staged file to verify
    /// @param expectedSha256 expected lowercase-hex SHA-256 (or `sha256:<hex>`), or `null`
    /// @param source         source URL/label for diagnostic messages
    /// @throws ArtifactIntegrityException when the computed digest differs
    /// @throws IOException                when the file cannot be read
    public static void verifySha256(Path file, @Nullable String expectedSha256, String source)
            throws IOException {
        if (expectedSha256 == null || expectedSha256.isBlank()) {
            return;
        }
        @Nullable String parsed = GitHubAsset.parseSha256Digest(expectedSha256);
        String expected = parsed != null ? parsed : expectedSha256.trim().toLowerCase(Locale.ROOT);
        String actual = sha256Hex(file);
        if (!expected.equals(actual)) {
            throw new ArtifactIntegrityException(
                    "Downloaded file hash does not match expected SHA-256: got "
                            + actual + ", expected " + expected + " for " + source);
        }
    }

    /// Returns `true` if `error` or any cause in its chain is an instance of `type`.
    ///
    /// @param error root throwable, possibly `null`
    /// @param type  exception class to match
    /// @return `true` when matched in the cause chain
    public static boolean hasCause(@Nullable Throwable error, Class<? extends Throwable> type) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            if (type.isInstance(cur)) {
                return true;
            }
        }
        return false;
    }

    /// Renders an error message for the retry log.
    ///
    /// @param error previous failure, possibly `null`
    /// @return a readable description
    private static String messageOf(@Nullable IOException error) {
        return error == null ? "no previous failure" : error.getMessage();
    }

    private MindustryDownloadPolicy() {
    }
}
