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
package determination.xenon.mindustry.modpack;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.VersionVariant;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import determination.xenon.mindustry.uuid.SanitizedSettings;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static determination.xenon.util.logging.Logger.LOG;

/// Packs a Mindustry instance (`game.jar` + `mods/` + `saves/` + `schematics/`
/// + `maps/` + `settings.bin`) into a single `.xenon` zip archive described by
/// a top-level `xenon-modpack.json`.
///
/// The accompanying [XenonModpackInstaller] can replay the zip onto a fresh
/// version-root. When sanitized, personal identity entries in `settings.bin`
/// are stripped and standalone `server_list.json` files are excluded so private
/// server addresses are not leaked.
@NotNullByDefault
public final class XenonModpackPacker {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    public static final String MANIFEST = "xenon-modpack.json";
    public static final String GAME_JAR = "game.jar";
    private static final int BUFFER_SIZE = 64 * 1024;

    private XenonModpackPacker() {
    }

    /// Packs the given version into `zipFile` with sanitization enabled.
    ///
    /// @param repo    repository owning the version root
    /// @param version instance to pack
    /// @param zipFile destination archive, overwritten
    /// @return the manifest written into the archive
    /// @throws IOException when the jar is missing or a file cannot be read/written
    public static XenonModpackManifest pack(XenonGameRepository repo,
                                            MindustryVersion version,
                                            Path zipFile) throws IOException {
        return pack(repo, version, zipFile, ExportMonitor.NONE);
    }

    /// Packs the given version into `zipFile`, reporting progress and honouring
    /// cancellation, with sanitization enabled.
    ///
    /// @param repo    repository owning the version root
    /// @param version instance to pack
    /// @param zipFile destination archive, overwritten
    /// @param monitor progress / cancellation sink
    /// @return the manifest written into the archive
    /// @throws IOException when the jar is missing or a file cannot be read/written
    public static XenonModpackManifest pack(XenonGameRepository repo,
                                            MindustryVersion version,
                                            Path zipFile,
                                            ExportMonitor monitor) throws IOException {
        return pack(repo, version, zipFile, monitor, true);
    }

