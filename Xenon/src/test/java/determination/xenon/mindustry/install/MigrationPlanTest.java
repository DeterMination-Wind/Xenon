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
package determination.xenon.mindustry.install;

import determination.xenon.mindustry.DataDirectoryPolicy;
import determination.xenon.mindustry.DataLease;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.migrate.InstanceDataMigration.Category;
import determination.xenon.mindustry.save.FullDataBackup;
import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import determination.xenon.util.SettingsMap;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Exercises the same planning and execution path as both FX entry points without a display.
@NotNullByDefault
public final class MigrationPlanTest {
    private static MindustryVersion version(String id) {
        MindustryVersion version = new MindustryVersion();
        version.setId(id);
        return version;
    }

    private static MindustryVersion source(XenonGameRepository repo) throws IOException {
        var source = version("source");
        Path data = source.resolveDataDir(repo.save(source));
        MindustrySettingsBin.replaceWith(data, Map.of("uuid", "player", "name", "name",
                "keybind", 9, "save-0-name", "campaign", "turn", 73, "usid-host", "secret"));
        Files.writeString(Files.createDirectories(data.resolve("saves")).resolve("0.msav"), "save");
        Files.writeString(Files.createDirectories(data.resolve("assetCache")).resolve("external"), "asset");
        Files.writeString(data.resolve("server_list.json"), "servers");
        return source;
    }

    @Test
    public void defaultWizardKeepsSettingsAndResourcesTogether(@TempDir Path root) throws IOException {
        var repo = new XenonGameRepository(root);
        var source = source(repo);
        var target = version("destination");
        var plan = MigrationPlan.preview(repo, source, target, MigrationPlan.Selection.full());
        assertFalse(Files.exists(repo.getVersionRoot(target)));
        Path data = target.resolveDataDir(repo.save(target));
        assertTrue(plan.conflicts().isEmpty());
        plan.execute(repo);
        var values = MindustrySettingsBin.readForUpdate(data);
        assertEquals(73, values.get("turn"));
        assertEquals(9, values.get("keybind"));
        assertEquals("campaign", values.get("save-0-name"));
        assertEquals("player", values.get("uuid"));
        assertEquals("asset", Files.readString(data.resolve("assetCache/external")));
        assertEquals("servers", Files.readString(data.resolve("server_list.json")));
        assertEquals("save", Files.readString(data.resolve("saves/0.msav")));
    }

    @Test
    public void freshIdentityRetainsProgressWithoutIdentityOrBackup(@TempDir Path root) throws IOException {
        var repo = new XenonGameRepository(root);
        var source = source(repo);
        var target = version("destination");
        Path data = target.resolveDataDir(repo.save(target));
        MigrationPlan.preview(repo, source, target, new MigrationPlan.Selection(
                EnumSet.allOf(Category.class), true, false)).execute(repo);
        var values = MindustrySettingsBin.readForUpdate(data);
        assertEquals(Map.of("keybind", 9, "save-0-name", "campaign", "turn", 73), values);
        assertFalse(Files.exists(data.resolve("server_list.json")));
        assertFalse(Files.exists(data.resolve("settings_backup.bin")));
    }

    @Test
    public void preservationGroupsExistingSettingsWithSaves(@TempDir Path root) throws IOException {
        var repo = new XenonGameRepository(root);
        var target = version("destination");
        Path data = target.resolveDataDir(repo.save(target));
        MindustrySettingsBin.replaceWith(data, Map.of("turn", 11));
        var plan = MigrationPlan.preview(repo, source(repo), target, MigrationPlan.Selection.full());
        assertEquals(Set.of(Category.SETTINGS, Category.SAVES), plan.conflicts());
        plan.execute(repo);
        assertEquals(11, MindustrySettingsBin.readForUpdate(data).get("turn"));
        assertFalse(Files.exists(data.resolve("saves/0.msav")));
    }

    @Test
    public void lateConflictsOrReselectionInvalidateConsent(@TempDir Path root) throws IOException {
        var repo = new XenonGameRepository(root);
        var source = source(repo);
        var target = version("destination");
        Path data = target.resolveDataDir(repo.save(target));
        var plan = MigrationPlan.preview(repo, source, target, new MigrationPlan.Selection(
                EnumSet.allOf(Category.class), false, true));
        MindustrySettingsBin.replaceWith(data, Map.of("turn", 11));
        assertThrows(IOException.class, () -> plan.execute(repo));
        assertEquals(11, MindustrySettingsBin.readForUpdate(data).get("turn"));
        var next = MigrationPlan.preview(repo, source, target, MigrationPlan.Selection.full());
        source.setLaunchSaveFile("other.zip");
        repo.save(source);
        assertThrows(IOException.class, () -> next.execute(repo));
    }

    @Test
    public void sourceAndTargetBothNeedExclusiveAccess(@TempDir Path root) throws IOException {
        var repo = new XenonGameRepository(root);
        var source = source(repo);
        var target = version("destination");
        var data = target.resolveDataDir(repo.save(target));
        var plan = MigrationPlan.preview(repo, source, target, MigrationPlan.Selection.full());
        try (var lease = DataLease.acquire(data)) {
            assertThrows(IOException.class, () -> plan.execute(repo));
        }
        try (var lease = DataLease.acquire(repo.getVersionRoot(source))) {
            assertThrows(IOException.class, () -> MigrationPlan.preview(repo, source, target, MigrationPlan.Selection.full()));
        }
        assertFalse(Files.exists(data));
    }

    @Test
    public void returningToIsolationPageDropsOldCopyAndCustomDestination(@TempDir Path root) throws IOException {
        var repo = new XenonGameRepository(root);
        var settings = new SettingsMap();
        settings.put(WizardKeys.COPY_PLAN, MigrationPlan.preview(repo, source(repo), version("new"),
                MigrationPlan.Selection.full()));
        settings.put(WizardKeys.CUSTOM_DATA_DIR, "old");
        settings.put(WizardKeys.DATA_DIR_POLICY, DataDirectoryPolicy.CUSTOM);
        settings.put(WizardKeys.VERSION_ID, "old");
        WizardKeys.resetDestination(settings);
        assertTrue(settings.asStringMap().isEmpty());
    }

    @Test
    public void explicitReplacementProtectsOriginalGeneration(@TempDir Path root) throws IOException {
        var repo = new XenonGameRepository(root);
        var target = version("destination");
        Path instance = repo.save(target);
        Path data = target.resolveDataDir(instance);
        MindustrySettingsBin.replaceWith(data, Map.of("turn", 11));
        Files.writeString(Files.createDirectories(data.resolve("saves")).resolve("other.msav"), "old");
        var plan = MigrationPlan.preview(repo, source(repo), target,
                new MigrationPlan.Selection(EnumSet.allOf(Category.class), false, true));
        plan.execute(repo);
        assertFalse(Files.exists(data.resolve("saves/other.msav")));
        assertEquals(73, MindustrySettingsBin.readForUpdate(data).get("turn"));
        try (var lease = DataLease.acquire(instance, data)) {
            var snapshots = FullDataBackup.list(instance, data);
            assertEquals(1, snapshots.size());
            FullDataBackup.restore(instance, data, snapshots.get(0));
        }
        assertFalse(Files.exists(data.resolve("saves/0.msav")));
        assertEquals("old", Files.readString(data.resolve("saves/other.msav")));
        assertEquals(11, MindustrySettingsBin.readForUpdate(data).get("turn"));
    }
}
