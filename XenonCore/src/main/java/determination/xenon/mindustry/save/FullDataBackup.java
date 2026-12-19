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

import determination.xenon.mindustry.DataLease;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import determination.xenon.util.DigestUtils;
import determination.xenon.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/// Private snapshots. The caller holds a lease for the instance and the active data
/// directory. Links are only made between snapshots, never to a live game file.
@NotNullByDefault
public final class FullDataBackup {
    public static final String DIRECTORY = ".xenon-snapshots";
    private static final List<String> CONTENT = List.of("saves", "maps", "mods", "schematics",
            "assetCache", "settings.bin", "server_list.json", "replays");
    private static final List<String> RECOVERY = List.of("settings_backup.bin", "settings_backups", "settings-backups");

    private FullDataBackup() {}

    /// Used by duplication when a custom game directory coincides with the instance root.
    public static boolean isManaged(String name) {
        return CONTENT.stream().anyMatch(name::equalsIgnoreCase) || RECOVERY.stream().anyMatch(name::equalsIgnoreCase);
    }

    private static Path store(Path root, Path data) throws IOException {
        Path real = DataLease.canonical(data);
        Path base = DataLease.canonical(root);
        String key = (real.startsWith(base) ? base.relativize(real) : real).toString();
        Path target = root.resolve(DIRECTORY).resolve(UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString());
        if (Files.isSymbolicLink(target.getParent()) || Files.isSymbolicLink(target)) {
            throw new IOException("Linked backup directory: " + target);
        }
        return target;
    }

