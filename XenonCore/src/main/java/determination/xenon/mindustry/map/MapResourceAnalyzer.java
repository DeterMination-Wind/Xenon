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

import determination.xenon.mindustry.save.MsavException;
import determination.xenon.mindustry.save.SaveFileReader;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

/// Parses a Mindustry `.msav` map/save file's content header and tile runs to
/// compute seven-category {@link MapResourceStats} using the effective-area
/// denominator.
@NotNullByDefault
public final class MapResourceAnalyzer {

    private static final int CONTENT_TYPE_BLOCK = 1;
    private static final int MAX_REGION_BYTES = 128 * 1024 * 1024;
    private static final int MAX_CONTENT_TYPES = 64;
    private static final int MAX_CONTENT_ENTRIES = 32768;

    private static final Set<String> MINEABLE_FLOORS = Set.of(
            "sand-floor", "darksand", "red-sand", "scrap-floor",
            "sand-water", "darksand-water", "darksand-tainted-water",
            "yellow-stone-plates", "ferric-craters"
    );

    private static final Set<String> LIQUID_FLOORS = Set.of(
            "water", "deepwater", "deep-water", "tainted-water", "deep-tainted-water",
            "darksand-tainted-water", "sand-water", "darksand-water",
            "tar", "slag", "pooled-slag", "cryofluid", "arkycite-floor"
    );

    private static final Set<String> NON_BUILDABLE_FLOORS = Set.of(
            "deepwater", "deep-water", "deep-tainted-water", "slag", "pooled-slag",
            "space", "empty", "arkycite-floor"
    );

    private static final Set<String> OUT_OF_BOUNDS_FLOORS = Set.of(
            "space", "empty"
    );

    private static final Set<String> WALL_ORE_BLOCKS = Set.of(
            "graphitic-wall", "beryllium-wall", "tungsten-wall", "ferric-stone-wall",
            "wall-ore-beryllium", "wall-ore-tungsten", "wall-ore-thorium", "wall-ore-carbide"
    );

    private static final Set<String> CORE_BLOCKS = Set.of(
            "core-shard", "core-foundation", "core-nucleus",
            "core-bastion", "core-citadel", "core-acropolis"
    );

    private static final Map<String, List<String>> VANILLA_FLOOR_ATTRIBUTES = Map.ofEntries(
            Map.entry("hotrock", List.of("heat")),
            Map.entry("magmarock", List.of("heat")),
            Map.entry("basalt", List.of("heat")),
            Map.entry("rhyolite", List.of("heat")),
            Map.entry("moss", List.of("spores")),
            Map.entry("spore-moss", List.of("spores")),
            Map.entry("shale", List.of("oil")),
            Map.entry("mud", List.of("water")),
            Map.entry("grass", List.of("water")),
            Map.entry("snow", List.of("water")),
            Map.entry("ice", List.of("water")),
            Map.entry("ice-snow", List.of("water")),
            Map.entry("salt", List.of("water")),
            Map.entry("basalt-vent", List.of("steam")),
            Map.entry("rhyolite-vent", List.of("steam")),
            Map.entry("carbon-vent", List.of("steam")),
            Map.entry("arkyic-vent", List.of("steam")),
            Map.entry("yellow-stone-vent", List.of("steam")),
            Map.entry("red-stone-vent", List.of("steam")),
            Map.entry("crystalline-vent", List.of("steam")),
            Map.entry("sand-floor", List.of("sand")),
            Map.entry("darksand", List.of("sand")),
            Map.entry("red-sand", List.of("sand"))
    );

    private MapResourceAnalyzer() {}

    /// Analyzes a `.msav` file without mod overrides.
    public static MapResourceStats analyze(Path msav) throws IOException {
        return analyze(msav, ModResourceLayer.empty());
    }

