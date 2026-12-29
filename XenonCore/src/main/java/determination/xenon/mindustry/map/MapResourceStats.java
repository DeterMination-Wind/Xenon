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
package determination.xenon.mindustry.map;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/// Seven-category resource and terrain statistics computed from a Mindustry
/// `.msav` map file using the effective-area denominator (excluding pure solid
/// walls and out-of-bounds/empty tiles).
///
/// @param width             map width in tiles
/// @param height            map height in tiles
/// @param totalTiles        total tile count (`width * height`)
/// @param solidWallTiles    pure solid wall and out-of-bounds tiles excluded from effective area
/// @param effectiveTiles    effective playable tile count (`totalTiles - solidWallTiles`)
/// @param floorOres         floor ore tile counts keyed by block name
/// @param wallOres          wall ore tile counts keyed by block name
/// @param mineableFloors    mineable floor tile counts keyed by block name
/// @param liquidFloors      pumpable liquid floor tile counts keyed by block name
/// @param attributeFloors   attribute-bonus floor tile counts keyed by attribute key (vanilla or raw mod key)
/// @param buildableTiles    buildable tile count within the effective area
/// @param coreTiles         core tile count
@NotNullByDefault
public record MapResourceStats(
        int width,
        int height,
        long totalTiles,
        long solidWallTiles,
        long effectiveTiles,
        @Unmodifiable Map<String, Long> floorOres,
        @Unmodifiable Map<String, Long> wallOres,
        @Unmodifiable Map<String, Long> mineableFloors,
        @Unmodifiable Map<String, Long> liquidFloors,
        @Unmodifiable Map<String, Long> attributeFloors,
        long buildableTiles,
        long coreTiles
) {
    public MapResourceStats {
        floorOres = freezeSortedDesc(floorOres);
        wallOres = freezeSortedDesc(wallOres);
        mineableFloors = freezeSortedDesc(mineableFloors);
        liquidFloors = freezeSortedDesc(liquidFloors);
        attributeFloors = freezeSortedDesc(attributeFloors);
    }

    /// Total tile count across all floor ores.
    public long totalFloorOreTiles() {
        return sum(floorOres);
    }

    /// Total tile count across all wall ores.
    public long totalWallOreTiles() {
        return sum(wallOres);
    }

    /// Total tile count across all mineable floors.
    public long totalMineableFloorTiles() {
        return sum(mineableFloors);
    }

    /// Total tile count across all pumpable liquid floors.
    public long totalLiquidFloorTiles() {
        return sum(liquidFloors);
    }

    /// Total tile count across all attribute-bonus floors.
    public long totalAttributeFloorTiles() {
        return sum(attributeFloors);
    }

    /// Returns `count / effectiveTiles * 100.0`, or `0.0` when `effectiveTiles <= 0`.
    public double percentOfEffective(long count) {
        if (effectiveTiles <= 0 || count <= 0) {
            return 0.0;
        }
        return (count * 100.0) / effectiveTiles;
    }

    /// Returns whether `attributeKey` is a custom modded attribute outside the 7 vanilla keys.
    public static boolean isCustomAttribute(String attributeKey) {
        return !ModResourceLayer.VANILLA_ATTRIBUTES.contains(attributeKey.toLowerCase(Locale.ROOT));
    }

    /// Formats a concise one-line list summary (dimensions + effective area + key percentages).
    public String formatCompactSummary() {
        return String.format(Locale.ROOT,
                "%dx%d · eff %d · ore %.1f%% · build %.1f%%",
                width, height, effectiveTiles,
                percentOfEffective(totalFloorOreTiles() + totalWallOreTiles()),
                percentOfEffective(buildableTiles));
    }

    private static long sum(Map<String, Long> map) {
        long total = 0L;
        for (long v : map.values()) {
            total += v;
        }
        return total;
    }

    private static Map<String, Long> freezeSortedDesc(Map<String, Long> input) {
        if (input == null || input.isEmpty()) {
            return Map.of();
        }
        Map<String, Long> sorted = new LinkedHashMap<>();
        input.entrySet().stream()
                .filter(e -> e.getValue() != null && e.getValue() > 0)
                .sorted((a, b) -> {
                    int cmp = Long.compare(b.getValue(), a.getValue());
                    return cmp != 0 ? cmp : a.getKey().compareTo(b.getKey());
                })
                .forEach(e -> sorted.put(e.getKey(), e.getValue()));
        return Collections.unmodifiableMap(sorted);
    }
}
