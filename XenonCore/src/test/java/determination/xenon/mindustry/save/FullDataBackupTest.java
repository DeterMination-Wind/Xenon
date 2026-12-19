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
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.migrate.InstanceDataMigration;
import determination.xenon.mindustry.migrate.InstanceDataMigration.Category;
import determination.xenon.mindustry.modpack.XenonModpackInstaller;
import determination.xenon.mindustry.modpack.XenonModpackPacker;
import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Map;
import java.util.zip.ZipFile;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Covers the reported loss of campaign state after moving an instance and exporting from it.
@NotNullByDefault
public final class FullDataBackupTest {
    private static final Map<String, Object> VALUES = Map.of(
            "turn", 65, "save-0-name", "Crater", "keybind-test", 33,
            "serpulo-s-1-info", "captured", "uuid", "player", "usid-server", "secret", "servers", "list");

    private static Path fixture(Path root) throws IOException {
        Path data = new MindustryVersion().resolveDataDir(root);
        MindustrySettingsBin.replaceWith(data, VALUES);
        for (String name : new String[]{"saves/0.msav", "maps/editor.msav", "assetCache/media/audio",
                "mods/local/mod.json", "schematics/test.msch", "server_list.json"}) {
            Path file = data.resolve(name);
            Files.createDirectories(file.getParent());
            Files.writeString(file, name);
        }
        return data;
    }

    @Test
    public void migrateThenExportPreservesProgress(@TempDir Path dir) throws IOException {
        Path root = dir.resolve("source");
        Path data = fixture(root);
        Path target = dir.resolve("target");
        Path active = target.resolve("active");
        InstanceDataMigration.run(new InstanceDataMigration.Request(root, data, target, active,
                EnumSet.allOf(Category.class), false), null);
        MindustrySettingsBin.putValuesOrThrow(active, Map.of("name", "new"));
        Path zip = dir.resolve("game.zip");
        FullDataBackup.exportZip(active, zip);
        try (var reader = new ZipFile(zip.toFile())) {
            assertTrue(reader.getEntry("settings_backup.bin") == null);
            assertTrue(reader.getEntry("assetCache/media/audio") != null);
            assertTrue(reader.getEntry("saves/0.msav") != null);
        }
        MindustryLaunchSaveService.importArchive(root, zip);
        Path loaded = MindustryLaunchSaveService.prepare(root, data, "game.zip");
        var values = MindustrySettingsBin.readForUpdate(loaded);
        VALUES.forEach((key, expected) -> assertEquals(expected, values.get(key)));
        assertEquals("new", values.get("name"));
        assertEquals("server_list.json", Files.readString(loaded.resolve("server_list.json")));
    }

    @Test
    public void privateAndPublicPacksDifferOnlyAsIntended(@TempDir Path dir) throws IOException {
        XenonGameRepository repo = new XenonGameRepository(dir.resolve("versions"));
        MindustryVersion version = new MindustryVersion();
        version.setId("original");
        version.setName("original");
        version.setJarPath("original.jar");
        version.setVariant(determination.xenon.mindustry.VersionVariant.MINDUSTRY_X);
        version.setBuild(34);
        version.setReleaseTag("v2026.05.X34");
        version.setBackupBudgetMiB(512);
        Path root = repo.getVersionRoot(version);
        fixture(root);
        Files.writeString(version.resolveJar(root), "game");
        repo.save(version);
        for (boolean sanitize : new boolean[]{false, true}) {
            String id = sanitize ? "public" : "private";
            Path pack = dir.resolve(id + ".xenon");
            XenonModpackPacker.pack(repo, version, pack, XenonModpackPacker.ExportMonitor.NONE, sanitize);
            var installed = XenonModpackInstaller.install(repo, pack, id);
            assertEquals(17, installed.getJavaReq());
            assertEquals("v2026.05.X34", installed.getReleaseTag());
            assertEquals(sanitize ? 2048 : 512, installed.getBackupBudgetMiB());
            Path active = installed.resolveDataDir(repo.getVersionRoot(installed));
            assertEquals(!sanitize, Files.exists(active.resolve("settings_backup.bin")));
            var values = MindustrySettingsBin.readForUpdate(active);
            assertEquals(!sanitize, values.containsKey("uuid"));
            assertEquals(!sanitize, values.containsKey("usid-server"));
            assertEquals(!sanitize, Files.exists(active.resolve("server_list.json")));
            assertEquals(65, values.get("turn"));
            assertEquals("assetCache/media/audio", Files.readString(active.resolve("assetCache/media/audio")));
        }
    }

    @Test
    public void freshIdentityHasNoRecoveryPathToOldIdentity(@TempDir Path dir) throws IOException {
        Path root = dir.resolve("source");
        Path data = fixture(root);
        Path dest = dir.resolve("other");
        Path active = dest.resolve("active");
        fixture(dest);
        MindustrySettingsBin.replaceWith(active, VALUES);
        InstanceDataMigration.run(new InstanceDataMigration.Request(root, data, dest, active,
                EnumSet.allOf(Category.class), true, true), null);
        assertEquals("Crater", MindustrySettingsBin.readForUpdate(active).get("save-0-name"));
        assertFalse(MindustrySettingsBin.readForUpdate(active).containsKey("uuid"));
        Files.delete(active.resolve("settings.bin"));
        assertFalse(MindustrySettingsBin.readValues(active).containsKey("uuid"));
        assertFalse(Files.exists(active.resolve("server_list.json")));
    }

