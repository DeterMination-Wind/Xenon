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
package determination.xenon.util.io;

import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;

/// Stage related component files on the destination filesystem. Restore previous
/// paths in reverse order unless the caller commits after its final metadata write.
@NotNullByDefault
public final class InstallTransaction implements AutoCloseable {
    private final Path stage;
    private final Deque<Move> moves = new ArrayDeque<>();

    /// Create a private workspace next to the target files.
    public InstallTransaction(Path root) throws IOException {
        stage = Files.createTempDirectory(Files.createDirectories(root), ".xenon-stage-");
    }

    /// Temporary files and backups are deleted together after commit.
    public Path directory() {
        return stage;
    }

    /// Move a completed file or directory into place, retaining the old one.
    public void publish(Path source, Path target) throws IOException {
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(target)) throw new IOException("Linked component: " + target);
            move(target, stage.resolve("backup-" + moves.size()));
        }
        move(source, target);
    }

    private void move(Path source, Path target) throws IOException {
        Files.move(source, target);
        moves.push(new Move(source, target));
    }

    /// Keep all published files.
    public void commit() {
        moves.clear();
    }

    @Override
    public void close() throws IOException {
        IOException failure = null;
        for (Move move : moves) {
            try {
                Files.move(move.target(), move.source());
            } catch (IOException ex) {
                if (failure == null) failure = new IOException("Recover component backups from " + stage);
                failure.addSuppressed(ex);
            }
        }
        if (failure != null) throw failure;
        FileUtils.deleteDirectoryQuietly(stage);
    }

    private record Move(Path source, Path target) {}
}
