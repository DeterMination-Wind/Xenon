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

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/// Structural check for complete Mindustry save downloads. The game still
/// interprets block, entity and Mod payloads when loading a verified file.
@NotNullByDefault
public final class MsavStructure {
    private static final long MAX_BYTES = 4L * 1024 * 1024 * 1024;

    private MsavStructure() {}

    /// Return false for unknown versions, which may only be saved separately.
    public static boolean verify(Path source) throws IOException {
        Inflater inflater = new Inflater();
        try (var raw = new BufferedInputStream(Files.newInputStream(source));
             var in = new DataInputStream(new InflaterInputStream(raw, inflater, 64 * 1024))) {
            if (in.readInt() != SaveFileReader.MAGIC) throw new IOException("Invalid MSAV magic");
            int version = in.readInt();
            if (version < 1 || version > 13) return false;
            int length = in.readInt();
            if (length < 2 || length > 16 * 1024 * 1024) throw new IOException("Invalid MSAV metadata size");
            byte[] bytes = new byte[length];
            in.readFully(bytes);
            try (var meta = new DataInputStream(new ByteArrayInputStream(bytes))) {
                int tags = meta.readShort();
                if (tags < 0) throw new IOException("Invalid MSAV tag count");
                for (int i = 0; i < tags; i++) {
                    meta.readUTF();
                    meta.readUTF();
                }
                if (meta.read() != -1) throw new IOException("MSAV metadata length mismatch");
            }

            long budget = MAX_BYTES - length - 12;
            if (version >= 12) budget = region(in, budget, version == 12 ? 12 : 8); // patches
            budget = region(in, budget, 1); // content
            if (version == 11) budget = region(in, budget, 1); // patches follow content in v11
            budget = map(in, budget, version);
            budget = region(in, budget, version >= 7 ? 10 : 1); // entities
            if (version >= 8) budget = region(in, budget, 2); // markers
            if (version >= 7) region(in, budget, 4); // custom chunks
            if (in.read() != -1 || !inflater.finished() || inflater.getRemaining() != 0 || raw.read() != -1) {
                throw new IOException("Invalid MSAV stream terminator");
            }
            return true;
        } finally {
            inflater.end();
        }
    }

    private static long region(DataInputStream in, long budget, int min) throws IOException {
        int length = in.readInt();
        if (length < min || length > budget - 4) throw new IOException("Invalid MSAV region length");
        in.skipNBytes(length);
        return budget - length - 4;
    }

    /// Floor runs and wall runs independently cover the entire map. Versions 1–3
    /// require a game content registry to distinguish walls from building chunks.
    private static long map(DataInputStream in, long budget, int version) throws IOException {
        int length = in.readInt();
        if (length < 12 || length > budget - 4) throw new IOException("Invalid MSAV map length");
        budget -= length + 4L;
        long tiles = (long) in.readUnsignedShort() * in.readUnsignedShort();
        if (tiles == 0 || tiles > Integer.MAX_VALUE) throw new IOException("Invalid map dimensions");
        length -= 4;
        long remaining = tiles;
        while (remaining > 0 && length >= 5) {
            in.readInt(); // floor and overlay
            remaining -= 1 + in.readUnsignedByte();
            length -= 5;
        }
        if (remaining != 0 || length < 3) throw new IOException("Invalid MSAV floor runs");
        if (version <= 3) {
            in.skipNBytes(length);
            return budget;
        }
        while (tiles > 0 && length >= 3) {
            in.readShort(); // block
            int flags = in.readUnsignedByte();
            length -= 3;
            tiles--;
            if ((flags & 4) != 0) {
                if (length < 7) throw new IOException("Truncated MSAV data tile");
                in.skipNBytes(7);
                length -= 7;
            }
            if ((flags & 1) != 0) {
                if (length < 1) throw new IOException("Truncated MSAV entity flag");
                length--;
                if (in.readBoolean()) {
                    int hdr = version < 10 ? 2 : 4;
                    if (length < hdr) throw new IOException("Truncated MSAV building chunk header");
                    int chunk = version < 10 ? in.readUnsignedShort() : in.readInt();
                    length -= hdr;
                    if (chunk < 1 || chunk > length) throw new IOException("Invalid MSAV building chunk");
                    in.skipNBytes(chunk);
                    length -= chunk;
                }
            } else if (version < 10 && (flags & 2) != 0) {
                if (length < 1) throw new IOException("Truncated MSAV tile data byte");
                in.readByte();
                length--;
            } else if ((flags & 4) == 0) {
                if (length < 1) throw new IOException("Truncated MSAV wall run length");
                int run = in.readUnsignedByte();
                length--;
                if (run > tiles) throw new IOException("MSAV wall run exceeds remaining tiles");
                tiles -= run;
            }
        }
        if (tiles != 0 || length != 0) throw new IOException("Invalid MSAV wall runs");
        return budget;
    }
}
