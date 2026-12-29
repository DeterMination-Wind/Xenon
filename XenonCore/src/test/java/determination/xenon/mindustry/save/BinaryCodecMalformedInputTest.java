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
package determination.xenon.mindustry.save;

import determination.xenon.mindustry.map.MapResourceAnalyzer;
import determination.xenon.mindustry.schematic.SchematicReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.assertThrows;

/// Malformed-input boundary tests for `.msav` and `.msch` binary codecs.
class BinaryCodecMalformedInputTest {

    @Test
    void msavRejectsTruncatedHeaderAndNegativeDimensions(@TempDir Path tempDir) throws IOException {
        Path empty = tempDir.resolve("empty.msav");
        Files.write(empty, new byte[0]);
        assertThrows(MsavException.class, () -> SaveFileReader.readHeader(empty));
        assertThrows(IOException.class, () -> MsavStructure.verify(empty));
        assertThrows(MsavException.class, () -> MapResourceAnalyzer.analyze(empty));

        Path randomBytes = tempDir.resolve("corrupt.msav");
        Files.write(randomBytes, new byte[]{0x12, 0x34, 0x56, 0x78, (byte) 0xFF});
        assertThrows(MsavException.class, () -> SaveFileReader.readHeader(randomBytes));
        assertThrows(IOException.class, () -> MapResourceAnalyzer.analyze(randomBytes));

        // Valid zlib with overflowing floor run
        Path overflow = tempDir.resolve("overflow.msav");
        try (var out = new DataOutputStream(new DeflaterOutputStream(Files.newOutputStream(overflow)))) {
            out.writeInt(SaveFileReader.MAGIC);
            out.writeInt(7);
            out.writeInt(2);
            out.writeShort(0); // 0 meta tags
            out.writeInt(1);
            out.writeByte(0); // 0 content types
            out.writeInt(12); // map region
            out.writeShort(1);
            out.writeShort(1);
            out.writeShort(0);
            out.writeShort(0);
            out.writeByte(250); // run of 251 > 1 tile!
        }
        assertThrows(MsavException.class, () -> MapResourceAnalyzer.analyze(overflow));
        assertThrows(IOException.class, () -> MsavStructure.verify(overflow));
    }

    @Test
    void mschRejectsInvalidDimensionsOutOfBoundsBlockIndexAndTruncatedConfig(@TempDir Path tempDir) throws IOException {
        // Negative width/height
        Path negDim = tempDir.resolve("neg.msch");
        writeRawMsch(negDim, 1, dos -> {
            dos.writeShort(-5);
            dos.writeShort(10);
            dos.writeByte(0);
        });
        assertThrows(IOException.class, () -> SchematicReader.readHeader(negDim));
        assertThrows(IOException.class, () -> SchematicReader.readBlueprint(negDim));

        // Huge width > 1024
        Path hugeDim = tempDir.resolve("huge.msch");
        writeRawMsch(hugeDim, 1, dos -> {
            dos.writeShort(-5);
            dos.writeShort(-5);
            dos.writeByte(0);
        });
        assertThrows(IOException.class, () -> SchematicReader.readHeader(hugeDim));

        // Out-of-bounds block index
        Path badIndex = tempDir.resolve("bad-index.msch");
        writeRawMsch(badIndex, 1, dos -> {
            dos.writeShort(4);
            dos.writeShort(4);
            dos.writeByte(0); // tags
            dos.writeByte(1); // blockCount = 1
            dos.writeUTF("router");
            dos.writeInt(1);  // tileCount = 1
            dos.writeByte(5); // blockIndex = 5 >= 1!
            dos.writeInt(0);
            dos.writeByte(0);
            dos.writeByte(0);
        });
        assertThrows(IOException.class, () -> SchematicReader.readBlueprint(badIndex));

        // Truncated config payload
        Path truncConfig = tempDir.resolve("trunc-config.msch");
        writeRawMsch(truncConfig, 1, dos -> {
            dos.writeShort(4);
            dos.writeShort(4);
            dos.writeByte(0);
            dos.writeByte(1);
            dos.writeUTF("message");
            dos.writeInt(1);
            dos.writeByte(0);
            dos.writeInt(0);
            dos.writeByte(14); // byte array config
            dos.writeInt(9999); // claims 9999 bytes, EOF immediately
        });
        assertThrows(IOException.class, () -> SchematicReader.readBlueprint(truncConfig));
    }

    @FunctionalInterface
    private interface PayloadWriter {
        void write(DataOutputStream dos) throws IOException;
    }

    private static void writeRawMsch(Path target, int version, PayloadWriter writer) throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(new DeflaterOutputStream(payload))) {
            writer.write(dos);
        }
        try (var out = Files.newOutputStream(target)) {
            out.write(SchematicReader.MAGIC);
            out.write(version);
            out.write(payload.toByteArray());
        }
    }
}
