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
package determination.xenon.mindustry.save;

import kala.compress.archivers.zip.ZipArchiveEntry;
import kala.compress.archivers.zip.ZipArchiveReader;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.mod.MindustryCrashRecovery;
import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import determination.xenon.util.DigestUtils;
import determination.xenon.util.io.CompressingUtils;
import determination.xenon.util.io.FileUtils;
import determination.xenon.util.io.Unzipper;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/// Manages launcher-selected Mindustry data archive saves.
///
/// In Mindustry/MindustryX, `.msav` files are map/sector files and `.mrep`
/// files are replays. Xenon's per-instance "save" selector therefore works
/// with complete `.zip` data archives: the archive root is expected to look
/// like a Mindustry data directory, for example `settings.bin`, `maps/`,
/// `saves/`, `mods/`, and `schematics/`.
@NotNullByDefault
public final class MindustryLaunchSaveService {

    /// Directory under the version root that stores imported save archives.
    public static final String ARCHIVES_DIR = "save-archives";

    /// Directory under the version root that stores extracted runtime copies.
    public static final String RUNTIMES_DIR = ".save-runtimes";

    /// Previous playable trees retained outside the replaceable runtime folder.
    public static final String RUNTIME_BACKUPS_DIR = ".save-runtime-backups";

    /// Marker written into extracted runtime directories.
    private static final String MARKER_FILE = ".xenon-save-archive.properties";

    /// Older releases shared this prefix between every longer archive name.
    private static final int LEGACY_NAME_LIMIT = 96;

    /// Returns the archive storage directory for a version root.
    public static Path archivesDir(Path versionRoot) {
        return versionRoot.resolve(ARCHIVES_DIR).toAbsolutePath().normalize();
    }

    /// Returns the extracted runtime directory root for a version root.
    public static Path runtimesDir(Path versionRoot) {
        return versionRoot.resolve(RUNTIMES_DIR).toAbsolutePath().normalize();
    }

