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
package determination.xenon.mindustry;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import determination.xenon.mindustry.modpack.XenonModpackPacker;
import determination.xenon.mindustry.uuid.SanitizedSettings;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/// Fingerprints for locally imported Mindustry client jars and `.xenon` modpacks.
///
/// An archive's outer byte-stream hash changes whenever it is sanitized,
/// repacked, or extracted and re-zipped. Recording both the raw original file
/// SHA-256 ({@link #sourceSha256()}) and a repack-resilient core content
/// fingerprint ({@link #coreFingerprint()}) lets duplicate detection match
/// identical imports first by original file hash and fall back to core entries
/// and `version.properties` when the outer archive was repacked.
///
/// @param sourceSha256    lowercase hex SHA-256 of the imported file bytes
/// @param coreFingerprint lowercase hex SHA-256 of stable core entries / metadata,
///                        or `null` when the file is not a readable zip/jar
@NotNullByDefault
public record ImportFingerprint(
        String sourceSha256,
        @Nullable String coreFingerprint
) {

    private static final int BUFFER_SIZE = 64 * 1024;
    private static final int MAX_MANIFEST_BYTES = 1024 * 1024;
    private static final Gson GSON = new Gson();

    /// Validates required fields.
    public ImportFingerprint {
        Objects.requireNonNull(sourceSha256, "sourceSha256");
    }

    /// How a candidate import matched an already-installed instance.
    public enum MatchKind {
        /// Exact match on the original imported file's SHA-256.
        ORIGINAL_FINGERPRINT,
        /// Match on repack-resilient core entries / `version.properties` digest.
        CORE_FINGERPRINT
    }

    /// Result of a duplicate-import check against a [XenonGameRepository].
    ///
    /// @param existing  the already-installed instance that matched
    /// @param kind      whether the match came from the original file hash or core fingerprint
    /// @param candidate fingerprint computed for the file being imported
    @NotNullByDefault
    public record DuplicateMatch(
            MindustryVersion existing,
            MatchKind kind,
            ImportFingerprint candidate
    ) {
        /// Validates required fields.
        public DuplicateMatch {
            Objects.requireNonNull(existing, "existing");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(candidate, "candidate");
        }
    }

    /// Computes the lowercase hex SHA-256 digest of `file`.
    ///
    /// @param file regular file to hash
    /// @return 64-character lowercase hexadecimal SHA-256 string
    /// @throws IOException when the file cannot be read
    public static String sha256(Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        MessageDigest digest = newSha256();
        byte[] buffer = new byte[BUFFER_SIZE];
        try (InputStream in = Files.newInputStream(file)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return toHex(digest.digest());
    }

    /// Computes fingerprints for an imported file, dispatching `.xenon`
    /// archives to [#forModpack(Path)] and all other files to [#forJar(Path)].
    ///
    /// @param file local `.jar` or `.xenon` file
    /// @return computed original and core fingerprints
    /// @throws IOException when the file cannot be read
    public static ImportFingerprint forFile(Path file) throws IOException {
        Objects.requireNonNull(file, "file");
        String name = file.getFileName() == null ? "" : file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (name.endsWith(".xenon")) {
            return forModpack(file);
        }
        return forJar(file);
    }

    /// Computes original and core fingerprints for a Mindustry client `.jar`.
    ///
    /// The core fingerprint combines parsed `version.properties` / manifest
    /// metadata with sorted zip entry names, CRC-32 values, and uncompressed
    /// sizes, so repacking the jar with different timestamps or compression
    /// levels produces the same core fingerprint.
    ///
    /// @param jar path to the jar file
    /// @return computed fingerprints
    /// @throws IOException when the file cannot be read
    public static ImportFingerprint forJar(Path jar) throws IOException {
        Objects.requireNonNull(jar, "jar");
        String sourceHash = sha256(jar);
        @Nullable String coreHash = computeJarCoreFingerprint(jar);
        return new ImportFingerprint(sourceHash, coreHash);
    }

    /// Computes original and core fingerprints for a `.xenon` modpack archive.
    ///
    /// The core fingerprint hashes the stable manifest identity (`name`,
    /// `variant`, `minBuild`), the bundled `game.jar` bytes, and sorted content
    /// entries (`mods/`, `maps/`, `saves/`, `schematics/`), intentionally
    /// excluding `exportedAt`, sanitization metadata, and `settings.bin` so a
    /// sanitized or repacked archive still matches the original package.
    ///
    /// @param zipFile path to the `.xenon` archive
    /// @return computed fingerprints
    /// @throws IOException when the file cannot be read
    public static ImportFingerprint forModpack(Path zipFile) throws IOException {
        Objects.requireNonNull(zipFile, "zipFile");
        String sourceHash = sha256(zipFile);
        @Nullable String coreHash = computeModpackCoreFingerprint(zipFile);
        return new ImportFingerprint(sourceHash, coreHash);
    }

    /// Searches `repo` for an existing instance that matches `candidateFile`.
    ///
    /// Matching prioritizes the recorded original file SHA-256 first, then
    /// falls back to the repack-resilient core fingerprint, and finally checks
    /// on-disk jars of legacy instances that were imported before fingerprints
    /// were recorded.
    ///
    /// @param repo          repository of installed Mindustry instances
    /// @param candidateFile local `.jar` or `.xenon` file about to be imported
    /// @return the first matching installed instance, or empty when unique
    /// @throws IOException when `candidateFile` cannot be read
    public static Optional<DuplicateMatch> findDuplicate(XenonGameRepository repo,
                                                         Path candidateFile) throws IOException {
        Objects.requireNonNull(repo, "repo");
        Objects.requireNonNull(candidateFile, "candidateFile");
        ImportFingerprint candidate = forFile(candidateFile);
        boolean isModpack = candidateFile.getFileName() != null
                && candidateFile.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xenon");

        List<MindustryVersion> installed = new ArrayList<>(repo.all());

        // 1. Prioritize original file SHA-256 recorded at import time.
        for (MindustryVersion existing : installed) {
            @Nullable String recordedSource = existing.getImportSourceSha256();
            if (recordedSource != null && recordedSource.equalsIgnoreCase(candidate.sourceSha256())) {
                return Optional.of(new DuplicateMatch(existing, MatchKind.ORIGINAL_FINGERPRINT, candidate));
            }
        }

        // 2. Fall back to core content fingerprint (handles repacked/sanitized archives).
        if (candidate.coreFingerprint() != null) {
            for (MindustryVersion existing : installed) {
                @Nullable String recordedCore = existing.getImportCoreFingerprint();
                if (recordedCore != null && recordedCore.equalsIgnoreCase(candidate.coreFingerprint())) {
                    return Optional.of(new DuplicateMatch(existing, MatchKind.CORE_FINGERPRINT, candidate));
                }
            }
        }

        // 3. Legacy instances without stored fingerprints: compare against installed jar on disk.
        if (!isModpack) {
            for (MindustryVersion existing : installed) {
                if (existing.getImportSourceSha256() != null || existing.getImportCoreFingerprint() != null) {
                    continue;
                }
                if (existing.getId() == null || existing.getId().isBlank()) {
                    continue;
                }
                try {
                    Path existingJar = existing.resolveJar(repo.getVersionRoot(existing));
                    if (!Files.isRegularFile(existingJar)) {
                        continue;
                    }
                    ImportFingerprint existingFp = forJar(existingJar);
                    if (existingFp.sourceSha256().equalsIgnoreCase(candidate.sourceSha256())) {
                        return Optional.of(new DuplicateMatch(existing, MatchKind.ORIGINAL_FINGERPRINT, candidate));
                    }
                    if (candidate.coreFingerprint() != null
                            && existingFp.coreFingerprint() != null
                            && candidate.coreFingerprint().equalsIgnoreCase(existingFp.coreFingerprint())) {
                        return Optional.of(new DuplicateMatch(existing, MatchKind.CORE_FINGERPRINT, candidate));
                    }
                } catch (IOException | RuntimeException ex) {
                    Logger.LOG.warning("Skipping legacy duplicate check for " + existing.getId() + ": " + ex.getMessage());
                }
            }
        }

        return Optional.empty();
    }

    private static @Nullable String computeJarCoreFingerprint(Path jar) {
        try {
            MessageDigest digest = newSha256();
            updateLine(digest, "jar:v1");
            MindustryJarMetadata metadata = MindustryJarMetadata.read(jar);
            if (metadata.hasVersionProperties() || metadata.mainClass() != null) {
                updateLine(digest, "build=" + nullableStr(metadata.build()));
                updateLine(digest, "number=" + nullableStr(metadata.versionNumber()));
                updateLine(digest, "type=" + nullableStr(metadata.type()));
                updateLine(digest, "modifier=" + nullableStr(metadata.modifier()));
                updateLine(digest, "commitHash=" + nullableStr(metadata.commitHash()));
                updateLine(digest, "mainClass=" + nullableStr(metadata.mainClass()));
            }
            try (ZipFile zip = new ZipFile(jar.toFile())) {
                List<ZipEntry> entries = sortedFileEntries(zip);
                for (ZipEntry entry : entries) {
                    updateLine(digest, entry.getName() + "|" + entry.getSize() + "|" + entry.getCrc());
                }
            }
            return toHex(digest.digest());
        } catch (IOException | IllegalArgumentException ex) {
            return null;
        }
    }

    private static @Nullable String computeModpackCoreFingerprint(Path zipFile) {
        try (ZipFile zip = new ZipFile(zipFile.toFile())) {
            MessageDigest digest = newSha256();
            updateLine(digest, "modpack:v1");

            @Nullable ZipEntry manifestEntry = zip.getEntry(XenonModpackPacker.MANIFEST);
            if (manifestEntry != null && !manifestEntry.isDirectory()) {
                byte[] manifestBytes = readBounded(zip, manifestEntry, MAX_MANIFEST_BYTES);
                if (manifestBytes != null) {
                    String json = new String(manifestBytes, StandardCharsets.UTF_8);
                    @Nullable XenonModpackPacker.XenonModpackManifest manifest =
                            GSON.fromJson(json, XenonModpackPacker.XenonModpackManifest.class);
                    if (manifest != null) {
                        updateLine(digest, "name=" + nullableStr(manifest.name));
                        updateLine(digest, "variant=" + nullableStr(manifest.variant));
                        updateLine(digest, "minBuild=" + manifest.minBuild);
                    }
                }
            }

            @Nullable ZipEntry gameJarEntry = zip.getEntry(XenonModpackPacker.GAME_JAR);
            if (gameJarEntry != null && !gameJarEntry.isDirectory()) {
                updateLine(digest, "game.jar.sha256=" + sha256Entry(zip, gameJarEntry));
            }

            for (ZipEntry entry : sortedFileEntries(zip)) {
                String name = entry.getName();
                if (name.equals(XenonModpackPacker.MANIFEST)
                        || name.equals(XenonModpackPacker.GAME_JAR)
                        || name.equals("settings.bin")
                        || SanitizedSettings.isPersonalFile(name)) {
                    continue;
                }
                updateLine(digest, name + "|" + entry.getSize() + "|" + entry.getCrc());
            }
            return toHex(digest.digest());
        } catch (IOException | IllegalArgumentException | JsonParseException ex) {
            return null;
        }
    }

    private static byte @Nullable [] readBounded(ZipFile zip, ZipEntry entry, int maxBytes) throws IOException {
        if (entry.getSize() > maxBytes) {
            return null;
        }
        try (InputStream in = zip.getInputStream(entry);
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[BUFFER_SIZE];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    return null;
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        }
    }

    private static String sha256Entry(ZipFile zip, ZipEntry entry) throws IOException {
        MessageDigest digest = newSha256();
        byte[] buffer = new byte[BUFFER_SIZE];
        try (InputStream in = zip.getInputStream(entry)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
        }
        return toHex(digest.digest());
    }

    private static List<ZipEntry> sortedFileEntries(ZipFile zip) {
        List<ZipEntry> entries = new ArrayList<>();
        Enumeration<? extends ZipEntry> enumeration = zip.entries();
        while (enumeration.hasMoreElements()) {
            ZipEntry entry = enumeration.nextElement();
            if (!entry.isDirectory()) {
                entries.add(entry);
            }
        }
        entries.sort(Comparator.comparing(ZipEntry::getName));
        return entries;
    }

    private static String nullableStr(@Nullable Object value) {
        return value == null ? "" : value.toString();
    }

    private static void updateLine(MessageDigest digest, String line) {
        digest.update(line.getBytes(StandardCharsets.UTF_8));
        digest.update((byte) '\n');
    }

    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }
}
