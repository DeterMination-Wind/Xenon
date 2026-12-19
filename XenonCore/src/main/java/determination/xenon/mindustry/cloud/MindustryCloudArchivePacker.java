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

import determination.xenon.mindustry.cloud.MindustryCloudArchiveManifest.FileEntry;
import determination.xenon.mindustry.cloud.MindustryCloudArchiveManifest.ModEntry;
import determination.xenon.mindustry.download.ProgressCallback;
import determination.xenon.mindustry.mod.MindustryLocalMod;
import determination.xenon.mindustry.mod.MindustryModManager;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/// Packs one Mindustry instance into a restorable cloud archive.
///
/// The manifest includes private data, external asset references and every
/// installed Mod original. A catalog entry does not prove that the same release
/// will still be available when the snapshot is restored.
///
/// The archive is written to a sibling temp file and moved into place only when
/// it is complete, so a cancellation or failure never leaves a half archive.
///
/// [#plan] predicts the archive content for the upload-format decision, while
/// [#pack] hashes the bytes it actually writes and records those values in the
/// manifest, so a file changing mid-pack cannot make the manifest lie.
@NotNullByDefault
public final class MindustryCloudArchivePacker {

    /// Includable top-level directories, in archive order.
    private static final List<String> DIRECTORIES = List.of("saves", "maps", "schematics", "assetCache");

    /// Shared I/O buffer size used for streaming reads and buffered zip writes.
    private static final int IO_BUFFER_SIZE = 64 * 1024;

    /// One pack configuration.
    ///
    /// @param gameVersion  game version such as `v157`, or empty
    /// @param build        game build number, or 0
    /// @param indexedMods  retained for compatibility with older callers
    /// @param maxModBytes  total byte budget for all Mod originals
    /// @param maxTotalBytes hard upper bound for the finished archive, or 0
    public record Options(String gameVersion, int build, Set<String> indexedMods,
                          long maxModBytes, long maxTotalBytes) {

        /// Uses the same size ceiling as the installer.
        ///
        /// @param gameVersion game version
        /// @param build       game build
        /// @param indexedMods legacy public index hint
        public Options(String gameVersion, int build, Set<String> indexedMods) {
            this(gameVersion, build, indexedMods, MindustryCloudArchiveInstaller.MAX_TOTAL_BYTES, 0);
        }

        /// Copies the indexed set and normalises names for lookup.
        public Options {
            indexedMods = indexedMods.stream()
                    .map(value -> value.toLowerCase(Locale.ROOT))
                    .collect(Collectors.toUnmodifiableSet());
        }
    }

    /// Result of one pack operation.
    ///
    /// @param archive finished archive path
    /// @param manifest manifest written into the archive
    /// @param size     archive size in bytes
    public record Result(Path archive, MindustryCloudArchiveManifest manifest, long size) {
    }

    /// One file selected for inclusion in the archive.
    ///
    /// @param archivePath archive-relative path with `/` separators
    /// @param source      file the bytes are read from
    /// @param size        uncompressed size in bytes
    /// @param sha256      lowercase hex SHA-256 of the file
    public record PlannedFile(String archivePath, Path source, long size, String sha256) {
    }

    /// A prediction of the archive content, computed before the archive is opened.
    ///
    /// [#pack] uses [#files] to choose what to write, but records the size and
    /// hash of the bytes it actually writes instead of these predicted values.
    ///
    /// @param files selected files in archive order
    /// @param mods  Mods recorded in the manifest
    public record Plan(@Unmodifiable List<PlannedFile> files,
                       @Unmodifiable List<ModEntry> mods) {

        /// Copies both lists defensively.
        public Plan {
            files = List.copyOf(files);
            mods = List.copyOf(mods);
        }
    }

    /// Selects every file and Mod the archive will contain.
    ///
    /// Sorted gameplay files and external assets precede settings and Mod originals.
    /// [#pack] hashes the outgoing bytes again to detect concurrent changes.
    ///
    /// Mod descriptors may omit `displayName` and `version`, so the recorded
    /// Mod name and version are normalised to non-empty values here: both the
    /// manifest and the upload metadata consume them without null checks.
    ///
    /// @param dataDir instance data directory
    /// @param options pack configuration
    /// @return the immutable plan
    /// @throws IOException when a directory walk or file read fails
    public static Plan plan(Path dataDir, Options options) throws IOException {
        return plan(dataDir, options, null);
    }