    /// List imported archive saves, newest first.
    public static @Unmodifiable List<MindustrySaveArchive> listArchives(Path versionRoot) throws IOException {
        Path archivesDir = archivesDir(versionRoot);
        if (!Files.isDirectory(archivesDir)) {
            return List.of();
        }

        List<MindustrySaveArchive> result = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(archivesDir)) {
            for (Path entry : stream) {
                if (!Files.isRegularFile(entry) || !isZip(entry.getFileName().toString())) {
                    continue;
                }
                result.add(readArchive(entry));
            }
        }
        result.sort(Comparator.comparing(MindustrySaveArchive::lastModified).reversed());
        return List.copyOf(result);
    }

    /// Import a `.zip` data archive into the version's archive storage.
    public static MindustrySaveArchive importArchive(Path versionRoot, Path source) throws IOException {
        if (!Files.isRegularFile(source)) {
            throw new IOException("Save archive does not exist: " + source);
        }
        if (!isZip(source.getFileName().toString())) {
            throw new IOException("Save archive must be a .zip file: " + source);
        }

        MindustrySaveArchive sourceArchive = readArchive(source);
        if (!looksLikeDataArchive(sourceArchive)) {
            throw new IOException("Not a Mindustry data archive: " + source);
        }

        Path archivesDir = archivesDir(versionRoot);
        Files.createDirectories(archivesDir);
        Path target = uniqueArchivePath(archivesDir, source.getFileName().toString());
        Path staging = Files.createTempFile(archivesDir, ".import-", ".tmp");
        try {
            Files.copy(source, staging, StandardCopyOption.REPLACE_EXISTING);
            if (Files.mismatch(source, staging) != -1 || !looksLikeDataArchive(readArchive(staging))) {
                throw new IOException("Archive changed during import");
            }
            Files.move(staging, target);
            return readArchive(target);
        } finally {
            Files.deleteIfExists(staging);
        }
    }

    /// Trash the imported file but never discard a runtime with independent progress.
    public static synchronized void deleteArchive(Path versionRoot, String archiveFileName) throws IOException {
        Path archive = resolveArchive(versionRoot, archiveFileName);
        if (FileUtils.deleteSafely(archive)) {
            Path runtime = runtimeDir(versionRoot, archive.getFileName().toString());
            if (Files.isDirectory(runtime)) {
                retainRuntime(versionRoot, runtime);
            }
        }
    }

    /// Resolves the current launch target without disk access, including archive selection.
    public static Path resolveLaunchDataDir(Path versionRoot, MindustryVersion version) {
        return resolveLaunchDataDir(versionRoot, version.resolveDataDir(versionRoot), version.getLaunchSaveFile());
    }

    /// Makes a first-use ZIP available to file operations. An existing runtime is authoritative
    /// only while the source archive still matches the recorded digest.
    public static synchronized Path ensureLaunchDataDir(Path versionRoot, MindustryVersion version)
            throws IOException {
        Path base = version.resolveDataDir(versionRoot);
        String selected = version.getLaunchSaveFile();
        if (selected == null || selected.isBlank()) {
            return base;
        }
        Path runtime = resolveLaunchDataDir(versionRoot, base, selected);
        if (!runtime.equals(base)) {
            migrateLegacyRuntime(versionRoot, selected, runtime);
        }
        if (Files.isDirectory(runtime) && !runtime.equals(base)) {
            Path archive = resolveArchive(versionRoot, selected);
            String digest = DigestUtils.digestToString("SHA-256", archive);
            if (!isRuntimeCurrent(runtime, archive, digest)) {
                throw new ChangedArchive(archive, runtime, digest);
            }
            return runtime;
        }
        return prepareArchive(versionRoot, selected);
    }

    /// Adopt a changed archive only when the user explicitly elects to keep current progress.
    public static synchronized void keepRuntime(Path root, String name) throws IOException {
        Path archive = resolveArchive(root, name);
        Path runtime = runtimeDir(root, name);
        if (!name.equals(readMarker(runtime).getProperty("archive"))) throw new IOException("Unknown runtime owner");
        writeMarker(runtime, archive, DigestUtils.digestToString("SHA-256", archive));
    }

    /// Only an explicit switch may replace progress made since the ZIP was imported.
    public static final class ChangedArchive extends IOException {
        private final Path file;
        private final String digest;

        private ChangedArchive(Path archive, Path runtime, String digest) {
            super("Archive changed: " + archive + " / " + runtime);
            this.file = archive;
            this.digest = digest;
        }

        /// Confirmation belongs to the specific archive that triggered the question.
        public void check(Path root, String selected) throws IOException {
            if (!file.equals(resolveArchive(root, selected))
                    || !digest.equals(DigestUtils.digestToString("SHA-256", file))) {
                throw new IOException("Selected archive changed during confirmation");
            }
        }
    }

    /// A directory created by a browser or an interrupted extraction is not yet a
    /// playable archive. Read-only checks and exit sync must not upload such a tree.
    public static boolean isLaunchDataDirReady(Path versionRoot, MindustryVersion version,
                                                Path expected) throws IOException {
        String selected = version.getLaunchSaveFile();
        Path base = version.resolveDataDir(versionRoot);
        if (!expected.equals(resolveLaunchDataDir(versionRoot, base, selected)) || !Files.isDirectory(expected)) {
            return false;
        }
        return selected == null || selected.isBlank()
                || (!expected.equals(base) && isRuntimeCurrent(expected, resolveArchive(versionRoot, selected),
                DigestUtils.digestToString("SHA-256", resolveArchive(versionRoot, selected))));
    }

    /// Resolve the effective data directory for launch.
    ///
    /// When no archive is selected, the caller-provided `defaultDataDir` is
    /// returned. When an archive is selected, Xenon extracts it into a managed
    /// runtime directory and returns that directory; the user's global or
    /// isolated data directory is not overwritten.
    public static synchronized Path prepare(Path versionRoot,
                               Path defaultDataDir,
                               @Nullable String selectedArchiveFile) throws IOException {
        if (selectedArchiveFile == null || selectedArchiveFile.isBlank()) {
            return defaultDataDir;
        }

        return prepareArchive(versionRoot, selectedArchiveFile);
    }

    /// Stage and validate a changed archive before touching the playable tree.
    private static Path prepareArchive(Path versionRoot, String selectedArchiveFile) throws IOException {
        Path archive = resolveArchive(versionRoot, selectedArchiveFile);
        Path runtime = runtimeDir(versionRoot, archive.getFileName().toString());
        migrateLegacyRuntime(versionRoot, selectedArchiveFile, runtime);
        String digest = DigestUtils.digestToString("SHA-256", archive);
        if (isRuntimeCurrent(runtime, archive, digest)) {
            return runtime;
        }
        if (!looksLikeDataArchive(readArchive(archive))) {
            throw new IOException("Not a Mindustry data archive: " + archive);
        }
        Path staging = Files.createTempDirectory(Files.createDirectories(runtimesDir(versionRoot)), ".extract-");
        try {
            new Unzipper(archive, staging)
                    .setEncoding(StandardCharsets.UTF_8)
                    .setReplaceExistentFile(true)
                    .unzip();
            if (!digest.equals(DigestUtils.digestToString("SHA-256", archive))) {
                throw new IOException("Save archive changed during extraction: " + archive);
            }
            if (Files.isDirectory(runtime)) {
                preserveRuntimeModState(runtime, staging);
            }
            // A launch marker shipped in a ZIP never describes a crash on this device.
            Files.deleteIfExists(staging.resolve(MindustryCrashRecovery.LAUNCH_MARKER_NAME));
            writeMarker(staging, archive, digest);
            installRuntime(versionRoot, runtime, staging);
        } finally {
            FileUtils.deleteDirectoryQuietly(staging);
        }
        return runtime;
    }

    /// Keep the original (including saves, notes, backups and settings) for manual recovery.
    private static Path retainRuntime(Path versionRoot, Path runtime) throws IOException {
        Path backups = Files.createDirectories(versionRoot.resolve(RUNTIME_BACKUPS_DIR));
        Path previous = Files.createTempDirectory(backups, System.currentTimeMillis() + "-")
                .resolve(runtime.getFileName());
        Files.move(runtime, previous);
        Logger.LOG.info("Retained previous save runtime at " + previous);
        return previous;
    }

    /// Commit a prepared tree, putting the old directory back on any failed move.
    static void installRuntime(Path versionRoot, Path runtime, Path staging) throws IOException {
        @Nullable Path previous = Files.isDirectory(runtime) ? retainRuntime(versionRoot, runtime) : null;
        try {
            Files.move(staging, runtime);
        } catch (IOException | RuntimeException failed) {
            if (previous != null) {
                try {
                    Files.move(previous, runtime);
                } catch (IOException | RuntimeException rollback) {
                    failed.addSuppressed(rollback);
                    throw new IOException("Previous save runtime retained at " + previous, failed);
                }
            }
            throw failed;
        }
    }

    /// Resolves the data directory a launch would use for a given archive
    /// selection without extracting the archive or touching the disk.
    ///
    /// UI pages use this to inspect the same directory the game will write to;
    /// the returned runtime directory may not exist yet.
    ///
    /// @param versionRoot the instance's version root
    /// @param defaultDataDir the data directory used when no archive is selected
    /// @param selectedArchiveFile the instance's selected archive file name, or `null` for no archive
    /// @return the effective data directory for the next launch
    public static Path resolveLaunchDataDir(Path versionRoot,
                                            Path defaultDataDir,
                                            @Nullable String selectedArchiveFile) {
        if (selectedArchiveFile == null || selectedArchiveFile.isBlank()) {
            return defaultDataDir;
        }
        return isArchiveName(selectedArchiveFile) ? runtimeDir(versionRoot, selectedArchiveFile) : defaultDataDir;
    }

    private static boolean isArchiveName(String fileName) {
        if (!isZip(fileName) || fileName.indexOf('/') >= 0 || fileName.indexOf('\\') >= 0) {
            return false;
        }
        try {
            Path file = Path.of(fileName).getFileName();
            return file != null && fileName.equals(file.toString());
        } catch (InvalidPathException invalid) {
            return false;
        }
    }

    /// Read directly from the untouched runtime into staging. A failed copy aborts
    /// the rebuild before anything has been moved away from the playable location.
    private static void preserveRuntimeModState(Path previous, Path staging) throws IOException {
        Path mods = previous.resolve("mods");
        if (Files.isDirectory(mods)) {
            Path target = Files.createDirectories(staging.resolve("mods"));
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(mods)) {
                for (Path entry : stream) {
                    applyPreservedModEntry(target, entry);
                }
            }
        }
        LinkedHashMap<String, Object> flags = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : MindustrySettingsBin.readValues(previous).entrySet()) {
            if (entry.getKey().startsWith("mod-") && entry.getKey().endsWith("-enabled")) {
                flags.put(entry.getKey(), entry.getValue());
            }
        }
        if (!flags.isEmpty()) {
            MindustrySettingsBin.putValuesOrThrow(staging, flags);
        }
        Path oldState = previous.resolve(MindustryCrashRecovery.STATE_DIR_NAME);
        Path newState = staging.resolve(MindustryCrashRecovery.STATE_DIR_NAME);
        if (Files.isDirectory(oldState) && !Files.exists(newState)) {
            FileUtils.copyDirectory(oldState, newState);
        }
    }

    /// Replays one preserved mods entry into the freshly extracted mods folder.
    ///
    /// <p>Directory mods cannot be toggled by renaming, so they are restored
    /// under their original name; newly extracted content wins when the
    /// archive already provides the same name. Regular archives keep the
    /// `.disabled` handling of {@link #applyPreservedModFile(Path, Path)},
    /// and any other entry type is skipped.</p>
    ///
    /// @param modsDir freshly extracted mods folder
    /// @param preserved preserved entry from the pre-rebuild mods folder
    /// @throws IOException when the entry cannot be copied
    private static void applyPreservedModEntry(Path modsDir, Path preserved) throws IOException {
        if (Files.isDirectory(preserved)) {
            Path target = modsDir.resolve(preserved.getFileName().toString());
            if (!Files.exists(target)) {
                FileUtils.copyDirectory(preserved, target);
            }
        } else if (Files.isRegularFile(preserved)) {
            applyPreservedModFile(modsDir, preserved);
        }
    }

    /// Restores one preserved archive: re-applies its disabled state, or
    /// copies a user-added archive the new extraction does not provide.
    ///
    /// @param modsDir freshly extracted mods folder
    /// @param preserved preserved archive file
    /// @throws IOException when the file cannot be copied or renamed
    private static void applyPreservedModFile(Path modsDir, Path preserved) throws IOException {
        String fileName = preserved.getFileName().toString();
        boolean disabled = fileName.toLowerCase(Locale.ROOT).endsWith(".disabled");
        String base = disabled
                ? fileName.substring(0, fileName.length() - ".disabled".length())
                : fileName;
        Path enabledTarget = modsDir.resolve(base);
        Path disabledTarget = modsDir.resolve(base + ".disabled");
        if (disabled) {
            if (Files.isRegularFile(enabledTarget)) {
                Files.move(enabledTarget, disabledTarget, StandardCopyOption.REPLACE_EXISTING);
            } else if (!Files.exists(disabledTarget)) {
                Files.copy(preserved, disabledTarget, StandardCopyOption.COPY_ATTRIBUTES);
            }
        } else if (!Files.exists(enabledTarget) && !Files.exists(disabledTarget)) {
            Files.copy(preserved, enabledTarget, StandardCopyOption.COPY_ATTRIBUTES);
        }
    }

    private static MindustrySaveArchive readArchive(Path archive) throws IOException {
        long size = Files.size(archive);
        Instant modified = Files.getLastModifiedTime(archive).toInstant();
        boolean hasSettings = false;
        int maps = 0;
        int sectors = 0;
        int replays = 0;
        int mods = 0;

        try (ZipArchiveReader reader = CompressingUtils.openZipFileWithPossibleEncoding(archive, StandardCharsets.UTF_8)) {
            for (ZipArchiveEntry entry : reader.getEntries()) {
                if (entry.isDirectory()) {
                    continue;
                }
                String name = normalizeEntry(entry.getName());
                String lower = name.toLowerCase(Locale.ROOT);
                if ("settings.bin".equals(lower)) {
                    hasSettings = true;
                } else if (lower.startsWith("maps/") && lower.endsWith(".msav")) {
                    maps++;
                } else if (lower.startsWith("saves/") && lower.endsWith(".msav")) {
                    sectors++;
                } else if (lower.startsWith("saves/") && lower.endsWith(".mrep")) {
                    replays++;
                } else if (lower.startsWith("mods/") && (lower.endsWith(".zip") || lower.endsWith(".jar"))) {
                    mods++;
                }
            }
        }

        return new MindustrySaveArchive(archive, size, modified, hasSettings, maps, sectors, replays, mods);
    }

    private static boolean looksLikeDataArchive(MindustrySaveArchive archive) {
        return archive.hasSettings()
                || archive.maps() > 0
                || archive.sectors() > 0
                || archive.replays() > 0
                || archive.mods() > 0;
    }

    private static Path resolveArchive(Path versionRoot, String archiveFileName) throws IOException {
        if (!isArchiveName(archiveFileName)) {
            throw new IOException("Save archive must be a .zip file name, not a path: " + archiveFileName);
        }
        Path archivesDir = archivesDir(versionRoot);
        Path archive = archivesDir.resolve(archiveFileName).toAbsolutePath().normalize();
        if (!archive.startsWith(archivesDir)) {
            throw new IOException("Save archive escapes archive directory: " + archiveFileName);
        }
        if (!Files.isRegularFile(archive)) {
            throw new IOException("Selected save archive does not exist: " + archive);
        }
        return archive;
    }

    private static Path uniqueArchivePath(Path archiveDir, String fileName) {
        String base = fileName;
        String ext = "";
        int dot = fileName.lastIndexOf('.');
        if (dot > 0) {
            base = fileName.substring(0, dot);
            ext = fileName.substring(dot);
        }

        Path target = archiveDir.resolve(fileName);
        for (int index = 1; Files.exists(target); index++) {
            target = archiveDir.resolve(base + "-" + index + ext);
        }
        return target;
    }

    private static String safeRuntimeName(String fileName) {
        return fileName.replaceAll("[<>:\"/\\\\|?*\\x00-\\x1F]", "_");
    }

    /// Include the exact 96-character boundary: a genuine file name of that
    /// length can also be the old prefix of another, longer archive.
    private static Path runtimeDir(Path versionRoot, String archiveFileName) {
        String safe = safeRuntimeName(archiveFileName);
        if (safe.length() >= LEGACY_NAME_LIMIT) {
            byte[] digest = DigestUtils.digest("SHA-256", archiveFileName.getBytes(StandardCharsets.UTF_8));
            // A compact name without the .zip suffix cannot alias a short archive.
            safe = "archive-" + HexFormat.of().formatHex(digest, 0, 16);
        }
        return runtimesDir(versionRoot).resolve(safe).toAbsolutePath().normalize();
    }

    /// Only the original archive named in the marker can claim a truncated tree.
    /// Never guess from a prefix, replace an existing destination, or migrate a link.
    private static void migrateLegacyRuntime(Path versionRoot, String fileName, Path runtime) throws IOException {
        if (fileName.length() < LEGACY_NAME_LIMIT || Files.exists(runtime, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Path legacy;
        try {
            String prefix = safeRuntimeName(fileName).substring(0, LEGACY_NAME_LIMIT);
            if (Character.isHighSurrogate(prefix.charAt(prefix.length() - 1))) {
                return;
            }
            legacy = runtimesDir(versionRoot).resolve(prefix);
            if (!Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(legacy.resolve(MARKER_FILE), LinkOption.NOFOLLOW_LINKS)
                    || !fileName.equals(readMarker(legacy).getProperty("archive"))) {
                return;
            }
        } catch (IOException | InvalidPathException unreadable) {
            Logger.LOG.warning("Leaving an unverified legacy save runtime in place", unreadable);
            return;
        }
        Files.move(legacy, runtime);
    }

    private static Properties readMarker(Path runtime) throws IOException {
        Properties properties = new Properties();
        Path marker = runtime.resolve(MARKER_FILE);
        if (Files.isRegularFile(marker)) {
            try (var in = Files.newInputStream(marker)) {
                properties.load(in);
            } catch (IllegalArgumentException malformed) {
                throw new IOException("Unreadable save archive marker: " + marker, malformed);
            }
        }
        return properties;
    }

    /// Match the actual ZIP bytes, not a timestamp changed by copying or syncing files.
    /// Older markers lack a checksum. Prefer the existing progress on a same-size match
    /// during this one-time upgrade, then use checksums on every subsequent launch.
    private static boolean isRuntimeCurrent(Path runtimeDir, Path archive, String digest) throws IOException {
        Properties properties = readMarker(runtimeDir);
        if (!archive.getFileName().toString().equals(properties.getProperty("archive"))) {
            return false;
        }
        String previous = properties.getProperty("sha256");
        return digest.equals(previous);
    }

    /// Commit a checksum only after successful extraction or migration of an old marker.
    private static void writeMarker(Path runtimeDir, Path archive, String digest) throws IOException {
        Properties properties = new Properties();
        properties.setProperty("archive", archive.getFileName().toString());
        properties.setProperty("size", Long.toString(Files.size(archive)));
        properties.setProperty("modified", Long.toString(Files.getLastModifiedTime(archive).toMillis()));
        properties.setProperty("sha256", digest);
        FileUtils.saveSafely(runtimeDir.resolve(MARKER_FILE),
                out -> properties.store(out, "Xenon Mindustry save archive runtime"));
    }

    private static String normalizeEntry(String name) {
        return name.replace('\\', '/').replaceFirst("^/+", "");
    }

    private static boolean isZip(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".zip");
    }

    private MindustryLaunchSaveService() {
    }
}
