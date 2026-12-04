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

import determination.xenon.mindustry.download.BeVersionList;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests build label formatting, Bleeding-Edge `v9` detection, and
/// compatibility warning key selection in [MindustryVersionDisplay].
@NotNullByDefault
public final class MindustryVersionDisplayTest {

    /// BE variant and bleeding-edge build types are recognized as v9 preview.
    @Test
    public void detectsV9BleedingEdgeFromVariantOrBuildType() {
        assertTrue(MindustryVersionDisplay.isV9BleedingEdge(VersionVariant.BE, "be"));
        assertTrue(MindustryVersionDisplay.isV9BleedingEdge(VersionVariant.BE, null));
        assertTrue(MindustryVersionDisplay.isV9BleedingEdge(VersionVariant.CUSTOM, "bleeding-edge"));
        assertTrue(MindustryVersionDisplay.isV9BleedingEdge(VersionVariant.CUSTOM, "BE"));
        assertFalse(MindustryVersionDisplay.isV9BleedingEdge(VersionVariant.VANILLA, "stable"));
        assertFalse(MindustryVersionDisplay.isV9BleedingEdge(VersionVariant.MINDUSTRY_X, "X"));
        assertFalse(MindustryVersionDisplay.isV9BleedingEdge(null, null));
        assertEquals("v9", BeVersionList.MAINLINE_BRANCH);
    }

    /// Era badge keys resolve for BE (v9 preview) and classified vanilla eras.
    @Test
    public void resolvesEraBadgeKeys() {
        assertEquals("xenon.mindustry.era.v9_preview",
                MindustryVersionDisplay.eraBadgeKey(VersionVariant.BE, 27965));
        assertEquals("xenon.mindustry.era.v8",
                MindustryVersionDisplay.eraBadgeKey(VersionVariant.VANILLA, 160));
        assertEquals("xenon.mindustry.era.v6",
                MindustryVersionDisplay.eraBadgeKey(VersionVariant.VANILLA, 126));
        assertNull(MindustryVersionDisplay.eraBadgeKey(VersionVariant.MINDUSTRY_X, 34));
    }

    /// Compatibility warning keys cover BE v9 builds and legacy pre-v7 builds.
    @Test
    public void selectsCompatibilityWarningKey() {
        assertEquals(MindustryVersionDisplay.BE_V9_WARNING_KEY,
                MindustryVersionDisplay.compatibilityWarningKey(VersionVariant.BE, 27965));
        assertEquals(MindustryVersionDisplay.LEGACY_WARNING_KEY,
                MindustryVersionDisplay.compatibilityWarningKey(VersionVariant.VANILLA, 126));
        assertNull(MindustryVersionDisplay.compatibilityWarningKey(VersionVariant.VANILLA, 160));
        assertNull(MindustryVersionDisplay.compatibilityWarningKey(VersionVariant.MINDUSTRY_X, 34));
    }

    /// Build labels format MindustryX channels and generic builds consistently.
    @Test
    public void formatsBuildLabels() {
        assertEquals("build 27965",
                MindustryVersionDisplay.buildLabel(VersionVariant.BE, 27965, "be"));
        assertEquals("X34",
                MindustryVersionDisplay.buildLabel(VersionVariant.MINDUSTRY_X, 34, "X"));
        assertEquals("B454",
                MindustryVersionDisplay.buildLabel(VersionVariant.MINDUSTRY_X, 0, null, "v146-B454"));
    }
}
