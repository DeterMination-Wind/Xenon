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
package determination.xenon.mindustry.cloud;

import determination.xenon.mindustry.cloud.MindustryCloudArchiveManifest.ModEntry;
import determination.xenon.mindustry.mod.MindustryLocalMod;
import determination.xenon.mindustry.mod.MindustryModManager;
import determination.xenon.mindustry.save.DataTransaction;
import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/// Restores a whole-instance cloud archive into an instance data directory.
///
/// Every entry is validated before anything is written: absolute paths, `..`
/// segments, drive letters and backslashes are rejected, the entry count and
/// total uncompressed size are bounded, and only the documented top-level
/// entries are accepted. Existing data is copied into a timestamped backup
/// directory first; a failed restore therefore never destroys the old state.
@NotNullByDefault
public final class MindustryCloudArchiveInstaller {

    /// Maximum number of zip entries accepted.
    public static final int MAX_ENTRIES = 20_000;

    /// Maximum total uncompressed size accepted (4 GiB).
    public static final long MAX_TOTAL_BYTES = 4L * 1024 * 1024 * 1024;

    /// Shared write/read ceiling on the uncompressed JSON descriptor.
    static final int MAX_MANIFEST_BYTES = 16 * 1024 * 1024;
    private static final List<String> SETTINGS_TREES = List.of("settings.bin", "settings_backup.bin",
            "settings_backups", "settings-backups");
    private static final String COMMIT = ".xenon-cloud-commit";
    private static final String PENDING = ".xenon-cloud-mods.json";

    /// Top-level directories that may be restored.
    private static final Set<String> ALLOWED_DIRECTORIES =
            Set.of("saves", "maps", "schematics", "assetCache", "mods");

    /// Windows device names that can never be used as file or directory names.
    private static final Set<String> WINDOWS_DEVICE_NAMES = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

    /// Timestamp format for backup directories.
    static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    /// Running suffix that keeps backup names unique within one process.
    private static final AtomicLong BACKUP_SEQUENCE = new AtomicLong();

    /// Builds a unique backup directory name with the `yyyyMMdd-HHmmss` prefix.
    static String backupName(Instant now) {
        return STAMP.format(now) + "-" + Long.toHexString(System.nanoTime()) + "-"
                + Long.toHexString(BACKUP_SEQUENCE.incrementAndGet());
    }

    /// Result of one restore.
    ///
    /// @param manifest    parsed archive manifest
    /// @param backupDir   directory holding the pre-restore data
    /// @param missingMods Mod ids the archive did not contain and that are not installed
    public record RestoreResult(MindustryCloudArchiveManifest manifest, Path backupDir,
                                List<String> missingMods) {
        /// Copies the Mod list.
        public RestoreResult {
            missingMods = List.copyOf(missingMods);
        }
    }

    /// Restores an archive.
    ///
    /// @param archive    downloaded archive
    /// @param dataDir    instance data directory
    /// @param backupRoot root under which the pre-restore backup is created
    /// @return restore details
    /// @throws IOException when validation, backup or extraction fails
    public static RestoreResult install(Path archive, Path dataDir, Path backupRoot)
            throws IOException {
        MindustryCloudArchiveManifest manifest = readManifest(archive);
        Files.createDirectories(dataDir);
        Path staging = Files.createTempDirectory(dataDir, ".xenon-cloud-staging-");
        Path backup = backupRoot.resolve(backupName(Instant.now()));
        try {
            extract(archive, staging);
            verifyHashes(staging, manifest);
            MindustryCloudManifestInstaller.rejectUndeclaredFiles(staging, manifest.files());
            backupExisting(dataDir, backup);
            replaceTrees(staging, dataDir, manifest);
            return new RestoreResult(manifest, backup, missingMods(dataDir, manifest));
        } finally {
            deleteTree(staging);
        }
    }