    /// Selects every file and Mod the archive will contain, with cancellation.
    ///
    /// Cancellation is honoured while walking and hashing, before any archive
    /// is opened.
    ///
    /// @param dataDir   instance data directory
    /// @param options   pack configuration
    /// @param cancelled cancellation flag, or `null`
    /// @return the immutable plan
    /// @throws IOException when a directory walk or file read fails, or the
    ///                     caller cancels
    public static Plan plan(Path dataDir, Options options,
                            @Nullable AtomicBoolean cancelled) throws IOException {
        checkCancelled(cancelled);
        List<PlannedFile> files = new ArrayList<>();
        for (String directory : DIRECTORIES) {
            files.addAll(planDirectory(dataDir.resolve(directory), directory, cancelled));
        }
        Path settings = dataDir.resolve("settings.bin");
        if (Files.isRegularFile(settings)) {
            files.add(plannedFile(settings, "settings.bin", cancelled));
        }
        List<ModEntry> mods = new ArrayList<>();
        // A public index name cannot reproduce the exact bytes, version or disabled state.
        // Keep originals until a source can guarantee those properties.
        Map<Path, PlannedFile> originals = new HashMap<>();
        long remaining = options.maxModBytes();
        for (PlannedFile file : planDirectory(dataDir.resolve("mods"), "mods", cancelled)) {
            if (file.size() > remaining) {
                throw new IOException("Mod originals exceed the configured size limit");
            }
            remaining -= file.size();
            files.add(file);
            originals.put(file.source().toAbsolutePath().normalize(), file);
        }
        for (MindustryLocalMod mod : scanMods(dataDir)) {
            checkCancelled(cancelled);
            Path source = mod.getFile();
            PlannedFile original = originals.get(source.toAbsolutePath().normalize());
            if (original == null && !Files.isDirectory(source)) {
                throw new IOException("Mod changed while planning: " + source);
            }
            String modVersion = mod.getVersion();
            mods.add(new ModEntry(mod.getInternalName(), mod.displayName(),
                    modVersion == null ? "" : modVersion, original == null ? "" : original.sha256(),
                    true, source.getFileName().toString(),
                    mod.isEnabled() && !mod.isUnparsable() && !mod.isIgnoredByDuplicate()));
        }
        validatePlan(files);
        return new Plan(files, mods);
    }

    /// Validates planned entries against the installer's restore rules and caps.
    ///
    /// @param files planned files in archive order
    /// @throws IOException when an entry is not restorable or a cap is exceeded
    private static void validatePlan(List<PlannedFile> files) throws IOException {
        if (files.size() >= MindustryCloudArchiveInstaller.MAX_ENTRIES) {
            throw new IOException("cloud archive has too many entries");
        }
        long total = 0;
        Set<Path> distinct = new java.util.HashSet<>();
        for (PlannedFile file : files) {
            if (!MindustryCloudManifestPlan.isRestorablePath(file.archivePath())) {
                throw new IOException("cloud archive entry is not restorable: "
                        + file.archivePath());
            }
            if (!distinct.add(Path.of(file.archivePath()).normalize())) {
                throw new IOException("Duplicate cloud file: " + file.archivePath());
            }
            if (file.size() < 0 || file.size() > MindustryCloudArchiveInstaller.MAX_TOTAL_BYTES - total) {
                throw new IOException("cloud archive is too large");
            }
            total += file.size();
        }
    }

    /// Packs one instance.
    ///
    /// The manifest records the size and SHA-256 of the bytes actually written,
    /// not the values predicted by [#plan]. When a written file differs from its
    /// planned entry, the staged copy is discarded.
    ///
    /// @param dataDir   instance data directory
    /// @param target    archive destination
    /// @param options   pack configuration
    /// @param progress  optional byte progress receiver
    /// @param cancelled cancellation flag, or `null`
    /// @return the finished archive and its manifest
    /// @throws IOException when reading, writing or cancellation fails
    public static Result pack(Path dataDir, Path target, Options options,
                              @Nullable ProgressCallback progress,
                              @Nullable AtomicBoolean cancelled) throws IOException {
        return pack(dataDir, target, options, plan(dataDir, options, cancelled), progress,
                cancelled);
    }

