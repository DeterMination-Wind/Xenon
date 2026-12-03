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
package determination.xenon.mindustry.schematic;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests lossless `.msch` metadata editing, atomic write-back, and share-code export.
@NotNullByDefault
public final class SchematicWriterTest {

    /// Updating name, description, and labels rewrites the tag map while keeping
    /// dimensions, unknown tags, and the raw block/tile/config payload identical.
    @Test
    public void updatesMetadataLosslesslyOnDisk(@TempDir Path tempDir) throws IOException {
        Map<String, String> initialTags = new LinkedHashMap<>();
        initialTags.put("name", "Old Factory");
        initialTags.put("description", "Initial description");
        initialTags.put("labels", "[\"old\",\"temp\"]");
        initialTags.put("contentMap", "{\"0\":\"conveyor\"}");
        initialTags.put("steamid", "123456789");

        byte[] originalBytes = buildSampleSchematic(12, 9, initialTags);
        byte[] originalTail = extractTailAfterTags(originalBytes);

        Path msch = tempDir.resolve("factory.msch");
        Files.write(msch, originalBytes);

        SchematicSummary updated = SchematicWriter.updateMetadata(
                msch,
                "Silicon Crucible v2",
                "Produces 240/s silicon",
                List.of("silicon", "power", "silicon"));

        assertEquals("Silicon Crucible v2", updated.name());
        assertEquals("Produces 240/s silicon", updated.description());
        assertEquals(List.of("silicon", "power"), SchematicWriter.parseLabels(updated.tags().get("labels")));
        assertEquals("{\"0\":\"conveyor\"}", updated.tags().get("contentMap"));
        assertEquals("123456789", updated.tags().get("steamid"));

        // Re-read full blueprint via SchematicReader to confirm blocks/tiles/dimensions.
        SchematicBlueprint blueprint = SchematicReader.readBlueprint(msch);
        assertEquals(12, blueprint.width());
        assertEquals(9, blueprint.height());
        assertArrayEquals(new String[]{"conveyor", "sorter", "message"}, blueprint.blockNames());
        assertEquals(3, blueprint.tiles().size());
        assertEquals("conveyor", blueprint.blockName(blueprint.tiles().get(0)));
        assertEquals("sorter", blueprint.blockName(blueprint.tiles().get(1)));
        assertEquals("message", blueprint.blockName(blueprint.tiles().get(2)));
        assertEquals(5, blueprint.tiles().get(2).x());
        assertEquals(4, blueprint.tiles().get(2).y());

        // Verify byte-for-byte identity of everything after the tag section.
        byte[] rewrittenBytes = Files.readAllBytes(msch);
        assertArrayEquals(originalTail, extractTailAfterTags(rewrittenBytes));
    }

    /// Share code generated after metadata editing imports cleanly back into a manager.
    @Test
    public void generatesUpdatedShareCodeRoundTrip(@TempDir Path tempDir) throws IOException {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("name", "Starter");
        tags.put("customKey", "keep-me");

        Path dir = tempDir.resolve("schematics");
        Files.createDirectories(dir);
        Path msch = dir.resolve("starter.msch");
        Files.write(msch, buildSampleSchematic(6, 6, tags));

        SchematicManager manager = new SchematicManager(dir);
        String shareCode = manager.updateMetadataAndExportBase64(
                msch, "Renamed Starter", "Updated notes", List.of("starter", "defense"));

        Path reimported = manager.importBase64(shareCode);
        SchematicSummary summary = SchematicReader.readHeader(reimported);
        assertEquals("Renamed Starter", summary.name());
        assertEquals("Updated notes", summary.description());
        assertEquals(List.of("starter", "defense"), SchematicWriter.parseLabels(summary.tags().get("labels")));
        assertEquals("keep-me", summary.tags().get("customKey"));
    }

    /// Parses both JSON-array labels and comma-separated user input cleanly.
    @Test
    public void parsesAndFormatsLabels() {
        assertEquals(List.of("power", "defense"), SchematicWriter.parseLabels("[\"power\",\"defense\"]"));
        assertEquals(List.of(), SchematicWriter.parseLabels("[]"));
        assertEquals(List.of(), SchematicWriter.parseLabels(null));
        assertEquals(List.of("alpha", "beta", "gamma"),
                SchematicWriter.parseUserLabels(" alpha , beta，gamma \n alpha "));
        assertEquals("[\"a\",\"b\"]", SchematicWriter.formatLabels(List.of("a", " ", "b", "a")));
        assertEquals("[]", SchematicWriter.formatLabels(List.of()));
    }

    /// Rejects malformed magic bytes without corrupting output.
    @Test
    public void rejectsInvalidMagic() {
        byte[] garbage = new byte[]{'b', 'a', 'd', '!', 1, 0, 0};
        IOException ex = assertThrows(IOException.class,
                () -> SchematicWriter.updateMetadata(garbage, "x", "y", List.of()));
        assertTrue(ex.getMessage().contains("magic"));
    }

    private static byte[] buildSampleSchematic(int width, int height, Map<String, String> tags) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        raw.write(SchematicReader.MAGIC);
        raw.write(SchematicReader.CURRENT_VERSION);
        try (DataOutputStream stream = new DataOutputStream(new DeflaterOutputStream(raw))) {
            stream.writeShort(width);
            stream.writeShort(height);
            stream.writeByte(tags.size());
            for (Map.Entry<String, String> entry : tags.entrySet()) {
                stream.writeUTF(entry.getKey());
                stream.writeUTF(entry.getValue());
            }
            // Block dictionary
            stream.writeByte(3);
            stream.writeUTF("conveyor");
            stream.writeUTF("sorter");
            stream.writeUTF("message");
            // Tile records (with null, int, and string configs + non-zero rotations)
            stream.writeInt(3);
            // Tile 0: conveyor at (0,0), null config, rot=1
            stream.writeByte(0);
            stream.writeInt(0);
            stream.writeByte(0);
            stream.writeByte(1);
            // Tile 1: sorter at (2,3), int config=42, rot=2
            stream.writeByte(1);
            stream.writeInt((2 & 0xFFFF) | ((3 & 0xFFFF) << 16));
            stream.writeByte(1);
            stream.writeInt(42);
            stream.writeByte(2);
            // Tile 2: message at (5,4), string config="hello", rot=3
            stream.writeByte(2);
            stream.writeInt((5 & 0xFFFF) | ((4 & 0xFFFF) << 16));
            stream.writeByte(4);
            stream.writeByte(1);
            stream.writeUTF("hello");
            stream.writeByte(3);
        }
        return raw.toByteArray();
    }

    private static byte[] extractTailAfterTags(byte[] rawMsch) throws IOException {
        ByteArrayInputStream compressed = new ByteArrayInputStream(
                rawMsch, SchematicReader.MAGIC.length + 1, rawMsch.length - SchematicReader.MAGIC.length - 1);
        try (DataInputStream in = new DataInputStream(new InflaterInputStream(compressed))) {
            in.readShort();
            in.readShort();
            int tagCount = in.readUnsignedByte();
            for (int i = 0; i < tagCount; i++) {
                in.readUTF();
                in.readUTF();
            }
            return in.readAllBytes();
        }
    }
}
