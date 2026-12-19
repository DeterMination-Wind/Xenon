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

import determination.xenon.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/// Stages whole categories on the same volume. Caller owns the data lease.
/// A failed rollback retains the originals and blocks launch until inspected.
@NotNullByDefault
public final class DataTransaction implements AutoCloseable {
    private final Path marker;
    private final List<Path> staging = new ArrayList<>();
    private final List<Change> changes = new ArrayList<>();
    private boolean retain;

    private record Change(Path target, Path incoming, Path previous, boolean existing) {}

    public static void check(Path data) throws IOException {
        Path file = data.resolve(".xenon-transaction");
        if (!Files.notExists(file)) throw new IOException("Unfinished data replacement: " + file);
    }

    public DataTransaction(Path data) throws IOException {
        check(data);
        marker = data.resolve(".xenon-transaction");
    }

    public Path stage(Path directory) throws IOException {
        Path path = Files.createTempDirectory(Files.createDirectories(directory), ".xenon-stage-");
        staging.add(path);
        return Files.createDirectory(path.resolve("new"));
    }

    /// An absent staged entry requests removal, including stale recovery files.
    public void replace(Path directory, Path stage, String name, boolean overwrite) throws IOException {
        Path target = directory.resolve(name);
        boolean existing = !Files.notExists(target, LinkOption.NOFOLLOW_LINKS);
        if (existing && (!overwrite || Files.isSymbolicLink(target))) {
            throw new IOException("Target changed or linked: " + target);
        }
        changes.add(new Change(target, stage.resolve(name), stage.getParent().resolve(name), existing));
    }

    public void commit() throws IOException {
        if (changes.isEmpty()) return;
        Files.createDirectories(marker.getParent());
        Files.write(marker, changes.stream().map(Change::toString).toList(),
                java.nio.file.StandardOpenOption.CREATE_NEW);
        List<Change> moved = new ArrayList<>();
        List<Change> installed = new ArrayList<>();
        try {
            for (Change change : changes) {
                if (change.existing()) {
                    Files.move(change.target(), change.previous());
                    moved.add(change);
                }
                if (Files.exists(change.incoming())) {
                    Files.move(change.incoming(), change.target());
                    installed.add(change);
                }
            }
            Files.delete(marker);
        } catch (IOException | RuntimeException failure) {
            try {
                for (int i = installed.size() - 1; i >= 0; i--) {
                    Change change = installed.get(i);
                    Files.move(change.target(), change.incoming());
                }
                for (int i = moved.size() - 1; i >= 0; i--) {
                    Change change = moved.get(i);
                    Files.move(change.previous(), change.target());
                }
                Files.delete(marker);
            } catch (IOException | RuntimeException rollback) {
                retain = true;
                failure.addSuppressed(rollback);
                throw new IOException("Recovery required: " + marker, failure);
            }
            throw failure;
        }
    }

    @Override
    public void close() {
        if (!retain) staging.forEach(FileUtils::deleteDirectoryQuietly);
    }
}
