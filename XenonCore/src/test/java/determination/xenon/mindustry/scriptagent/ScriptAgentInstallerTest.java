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
package determination.xenon.mindustry.scriptagent;

import determination.xenon.mindustry.download.GitHubReleaseClient;
import determination.xenon.mindustry.server.ServerInstance;
import determination.xenon.mindustry.server.ServerInstanceManager;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Keep the release JAR, script set and server metadata at the same generation.
@NotNullByDefault
final class ScriptAgentInstallerTest {
    private static void archive(Path file, String name, String value) throws IOException {
        try (var zip = new ZipOutputStream(Files.newOutputStream(file))) {
            zip.putNextEntry(new ZipEntry(name));
            zip.write(value.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
    }

    private static void assets(Path jar, Path scripts) throws IOException {
        archive(jar, "plugin.json", "{\"name\":\"ScriptAgent\",\"version\":\"2\"}");
        archive(scripts, "a.kts", "@Module");
    }

    @Test
    void abortsPartialDownloadsAndFailedMetadataThenRetries(@TempDir Path temp) throws IOException {
        var manager = new ServerInstanceManager(temp.resolve("servers"));
        var server = new ServerInstance();
        server.setId("server");
        Path root = manager.save(server);
        Path live = server.resolveDataDir(root);
        Path jar = Files.createDirectories(live.resolve("mods")).resolve("scriptagent.jar");
        Path module = Files.createDirectories(live.resolve("scripts")).resolve("a.kts");
        Path custom = Files.writeString(live.resolve("scripts/local.kts"), "local");
        Files.writeString(jar, "old");
        Files.writeString(module, "previous");
        var installer = new ScriptAgentInstaller(new GitHubReleaseClient(temp.resolve("cache")), manager);
        assertThrows(IOException.class, () -> installer.install(server, (first, second) -> {
            archive(first, "plugin.json", "{\"name\":\"ScriptAgent\"}");
            throw new IOException("Interrupted");
        }));
        assertThrows(IOException.class, () -> installer.install(server, (first, second) -> {
            archive(first, "plugin.json", "{\"name\":\"ScriptAgent\"}");
            archive(second, "empty.kts", " ");
        }));
        assertEquals("old", Files.readString(jar));
        assertEquals("previous", Files.readString(module));
        assertFalse(server.isScriptAgent());
        // Force a failure after both moves, during final metadata persistence.
        Files.writeString(live.resolve("config.json"), "invalid json");
        assertThrows(IOException.class, () -> installer.install(server, ScriptAgentInstallerTest::assets));
        assertEquals("old", Files.readString(jar));
        assertEquals("previous", Files.readString(module));
        assertEquals("local", Files.readString(custom));
        assertFalse(server.isScriptAgent());
        Files.writeString(live.resolve("config.json"), "{}");
        installer.install(server, ScriptAgentInstallerTest::assets);
        assertTrue(Files.size(jar) > 3);
        assertEquals("@Module", Files.readString(module));
        assertEquals("local", Files.readString(custom));
        manager.refresh();
        assertTrue(manager.get("server").orElseThrow().isScriptAgent());
    }

    @Test
    void rejectsArchivesWithNoScripts(@TempDir Path temp) throws IOException {
        Path zip = temp.resolve("empty.zip");
        archive(zip, "note.txt", "not a module");
        assertThrows(IOException.class, () -> ScriptAgentInstaller.extractZip(zip, temp.resolve("scripts")));
        Files.writeString(zip, "truncated");
        assertThrows(IOException.class, () -> ScriptAgentInstaller.extractZip(zip, temp.resolve("scripts")));
    }
}