    private static Properties index(Path data, boolean privateCopy) throws IOException {
        Properties result = new Properties();
        Path physical = DataLease.canonical(data);
        List<String> categories = new ArrayList<>(CONTENT);
        if (privateCopy) categories.addAll(RECOVERY);
        for (String name : categories) {
            Path path = data.resolve(name);
            if (Files.notExists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
            try (var files = Files.walk(path)) {
                for (Path file : files.toList()) {
                    if (Files.isSymbolicLink(file) || !DataLease.canonical(file).startsWith(physical)) {
                        throw new IOException("Cannot snapshot links: " + file);
                    }
                    if (Files.isDirectory(file)) continue;
                    if (!Files.isRegularFile(file)) throw new IOException("Unsupported file: " + file);
                    String relative = data.relativize(file).toString().replace('\\', '/');
                    if (!privateCopy && relative.startsWith("saves/backups/")) continue;
                    result.setProperty(relative, DigestUtils.digestToString("SHA-256", file));
                }
            }
        }
        return result;
    }

    private static Properties read(Path snapshot) throws IOException {
        Properties manifest = new Properties();
        try (InputStream input = Files.newInputStream(snapshot.resolve("snapshot.properties"))) {
            manifest.load(input);
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Invalid snapshot index: " + snapshot, malformed);
        }
        return manifest;
    }

    public static List<Path> list(Path root, Path data) throws IOException {
        Path folder = store(root, data);
        if (!Files.isDirectory(folder)) return List.of();
        try (var entries = Files.list(folder)) {
            return entries.filter(p -> !Files.isSymbolicLink(p)
                    && p.getFileName().toString().matches("[0-9]{13}-(auto|manual|protect)-[a-f0-9-]{36}")
                    && Files.isRegularFile(p.resolve("snapshot.properties")))
                    .sorted(Comparator.reverseOrder()).toList();
        }
    }

    public static void protect(Path root, Path data, String reason) throws IOException {
        snapshot(root, data, "protect", reason);
    }

    public static void manual(Path root, Path data) throws IOException {
        if (!snapshot(root, data, "manual", "manual")) throw new IOException("No game data to back up");
    }

    public static void automatic(Path root, Path data, MindustryVersion version) throws IOException {
        if (version.isAutoBackupEnabled() && snapshot(root, data, "auto", "exit")) {
            prune(root, data, version.getAutoBackupKeep(), version.getBackupBudgetMiB() * 1024L * 1024L);
        }
    }

    private static boolean snapshot(Path root, Path data, String kind, String reason) throws IOException {
        DataTransaction.check(data);
        if (!Files.isDirectory(data)) return false;
        if (!kind.equals("protect") && MindustrySettingsBin.readForUpdate(data).isEmpty()
                && Files.isDirectory(data.resolve("saves"))) {
            try (var worlds = Files.walk(data.resolve("saves"))) {
                if (worlds.anyMatch(p -> p.toString().toLowerCase(java.util.Locale.ROOT).endsWith(".msav"))) {
                    throw new IOException("Worlds without settings.bin: " + data);
                }
            }
        }
        Properties manifest = index(data, true);
        if (manifest.isEmpty()) return false;
        List<Path> existing = list(root, data);
        Path last = existing.isEmpty() ? null : existing.get(0);
        if (last != null && !kind.equals("manual")) {
            try {
                if (manifest.equals(read(last)) && manifest.equals(index(last.resolve("data"), true))) {
                    if (kind.equals("protect") && last.getFileName().toString().contains("-auto-")
                            && Files.notExists(last.resolve("pinned"))) Files.createFile(last.resolve("pinned"));
                    return false;
                }
            } catch (IOException invalid) {
                // A damaged older snapshot must never prevent creating a fresh one.
                last = null;
            }
        }
        Path store = Files.createDirectories(store(root, data));
        Path stage = Files.createTempDirectory(store, ".writing-");
        try {
            copy(data, stage.resolve("data"), manifest, last);
            if (!manifest.equals(index(data, true))) throw new IOException("Data changed during backup");
            try (OutputStream output = Files.newOutputStream(stage.resolve("snapshot.properties"))) {
                manifest.store(output, reason);
            }
            long now = System.currentTimeMillis();
            if (last != null) now = Math.max(now, 1 + timestamp(last));
            Files.move(stage, store.resolve(now + "-" + kind + "-" + UUID.randomUUID()));
            return true;
        } finally {
            FileUtils.deleteDirectoryQuietly(stage);
        }
    }

    private static void copy(Path source, Path target, Properties manifest, @Nullable Path last) throws IOException {
        for (String name : manifest.stringPropertyNames()) {
            Path file = source.resolve(name);
            Path out = target.resolve(name);
            Files.createDirectories(out.getParent());
            if (last != null) {
                Path previous = last.resolve("data").resolve(name);
                if (Files.isRegularFile(previous) && !Files.isSymbolicLink(previous)
                        && manifest.getProperty(name).equals(DigestUtils.digestToString("SHA-256", previous))) {
                    try {
                        Files.createLink(out, previous);
                        continue;
                    } catch (IOException | UnsupportedOperationException ignored) {
                        // Cross-volume and non-NTFS stores can still use ordinary copies.
                    }
                }
            }
            Files.copy(file, out, StandardCopyOption.COPY_ATTRIBUTES);
        }
        if (!manifest.equals(index(target, true))) throw new IOException("Snapshot verification failed");
    }

    private static long timestamp(Path snapshot) {
        return Long.parseLong(snapshot.getFileName().toString().substring(0, 13));
    }

    /// The quota applies across launch targets. Retain a known copy of each target,
    /// even when those copies alone exceed the requested count or byte budget.
    private static void prune(Path root, Path data, int keep, long limit) throws IOException {
        Set<Object> accounted = new HashSet<>();
        long bytes = 0;
        int count = 0;
        List<Path> candidates = new ArrayList<>();
        Path base = store(root, data).getParent();
        try (var stores = Files.list(base)) {
            for (Path target : stores.toList()) {
                if (!Files.isDirectory(target) || Files.isSymbolicLink(target)
                        || !target.getFileName().toString().matches("[a-f0-9-]{36}")) continue;
                try (var entries = Files.list(target)) {
                    entries.filter(p -> !Files.isSymbolicLink(p) && p.getFileName().toString()
                            .matches("[0-9]{13}-auto-[a-f0-9-]{36}")).forEach(candidates::add);
                }
            }
        }
        candidates.sort(Comparator.comparingLong(FullDataBackup::timestamp).reversed());
        Set<Path> retained = new HashSet<>();
        for (Path snapshot : candidates) {
            if (!snapshot.getFileName().toString().contains("-auto-")) continue;
            if (Files.exists(snapshot.resolve("pinned")) || Files.exists(snapshot.resolve("note"))) continue;
            try (var entries = Files.list(snapshot)) {
                if (entries.count() != 2) continue;
            }
            Properties manifest;
            Path tree = snapshot.resolve("data");
            if (!Files.isDirectory(tree) || Files.isSymbolicLink(tree)) continue;
            try {
                manifest = read(snapshot);
                if (manifest.isEmpty() || !manifest.equals(index(tree, true))) continue;
            } catch (IOException damaged) {
                continue;
            }
            for (String name : manifest.stringPropertyNames()) {
                Path file = tree.resolve(name);
                Object key = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
                if (key == null || accounted.add(key)) bytes += Files.size(file);
            }
            count++;
            if (!retained.add(snapshot.getParent()) && (count > keep || bytes > limit)) {
                FileUtils.deleteDirectory(snapshot);
            }
        }
    }

    public static void restore(Path root, Path data, Path snapshot) throws IOException {
        if (!list(root, data).contains(snapshot)) throw new IOException("Wrong snapshot target");
        Path source = snapshot.resolve("data");
        Properties manifest = read(snapshot);
        if (manifest.isEmpty() || !manifest.equals(index(source, true))) throw new IOException("Invalid snapshot");
        // Never create a recovery folder inside an immutable snapshot.
        if (manifest.containsKey("settings.bin")) MindustrySettingsBin.read(source);
        protect(root, data, "restore");
        try (DataTransaction transaction = new DataTransaction(data)) {
            Path stage = transaction.stage(data);
            copy(source, stage, manifest, null);
            for (String name : CONTENT) transaction.replace(data, stage, name, true);
            for (String name : RECOVERY) transaction.replace(data, stage, name, true);
            transaction.commit();
        }
    }

    /// Portable Mindustry format. No launcher metadata, old settings, or automatic save copies.
    public static void exportZip(Path data, Path target) throws IOException {
        DataTransaction.check(data);
        if (MindustrySettingsBin.readForUpdate(data).isEmpty()) throw new IOException("Missing settings.bin");
        Path absolute = target.toAbsolutePath().normalize();
        if (DataLease.canonical(absolute).startsWith(DataLease.canonical(data))) {
            throw new IOException("Choose a destination outside the game data directory");
        }
        Properties manifest = index(data, false);
        Path stage = Files.createTempFile(absolute.getParent(), ".export-", ".tmp");
        try {
            try (var zip = new ZipOutputStream(Files.newOutputStream(stage))) {
                for (String name : manifest.stringPropertyNames()) {
                    zip.putNextEntry(new ZipEntry(name));
                    Files.copy(data.resolve(name), zip);
                    zip.closeEntry();
                }
            }
            try (var zip = new ZipFile(stage.toFile())) {
                for (String name : manifest.stringPropertyNames()) {
                    try (var input = zip.getInputStream(zip.getEntry(name))) {
                        if (!manifest.getProperty(name).equals(DigestUtils.digestToString("SHA-256", input))) {
                            throw new IOException("ZIP verification failed: " + name);
                        }
                    }
                }
            }
            if (!manifest.equals(index(data, false))) throw new IOException("Data changed during export");
            Files.move(stage, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(stage);
        }
    }
}