    /// Packs one instance from an existing plan.
    ///
    /// The manifest records the size and SHA-256 of the bytes actually written,
    /// not the values predicted by [#plan]; packed Mod entries are rebuilt from
    /// those written digests so `mods[]` and `files[]` cannot disagree. When a
    /// written file differs from its planned entry, the staged copy is discarded.
    ///
    /// @param dataDir   instance data directory
    /// @param target    archive destination
    /// @param options   pack configuration
    /// @param plan      precomputed plan to write
    /// @param progress  optional byte progress receiver
    /// @param cancelled cancellation flag, or `null`
    /// @return the finished archive and its manifest
    /// @throws IOException when reading, writing or cancellation fails
    public static Result pack(Path dataDir, Path target, Options options, Plan plan,
                              @Nullable ProgressCallback progress,
                              @Nullable AtomicBoolean cancelled) throws IOException {
        checkCancelled(cancelled);
        if (plan.files().isEmpty()) throw new IOException("Empty cloud archive");
        validatePlan(plan.files());
        List<FileEntry> files = plan.files().stream()
                .map(file -> new FileEntry(file.archivePath(), file.size(), file.sha256())).toList();
        MindustryCloudArchiveManifest manifest = new MindustryCloudArchiveManifest(
                MindustryCloudArchiveManifest.SCHEMA, options.gameVersion(), options.build(), Instant.now(),
                writtenModEntries(plan.mods(), files), files);
        byte[] manifestBytes = manifest.toJson().toString().getBytes(StandardCharsets.UTF_8);
        long plannedBytes = plan.files().stream().mapToLong(PlannedFile::size).sum();
        if (manifestBytes.length > MindustryCloudArchiveInstaller.MAX_MANIFEST_BYTES
                || manifestBytes.length > MindustryCloudArchiveInstaller.MAX_TOTAL_BYTES - plannedBytes
                || options.maxTotalBytes() > 0 && plannedBytes + manifestBytes.length > options.maxTotalBytes()) {
            throw new IOException("cloud archive exceeds the restore limit including its manifest");
        }
        Path parent = target.toAbsolutePath().getParent();
        if (parent != null) Files.createDirectories(parent);
        checkCancelled(cancelled);
        Path temp = Files.createTempFile(target.toAbsolutePath().getParent(), ".xenon-cloud-", ".part");
        long written = 0;
        try {
            byte[] buffer = new byte[IO_BUFFER_SIZE];
            MessageDigest digest = digest();
            try (ZipOutputStream zip = new ZipOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(temp), IO_BUFFER_SIZE))) {
                for (PlannedFile file : plan.files()) {
                    WrittenFile packed = writePlannedFile(zip, file, written, options,
                            buffer, digest, progress, cancelled);
                    written = packed.written();
                    if (packed.entry().size() != file.size()
                            || !packed.entry().sha256().equalsIgnoreCase(file.sha256())) {
                        throw new IOException("Cloud archive content changed while packing "
                                + file.archivePath());
                    }
                }
                checkCancelled(cancelled);
                zip.setLevel(Deflater.DEFAULT_COMPRESSION);
                zip.putNextEntry(new ZipEntry(MindustryCloudArchiveManifest.ENTRY_NAME));
                zip.write(manifestBytes);
                zip.closeEntry();
                written += manifestBytes.length;
                if (options.maxTotalBytes() > 0 && written > options.maxTotalBytes()) {
                    throw new IOException("archive exceeds the configured size limit");
                }
                if (progress != null) progress.onProgress(written, 0);
                zip.finish();
            }
            long size = Files.size(temp);
            checkCancelled(cancelled);
            moveIntoPlace(temp, target);
            return new Result(target, manifest, size);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
    }

    /// Plans one directory tree, sorted for deterministic archives.
    private static List<PlannedFile> planDirectory(Path root, String prefix,
                                                   @Nullable AtomicBoolean cancelled)
            throws IOException {
        checkCancelled(cancelled);
        if (Files.notExists(root)) return List.of();
        if (!Files.isDirectory(root) || Files.isSymbolicLink(root)) {
            throw new IOException("Invalid archive source directory: " + root);
        }
        List<Path> paths;
        try (Stream<Path> stream = Files.walk(root)) {
            paths = stream.filter(path -> !Files.isDirectory(path) || Files.isSymbolicLink(path))
                    .sorted(Comparator.comparing(Path::toString))
                    .toList();
        }
        List<PlannedFile> files = new ArrayList<>(paths.size());
        for (Path path : paths) {
            checkCancelled(cancelled);
            String relative = root.relativize(path).toString().replace('\\', '/');
            String entryName = prefix + "/" + relative;
            if ("saves".equals(prefix) && relative.regionMatches(true, 0, "backups/", 0, "backups/".length())) {
                continue;
            }
            files.add(plannedFile(path, entryName, cancelled));
        }
        return files;
    }

    /// Plans one file and records its size and digest.
    private static PlannedFile plannedFile(Path file, String entryName,
                                           @Nullable AtomicBoolean cancelled) throws IOException {
        checkCancelled(cancelled);
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file)) {
            throw new IOException("Invalid archive source: " + file);
        }
        return new PlannedFile(entryName, file, Files.size(file),
                fileDigest(file, cancelled));
    }

    /// One file as it was actually written into the archive.
    ///
    /// @param entry   manifest entry derived from the written bytes
    /// @param written running total of archive bytes written
    private record WrittenFile(FileEntry entry, long written) {
    }

    /// Writes one planned file, hashing the bytes that are actually copied.
    private static WrittenFile writePlannedFile(ZipOutputStream zip, PlannedFile file, long written,
                                                Options options,
                                                byte[] buffer, MessageDigest digest,
                                                @Nullable ProgressCallback progress,
                                                @Nullable AtomicBoolean cancelled)
            throws IOException {
        checkCancelled(cancelled);
        zip.setLevel(isAlreadyCompressed(file.archivePath())
                ? Deflater.NO_COMPRESSION
                : Deflater.DEFAULT_COMPRESSION);
        ZipEntry entry = new ZipEntry(file.archivePath());
        // Load order for duplicate Mod IDs depends on last modification time.
        if (file.archivePath().startsWith("mods/")) {
            entry.setLastModifiedTime(Files.getLastModifiedTime(file.source()));
        }
        zip.putNextEntry(entry);
        digest.reset();
        long total = written;
        long size = 0;
        try (InputStream input = Files.newInputStream(file.source())) {
            int read;
            while ((read = input.read(buffer)) > 0) {
                checkCancelled(cancelled);
                if (read > file.size() - size) throw new IOException("Cloud source grew during transfer");
                zip.write(buffer, 0, read);
                digest.update(buffer, 0, read);
                size += read;
                total += read;
                if (progress != null) progress.onProgress(total, 0);
                if (options.maxTotalBytes() > 0 && total > options.maxTotalBytes()) {
                    throw new IOException("archive exceeds the configured size limit");
                }
            }
        }
        zip.closeEntry();
        return new WrittenFile(new FileEntry(file.archivePath(), size,
                HexFormat.of().formatHex(digest.digest())), total);
    }

    /// Returns whether an archive entry is already compressed so re-deflating wastes CPU.
    private static boolean isAlreadyCompressed(String archivePath) {
        String lower = archivePath.toLowerCase(Locale.ROOT);
        return lower.endsWith(".zip")
                || lower.endsWith(".jar")
                || lower.endsWith(".msav")
                || lower.endsWith(".msch")
                || lower.endsWith(".png")
                || lower.endsWith(".ogg")
                || lower.endsWith(".mp3")
                || lower.endsWith(".gz");
    }

    /// Rebuilds Mod entries with the digests of the files actually written.
    ///
    /// @param planned planned Mod entries
    /// @param files   written file entries
    /// @return Mod entries whose packed hashes match `files[]`
    private static List<ModEntry> writtenModEntries(List<ModEntry> planned,
                                                    List<FileEntry> files) {
        Map<String, String> digests = new HashMap<>();
        for (FileEntry file : files) {
            digests.put(file.path(), file.sha256());
        }
        List<ModEntry> mods = new ArrayList<>(planned.size());
        for (ModEntry mod : planned) {
            String sha256 = mod.sha256();
            if (mod.packed() && !mod.fileName().isBlank()) {
                @Nullable String written = digests.get("mods/" + mod.fileName());
                if (written != null) sha256 = written;
            }
            mods.add(new ModEntry(mod.id(), mod.name(), mod.version(), sha256,
                    mod.packed(), mod.fileName(), mod.enabled()));
        }
        return mods;
    }

    /// Scans the instance Mods, tolerating a missing directory.
    private static List<MindustryLocalMod> scanMods(Path dataDir) throws IOException {
        Path modsDir = dataDir.resolve("mods");
        if (!Files.isDirectory(modsDir)) {
            return List.of();
        }
        try {
            return new MindustryModManager(modsDir, dataDir).scanAll();
        } catch (RuntimeException e) {
            throw new IOException("Cannot scan Mods for the cloud archive", e);
        }
    }

    /// Throws when the caller cancelled the pack.
    private static void checkCancelled(@Nullable AtomicBoolean cancelled) throws IOException {
        if (cancelled != null && cancelled.get()) {
            throw new InterruptedIOException("cloud archive creation cancelled");
        }
    }

    /// Moves the finished temp archive into place.
    private static void moveIntoPlace(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /// Creates a SHA-256 digest.
    private static MessageDigest digest() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is not available", e);
        }
    }

    /// Computes the lowercase hex SHA-256 of one readable file.
    private static String fileDigest(Path file, @Nullable AtomicBoolean cancelled)
            throws IOException {
        checkCancelled(cancelled);
        MessageDigest digest = digest();
        try (InputStream input = Files.newInputStream(file)) {
            byte[] buffer = new byte[IO_BUFFER_SIZE];
            int read;
            while ((read = input.read(buffer)) > 0) {
                checkCancelled(cancelled);
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private MindustryCloudArchivePacker() {
    }
}