    /// Reads and validates the manifest of an archive.
    ///
    /// @param archive archive to read
    /// @return the parsed manifest
    /// @throws IOException when the archive is unreadable or the manifest is missing
    public static MindustryCloudArchiveManifest readManifest(Path archive) throws IOException {
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            ZipEntry entry = zip.getEntry(MindustryCloudArchiveManifest.ENTRY_NAME);
            if (entry == null) {
                throw new IOException("cloud archive has no manifest");
            }
            try (InputStream input = zip.getInputStream(entry)) {
                byte[] descriptor = input.readNBytes(MAX_MANIFEST_BYTES + 1);
                if (descriptor.length > MAX_MANIFEST_BYTES) throw new IOException("Oversized cloud manifest");
                return MindustryCloudArchiveManifest.parse(new String(descriptor, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
                throw new IOException("cloud archive manifest is invalid: " + e.getMessage(), e);
            }
        }
    }

    /// Validates every entry and extracts it into the staging directory.
    ///
    /// The declared entry size is a cheap early reject; the bytes actually
    /// copied are counted separately so a lying header cannot bypass the cap.
    private static void extract(Path archive, Path staging) throws IOException {
        int entries = 0;
        long declaredTotal = 0;
        long copiedTotal = 0;
        Set<Path> names = new HashSet<>();
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            var enumeration = zip.entries();
            while (enumeration.hasMoreElements()) {
                ZipEntry entry = enumeration.nextElement();
                if (++entries > MAX_ENTRIES) {
                    throw new IOException("cloud archive has too many entries");
                }
                String name = entry.getName();
                validateEntryName(name);
                if (!names.add(staging.resolve(name).normalize())) {
                    throw new IOException("Duplicate cloud archive entry: " + name);
                }
                if (entry.isDirectory()) {
                    continue;
                }
                long declaredSize = Math.max(0, entry.getSize());
                if (declaredSize > MAX_TOTAL_BYTES - declaredTotal) {
                    throw new IOException("cloud archive is too large");
                }
                declaredTotal += declaredSize;
                if (MindustryCloudArchiveManifest.ENTRY_NAME.equals(name)) {
                    copiedTotal += declaredSize;
                    continue;
                }
                Path target = staging.resolve(name).normalize();
                if (!target.startsWith(staging.normalize())) {
                    throw new IOException("cloud archive entry escapes the target: " + name);
                }
                Path parent = target.getParent();
                if (parent != null) Files.createDirectories(parent);
                try (InputStream input = zip.getInputStream(entry);
                     OutputStream output = Files.newOutputStream(target)) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = input.read(buffer)) > 0) {
                        if (read > MAX_TOTAL_BYTES - copiedTotal) {
                            throw new IOException("cloud archive is too large");
                        }
                        copiedTotal += read;
                        output.write(buffer, 0, read);
                    }
                }
                if (name.startsWith("mods/") && entry.getLastModifiedTime() != null) {
                    Files.setLastModifiedTime(target, entry.getLastModifiedTime());
                }
            }
        }
    }

    /// Rejects absolute, traversing and non-whitelisted entry names.
    ///
    /// Windows-reserved device names and path segments ending in `.` or a space
    /// are rejected as well, because the restore target cannot represent them.
    static void validateEntryName(String name) throws IOException {
        if (name == null || name.isBlank() || name.startsWith("/") || name.startsWith("\\")
                || name.contains("\\") || name.contains(":")
                || name.indexOf('\0') >= 0) {
            throw new IOException("cloud archive entry is unsafe: " + name);
        }
        validateSegments(name);
        if (name.equalsIgnoreCase("saves/backups")
                || name.regionMatches(true, 0, "saves/backups/", 0, "saves/backups/".length())) {
            throw new IOException("Local backup history cannot be restored from the cloud");
        }
        if (MindustryCloudArchiveManifest.ENTRY_NAME.equals(name)) {
            return;
        }
        int slash = name.indexOf('/');
        if (slash > 0) {
            String top = name.substring(0, slash);
            if (ALLOWED_DIRECTORIES.contains(top)) {
                return;
            }
        }
        if ("settings.bin".equals(name)) {
            return;
        }
        throw new IOException("cloud archive entry is not restorable: " + name);
    }

    /// Rejects Windows-reserved device names, empty/parent segments and trailing dots/spaces.
    private static void validateSegments(String name) throws IOException {
        int limit = name.endsWith("/") ? name.length() - 1 : name.length();
        if (limit == 0 || name.charAt(limit - 1) == '/') {
            throw new IOException("cloud archive entry is unsafe: " + name);
        }
        int start = 0;
        while (start < limit) {
            int slash = name.indexOf('/', start);
            int end = (slash < 0 || slash >= limit) ? limit : slash;
            if (end == start) {
                throw new IOException("cloud archive entry is unsafe: " + name);
            }
            String segment = name.substring(start, end);
            if ("..".equals(segment)) {
                throw new IOException("cloud archive entry is unsafe: " + name);
            }
            validateSegment(segment, name);
            if (slash < 0 || slash >= limit) {
                return;
            }
            start = slash + 1;
        }
    }

    /// Rejects one unsafe path segment.
    private static void validateSegment(String segment, String name) throws IOException {
        char last = segment.charAt(segment.length() - 1);
        if (last == '.' || last == ' ') {
            throw new IOException("cloud archive entry is unsafe: " + name);
        }
        int dot = segment.indexOf('.');
        String stem = (dot < 0 ? segment : segment.substring(0, dot))
                .toUpperCase(Locale.ROOT);
        if (WINDOWS_DEVICE_NAMES.contains(stem)) {
            throw new IOException("cloud archive entry is unsafe: " + name);
        }
    }

    /// Verifies the extracted files against the manifest hashes.
    private static void verifyHashes(Path staging, MindustryCloudArchiveManifest manifest)
            throws IOException {
        Set<Path> seen = new HashSet<>();
        if (manifest.files().isEmpty()) throw new IOException("Empty cloud archive");
        for (MindustryCloudArchiveManifest.FileEntry expected : manifest.files()) {
            if (!seen.add(staging.resolve(expected.path()).normalize())) {
                throw new IOException("Duplicate cloud archive path: " + expected.path());
            }
            verifyEntry(staging, expected);
        }
    }

    /// Verifies one staged file against its manifest entry.
    ///
    /// Every staged file requires both an exact byte count and a nonblank hash.
    ///
    /// @param staging  directory holding the extracted files
    /// @param expected manifest entry to check
    /// @throws IOException when the path escapes `staging`, the file is missing
    ///                     or does not match
    static void verifyEntry(Path staging, MindustryCloudArchiveManifest.FileEntry expected)
            throws IOException {
        Path root = staging.normalize();
        Path file = root.resolve(expected.path()).normalize();
        if (!file.startsWith(root)) {
            throw new IOException("cloud manifest entry escapes the staging directory: "
                    + expected.path());
        }
        if (!Files.isRegularFile(file)) {
            throw new IOException("cloud archive is missing " + expected.path());
        }
        long size = Files.size(file);
        if (size != expected.size()) {
            throw new IOException("cloud archive size mismatch for " + expected.path());
        }
        if (expected.sha256().isBlank() || !expected.sha256().equalsIgnoreCase(sha256(file))) {
            throw new IOException("cloud archive hash mismatch for " + expected.path());
        }
    }

    /// Computes the lowercase hex SHA-256 of one file.
    static String sha256(Path file) throws IOException {
        try (InputStream input = Files.newInputStream(file)) {
            java.security.MessageDigest digest;
            try {
                digest = java.security.MessageDigest.getInstance("SHA-256");
            } catch (java.security.NoSuchAlgorithmException e) {
                throw new IOException("SHA-256 is not available", e);
            }
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        }
    }

    /// Copies existing top-level data into the backup directory.
    static void backupExisting(Path dataDir, Path backup) throws IOException {
        DataTransaction.check(dataDir);
        Files.createDirectories(backup);
        List<String> local = new ArrayList<>(ALLOWED_DIRECTORIES);
        local.addAll(SETTINGS_TREES);
        local.add(PENDING);
        for (String name : local) {
            Path source = dataDir.resolve(name);
            if (Files.notExists(source, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
            if (Files.isSymbolicLink(source)) throw new IOException("Cannot replace linked data: " + source);
            if (Files.isDirectory(source)) {
                copyTree(source, backup.resolve(name));
            } else {
                Files.copy(source, backup.resolve(name));
            }
        }
    }

    /// Prepare all merges before moving live data. The enclosing installer has
    /// Check before every launch, even offline or after switching off cloud sync.
    public static List<String> pendingMods(Path dataDir) throws IOException {
        Path transaction = dataDir.resolve(COMMIT);
        if (!Files.notExists(transaction)) {
            throw new IOException("Incomplete cloud restore. Previous files: " + Files.readString(transaction));
        }
        Path marker = dataDir.resolve(PENDING);
        if (Files.notExists(marker)) return List.of();
        try {
            MindustryCloudArchiveManifest expected = MindustryCloudArchiveManifest.parse(Files.readString(marker));
            List<String> missing = unmatchedMods(dataDir, expected);
            if (missing.isEmpty()) Files.delete(marker);
            return missing;
        } catch (IllegalArgumentException failed) {
            throw new IOException("Cannot verify pending Mod requirements: " + marker, failed);
        }
    }

    /// The archive covers complete trees. An absent tree is empty. Local backups
    /// stay outside the snapshot, as does the asset cache in legacy ZIPs.
    static void replaceTrees(Path staging, Path dataDir, MindustryCloudArchiveManifest manifest)
            throws IOException {
        List<String> trees = new ArrayList<>(List.of("saves", "maps", "schematics", "mods"));
        if (manifest.schema() >= 2 || Files.exists(staging.resolve("assetCache"))) trees.add("assetCache");
        for (String tree : trees) Files.createDirectories(staging.resolve(tree));
        Path backups = dataDir.resolve("saves/backups");
        if (Files.isDirectory(backups)) copyTree(backups, staging.resolve("saves/backups"));
        // The game's own recovery logic must not substitute an older profile for
        // this generation. Old recovery files remain in the protection backup.
        MindustrySettingsBin.read(staging);
        if (Files.exists(staging.resolve("settings.bin"))) {
            Files.copy(staging.resolve("settings.bin"), staging.resolve("settings_backup.bin"));
        }
        trees.addAll(SETTINGS_TREES);
        // Legacy archives may omit public Mods. Only reuse byte-identical originals.
        for (ModEntry entry : manifest.mods()) {
            if (entry.packed() || entry.sha256().isBlank()) continue;
            Path localMods = dataDir.resolve("mods");
            if (!Files.isDirectory(localMods)) break;
            try (Stream<Path> stream = Files.list(localMods)) {
                for (Path path : stream.filter(Files::isRegularFile).toList()) {
                    Path destination = staging.resolve("mods").resolve(path.getFileName());
                    if (!Files.exists(destination) && entry.sha256().equalsIgnoreCase(sha256(path))) {
                        Files.copy(path, destination);
                        break;
                    }
                }
            }
        }
        Path transaction = dataDir.resolve(COMMIT);
        if (!Files.notExists(transaction)) throw new IOException("Unfinished cloud restore: " + transaction);
        Path previous = Files.createTempDirectory(dataDir, ".xenon-cloud-previous-");
        Path pending = dataDir.resolve(PENDING);
        Files.writeString(transaction, previous.toString(), java.nio.file.StandardOpenOption.CREATE_NEW);
        List<String> moved = new ArrayList<>();
        try {
            for (String name : trees) {
                Path source = staging.resolve(name);
                Path target = dataDir.resolve(name);
                if (Files.exists(target)) {
                    Files.move(target, previous.resolve(name));
                }
                moved.add(name);
                if (Files.exists(source)) Files.move(source, target);
            }
            if (Files.exists(pending)) {
                Files.move(pending, previous.resolve(PENDING));
            }
            moved.add(PENDING);
            if (!manifest.mods().isEmpty()) {
                Files.writeString(pending, manifest.toJson().toString(), java.nio.file.StandardOpenOption.CREATE_NEW);
            }
            Files.delete(transaction);
        } catch (IOException | RuntimeException failed) {
            for (int index = moved.size() - 1; index >= 0; index--) {
                String name = moved.get(index);
                Path target = dataDir.resolve(name);
                try {
                    if (Files.exists(target)) {
                        Files.move(target, staging.resolve(name));
                    }
                    if (Files.exists(previous.resolve(name))) {
                        Files.move(previous.resolve(name), target);
                    }
                } catch (IOException | RuntimeException rollback) {
                    failed.addSuppressed(rollback);
                }
            }
            if (failed.getSuppressed().length > 0) {
                throw new IOException("Incomplete cloud rollback; original files retained at " + previous, failed);
            }
            Files.deleteIfExists(transaction);
            Files.deleteIfExists(previous);
            throw failed;
        }
        try {
            deleteTree(previous);
        } catch (IOException cleanup) {
            Logger.LOG.warning("Cannot remove previous cloud data " + previous, cleanup);
        }
    }

    /// Lists Mods that the archive did not pack and the instance still lacks.
    static List<String> missingMods(Path dataDir, MindustryCloudArchiveManifest manifest) {
        Set<String> installed = new HashSet<>();
        Path modsDir = dataDir.resolve("mods");
        if (Files.isDirectory(modsDir)) {
            try {
                for (MindustryLocalMod mod : new MindustryModManager(modsDir, dataDir).scanAll()) {
                    installed.add(mod.getInternalName().toLowerCase(Locale.ROOT));
                }
            } catch (RuntimeException e) {
                Logger.LOG.info("Cannot scan restored Mods: " + e.getMessage());
            }
        }
        List<String> missing = new ArrayList<>();
        for (ModEntry mod : manifest.mods()) {
            if (mod.packed() || !mod.enabled()) {
                continue;
            }
            if (!installed.contains(mod.id().toLowerCase(Locale.ROOT))) {
                missing.add(mod.id());
            }
        }
        return missing;
    }

    /// Recheck missing and auto-filled Mods after installation. A matching id
    /// alone is insufficient when a snapshot also records a version or digest.
    public static List<String> unmatchedMods(Path dataDir, MindustryCloudArchiveManifest manifest) {
        Map<String, MindustryLocalMod> actual = new HashMap<>();
        try {
            for (MindustryLocalMod mod : new MindustryModManager(dataDir.resolve("mods"), dataDir).scanAll()) {
                if (mod.isEnabled() && !mod.isUnparsable() && !mod.isIgnoredByDuplicate()) {
                    actual.put(mod.getInternalName().toLowerCase(Locale.ROOT), mod);
                }
            }
        } catch (RuntimeException ex) {
            Logger.LOG.warning("Unable to verify restored Mods", ex);
        }
        // A disabled entry should not be installed or activated. An enabled
        // copy with the same id in the snapshot takes precedence over duplicates.
        Set<String> enabled = new HashSet<>();
        for (ModEntry entry : manifest.mods()) {
            if (entry.enabled()) {
                enabled.add(entry.id().toLowerCase(Locale.ROOT));
            }
        }
        List<String> unmatched = new ArrayList<>();
        for (ModEntry expected : manifest.mods()) {
            String id = expected.id().toLowerCase(Locale.ROOT);
            MindustryLocalMod mod = actual.get(id);
            if (!expected.enabled()) {
                if (mod != null && !enabled.contains(id)) {
                    unmatched.add(expected.id());
                }
                continue;
            }
            if (mod == null || (!expected.version().isBlank() && !expected.version().equals(mod.getVersion()))) {
                unmatched.add(expected.id());
            } else if (!expected.sha256().isBlank()) {
                try {
                    if (!Files.isRegularFile(mod.getFile())
                            || !expected.sha256().equalsIgnoreCase(sha256(mod.getFile()))) {
                        unmatched.add(expected.id());
                    }
                } catch (IOException ex) {
                    unmatched.add(expected.id());
                    Logger.LOG.warning("Cannot verify restored Mod " + expected.id(), ex);
                }
            }
        }
        return List.copyOf(unmatched);
    }

    /// Copies a tree, replacing files with the same name.
    static void copyTree(Path source, Path target) throws IOException {
        List<Path> paths;
        try (Stream<Path> stream = Files.walk(source)) {
            paths = stream.sorted(Comparator.comparing(Path::toString)).toList();
        }
        for (Path path : paths) {
            if (Files.isSymbolicLink(path)) throw new IOException("Linked game data: " + path);
            Path relative = source.relativize(path);
            Path destination = target.resolve(relative.toString());
            if (Files.isDirectory(path)) {
                Files.createDirectories(destination);
            } else {
                Path parent = destination.getParent();
                if (parent != null) Files.createDirectories(parent);
                Files.copy(path, destination, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    /// Deletes a tree, ignoring a missing path.
    static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private MindustryCloudArchiveInstaller() {
    }
}
