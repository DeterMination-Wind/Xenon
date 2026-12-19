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
package determination.xenon.mindustry.uuid;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

/// Requires a deliberate decision before a damaged or abruptly reduced table is changed.
@NotNullByDefault
public final class SettingsRecovery extends IOException {
    private final Path directory;
    private final Path preserved;
    private final @Nullable Path candidate;
    private final int before;
    private final int after;

    private SettingsRecovery(Path data, Path saved, @Nullable Path source, int now, int previous) {
        super("Settings require recovery: " + data + " (" + now + " -> " + previous + ")");
        directory = data;
        preserved = saved;
        candidate = source;
        before = now;
        after = previous;
    }

    public Path directory() { return directory; }

    public Path preserved() { return preserved; }

    public @Nullable Path candidate() { return candidate; }

    public int before() { return before; }

    public int after() { return after; }

    /// Only regular snapshots owned by Arc or Xenon are eligible.
    private static List<Path> candidates(Path data) throws IOException {
        List<Path> files = new ArrayList<>(MindustrySettingsBackups.list(data));
        Path backup = data.resolve(MindustrySettingsBin.BACKUP_NAME);
        if (Files.isRegularFile(backup)) files.add(backup);
        Path arc = data.resolve(MindustrySettingsBin.BACKUP_FOLDER_NAME);
        if (Files.isDirectory(arc)) {
            try (var entries = Files.list(arc)) {
                entries.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().endsWith(".bin"))
                        .forEach(files::add);
            }
        }
        files.sort(Comparator.comparingLong((Path p) -> p.toFile().lastModified()).reversed());
        return files;
    }

    static LinkedHashMap<String, Object> checked(Path data) throws IOException {
        Path primary = data.resolve(MindustrySettingsBin.FILE_NAME);
        LinkedHashMap<String, Object> current = null;
        try {
            current = MindustrySettingsBin.readFileOrThrow(primary);
        } catch (MindustrySettingsBin.UnsupportedSettings | java.nio.file.FileSystemException unsupported) {
            throw unsupported;
        } catch (IOException damaged) {
            if (Files.exists(primary) && !Files.isRegularFile(primary)) throw damaged;
        }
        int count = current == null ? 0 : current.size();
        Path restore = null;
        int previous = 0;
        for (Path file : candidates(data)) {
            try {
                int size = MindustrySettingsBin.readFileOrThrow(file).size();
                if (current != null && size <= Math.max(7, count * 2)) continue;
                if (size <= previous) continue;
                restore = file;
                previous = size;
            } catch (IOException invalid) {
                // Keep looking for a complete, parseable backup.
            }
        }
        if (current != null && restore == null) return current;
        Path saved = Files.createTempDirectory(Files.createDirectories(data.resolve(".xenon-recovery")), "settings-");
        if (Files.exists(primary)) Files.copy(primary, saved.resolve("original.bin"));
        if (restore != null) Files.copy(restore, saved.resolve("candidate.bin"));
        Path backup = data.resolve(MindustrySettingsBin.BACKUP_NAME);
        if (Files.isRegularFile(backup)) Files.copy(backup, saved.resolve("backup.bin"));
        throw new SettingsRecovery(data, saved, restore, count, previous);
    }

    /// Caller holds the data lease and has shown the original and replacement counts.
    public void confirm() throws IOException {
        if (candidate == null) throw this;
        Path original = preserved.resolve("original.bin");
        Path current = directory.resolve(MindustrySettingsBin.FILE_NAME);
        if (Files.exists(current) != Files.exists(original)
                || Files.exists(current) && Files.mismatch(current, original) != -1) {
            throw new IOException("Settings changed during recovery");
        }
        MindustrySettingsBin.replaceWith(directory,
                MindustrySettingsBin.readFileOrThrow(preserved.resolve("candidate.bin")));
    }
}
