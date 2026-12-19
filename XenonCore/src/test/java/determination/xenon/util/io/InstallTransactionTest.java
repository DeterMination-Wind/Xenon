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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Failure to publish a later part must leave the old installation recoverable.
@NotNullByDefault
final class InstallTransactionTest {
    @Test
    void missingPartRestoresFilesAndDirectories(@TempDir Path root) throws IOException {
        Path first = Files.writeString(root.resolve("current.jar"), "original");
        Path second = Files.createDirectory(root.resolve("scripts"));
        Files.writeString(second.resolve("module.kts"), "old");
        assertThrows(IOException.class, () -> {
            try (var install = new InstallTransaction(root)) {
                Path stage = install.directory();
                install.publish(Files.writeString(stage.resolve("new.jar"), "updated"), first);
                install.publish(stage.resolve("missing"), second);
                install.commit();
            }
        });
        assertEquals("original", Files.readString(first));
        assertEquals("old", Files.readString(second.resolve("module.kts")));
        try (var entries = Files.list(root)) {
            assertEquals(2L, entries.count());
        }
    }

    @Test
    void interruptedRollbackRetainsOriginalsForRecovery(@TempDir Path root) throws IOException {
        Path current = Files.writeString(root.resolve("current"), "original");
        var install = new InstallTransaction(root);
        Path staged = Files.writeString(install.directory().resolve("incoming"), "new");
        install.publish(staged, current);
        Files.createDirectory(staged);
        Files.writeString(staged.resolve("block"), "keep");
        IOException failure = assertThrows(IOException.class, install::close);
        assertTrue(failure.getMessage().contains(install.directory().toString()));
        assertEquals("original", Files.readString(install.directory().resolve("backup-0")));
        assertEquals("new", Files.readString(current));
        assertFalse(Files.notExists(staged.resolve("block")));
    }
}