    /// Analyzes a `.msav` file using `modLayer` for custom modded block attributes and ores.
    public static MapResourceStats analyze(Path msav, @Nullable ModResourceLayer modLayer) throws IOException {
        Objects.requireNonNull(msav, "msav");
        ModResourceLayer layer = modLayer == null ? ModResourceLayer.empty() : modLayer;

        Inflater inflater = new Inflater();
        try (var raw = new BufferedInputStream(Files.newInputStream(msav));
             var in = new DataInputStream(new InflaterInputStream(raw, inflater, 64 * 1024))) {
            int magic = in.readInt();
            if (magic != SaveFileReader.MAGIC) {
                throw new MsavException.InvalidMagic("Invalid MSAV magic in " + msav);
            }
            int version = in.readInt();
            if (version < 1 || version > 13) {
                throw new MsavException.UnsupportedVersion(version, "Unsupported MSAV version " + version);
            }

            // Skip meta region.
            skipRegion(in, "meta");
            if (version >= 12) {
                skipRegion(in, "patches");
            }

            // Read content region to map block IDs -> names.
            Map<Integer, String> blockNames = readContentBlockMap(in);

            if (version == 11) {
                skipRegion(in, "patches");
            }

            // Read map region (floor/overlay runs + wall/block runs).
            return readMapRegion(in, version, blockNames, layer);
        } catch (EOFException e) {
            throw new MsavException.Truncated("Truncated .msav while analyzing resources: " + msav, e);
        } catch (ZipException e) {
            throw new MsavException("Corrupt zlib stream in " + msav, e);
        } finally {
            inflater.end();
        }
    }

    private static void skipRegion(DataInputStream in, String name) throws IOException {
        int length = in.readInt();
        if (length < 0 || length > MAX_REGION_BYTES) {
            throw new MsavException("Invalid MSAV " + name + " region length: " + length);
        }
        in.skipNBytes(length);
    }

    private static Map<Integer, String> readContentBlockMap(DataInputStream in) throws IOException {
        int length = in.readInt();
        if (length < 1 || length > MAX_REGION_BYTES) {
            throw new MsavException("Invalid MSAV content region length: " + length);
        }
        byte[] data = new byte[length];
        in.readFully(data);

        Map<Integer, String> blocks = new HashMap<>();
        try (var contentIn = new DataInputStream(new ByteArrayInputStream(data))) {
            int mapped = contentIn.readUnsignedByte();
            if (mapped > MAX_CONTENT_TYPES) {
                throw new MsavException("Invalid MSAV content type count: " + mapped);
            }
            for (int i = 0; i < mapped; i++) {
                int typeId = contentIn.readUnsignedByte();
                int total = contentIn.readUnsignedShort();
                if (total > MAX_CONTENT_ENTRIES) {
                    throw new MsavException("Invalid MSAV content entry count: " + total);
                }
                for (int id = 0; id < total; id++) {
                    String name = contentIn.readUTF();
                    if (typeId == CONTENT_TYPE_BLOCK) {
                        blocks.put(id, name.toLowerCase(Locale.ROOT));
                    }
                }
            }
        }
        return blocks;
    }

