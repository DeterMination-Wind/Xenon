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
package determination.xenon.mindustry.mod;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/// Tests game version range parsing, formatting, build compatibility, and download formatting.
@NotNullByDefault
public final class MindustryRemoteModCompatibilityTest {

    /// Parses `gameVersionRanges`, `minGameVersion`, and `totalDownloads` from index JSON.
    @Test
    public void parsesRangesAndDownloadsFromIndex() {
        String json = """
                [
                  {
                    "repo": "DeterMination-Wind/Neon",
                    "name": "Neon",
                    "minGameVersion": "160.1",
                    "totalDownloads": 4125,
                    "gameVersionRanges": [{"from": "160.1", "to": "160.8"}]
                  },
                  {
                    "repo": "Slava0135/reVision",
                    "name": "revision",
                    "minGameVersion": "154",
                    "totalDownloads": 256406,
                    "gameVersionRanges": [{"from": "154", "to": "154"}]
                  },
                  {
                    "repo": "example/legacy-mod",
                    "name": "legacy",
                    "minGameVersion": "146"
                  }
                ]
                """;
        List<MindustryRemoteMod> mods = MindustryModsIndexRepository.parse(json);
        assertEquals(3, mods.size());

        MindustryRemoteMod neon = mods.get(0);
        assertEquals("v160.1-v160.8", neon.formatGameVersionRange());
        assertEquals(4125L, neon.getTotalDownloads());
        assertEquals(MindustryRemoteMod.BuildCompatibility.COMPATIBLE, neon.compatibilityWithBuild(160));
        assertEquals(MindustryRemoteMod.BuildCompatibility.INCOMPATIBLE, neon.compatibilityWithBuild(154));
        assertEquals(MindustryRemoteMod.BuildCompatibility.INCOMPATIBLE, neon.compatibilityWithBuild(161));
        assertEquals(MindustryRemoteMod.BuildCompatibility.UNKNOWN, neon.compatibilityWithBuild(0));

        MindustryRemoteMod rev = mods.get(1);
        assertEquals("v154", rev.formatGameVersionRange());
        assertEquals(MindustryRemoteMod.BuildCompatibility.COMPATIBLE, rev.compatibilityWithBuild(154));
        assertEquals(MindustryRemoteMod.BuildCompatibility.INCOMPATIBLE, rev.compatibilityWithBuild(160));

        MindustryRemoteMod legacy = mods.get(2);
        assertEquals("v146+", legacy.formatGameVersionRange());
        assertEquals(MindustryRemoteMod.BuildCompatibility.COMPATIBLE, legacy.compatibilityWithBuild(146));
        assertEquals(MindustryRemoteMod.BuildCompatibility.COMPATIBLE, legacy.compatibilityWithBuild(160));
        assertEquals(MindustryRemoteMod.BuildCompatibility.INCOMPATIBLE, legacy.compatibilityWithBuild(145));
    }

    /// Formats download counts compactly and handles empty/zero inputs.
    @Test
    public void formatsDownloadsAndEmptyRanges() {
        assertEquals("", MindustryRemoteMod.formatDownloads(0));
        assertEquals("412", MindustryRemoteMod.formatDownloads(412));
        assertEquals("4.1k", MindustryRemoteMod.formatDownloads(4125));
        assertEquals("10k", MindustryRemoteMod.formatDownloads(10_000));
        assertEquals("1M", MindustryRemoteMod.formatDownloads(999_950));
        assertEquals("1.2M", MindustryRemoteMod.formatDownloads(1_240_000));

        MindustryRemoteMod unknown = new MindustryRemoteMod(
                "x", "X", null, null, "owner/x", null, null, 0, 0, null, null, List.of());
        assertNull(unknown.formatGameVersionRange());
        assertEquals(MindustryRemoteMod.BuildCompatibility.UNKNOWN, unknown.compatibilityWithBuild(160));
    }

    /// Malformed range bounds do not widen to unbounded, and spaced `v 146` parses cleanly.
    @Test
    public void rejectsMalformedBoundsAndParsesSpacedPrefix() {
        MindustryRemoteMod.GameVersionRange malformed =
                new MindustryRemoteMod.GameVersionRange("146", "TBD");
        assertNull(malformed.matchesBuild(150));

        MindustryRemoteMod spaced = new MindustryRemoteMod(
                "s", "Spaced", null, null, "owner/s", null, null, 0, 0,
                null, null, List.of(), null, List.of(), "v 146", List.of(), 0L);
        assertEquals(MindustryRemoteMod.BuildCompatibility.COMPATIBLE, spaced.compatibilityWithBuild(146));
        assertEquals(MindustryRemoteMod.BuildCompatibility.INCOMPATIBLE, spaced.compatibilityWithBuild(145));

        MindustryRemoteMod bareV = new MindustryRemoteMod(
                "v", "BareV", null, null, "owner/v", null, null, 0, 0,
                null, null, List.of(), null, List.of(), "v", List.of(), 0L);
        assertNull(bareV.formatGameVersionRange());
    }
}
