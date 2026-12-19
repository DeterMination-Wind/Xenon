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
package determination.xenon.mindustry.ui;

import determination.xenon.mindustry.MindustryClientRuntimeRegistry.Exited;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Verifies exit decisions without starting JavaFX or accessing network services.
@NotNullByDefault
public final class MindustryRoutesTest {

    /// Edits need exclusive ownership of the root and selected data.
    @Test
    void serializesInstanceEditsAcrossSharedDirectories(@TempDir Path dir) {
        Path root = dir.resolve("one");
        Path other = dir.resolve("two");
        Path shared = dir.resolve("shared");
        assertTrue(MindustryRoutes.reserveEdit(root, shared));
        try {
            assertFalse(MindustryRoutes.reserveEdit(root, dir.resolve("new-data")));
            assertFalse(MindustryRoutes.reserveEdit(other, shared));
        } finally {
            MindustryRoutes.finishPreparation(root, shared);
        }
        assertTrue(MindustryRoutes.reserveEdit(other, shared));
        MindustryRoutes.finishPreparation(other, shared);
    }

    /// Changes to a mutable descriptor must not redirect a pending upload
    /// or change the retention policy for the just-launched instance.
    @Test
    void retainsOriginalInstanceAndRequiresCleanExit(@TempDir Path dir) {
        Path a = dir.resolve("profile-a/versions/world");
        Path b = dir.resolve("profile-b/versions/world");
        MindustryVersion version = new MindustryVersion();
        version.setId("world");
        version.setCloudMode(MindustryVersion.CloudMode.INSTANCE_ARCHIVE);
        version.setCloudAutoSync(true);
        version.setCloudArchiveSlotId("base-slot");
        version.setLaunchSaveFile("first.zip");
        assertTrue(version.getCloudArchiveSlotId().isEmpty());
        version.bindCloudArchive(51, "slot-a");
        version.setAutoBackupKeep(17);
        Path runtime = MindustryLaunchSaveService.resolveLaunchDataDir(a, version);
        MindustryVersion captured = MindustryRoutes.exitPolicy(version, a);

        version.setRepositoryRoot(b.getParent());
        version.setCloudArchiveSlotId("slot-b");
        version.setLaunchSaveFile("other.zip");
        version.setAutoBackupKeep(2);
        assertEquals("slot-a", captured.getCloudArchiveSlotId());
        assertEquals(51, captured.getCloudArchiveOwner());
        assertEquals(a.getParent(), captured.getRepositoryRoot());
        assertEquals("first.zip", captured.getLaunchSaveFile());
        assertEquals(17, captured.getAutoBackupKeep());

        Exited normal = new Exited("world", 42, 0, List.of(), runtime, null, false);
        assertTrue(MindustryRoutes.canUpload(captured, a, normal));
        assertFalse(MindustryRoutes.canUpload(captured, b, normal));
        assertFalse(MindustryRoutes.canUpload(captured, a,
                new Exited("world", 42, 1, List.of(), runtime, null, false)));
        assertFalse(MindustryRoutes.canUpload(captured, a,
                new Exited("world", 42, 0, List.of(), runtime, null, true)));
        assertFalse(MindustryRoutes.canUpload(captured, a,
                new Exited("world", 42, 0, List.of(), runtime, null, false, true)));
        assertFalse(MindustryRoutes.canUpload(captured, a,
                new Exited("world", 42, 0, List.of(), captured.resolveDataDir(a), null, false)));
        captured.setCloudArchiveSlotId("");
        assertFalse(MindustryRoutes.canUpload(captured, a, normal));
    }

    @Test
    void steamPreflightRejectsAnIgnoredZipBeforeExtraction(@TempDir Path root) throws Exception {
        MindustryVersion version = new MindustryVersion();
        version.setId("steam");
        version.setJarPath("steam.jar");
        try (var zip = new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(root.resolve("steam.jar")))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("version.properties"));
            zip.write("build=159\nmodifier=steam\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        version.setDataDirPolicy(determination.xenon.mindustry.DataDirectoryPolicy.CUSTOM);
        version.setCustomDataDir(root.resolve("saves").toString());
        assertEquals(root.resolve("saves"), determination.xenon.mindustry.MindustryLaunchService.preflight(root, version));
        version.setLaunchSaveFile("selected.zip");
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class,
                () -> determination.xenon.mindustry.MindustryLaunchService.preflight(root, version));
        assertFalse(java.nio.file.Files.exists(MindustryLaunchSaveService.runtimesDir(root)));
    }
}
