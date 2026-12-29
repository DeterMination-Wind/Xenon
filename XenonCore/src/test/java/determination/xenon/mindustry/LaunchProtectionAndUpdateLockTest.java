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
package determination.xenon.mindustry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LaunchProtectionAndUpdateLockTest {

    @Test
    void guardsBeGlobalIsolationAndSharedCrossVersionChanges(@TempDir Path tempDir) {
        MindustryVersion beGlobal = new MindustryVersion();
        beGlobal.setId("be-25000");
        beGlobal.setVariant(VersionVariant.BE);
        beGlobal.setBuild(25000);
        beGlobal.setDataDirPolicy(DataDirectoryPolicy.GLOBAL);

        var beAssessment = SharedDataDirectoryGuard.assess(beGlobal, tempDir);
        assertEquals(SharedDataDirectoryGuard.Status.BE_ISOLATION_REQUIRED, beAssessment.status());
        assertEquals(SharedDataDirectoryGuard.SharingReason.ACTIVE_SHARED_DIR, beAssessment.sharingReason());
        assertTrue(beAssessment.requiresPrompt());

        // Record vanilla 146 in shared dir, then try launching 140 (downgrade) and 150 (upgrade)
        MindustryVersion v146 = new MindustryVersion();
        v146.setId("v146");
        v146.setVariant(VersionVariant.VANILLA);
        v146.setBuild(146);
        v146.setDataDirPolicy(DataDirectoryPolicy.GLOBAL);
        SharedDataDirectoryGuard.recordLaunch(v146, tempDir);

        MindustryVersion v140 = new MindustryVersion();
        v140.setId("v140");
        v140.setVariant(VersionVariant.VANILLA);
        v140.setBuild(140);
        v140.setDataDirPolicy(DataDirectoryPolicy.GLOBAL);
        var down = SharedDataDirectoryGuard.assess(v140, tempDir);
        assertEquals(SharedDataDirectoryGuard.Status.SHARED_DOWNGRADE_RISK, down.status());
        assertEquals(SharedDataDirectoryGuard.SharingReason.ACTIVE_SHARED_DIR, down.sharingReason());

        MindustryVersion v150 = new MindustryVersion();
        v150.setId("v150");
        v150.setVariant(VersionVariant.VANILLA);
        v150.setBuild(150);
        v150.setDataDirPolicy(DataDirectoryPolicy.GLOBAL);
        var up = SharedDataDirectoryGuard.assess(v150, tempDir);
        assertEquals(SharedDataDirectoryGuard.Status.SHARED_UPGRADE_RISK, up.status());

        // Legacy v5 build (< 105) cannot honor MINDUSTRY_DATA_DIR even when ISOLATED is selected
        MindustryVersion legacyV5 = new MindustryVersion();
        legacyV5.setId("v104");
        legacyV5.setVariant(VersionVariant.VANILLA);
        legacyV5.setBuild(104);
        legacyV5.setDataDirPolicy(DataDirectoryPolicy.ISOLATED);
        var legacyDown = SharedDataDirectoryGuard.assess(legacyV5, tempDir);
        assertEquals(SharedDataDirectoryGuard.Status.SHARED_DOWNGRADE_RISK, legacyDown.status());
        assertEquals(SharedDataDirectoryGuard.SharingReason.LEGACY_NO_DATA_DIR_OVERRIDE, legacyDown.sharingReason());
    }

    @Test
    void instanceUpdateLockPreventsConcurrentAccessAndReleasesCleanly() {
        String id = "test-lock-instance";
        assertFalse(InstanceUpdateLockRegistry.isLocked(id));

        try (var handle = InstanceUpdateLockRegistry.tryLock(id, "game-update")) {
            assertNotNull(handle);
            assertTrue(InstanceUpdateLockRegistry.isLocked(id));
            assertEquals("game-update", InstanceUpdateLockRegistry.lockReason(id));
            assertNull(InstanceUpdateLockRegistry.tryLock(id, "concurrent-launch"));
        }

        assertFalse(InstanceUpdateLockRegistry.isLocked(id));
        assertNull(InstanceUpdateLockRegistry.lockReason(id));
    }
}