    @Test
    public void automaticDeduplicatesAndRestoresWithoutAliasingLiveData(@TempDir Path root) throws IOException {
        Path data = fixture(root);
        MindustryVersion version = new MindustryVersion();
        version.setAutoBackupKeep(1);
        FullDataBackup.automatic(root, data, version);
        FullDataBackup.automatic(root, data, version);
        assertEquals(1, FullDataBackup.list(root, data).size());
        Path first = FullDataBackup.list(root, data).get(0);
        Files.createFile(first.resolve("pinned"));
        Files.writeString(data.resolve("saves/0.msav"), "newer");
        Files.writeString(data.resolve("maps/later.msav"), "later");
        FullDataBackup.automatic(root, data, version);
        Files.writeString(data.resolve("saves/0.msav"), "latest");
        FullDataBackup.automatic(root, data, version);
        assertEquals(2, FullDataBackup.list(root, data).size());
        FullDataBackup.restore(root, data, first);
        assertFalse(Files.exists(data.resolve("maps/later.msav")));
        assertEquals("saves/0.msav", Files.readString(data.resolve("saves/0.msav")));
        assertEquals(VALUES, MindustrySettingsBin.readForUpdate(data));
        Files.writeString(data.resolve("saves/0.msav"), "after restore");
        assertEquals("saves/0.msav", Files.readString(first.resolve("data/saves/0.msav")));
        assertTrue(FullDataBackup.list(root, root.resolve("another")).isEmpty());
    }

    @Test
    public void corruptedSnapshotNeverReplacesCurrentFiles(@TempDir Path root) throws IOException {
        Path data = fixture(root);
        FullDataBackup.manual(root, data);
        Path snapshot = FullDataBackup.list(root, data).get(0);
        Files.writeString(snapshot.resolve("data/settings.bin"), "broken");
        assertThrows(IOException.class, () -> FullDataBackup.restore(root, data, snapshot));
        assertEquals(VALUES, MindustrySettingsBin.readForUpdate(data));
    }

    @Test
    public void commitFailureRollsBackEarlierCategories(@TempDir Path data) throws IOException {
        Files.writeString(data.resolve("one"), "old");
        try (var tx = new DataTransaction(data)) {
            Path stage = tx.stage(data);
            Files.writeString(stage.resolve("one"), "new");
            Files.writeString(stage.resolve("two"), "new");
            tx.replace(data, stage, "one", true);
            tx.replace(data, stage, "two", false);
            Files.writeString(data.resolve("two"), "concurrent");
            assertThrows(IOException.class, tx::commit);
        }
        DataTransaction.check(data);
        assertEquals("old", Files.readString(data.resolve("one")));
        assertEquals("concurrent", Files.readString(data.resolve("two")));
    }

    @Test
    public void twoInstancesCannotReserveTheSamePhysicalTarget(@TempDir Path root) throws IOException {
        Path first = root.resolve("active");
        try (var lease = DataLease.acquire(first, first)) {
            Files.createDirectories(first);
            assertThrows(IOException.class, () -> DataLease.acquire(root.resolve("copy"), first.resolve("../active")));
            try (var other = DataLease.acquire(root.resolve("copy"))) {
                assertTrue(Files.exists(first));
            }
        }
        try (var released = DataLease.acquire(first)) {
            assertTrue(Files.exists(first));
        }
    }

    @Test
    public void launcherHandoverIsExclusive(@TempDir Path dir) throws IOException {
        try (var lease = DataLease.acquire(dir)) {
            assertFalse(DataLease.beginLauncherUpdate());
        }
        assertTrue(DataLease.beginLauncherUpdate());
        try {
            assertFalse(DataLease.beginLauncherUpdate());
            assertThrows(IOException.class, () -> DataLease.acquire(dir));
        } finally {
            DataLease.cancelLauncherUpdate();
        }
        try (var lease = DataLease.acquire(dir)) {
            assertTrue(Files.isDirectory(dir));
        }
    }

    /// A second JVM must contend even if the launcher's in-memory registry is empty.
    @Test
    public void excludesIndependentProcess(@TempDir Path data) throws Exception {
        try (var lease = DataLease.acquire(data)) {
            assertEquals(7, child(data));
        }
        assertEquals(0, child(data));
    }

    private static int child(Path data) throws Exception {
        String executable = ProcessHandle.current().info().command().orElseThrow();
        String classes = Path.of(LeaseProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + java.io.File.pathSeparator + Path.of(DataLease.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Process child = new ProcessBuilder(executable, "-Xmx48m", "-cp", classes, LeaseProbe.class.getName(),
                data.toString()).inheritIO().start();
        try {
            assertTrue(child.waitFor(20, java.util.concurrent.TimeUnit.SECONDS));
            return child.exitValue();
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    @NotNullByDefault
    public static final class LeaseProbe {
        public static void main(String[] args) {
            try (var lease = DataLease.acquire(Path.of(args[0]))) {
                // Only the second launch should reach this point.
            } catch (IOException busy) {
                System.exit(7);
            }
        }
    }
}
