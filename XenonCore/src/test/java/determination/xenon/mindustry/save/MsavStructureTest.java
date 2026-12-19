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

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// A readable metadata header alone never authorizes overwriting a world.
@NotNullByDefault
public final class MsavStructureTest {
    @Test
    public void checksVersionSpecificRegionsAndZlibTrailer(@TempDir Path root) throws IOException {
        Path save = root.resolve("world.msav");
        for (int version = 1; version <= 13; version++) {
            write(save, version, false, false);
            assertTrue(MsavStructure.verify(save), "version " + version);
            byte[] bytes = Files.readAllBytes(save);
            Files.write(save, Arrays.copyOf(bytes, bytes.length - 1));
            assertThrows(IOException.class, () -> MsavStructure.verify(save));
            Files.write(save, bytes);
            Files.write(save, new byte[]{1}, StandardOpenOption.APPEND);
            assertThrows(IOException.class, () -> MsavStructure.verify(save));
        }
        write(save, 14, false, false);
        assertFalse(MsavStructure.verify(save));
    }

    @Test
    public void rejectsMetadataOnlyAndOverlongWalls(@TempDir Path root) throws IOException {
        Path save = root.resolve("world.msav");
        write(save, 13, true, false);
        assertThrows(IOException.class, () -> MsavStructure.verify(save));
        write(save, 13, false, true);
        assertThrows(IOException.class, () -> MsavStructure.verify(save));
    }

    private static void write(Path save, int version, boolean headerOnly, boolean malformed) throws IOException {
        try (var out = new DataOutputStream(new DeflaterOutputStream(Files.newOutputStream(save)))) {
            out.writeInt(SaveFileReader.MAGIC);
            out.writeInt(version);
            region(out, 2);
            if (headerOnly) return;
            if (version >= 12) region(out, version == 12 ? 12 : 8);
            region(out, 1);
            if (version == 11) region(out, 1);
            out.writeInt(13);
            out.writeShort(1);
            out.writeShort(1);
            out.writeInt(0);
            out.writeByte(0);
            out.writeShort(0);
            out.writeByte(0);
            out.writeByte(malformed ? 1 : 0);
            region(out, 10);
            if (version >= 8) region(out, 2);
            if (version >= 7) region(out, 4);
        }
    }

    private static void region(DataOutputStream out, int bytes) throws IOException {
        out.writeInt(bytes);
        out.write(new byte[bytes]);
    }
}