    private static MapResourceStats readMapRegion(DataInputStream in,
                                                  int version,
                                                  Map<Integer, String> blockNames,
                                                  ModResourceLayer layer) throws IOException {
        int length = in.readInt();
        if (length < 12 || length > MAX_REGION_BYTES) {
            throw new MsavException("Invalid MSAV map region length: " + length);
        }
        int width = in.readUnsignedShort();
        int height = in.readUnsignedShort();
        long totalTiles = (long) width * height;
        if (width == 0 || height == 0 || totalTiles > 16_777_216L) {
            throw new MsavException("Invalid MSAV map dimensions: " + width + "x" + height);
        }
        int remainingBytes = length - 4;
        long maxEncodableFloorTiles = (long) (remainingBytes / 5) * 256L;
        if (totalTiles > maxEncodableFloorTiles) {
            throw new MsavException.Truncated("MSAV map region too small for " + width + "x" + height);
        }

        short[] floorIds = new short[(int) totalTiles];
        short[] overlayIds = new short[(int) totalTiles];
        int tileIdx = 0;
        while (tileIdx < totalTiles) {
            if (remainingBytes < 5) {
                throw new MsavException.Truncated("Truncated MSAV floor runs");
            }
            short floorId = in.readShort();
            short overlayId = in.readShort();
            int run = 1 + in.readUnsignedByte();
            remainingBytes -= 5;
            if (tileIdx + run > totalTiles) {
                throw new MsavException("MSAV floor run overflows map tile count");
            }
            for (int k = 0; k < run; k++) {
                floorIds[tileIdx] = floorId;
                overlayIds[tileIdx] = overlayId;
                tileIdx++;
            }
        }

        short[] blockIds = new short[(int) totalTiles];
        if (version >= 4) {
            int wallIdx = 0;
            while (wallIdx < totalTiles) {
                if (remainingBytes < 3) {
                    throw new MsavException.Truncated("Truncated MSAV wall runs");
                }
                short blockId = in.readShort();
                int flags = in.readUnsignedByte();
                remainingBytes -= 3;
                blockIds[wallIdx++] = blockId;

                if ((flags & 4) != 0) {
                    if (remainingBytes < 7) {
                        throw new MsavException.Truncated("Truncated MSAV data tile");
                    }
                    in.skipNBytes(7);
                    remainingBytes -= 7;
                }
                if ((flags & 1) != 0) {
                    if (remainingBytes < 1) {
                        throw new MsavException.Truncated("Truncated MSAV entity flag");
                    }
                    remainingBytes--;
                    if (in.readBoolean()) {
                        int headerSize = version < 10 ? 2 : 4;
                        if (remainingBytes < headerSize) {
                            throw new MsavException.Truncated("Truncated MSAV building chunk length");
                        }
                        int chunk = version < 10 ? in.readUnsignedShort() : in.readInt();
                        remainingBytes -= headerSize;
                        if (chunk < 1 || chunk > remainingBytes) {
                            throw new MsavException("Invalid MSAV building chunk length: " + chunk);
                        }
                        in.skipNBytes(chunk);
                        remainingBytes -= chunk;
                    }
                } else if (version < 10 && (flags & 2) != 0) {
                    if (remainingBytes < 1) {
                        throw new MsavException.Truncated("Truncated MSAV tile data byte");
                    }
                    in.readByte();
                    remainingBytes--;
                } else if ((flags & 4) == 0) {
                    if (remainingBytes < 1) {
                        throw new MsavException.Truncated("Truncated MSAV wall run length");
                    }
                    int run = in.readUnsignedByte();
                    remainingBytes--;
                    if (wallIdx + run > totalTiles) {
                        throw new MsavException("MSAV wall run overflows map tile count");
                    }
                    for (int k = 0; k < run; k++) {
                        blockIds[wallIdx++] = blockId;
                    }
                }
            }
        }

        if (version >= 4 && remainingBytes != 0) {
            throw new MsavException("Unexpected trailing bytes in MSAV map region: " + remainingBytes);
        }
        return aggregate(width, height, floorIds, overlayIds, blockIds, blockNames, layer);
    }

