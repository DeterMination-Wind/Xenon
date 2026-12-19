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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Unit tests for [MindustrySettingsCopyService].
@NotNullByDefault
public final class MindustrySettingsCopyServiceTest {

    /// Blacklist excludes personal identity, mod runtime flags, and campaign progress keys.
    @Test
    public void blacklistFiltersIdentityModStateAndCampaignKeys() {
        List<String> excluded = List.of(
                "uuid",
                "usid-127.0.0.1",
                "ip",
                "servers",
                "name",
                "name-forced",
                "bans",
                "banned-ips",
                "mod-alpha-enabled",
                "mod-my-mod-failed",
                "MOD-UpperCase-Enabled",
                "sector-serpulo-15",
                "unlock-duo",
                "content-block-duo",
                "req-copper-wall",
                "campaign-planet",
                "serpulo-s-15",
                "erekir-last-sector",
                "planet-serpulo-unlocked",
                "research-duo",
                "last-planet",
                "turn", "utimei", "last-sector-save", "save-0-name", "save-0-autosave",
                "foo-s-1-info", "launch-resources-seq", "last-sector"
        );
        for (String key : excluded) {
            assertTrue(MindustrySettingsCopyService.isExcluded(key),
                    "Expected key to be excluded: " + key);
        }

        List<String> allowed = List.of(
                "sfxvol",
                "musicvol",
                "fullscreen",
                "vsync",
                "uiscale",
                "locale",
                "keybind-default-move_x",
                "mod-alpha-custom-pref",
                "mod--enabled",
                "autosave"
        );
        for (String key : allowed) {
            assertFalse(MindustrySettingsCopyService.isExcluded(key),
                    "Expected preference key to be allowed: " + key);
        }
    }

    /// FILL_MISSING preview only adds keys absent from target and skips existing ones.
    @Test
    public void fillMissingPreviewAndCopy(@TempDir Path tempDir) throws IOException {
        Path sourceDir = tempDir.resolve("source");
        Path targetDir = tempDir.resolve("target");

        LinkedHashMap<String, Object> source = new LinkedHashMap<>();
        source.put("uuid", "src-uuid");
        source.put("usid-play.example.com", "src-usid");
        source.put("name", "SourcePlayer");
        source.put("mod-test-enabled", Boolean.TRUE);
        source.put("mod-broken-failed", Boolean.TRUE);
        source.put("sector-serpulo-1", 10);
        source.put("unlock-duo", Boolean.TRUE);
        source.put("sfxvol", 80);
        source.put("musicvol", 40);
        source.put("fullscreen", Boolean.TRUE);
        source.put("uiscale", 125);
        MindustrySettingsBin.putValuesOrThrow(sourceDir, source);

        LinkedHashMap<String, Object> target = new LinkedHashMap<>();
        target.put("uuid", "target-uuid");
        target.put("name", "TargetPlayer");
        target.put("sfxvol", 50);
        target.put("target-only", "keep");
        MindustrySettingsBin.putValuesOrThrow(targetDir, target);

        MindustrySettingsCopyService.CopyPreview preview = MindustrySettingsCopyService.preview(
                sourceDir, targetDir, MindustrySettingsCopyService.CopyMode.FILL_MISSING);

        assertEquals(MindustrySettingsCopyService.CopyMode.FILL_MISSING, preview.mode());
        assertEquals(List.of("musicvol", "fullscreen", "uiscale"), preview.addedKeys());
        assertEquals(List.of(), preview.overwrittenKeys());
        assertEquals(List.of("sfxvol"), preview.skippedKeys());
        assertEquals(7, preview.excludedCount());
        assertEquals(3, preview.totalChanges());
        assertTrue(preview.hasChanges());

        MindustrySettingsCopyService.CopyPreview applied = MindustrySettingsCopyService.copy(
                sourceDir, targetDir, MindustrySettingsCopyService.CopyMode.FILL_MISSING);
        assertEquals(preview.addedKeys(), applied.addedKeys());

        LinkedHashMap<String, Object> after = MindustrySettingsBin.read(targetDir).values();
        assertEquals("target-uuid", after.get("uuid"));
        assertEquals("TargetPlayer", after.get("name"));
        assertEquals(50, after.get("sfxvol"));
        assertEquals(40, after.get("musicvol"));
        assertEquals(Boolean.TRUE, after.get("fullscreen"));
        assertEquals(125, after.get("uiscale"));
        assertEquals("keep", after.get("target-only"));
        assertFalse(after.containsKey("mod-test-enabled"));
        assertFalse(after.containsKey("sector-serpulo-1"));
        assertFalse(after.containsKey("usid-play.example.com"));

        // Backup snapshot was created and settings_backup.bin stayed in sync.
        assertEquals(1, MindustrySettingsBackups.list(targetDir).size());
        assertEquals(after, MindustrySettingsBin.readFileOrThrow(
                targetDir.resolve(MindustrySettingsBin.BACKUP_NAME)));
    }

