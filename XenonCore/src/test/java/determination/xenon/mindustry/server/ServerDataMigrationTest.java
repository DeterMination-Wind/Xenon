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
import determination.xenon.mindustry.scriptagent.ScriptAgentModuleManager;
import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Legacy server files must never silently replace live content or modify shared directories.
@NotNullByDefault
final class ServerDataMigrationTest {

    private static ServerInstance server() {
        ServerInstance instance = new ServerInstance();
        instance.setId("server");
        instance.setPort(17777);
        return instance;
    }

    private static void write(Path file, String value) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, value);
    }

    @Test
    void reviewPreservesBothGenerationsAndMapsLauncherSettings(@TempDir Path temp) throws IOException {
        ServerInstanceManager manager = new ServerInstanceManager(temp);
        ServerInstance instance = server();
        Path root = manager.save(instance);
        Path legacy = instance.legacyDataDir(root);
        Path live = root.resolve("config");
        Files.delete(live.resolve("config.json"));
        write(live.resolve("maps/test.msav"), "current");
        write(legacy.resolve("maps/test.msav"), "legacy");
        write(legacy.resolve("mods/mod.jar"), "mod");
        write(legacy.resolve("config/scripts/mod.kts"), "@Module");
        write(legacy.resolve("config/config.json"),
                "{\"name\":\"srv\",\"socketInput\":true,\"allowCustomClients\":true,\"autoUpdate\":true}");
        MindustrySettingsBin.replaceWith(live, Map.of("custom", 7));
        var reviewed = ServerDataMigration.preview(instance, root);
        assertEquals(3, reviewed.additions().size());
        assertEquals(1, reviewed.conflicts().size());
        assertTrue(reviewed.conflicts().contains(Path.of("maps/test.msav")));
        assertTrue(ServerDataMigration.pending(instance, root));
        ServerDataMigration.apply(instance, manager, reviewed);
        assertEquals("current", Files.readString(live.resolve("maps/test.msav")));
        assertEquals("legacy", Files.readString(legacy.resolve("maps/test.msav")));
        assertEquals("mod", Files.readString(live.resolve("mods/mod.jar")));
        assertEquals(live.resolve("scripts"), new ScriptAgentModuleManager(instance, manager).scriptsDir());
        assertEquals("@Module", Files.readString(live.resolve("scripts/mod.kts")));
        assertFalse(ServerDataMigration.pending(instance, root));
        Path backup = Path.of(Files.readString(root.resolve(".xenon-server-migrated")));
        assertEquals("current", Files.readString(backup.resolve("live/maps/test.msav")));
        assertEquals("legacy", Files.readString(backup.resolve("legacy/maps/test.msav")));
        for (int attempt = 0; attempt < 2; attempt++) {
            manager.refresh();
            var current = manager.get(instance.getId()).orElseThrow();
            new ServerConfigManager(current, manager).prepareLaunch();
            var values = MindustrySettingsBin.readForUpdate(live);
            assertEquals("srv", values.get("servername"));
            assertEquals(true, values.get("autoUpdate"));
            assertEquals(true, values.get("socket"));
            assertEquals(true, values.get("allow-custom"));
            assertEquals(17777, values.get("port"));
            assertEquals(7, values.get("custom"));
        }
    }

    @Test
    void staleReviewBlocksSameNameContentChange(@TempDir Path temp) throws IOException {
        var manager = new ServerInstanceManager(temp);
        var instance = server();
        Path root = manager.save(instance);
        Path file = instance.legacyDataDir(root).resolve("mods/a.jar");
        write(file, "reviewed");
        var plan = ServerDataMigration.preview(instance, root);
        write(file, "modified");
        assertThrows(IOException.class, () -> ServerDataMigration.apply(instance, manager, plan));
        assertFalse(Files.exists(root.resolve("config/mods/a.jar")));
        assertTrue(ServerDataMigration.pending(instance, root));
    }

    @Test
    void customDirectoryRequiresReviewWithoutCopyingClientData(@TempDir Path temp) throws IOException {
        var manager = new ServerInstanceManager(temp);
        var instance = server();
        Path custom = temp.resolve("shared");
        write(custom.resolve("settings.bin"), "private");
        instance.setDataDirPolicy(DataDirectoryPolicy.CUSTOM);
        instance.setCustomDataDir(custom.toString());
        Path root = manager.save(instance);
        var plan = ServerDataMigration.preview(instance, root);
        assertTrue(plan.external());
        assertTrue(plan.additions().isEmpty());
        ServerDataMigration.apply(instance, manager, plan);
        assertFalse(ServerDataMigration.pending(instance, root));
        assertFalse(Files.exists(root.resolve("config/settings.bin")));
        assertEquals("private", Files.readString(custom.resolve("settings.bin")));
    }
}
