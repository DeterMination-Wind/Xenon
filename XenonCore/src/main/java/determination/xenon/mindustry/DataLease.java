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

import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import java.util.UUID;

/// Cross-process exclusion for a physical instance and its active game directory.
/// Locks live outside the trees so Windows can rename a reserved instance.
@NotNullByDefault
public final class DataLease implements AutoCloseable {
    private static int owners;
    private static boolean updating;
    private boolean counted;
    private final List<FileChannel> channels = new ArrayList<>();

    private DataLease() {}

    /// The updater exits this JVM. It must neither drop leases nor admit new work.
    public static synchronized boolean beginLauncherUpdate() {
        if (owners != 0 || updating) return false;
        updating = true;
        return true;
    }

    public static synchronized void cancelLauncherUpdate() {
        updating = false;
    }

    /// Resolve the longest existing ancestor so first-use paths and aliases agree.
    public static Path canonical(Path path) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Path parent = absolute;
        while (Files.notExists(parent) && parent.getParent() != null) parent = parent.getParent();
        return parent.toRealPath().resolve(parent.relativize(absolute)).normalize();
    }

    /// Acquire all keys without blocking. Never unlink a lock file on release.
    public static DataLease acquire(Path... paths) throws IOException {
        TreeSet<Path> keys = new TreeSet<>();
        for (Path path : paths) keys.add(canonical(path));
        Path locks = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), "xenon-data-locks"));
        DataLease lease = new DataLease();
        synchronized (DataLease.class) {
            if (updating) throw new IOException("Launcher update in progress");
            owners++;
            lease.counted = true;
        }
        try {
            for (Path key : keys) {
                String id = key.toString();
                if (java.io.File.separatorChar == 92) id = id.toLowerCase(Locale.ROOT);
                Path lock = locks.resolve(UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)) + ".lock");
                FileChannel channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                lease.channels.add(channel);
                try {
                    if (channel.tryLock() == null) throw new IOException("Game data busy: " + key);
                } catch (OverlappingFileLockException busy) {
                    throw new IOException("Game data busy: " + key, busy);
                }
            }
            return lease;
        } catch (IOException | RuntimeException failure) {
            lease.close();
            throw failure;
        }
    }

    @Override
    public synchronized void close() {
        for (FileChannel channel : channels) {
            try {
                channel.close();
            } catch (IOException failed) {
                determination.xenon.util.logging.Logger.LOG.warning("Cannot close game data lock", failed);
            }
        }
        channels.clear();
        synchronized (DataLease.class) {
            if (counted) owners--;
            counted = false;
        }
    }
}