    /// OVERWRITE_EXISTING updates differing keys, skips identical ones (including byte[]), and respects blacklist.
    @Test
    public void overwriteExistingPreviewAndCopy(@TempDir Path tempDir) throws IOException {
        Path sourceDir = tempDir.resolve("source");
        Path targetDir = tempDir.resolve("target");

        LinkedHashMap<String, Object> source = new LinkedHashMap<>();
        source.put("uuid", "src-uuid");
        source.put("erekir-sector-2", 99);
        source.put("sfxvol", 90);
        source.put("musicvol", 40);
        source.put("locale", "zh_CN");
        source.put("blob-same", new byte[]{1, 2, 3});
        source.put("blob-diff", new byte[]{4, 5, 6});
        MindustrySettingsBin.putValuesOrThrow(sourceDir, source);

        LinkedHashMap<String, Object> target = new LinkedHashMap<>();
        target.put("uuid", "target-uuid");
        target.put("sfxvol", 30);
        target.put("musicvol", 40);
        target.put("blob-same", new byte[]{1, 2, 3});
        target.put("blob-diff", new byte[]{9, 9, 9});
        MindustrySettingsBin.putValuesOrThrow(targetDir, target);

        MindustrySettingsCopyService.CopyPreview preview = MindustrySettingsCopyService.preview(
                sourceDir, targetDir, MindustrySettingsCopyService.CopyMode.OVERWRITE_EXISTING);

        assertEquals(List.of("locale"), preview.addedKeys());
        assertEquals(List.of("sfxvol", "blob-diff"), preview.overwrittenKeys());
        assertEquals(List.of("musicvol", "blob-same"), preview.skippedKeys());
        assertEquals(List.of("uuid", "erekir-sector-2"), preview.excludedKeys());
        assertEquals(3, preview.totalChanges());

        MindustrySettingsCopyService.copy(
                sourceDir, targetDir, MindustrySettingsCopyService.CopyMode.OVERWRITE_EXISTING);

        LinkedHashMap<String, Object> after = MindustrySettingsBin.read(targetDir).values();
        assertEquals("target-uuid", after.get("uuid"));
        assertFalse(after.containsKey("erekir-sector-2"));
        assertEquals(90, after.get("sfxvol"));
        assertEquals(40, after.get("musicvol"));
        assertEquals("zh_CN", after.get("locale"));
        assertArrayEquals(new byte[]{1, 2, 3}, (byte[]) after.get("blob-same"));
        assertArrayEquals(new byte[]{4, 5, 6}, (byte[]) after.get("blob-diff"));
    }

    /// Copying into a brand-new target without settings.bin creates a valid file with allowed preferences only.
    @Test
    public void copiesIntoFreshTargetWithoutExistingSettings(@TempDir Path tempDir) throws IOException {
        Path sourceDir = tempDir.resolve("source");
        Path targetDir = tempDir.resolve("fresh-target");

        MindustrySettingsBin.putValuesOrThrow(sourceDir, Map.of(
                "uuid", "src-uuid",
                "sfxvol", 75,
                "fullscreen", Boolean.FALSE));

        MindustrySettingsCopyService.CopyPreview applied = MindustrySettingsCopyService.copy(
                sourceDir, targetDir, MindustrySettingsCopyService.CopyMode.FILL_MISSING);

        assertEquals(2, applied.addedCount());
        assertEquals(0, applied.overwrittenCount());
        assertEquals(1, applied.excludedCount());

        LinkedHashMap<String, Object> after = MindustrySettingsBin.read(targetDir).values();
        assertEquals(2, after.size());
        assertEquals(75, after.get("sfxvol"));
        assertEquals(Boolean.FALSE, after.get("fullscreen"));
        assertFalse(after.containsKey("uuid"));
    }

    /// A no-op copy does not create a backup or rewrite the target file.
    @Test
    public void noOpCopySkipsWriteAndBackup(@TempDir Path tempDir) throws IOException {
        Path sourceDir = tempDir.resolve("source");
        Path targetDir = tempDir.resolve("target");

        MindustrySettingsBin.putValuesOrThrow(sourceDir, Map.of("sfxvol", 75, "uuid", "src"));
        MindustrySettingsBin.putValuesOrThrow(targetDir, Map.of("sfxvol", 75, "uuid", "dst"));

        MindustrySettingsCopyService.CopyPreview result = MindustrySettingsCopyService.copy(
                sourceDir, targetDir, MindustrySettingsCopyService.CopyMode.OVERWRITE_EXISTING);

        assertFalse(result.hasChanges());
        assertEquals(0, result.totalChanges());
        assertEquals(1, result.skippedCount());
        assertEquals(1, result.excludedCount());
        assertTrue(MindustrySettingsBackups.list(targetDir).isEmpty());
    }

    /// Corrupt target settings.bin aborts the copy instead of clobbering user data.
    @Test
    public void corruptTargetThrowsWithoutOverwriting(@TempDir Path tempDir) throws IOException {
        Path sourceDir = tempDir.resolve("source");
        Path targetDir = tempDir.resolve("target");

        MindustrySettingsBin.putValuesOrThrow(sourceDir, Map.of("sfxvol", 80));
        Files.createDirectories(targetDir);
        Path corruptTarget = targetDir.resolve(MindustrySettingsBin.FILE_NAME);
        Files.writeString(corruptTarget, "corrupt-data");

        assertThrows(IOException.class, () -> MindustrySettingsCopyService.copy(
                sourceDir, targetDir, MindustrySettingsCopyService.CopyMode.FILL_MISSING));
        assertEquals("corrupt-data", Files.readString(corruptTarget));
    }

    @Test
    void excludesMindustryTechTreeUnlockedAndLastPlanetKeys() {
        assertTrue(MindustrySettingsCopyService.isExcluded("block-duo-unlocked"));
        assertTrue(MindustrySettingsCopyService.isExcluded("item-copper-unlocked"));
        assertTrue(MindustrySettingsCopyService.isExcluded("unit-dagger-seen"));
        assertTrue(MindustrySettingsCopyService.isExcluded("lastplanet"));
        assertFalse(MindustrySettingsCopyService.isExcluded("sfxvol"));
    }
}
