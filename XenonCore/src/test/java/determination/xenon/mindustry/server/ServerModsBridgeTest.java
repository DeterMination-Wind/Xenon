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
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// End-to-end tests using regular ZIP files in isolated client and server roots.
@NotNullByDefault
final class ServerModsBridgeTest {
    @TempDir
    Path temp;

    private final MindustryVersion client = new MindustryVersion();
    private final ServerInstance server = new ServerInstance();

    private ServerInstanceManager manager() {
        server.setId("test-server");
        return new ServerInstanceManager(temp.resolve("servers"));
    }

    private Path clientMods() {
        return client.resolveDataDir(temp).resolve("mods");
    }

    private Path serverMods() {
        ServerInstanceManager registry = manager();
        return server.resolveDataDir(registry.getServerRoot(server.getId())).resolve("mods");
    }

    /// Missing, empty, unrelated and broken source files cannot clear server plugins.
    @Test
    void incompleteSourcePreservesServerPlugins() throws IOException {
        Path plugin = Files.writeString(Files.createDirectories(serverMods()).resolve("scriptagent.jar"), "plugin");
        assertThrows(IOException.class, () -> ServerModsBridge.syncFromClient(server, manager(), client, temp));
        Files.createDirectories(clientMods());
        assertThrows(IOException.class, () -> ServerModsBridge.syncFromClient(server, manager(), client, temp));
        Files.writeString(clientMods().resolve("README.txt"), "notes");
        assertThrows(IOException.class, () -> ServerModsBridge.syncFromClient(server, manager(), client, temp));
        Files.writeString(clientMods().resolve("broken.jar"), "not a zip");
        assertThrows(IOException.class, () -> ServerModsBridge.syncFromClient(server, manager(), client, temp));
        assertEquals("plugin", Files.readString(plugin));
    }

    /// The same physical directory never becomes both the sync source and target.
    @Test
    void sharedDataDirectoryIsRejected() throws IOException {
        Path plugin = mod(serverMods().resolve("keep.jar"), "keep", "1");
        client.setDataDirPolicy(DataDirectoryPolicy.CUSTOM);
        client.setCustomDataDir(serverMods().getParent().toString());
        assertThrows(IOException.class, () -> ServerModsBridge.syncFromClient(server, manager(), client, temp));
        assertTrue(Files.exists(plugin));
    }

    /// Update by internal ID, preserve unrelated same-name files, and allow an idempotent retry.
    @Test
    void previewMergesByIdAndKeepsRecoverableBackup() throws IOException {
        Path old = mod(serverMods().resolve("old.jar"), "example", "1");
        byte[] original = Files.readAllBytes(old);
        Path plugin = mod(serverMods().resolve("new.jar"), "server-only", "1");
        byte[] untouched = Files.readAllBytes(plugin);
        Path incoming = mod(clientMods().resolve("new.jar"), "example", "2");
        mod(clientMods().resolve("disabled.jar.disabled"), "example", "0");
        Path output = serverMods().resolve("new-2.jar");
        var plan = ServerModsBridge.previewSync(server, manager(), client, temp);
        assertTrue(Files.exists(old));
        assertFalse(Files.exists(output));
        assertEquals(List.of(old), plan.changes().backups());
        assertEquals(List.of(output), plan.changes().writes());
        Path backup = ServerModsBridge.applySync(plan).orElseThrow();
        assertArrayEquals(original, Files.readAllBytes(backup.resolve("old.jar")));
        assertFalse(Files.exists(old));
        assertEquals(-1L, Files.mismatch(incoming, output));
        assertArrayEquals(untouched, Files.readAllBytes(plugin));
        var repeated = ServerModsBridge.previewSync(server, manager(), client, temp);
        assertTrue(repeated.changes().backups().isEmpty());
        assertTrue(repeated.changes().writes().isEmpty());
    }

    /// A failed individual move after earlier moves must roll the whole change back.
    @Test
    void publishFailureRestoresOldVersionsWithoutClobberingNewFiles() throws IOException {
        Path old = mod(serverMods().resolve("old.jar"), "alpha", "1");
        byte[] original = Files.readAllBytes(old);
        mod(clientMods().resolve("alpha.jar"), "alpha", "2");
        mod(clientMods().resolve("beta.jar"), "beta", "1");
        var plan = ServerModsBridge.previewSync(server, manager(), client, temp);
        List<Path> writes = plan.changes().writes();
        Files.writeString(writes.get(1), "external change");
        assertThrows(IOException.class, () -> ServerModsBridge.applySync(plan));
        assertFalse(Files.exists(writes.get(0)));
        assertEquals("external change", Files.readString(writes.get(1)));
        assertArrayEquals(original, Files.readAllBytes(old));
    }

