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
package determination.xenon.mindustry.server;

import determination.xenon.mindustry.DataDirectoryPolicy;
import determination.xenon.util.DigestUtils;
import determination.xenon.util.io.FileUtils;
import determination.xenon.util.io.InstallTransaction;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/// Review old launcher-managed files independently of live server data.
/// Existing server files always win. Never move a client or shared data tree.
@NotNullByDefault
public final class ServerDataMigration {
    private static final String MARKER = ".xenon-server-migrated";
    private ServerDataMigration() {}

    /// Paths in the preview are relative to the actual server data directory.
    public record Plan(Path source, Path target, List<Path> additions, List<Path> conflicts,
                       boolean external, Map<Path, String> fingerprints) {}

    static boolean pending(ServerInstance instance, Path root) {
        return Files.notExists(root.resolve(MARKER))
                && Files.exists(instance.legacyDataDir(root), LinkOption.NOFOLLOW_LINKS);
    }

    /// Inspect legacy files without creating either directory.
    public static Plan preview(ServerInstance instance, Path root) throws IOException {
        Path source = instance.legacyDataDir(root);
        Path target = instance.resolveDataDir(root);
        List<Path> additions = new ArrayList<>();
        List<Path> conflicts = new ArrayList<>();
        Map<Path, String> fingerprints = new HashMap<>();
        boolean external = pending(instance, root) && instance.getDataDirPolicy() != DataDirectoryPolicy.ISOLATED;
        if (pending(instance, root) && !external) {
            Set<Path> mappedPaths = new HashSet<>();
            if (Files.exists(target)) {
                for (Path file : regularFiles(target)) {
                    fingerprints.put(file, DigestUtils.digestToString("SHA-256", file));
                }
            }
            for (Path file : regularFiles(source)) {
                Path name = mapped(source.relativize(file));
                if (!mappedPaths.add(name)) throw new IOException("Duplicate migration path: " + name);
                fingerprints.put(file, DigestUtils.digestToString("SHA-256", file));
                Path live = target.resolve(name);
                if (Files.notExists(live)) additions.add(name);
                else if (!Files.isRegularFile(live) || Files.mismatch(file, live) != -1) conflicts.add(name);
            }
        }
        return new Plan(source, target, List.copyOf(additions), List.copyOf(conflicts), external,
                Map.copyOf(fingerprints));
    }

    private static Path mapped(Path path) {
        if (path.startsWith("config/scripts") || path.equals(Path.of("config/config.json")))
            return path.subpath(1, path.getNameCount());
        return path;
    }

    private static List<Path> regularFiles(Path directory) throws IOException {
        try (var stream = Files.walk(directory)) {
            List<Path> files = new ArrayList<>();
            for (Path path : stream.sorted().toList()) {
                if (Files.isSymbolicLink(path)) throw new IOException("Linked server file: " + path);
                if (Files.isRegularFile(path)) files.add(path);
                else if (!Files.isDirectory(path)) throw new IOException("Unsupported server file: " + path);
            }
            return files;
        }
    }

    /// Back up both trees before publishing a merged directory and its one-time marker.
    public static void apply(ServerInstance instance, ServerInstanceManager manager, Plan reviewed) throws IOException {
        synchronized (manager) {
            Path root = manager.getServerRoot(instance.getId());
            if (manager.getRunningProcesses().containsKey(instance.getId())
                    || !reviewed.equals(preview(instance, root))) throw new IOException("Server data changed");
            if (!pending(instance, root)) return;
            if (reviewed.external()) {
                // Never traverse or import a shared directory. The user explicitly
                // accepted starting with the existing server-local configuration.
                Files.writeString(root.resolve(MARKER), "Kept external directory: " + reviewed.source(),
                        java.nio.file.StandardOpenOption.CREATE_NEW);
                return;
            }
            Path backup = Files.createTempDirectory(root, ".xenon-server-backup-");
            Path legacy = backup.resolve("legacy");
            FileUtils.copyDirectory(reviewed.source(), legacy);
            try (InstallTransaction tx = new InstallTransaction(root)) {
                Path merged = Files.createDirectory(tx.directory().resolve("merged"));
                if (Files.exists(reviewed.target())) {
                    regularFiles(reviewed.target());
                    FileUtils.copyDirectory(reviewed.target(), backup.resolve("live"));
                    FileUtils.copyDirectory(backup.resolve("live"), merged);
                }
                Set<Path> additions = Set.copyOf(reviewed.additions());
                for (Path file : regularFiles(legacy)) {
                    Path name = mapped(legacy.relativize(file));
                    if (!additions.contains(name)) continue;
                    Path output = merged.resolve(name);
                    Files.createDirectories(output.getParent());
                    Files.copy(file, output);
                }
                if (!reviewed.equals(preview(instance, root))) throw new IOException("Server data changed during copy");
                Path marker = Files.writeString(tx.directory().resolve("marker"), backup.toString());
                tx.publish(merged, reviewed.target());
                tx.publish(marker, root.resolve(MARKER));
                tx.commit();
            }
        }
    }
}
