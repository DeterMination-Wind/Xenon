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

import determination.xenon.mindustry.mod.MindustryLocalMod;
import determination.xenon.mindustry.save.SaveFileReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapResourceAnalyzerTest {

    @Test
    void computesEffectiveAreaSevenCategoriesAndCustomModAttributes(@TempDir Path tempDir) throws IOException {
        // Create two mods: base-mod and ext-mod (depends on base-mod), verifying dependency order + sprites-override
        Path baseZip = tempDir.resolve("base-mod.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(baseZip))) {
            zos.putNextEntry(new ZipEntry("sprites/ore-copper.png"));
            zos.write(new byte[]{1, 2, 3});
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("content/blocks/plasma-floor.hjson"));
            zos.write("{\n  attributes: {\n    plasma-energy: 0.75\n  }\n}\n".getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        Path extZip = tempDir.resolve("ext-mod.zip");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(extZip))) {
            zos.putNextEntry(new ZipEntry("sprites-override/ore-copper.png"));
            zos.write(new byte[]{9, 8, 7});
            zos.closeEntry();
        }

        MindustryLocalMod baseMod = new MindustryLocalMod(
                baseZip, "base-mod", "Base", "", "1.0", "", "", 146, false, List.of());
        MindustryLocalMod extMod = new MindustryLocalMod(
                extZip, "ext-mod", "Ext", "", "1.0", "", "", 146, false, List.of("base-mod"));

        // Pass in reverse order to verify topological dependency sorting.
        ModResourceLayer layer = ModResourceLayer.loadFromMods(List.of(extMod, baseMod));
        assertArrayEquals(new byte[]{9, 8, 7}, layer.findSprite("ore-copper"));
        assertTrue(layer.findBlockAttributes("plasma-floor") != null);

        // Build a synthetic 2x4 (8 tiles) v7 .msav map:
        // Blocks:
        // 0: air, 1: stone-wall, 2: sand-floor, 3: water, 4: hotrock,
        // 5: ore-copper, 6: wall-ore-beryllium, 7: core-shard, 8: plasma-floor
        List<String> blocks = List.of(
                "air", "stone-wall", "sand-floor", "water", "hotrock",
                "ore-copper", "wall-ore-beryllium", "core-shard", "plasma-floor");

        // 8 tiles:
        // 0: sand-floor + ore-copper, block=air (floor ore + mineable + sand attr + buildable)
        // 1: water + air, block=air (liquid + buildable)
        // 2: hotrock + air, block=air (heat attr + buildable)
        // 3: plasma-floor + air, block=air (custom attr "plasma-energy" + buildable)
        // 4: sand-floor + air, block=core-shard (core + mineable + buildable)
        // 5: sand-floor + air, block=wall-ore-beryllium (wall ore, not solid natural wall)
        // 6: sand-floor + air, block=stone-wall (solid wall -> excluded from effective area)
        // 7: sand-floor + air, block=stone-wall (solid wall -> excluded from effective area)
        int[] floors = {2, 3, 4, 8, 2, 2, 2, 2};
        int[] overlays = {5, 0, 0, 0, 0, 0, 0, 0};
        int[] walls = {0, 0, 0, 0, 7, 6, 1, 1};

        Path msav = writeSyntheticMsav(tempDir.resolve("sample.msav"), 7, 2, 4, blocks, floors, overlays, walls);
        MapResourceStats stats = MapResourceAnalyzer.analyze(msav, layer);

        assertEquals(8, stats.totalTiles());
        assertEquals(2, stats.solidWallTiles());
        assertEquals(6, stats.effectiveTiles());
        assertEquals(1L, stats.floorOres().get("ore-copper"));
        assertEquals(1L, stats.wallOres().get("wall-ore-beryllium"));
        assertEquals(3L, stats.mineableFloors().get("sand-floor"));
        assertEquals(1L, stats.liquidFloors().get("water"));
        assertEquals(1L, stats.attributeFloors().get("heat"));
        assertEquals(1L, stats.attributeFloors().get("plasma-energy"));
        assertTrue(MapResourceStats.isCustomAttribute("plasma-energy"));
        assertFalse(MapResourceStats.isCustomAttribute("heat"));
        assertEquals(1L, stats.coreTiles());
        assertEquals(5L, stats.buildableTiles());
        // Percentage uses effective area (6), not total (8).
        assertEquals(100.0 / 6.0, stats.percentOfEffective(1), 0.01);
        assertTrue(stats.formatCompactSummary().contains("2x4"));
        assertTrue(stats.formatCompactSummary().contains("eff 6"));
    }

    private static Path writeSyntheticMsav(Path target, int version, int width, int height,
                                           List<String> blocks, int[] floors, int[] overlays, int[] walls)
            throws IOException {
        try (var out = new DataOutputStream(new DeflaterOutputStream(Files.newOutputStream(target)))) {
            out.writeInt(SaveFileReader.MAGIC);
            out.writeInt(version);

            // Meta region
            ByteArrayOutputStream metaBuf = new ByteArrayOutputStream();
            try (DataOutputStream meta = new DataOutputStream(metaBuf)) {
                meta.writeShort(1);
                meta.writeUTF("mapname");
                meta.writeUTF("Test Map");
            }
            out.writeInt(metaBuf.size());
            out.write(metaBuf.toByteArray());

            // Content region (1 type: block=1)
            ByteArrayOutputStream contentBuf = new ByteArrayOutputStream();
            try (DataOutputStream content = new DataOutputStream(contentBuf)) {
                content.writeByte(1);
                content.writeByte(1);
                content.writeShort(blocks.size());
                for (String b : blocks) {
                    content.writeUTF(b);
                }
            }
            out.writeInt(contentBuf.size());
            out.write(contentBuf.toByteArray());

            // Map region
            ByteArrayOutputStream mapBuf = new ByteArrayOutputStream();
            try (DataOutputStream map = new DataOutputStream(mapBuf)) {
                map.writeShort(width);
                map.writeShort(height);
                for (int i = 0; i < floors.length; i++) {
                    map.writeShort(floors[i]);
                    map.writeShort(overlays[i]);
                    map.writeByte(0); // run of 1
                }
                for (int wall : walls) {
                    map.writeShort(wall);
                    map.writeByte(0); // flags=0
                    map.writeByte(0); // extra run=0
                }
            }
            out.writeInt(mapBuf.size());
            out.write(mapBuf.toByteArray());
        }
        return target;
    }
}