    /// Changes made to either side after confirmation must invalidate the planned update.
    @Test
    void changedFilesAreRejectedBeforeCommit() throws IOException {
        Path old = mod(serverMods().resolve("alpha.jar"), "alpha", "1");
        Path source = mod(clientMods().resolve("alpha.jar"), "alpha", "2");
        byte[] original = Files.readAllBytes(old);
        var first = ServerModsBridge.previewSync(server, manager(), client, temp);
        mod(source, "alpha", "3");
        assertThrows(IOException.class, () -> ServerModsBridge.applySync(first));
        assertArrayEquals(original, Files.readAllBytes(old));
        var second = ServerModsBridge.previewSync(server, manager(), client, temp);
        Files.writeString(old, "external change");
        assertThrows(IOException.class, () -> ServerModsBridge.applySync(second));
        assertEquals("external change", Files.readString(old));
    }

    /// A stale preview must never remove the last surviving copy of a Mod.
    @Test
    void missingRetainedArchivePreservesDuplicates() throws IOException {
        Path old = mod(serverMods().resolve("old.jar"), "alpha", "1");
        byte[] original = Files.readAllBytes(old);
        Path source = mod(clientMods().resolve("alpha.jar"), "alpha", "2");
        Path retained = Files.copy(source, serverMods().resolve("alpha.jar"));
        var plan = ServerModsBridge.previewSync(server, manager(), client, temp);
        assertTrue(plan.changes().writes().isEmpty());
        assertEquals(List.of(old), plan.changes().backups());
        Files.delete(retained);
        assertThrows(IOException.class, () -> ServerModsBridge.applySync(plan));
        assertArrayEquals(original, Files.readAllBytes(old));
        Files.writeString(retained, "replaced externally");
        assertThrows(IOException.class, () -> ServerModsBridge.applySync(plan));
        assertArrayEquals(original, Files.readAllBytes(old));
        assertEquals("replaced externally", Files.readString(retained));
    }

    /// A new same-ID sibling can silently override the approved version in the game.
    @Test
    void conflictingModAddedAfterPreviewAbortsSync() throws IOException {
        Path old = mod(serverMods().resolve("alpha.jar"), "alpha", "1");
        byte[] before = Files.readAllBytes(old);
        mod(clientMods().resolve("alpha.jar"), "alpha", "2");
        var plan = ServerModsBridge.previewSync(server, manager(), client, temp);
        Path competitor = mod(serverMods().resolve("other.jar"), "alpha", "3");
        assertThrows(IOException.class, () -> ServerModsBridge.applySync(plan));
        assertArrayEquals(before, Files.readAllBytes(old));
        assertTrue(Files.exists(competitor));
    }

    /// Even when the plan only removes duplicates, keep checking the source.
    @Test
    void changedRetainedSourcePreservesDuplicates() throws IOException {
        Path source = mod(clientMods().resolve("alpha.jar"), "alpha", "2");
        Path old = mod(serverMods().resolve("old.jar"), "alpha", "1");
        Files.copy(source, serverMods().resolve("alpha.jar"));
        var plan = ServerModsBridge.previewSync(server, manager(), client, temp);
        assertTrue(plan.changes().writes().isEmpty());
        mod(source, "alpha", "3");
        assertThrows(IOException.class, () -> ServerModsBridge.applySync(plan));
        assertTrue(Files.exists(old));
    }

    /// A first-use ZIP should contribute its Mods instead of those in the base instance.
    @Test
    void syncFollowsSelectedArchive() throws IOException {
        Path base = mod(clientMods().resolve("base.jar"), "base", "1");
        Path archived = mod(temp.resolve("archive.jar"), "archive", "1");
        Path dir = Files.createDirectories(MindustryLaunchSaveService.archivesDir(temp));
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(dir.resolve("save.zip")))) {
            zip.putNextEntry(new ZipEntry("mods/archive.jar"));
            Files.copy(archived, zip);
            zip.closeEntry();
        }
        client.setLaunchSaveFile("save.zip");
        ServerModsBridge.syncFromClient(server, manager(), client, temp);
        assertFalse(Files.exists(serverMods().resolve(base.getFileName())));
        assertEquals(-1L, Files.mismatch(archived, serverMods().resolve("archive.jar")));
    }

    /// Write a parseable Mod with deterministic descriptor metadata.
    private static Path mod(Path file, String id, String version) throws IOException {
        Files.createDirectories(file.getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry("mod.json"));
            zip.write(("{\"name\":\"" + id + "\",\"version\":\"" + version + "\"}").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return file;
    }
}