    private static MapResourceStats aggregate(int width,
                                              int height,
                                              short[] floorIds,
                                              short[] overlayIds,
                                              short[] blockIds,
                                              Map<Integer, String> blockNames,
                                              ModResourceLayer layer) {
        long totalTiles = (long) width * height;
        long solidWallTiles = 0L;
        long buildableTiles = 0L;
        long coreTiles = 0L;

        Map<String, Long> floorOres = new LinkedHashMap<>();
        Map<String, Long> wallOres = new LinkedHashMap<>();
        Map<String, Long> mineableFloors = new LinkedHashMap<>();
        Map<String, Long> liquidFloors = new LinkedHashMap<>();
        Map<String, Long> attributeFloors = new LinkedHashMap<>();

        for (int i = 0; i < totalTiles; i++) {
            String floor = blockNames.getOrDefault((int) floorIds[i], "");
            String overlay = blockNames.getOrDefault((int) overlayIds[i], "");
            String block = blockNames.getOrDefault((int) blockIds[i], "air");

            @Nullable ModResourceLayer.BlockAttributes floorMod = layer.findBlockAttributes(floor);
            @Nullable ModResourceLayer.BlockAttributes overlayMod = layer.findBlockAttributes(overlay);
            @Nullable ModResourceLayer.BlockAttributes blockMod = layer.findBlockAttributes(block);

            boolean isCore = isCoreBlock(block);
            boolean isWallOre = isWallOre(block, overlay, blockMod, overlayMod);
            boolean isOob = OUT_OF_BOUNDS_FLOORS.contains(floor);
            boolean isSolidWall = isSolidNaturalWall(block, isCore, isWallOre);

            if (isCore) {
                coreTiles++;
            }
            if (isWallOre) {
                String oreKey = !overlay.isEmpty() && !"air".equals(overlay) && isWallOreName(overlay, overlayMod)
                        ? overlay : block;
                wallOres.merge(oreKey, 1L, Long::sum);
            }

            if (isOob || isSolidWall) {
                solidWallTiles++;
                continue;
            }

            // Inside effective area:
            if (isFloorOre(overlay, overlayMod)) {
                floorOres.merge(overlay, 1L, Long::sum);
            }
            if (isMineableFloor(floor, floorMod)) {
                mineableFloors.merge(floor, 1L, Long::sum);
            }
            if (isLiquidFloor(floor, floorMod)) {
                liquidFloors.merge(floor, 1L, Long::sum);
            }

            // Attribute-bonus floors: vanilla mapping + custom modded attribute keys fallback.
            List<String> vanillaAttrs = VANILLA_FLOOR_ATTRIBUTES.get(floor);
            if (vanillaAttrs != null) {
                for (String attr : vanillaAttrs) {
                    attributeFloors.merge(attr, 1L, Long::sum);
                }
            }
            if (floorMod != null && !floorMod.attributes().isEmpty()) {
                for (String customKey : floorMod.attributes().keySet()) {
                    if (vanillaAttrs == null || !vanillaAttrs.contains(customKey)) {
                        attributeFloors.merge(customKey, 1L, Long::sum);
                    }
                }
            }

            if (!NON_BUILDABLE_FLOORS.contains(floor) && !isWallOre) {
                buildableTiles++;
            }
        }

        long effectiveTiles = Math.max(0L, totalTiles - solidWallTiles);
        return new MapResourceStats(
                width, height, totalTiles, solidWallTiles, effectiveTiles,
                floorOres, wallOres, mineableFloors, liquidFloors, attributeFloors,
                buildableTiles, coreTiles);
    }

    private static boolean isCoreBlock(String block) {
        return CORE_BLOCKS.contains(block) || block.startsWith("core-") || block.endsWith("-core");
    }

    private static boolean isWallOre(String block, String overlay,
                                     @Nullable ModResourceLayer.BlockAttributes blockMod,
                                     @Nullable ModResourceLayer.BlockAttributes overlayMod) {
        return isWallOreName(block, blockMod) || isWallOreName(overlay, overlayMod);
    }

    private static boolean isWallOreName(String name, @Nullable ModResourceLayer.BlockAttributes mod) {
        if (name.isEmpty() || "air".equals(name)) return false;
        if (WALL_ORE_BLOCKS.contains(name) || name.startsWith("wall-ore-") || name.contains("ore-wall")) {
            return true;
        }
        return mod != null && mod.isWallOre();
    }

    private static boolean isSolidNaturalWall(String block, boolean isCore, boolean isWallOre) {
        if (block.isEmpty() || "air".equals(block) || isCore || isWallOre) {
            return false;
        }
        return block.endsWith("-wall") || block.equals("cliff") || block.endsWith("-boulder")
                || block.endsWith("-tree") || block.equals("dune-wall") || block.equals("stone-wall")
                || block.equals("shale-wall") || block.equals("snow-wall") || block.equals("ice-wall");
    }

    private static boolean isFloorOre(String overlay, @Nullable ModResourceLayer.BlockAttributes mod) {
        if (overlay.isEmpty() || "air".equals(overlay)) return false;
        if (overlay.startsWith("ore-") && !overlay.startsWith("wall-ore-")) {
            return true;
        }
        return mod != null && mod.isOre() && !mod.isWallOre();
    }

    private static boolean isMineableFloor(String floor, @Nullable ModResourceLayer.BlockAttributes mod) {
        if (MINEABLE_FLOORS.contains(floor)) return true;
        return mod != null && mod.itemDrop() != null && !mod.itemDrop().isBlank();
    }

    private static boolean isLiquidFloor(String floor, @Nullable ModResourceLayer.BlockAttributes mod) {
        if (LIQUID_FLOORS.contains(floor)) return true;
        return mod != null && mod.liquidDrop() != null && !mod.liquidDrop().isBlank();
    }
}