    /// Packs one instance into a `.xenon` archive.
    ///
    /// With `sanitize`, `settings.bin` is rewritten into the archive without
    /// the entries that identify the exporting player (`uuid`, `usid-*`, `ip`,
    /// `name`, `servers`, ban lists) and standalone `server_list.json` files
    /// (whether at the data directory root or inside subdirectories) are
    /// excluded. Historical backups, notes and retention metadata are private;
    /// don't even list their filenames in the public manifest.
    /// The live files in the data directory are never modified: the
    /// filtered `settings.bin` copy is staged in a temporary file and only that
    /// copy is zipped. The manifest records which keys and files were dropped
    /// so the recipient can see exactly what was redacted.
    ///
    /// @param repo     repository owning the version root
    /// @param version  instance to pack
    /// @param zipFile  destination archive, overwritten
    /// @param monitor  progress / cancellation sink
    /// @param sanitize whether to strip personal identity and private server lists
    /// @return the manifest written into the archive
    /// @throws IOException when the jar is missing or a file cannot be read/written
    public static XenonModpackManifest pack(XenonGameRepository repo,
                                            MindustryVersion version,
                                            Path zipFile,
                                            ExportMonitor monitor,
                                            boolean sanitize) throws IOException {
        Path versionRoot = repo.getVersionRoot(version);
        Path dataDir = MindustryLaunchSaveService.ensureLaunchDataDir(versionRoot, version);

        XenonModpackManifest manifest = new XenonModpackManifest();
        manifest.name = version.getName();
        manifest.version = "1";
        manifest.variant = version.getVariant();
        manifest.minBuild = version.getBuild();
        manifest.javaRelease = version.getJavaReq();
        manifest.releaseTag = version.getReleaseTag();
        manifest.buildType = version.getBuildType();
        if (!sanitize) {
            MindustrySettingsBin.readForUpdate(dataDir);
            manifest.keep = version.getAutoBackupKeep();
            manifest.budgetMiB = version.getBackupBudgetMiB();
        }
        manifest.exportedAt = Instant.now().toString();
        manifest.sanitized = sanitize;

        List<PendingEntry> entries = new ArrayList<>();
        Path jar = version.resolveJar(versionRoot);
        if (!Files.isRegularFile(jar)) {
            throw new IOException("Mindustry client jar not found: " + jar);
        }
        Path output = zipFile.toAbsolutePath().normalize();
        boolean replacing = Files.exists(output);
        if (replacing && (Files.isSameFile(output, jar)
                || Files.isRegularFile(dataDir.resolve("settings.bin"))
                && Files.isSameFile(output, dataDir.resolve("settings.bin")))) {
            throw new IOException("Cannot overwrite an instance file with an export");
        }
        entries.add(new PendingEntry(jar, GAME_JAR, Files.size(jar)));

        List<String> content = new ArrayList<>(List.of("mods", "saves", "schematics", "maps", "assetCache", "replays"));
        if (!sanitize) {
            content.add("settings_backups");
            content.add("settings-backups");
            Path backup = dataDir.resolve("settings_backup.bin");
            if (Files.isRegularFile(backup)) entries.add(new PendingEntry(backup, "settings_backup.bin", Files.size(backup)));
        }
        for (String dir : content) {
            Path src = dataDir.resolve(dir);
            if (Files.isSymbolicLink(src)) throw new IOException("Linked content directory: " + src);
            if (!Files.isDirectory(src)) continue;
            try (Stream<Path> files = Files.walk(src)) {
                for (Path file : files.filter(Files::isRegularFile)
                        .sorted(Comparator.comparing(Path::toString))
                        .toList()) {
                    if (Files.isSymbolicLink(file)) throw new IOException("Linked content: " + file);
                    String relative = src.relativize(file).toString().replace('\\', '/');
                    String entryName = dir + "/" + relative;
                    // A prior export may itself contain private settings and backups.
                    boolean pack = relative.toLowerCase(java.util.Locale.ROOT).endsWith(".xenon");
                    if (sanitize && pack) continue;
                    if (replacing && Files.isSameFile(file, output)) {
                        if (pack) continue;
                        throw new IOException("Cannot overwrite an instance file with an export");
                    }
                    if (sanitize && "saves".equals(dir)
                            && relative.regionMatches(true, 0, "backups/", 0, "backups/".length())) {
                        continue;
                    }
                    if (sanitize && SanitizedSettings.isPersonalFile(entryName)) {
                        manifest.removedFiles.add(entryName);
                        LOG.info("Excluding personal file from sanitized export: " + entryName);
                        continue;
                    }
                    entries.add(new PendingEntry(file, entryName, Files.size(file)));
                }
            }
        }

        Path settings = dataDir.resolve("settings.bin");
        @Nullable Path stagedSettings = null;
        if (Files.isDirectory(dataDir)) {
            try (Stream<Path> rootFiles = Files.list(dataDir)) {
                List<Path> personalFiles = rootFiles
                        .filter(Files::isRegularFile)
                        .filter(p -> p.getFileName() != null
                                && SanitizedSettings.isPersonalFile(p.getFileName().toString()))
                        .sorted()
                        .toList();
                for (Path personalFile : personalFiles) {
                    String fileName = personalFile.getFileName().toString();
                    if (sanitize) {
                        manifest.removedFiles.add(fileName);
                        LOG.info("Excluding " + fileName + " from sanitized export");
                    } else {
                        entries.add(new PendingEntry(personalFile, fileName, Files.size(personalFile)));
                    }
                }
            }
        }

        Path parent = Files.createDirectories(output.getParent());
        Path stagedPack = Files.createTempFile(parent, ".xenon-export-", ".tmp");
        try {
            if (Files.isRegularFile(settings)) {
                if (sanitize) {
                    SanitizedSettings filtered = SanitizedSettings.filter(MindustrySettingsBin.readForUpdate(dataDir));
                    if (!filtered.values().isEmpty()) {
                        stagedSettings = Files.createTempFile(parent, ".xenon-settings-", ".bin");
                        MindustrySettingsBin.writeFile(stagedSettings, filtered.values());
                        entries.add(new PendingEntry(stagedSettings, "settings.bin", Files.size(stagedSettings)));
                    }
                    for (String key : filtered.removedKeys()) {
                        // usid- keys include the actual address of a private server.
                        manifest.removedSettingsKeys.add(key.regionMatches(true, 0, "usid-", 0, 5) ? "usid-*" : key);
                    }
                } else {
                    entries.add(new PendingEntry(settings, "settings.bin", Files.size(settings)));
                }
            }
            if (replacing) {
                for (PendingEntry entry : entries) {
                    if (Files.isSameFile(output, entry.file())) throw new IOException("Cannot overwrite instance data");
                }
            }
            long totalBytes = entries.stream().mapToLong(PendingEntry::size).sum();
            monitor.update(0, totalBytes);
            long written = 0;
            try (OutputStream os = Files.newOutputStream(stagedPack);
                 ZipOutputStream zip = new ZipOutputStream(os)) {
                for (PendingEntry entry : entries) {
                    monitor.checkCancelled();
                    written = addFile(zip, manifest, entry, written, totalBytes, monitor);
                }

                monitor.checkCancelled();
                zip.putNextEntry(new ZipEntry(MANIFEST));
                zip.write(GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                monitor.update(totalBytes, totalBytes);
            }
            monitor.checkCancelled();
            try {
                Files.move(stagedPack, output, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(stagedPack, output, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            try {
                Files.deleteIfExists(stagedPack);
            } finally {
                if (stagedSettings != null) Files.deleteIfExists(stagedSettings);
            }
        }
        LOG.info("Xenon Modpack written: " + zipFile + " (" + manifest.files.size() + " entries)");
        return manifest;
    }

    private static long addFile(ZipOutputStream zip,
                                XenonModpackManifest manifest,
                                PendingEntry entry,
                                long written,
                                long totalBytes,
                                ExportMonitor monitor) throws IOException {
        MessageDigest digest = sha1Digest();
        long start = written;
        zip.putNextEntry(new ZipEntry(entry.entryName()));
        byte[] buffer = new byte[BUFFER_SIZE];
        try (InputStream in = new DigestInputStream(Files.newInputStream(entry.file()), digest)) {
            int read;
            while ((read = in.read(buffer)) >= 0) {
                monitor.checkCancelled();
                zip.write(buffer, 0, read);
                written += read;
                monitor.update(written, totalBytes);
            }
        }
        zip.closeEntry();
        if (written - start != entry.size()) {
            throw new IOException("File size changed during export: " + entry.entryName());
        }
        manifest.files.add(new XenonModpackManifest.Entry(
                entry.entryName(), entry.size(), hex(digest.digest()), "bundled"));
        return written;
    }

    private static MessageDigest sha1Digest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException ex) {
            throw new IOException("SHA-1 digest is unavailable", ex);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private record PendingEntry(Path file, String entryName, long size) {
    }

    /// Receives byte progress from a streaming modpack export.
    public interface ExportMonitor {
        ExportMonitor NONE = new ExportMonitor() {
        };

        /// Called whenever the packer has written more payload bytes.
        default void update(long writtenBytes, long totalBytes) {
        }

        /// Whether the caller has requested cancellation.
        default boolean isCancelled() {
            return false;
        }

        /// Throws a cancellation exception when the export should stop.
        default void checkCancelled() {
            if (isCancelled()) {
                throw new CancellationException("Modpack export cancelled");
            }
        }
    }

    /// POJO mirroring `xenon-modpack.json`. Public for Gson + UI.
    public static final class XenonModpackManifest {
        public @Nullable String name;
        public @Nullable String version;
        public @Nullable VersionVariant variant;
        public int minBuild;
        public int javaRelease;
        public @Nullable String releaseTag;
        public @Nullable String buildType;
        public int keep;
        public int budgetMiB;
        public @Nullable String exportedAt;
        public final List<Entry> files = new ArrayList<>();
        public final Map<String, String> settings = new LinkedHashMap<>();
        /// Whether personal identity and private server lists were stripped.
        public boolean sanitized = true;
        /// Settings keys dropped by the sanitizer, for recipient transparency.
        public final List<String> removedSettingsKeys = new ArrayList<>();
        /// Standalone personal files excluded by the sanitizer (e.g. `server_list.json`).
        public final List<String> removedFiles = new ArrayList<>();

        /// One bundled or referenced archive entry.
        public static final class Entry {
            public @Nullable String path;
            public long size;
            public @Nullable String sha1;
            public @Nullable String source; // "bundled" | "github" | "url"

            public Entry() {
            }

            public Entry(String path, long size, String sha1, String source) {
                this.path = path;
                this.size = size;
                this.sha1 = sha1;
                this.source = source;
            }
        }
    }
}
