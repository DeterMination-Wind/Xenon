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

import determination.xenon.util.logging.Logger;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

/**
 * Header-only parser for Mindustry {@code .msch} schematic files.
 *
 * <p>Mirrors the prefix of {@code mindustry.game.Schematics#read(InputStream)}
 * but stops as soon as the tag StringMap has been consumed; the per-tile
 * payload (block dictionary + tile records) is intentionally skipped so a
 * directory full of schematics can be listed without paying the full inflate
 * + decode cost.</p>
 *
 * <p>On-disk layout of a {@code .msch} file:</p>
 * <pre>
 *   byte[4] magic   = 'm','s','c','h'         (== big-endian int 0x6D736368)
 *   byte    version                            (currently 1)
 *   --- zlib (DEFLATE wrapped) stream begins here ---
 *     short  width
 *     short  height
 *     ubyte  tagCount
 *     repeated tagCount times:
 *       UTF   key      (DataInput.writeUTF: u16 length + modified UTF-8)
 *       UTF   value
 *     ubyte  blockDictionaryLength       (NOT read here)
 *     ...    blockNames + tile records   (NOT read here)
 * </pre>
 *
 * <p>This class never instantiates Mindustry blocks or constructs a
 * {@link Tile}-equivalent list — it has zero dependency on the Mindustry
 * runtime, only on the JDK ({@link InflaterInputStream},
 * {@link DataInputStream}).</p>
 */
public final class SchematicReader {

    /** The 4 bytes that every {@code .msch} file starts with: {@code 'm','s','c','h'}. */
    public static final byte[] MAGIC = {'m', 's', 'c', 'h'};

    /** Big-endian {@code int} form of {@link #MAGIC}, i.e. {@code 0x6D736368}. */
    public static final int MAGIC_INT = 0x6D736368;

    /** Latest schematic format version this reader is willing to parse. */
    public static final int CURRENT_VERSION = 1;

    private static final int BUFFER_SIZE = 8 * 1024;

    /// Deepest nested config array this reader descends into.
    ///
    /// Config type 22 is a nested object array, so a hostile file can chain
    /// arrays to drive the recursive skip arbitrarily deep and overflow the
    /// stack. Real schematics nest one or two levels, so a small bound aborts
    /// the preview instead of the process.
    private static final int MAX_CONFIG_DEPTH = 16;

    private SchematicReader() {
        // utility class
    }

    /**
     * Parse only the magic, version and tag StringMap of {@code msch}.
     *
     * <p>The tile-block region is not consumed — the underlying stream is
     * closed as soon as the tag map has been read, so this method is cheap
     * even on large schematics.</p>
     *
     * @param msch path to a Mindustry schematic file
     * @return non-null summary built from the parsed header
     * @throws IOException if the file is missing/unreadable, the magic is
     *                     wrong, the version is from a newer game build, the
     *                     stream is truncated, or the zlib payload is invalid
     */
    public static SchematicSummary readHeader(Path msch) throws IOException {
        Objects.requireNonNull(msch, "msch");

        try (InputStream raw = Files.newInputStream(msch);
             InputStream buffered = new BufferedInputStream(raw, BUFFER_SIZE)) {

            // Magic + version are stored OUTSIDE the zlib stream, mirroring
            // mindustry.game.Schematics.read(InputStream).
            for (int i = 0; i < MAGIC.length; i++) {
                int b = buffered.read();
                if (b < 0) {
                    throw new IOException("Truncated .msch header (magic byte " + i + ") for " + msch);
                }
                if ((byte) b != MAGIC[i]) {
                    throw new IOException(String.format(
                            "Invalid .msch magic for %s: expected 0x%08X (\"msch\") but byte %d was 0x%02X",
                            msch, MAGIC_INT, i, b & 0xFF));
                }
            }

            int version = buffered.read();
            if (version < 0) {
                throw new IOException("Truncated .msch header (version byte) for " + msch);
            }
            if (version > CURRENT_VERSION) {
                throw new IOException("Unknown .msch version " + version + " for " + msch
                        + " (this build supports up to " + CURRENT_VERSION + ")");
            }

            try (DataInputStream stream = new DataInputStream(new InflaterInputStream(buffered))) {
                short width;
                short height;
                int tagCount;
                try {
                    width = stream.readShort();
                    height = stream.readShort();
                    tagCount = stream.readUnsignedByte();
                } catch (EOFException e) {
                    throw new IOException("Truncated .msch (size/tag-count) for " + msch, e);
                }
                if (width <= 0 || height <= 0) {
                    throw new IOException("Invalid .msch dimensions " + width + "x" + height + " for " + msch);
                }

                Map<String, String> tags = new LinkedHashMap<>(Math.max(8, tagCount * 2));
                for (int i = 0; i < tagCount; i++) {
                    String key;
                    String value;
                    try {
                        key = stream.readUTF();
                        value = stream.readUTF();
                    } catch (EOFException e) {
                        throw new IOException("Truncated .msch (tag entry " + i + " of " + tagCount
                                + ") for " + msch, e);
                    }
                    tags.put(key, value);
                }

                String name = tags.getOrDefault("name", "");
                String description = tags.getOrDefault("description", "");

                Logger.LOG.debug("Parsed .msch " + msch.getFileName()
                        + " version=" + version
                        + " size=" + width + "x" + height
                        + " tags=" + tags.size());

                return new SchematicSummary(msch, name, description, width, height, tags);
            }
        } catch (ZipException e) {
            throw new IOException("Failed to inflate .msch payload (not a valid zlib stream?): " + msch, e);
        }
    }

    /// Parses the full tile list of `msch`, for previews.
    ///
    /// Layout after the tag map (see [SchematicSummary] for the prefix):
    /// <pre>
    ///   ubyte  blockCount
    ///   repeated blockCount times:
    ///     UTF  blockName
    ///   int    tileCount
    ///   repeated tileCount times:
    ///     byte   blockIndex (into the dictionary above)
    ///     int    packed position (Point2.pack(x, y))
    ///     ...    config object (version 1+) or int (version 0) — skipped
    ///     byte   rotation
    /// </pre>
    ///
    /// Only the dictionary and positions are kept; configs are skipped with a
    /// type-aware skip so a schematic full of configured blocks still parses.
    ///
    /// @param msch path to a Mindustry schematic file
    /// @return parsed blueprint
    /// @throws IOException when the file is unreadable, the magic/version is
    ///     wrong, a config uses an unknown type, or the payload is truncated
    public static SchematicBlueprint readBlueprint(Path msch) throws IOException {
        Objects.requireNonNull(msch, "msch");
        try (InputStream raw = Files.newInputStream(msch);
             InputStream buffered = new BufferedInputStream(raw, BUFFER_SIZE)) {
            for (int i = 0; i < MAGIC.length; i++) {
                int b = buffered.read();
                if (b < 0 || (byte) b != MAGIC[i]) {
                    throw new IOException("Invalid .msch magic for " + msch);
                }
            }
            int version = buffered.read();
            if (version < 0) {
                throw new IOException("Truncated .msch header (version byte) for " + msch);
            }
            if (version > CURRENT_VERSION) {
                throw new IOException("Unknown .msch version " + version + " for " + msch);
            }

            try (DataInputStream stream = new DataInputStream(new InflaterInputStream(buffered))) {
                int width = stream.readShort();
                int height = stream.readShort();
                if (width <= 0 || height <= 0) {
                    throw new IOException("Invalid .msch dimensions " + width + "x" + height + " for " + msch);
                }
                int tagCount = stream.readUnsignedByte();
                Map<String, String> tags = new LinkedHashMap<>(Math.max(8, tagCount * 2));
                for (int i = 0; i < tagCount; i++) {
                    tags.put(stream.readUTF(), stream.readUTF());
                }

                int blockCount = stream.readUnsignedByte();
                String[] names = new String[blockCount];
                for (int i = 0; i < blockCount; i++) {
                    names[i] = stream.readUTF();
                }

                int tileCount = stream.readInt();
                if (tileCount < 0 || tileCount > 128 * 128) {
                    throw new IOException("Invalid .msch tile count " + tileCount + " for " + msch);
                }
                java.util.List<SchematicBlueprint.Tile> tiles = new java.util.ArrayList<>(tileCount);
                for (int i = 0; i < tileCount; i++) {
                    int blockIndex = stream.readUnsignedByte();
                    if (blockIndex >= blockCount) {
                        throw new IOException("Invalid .msch block index " + blockIndex + " >= " + blockCount + " for " + msch);
                    }
                    int position = stream.readInt();
                    if (version == 0) {
                        stream.readInt();
                    } else {
                        skipConfig(stream, 0);
                    }
                    stream.readByte();
                    int x = position & 0xFFFF;
                    int y = (position >>> 16) & 0xFFFF;
                    tiles.add(new SchematicBlueprint.Tile(x, y, blockIndex));
                }
                return new SchematicBlueprint(width, height, names, tiles, tags);
            }
        } catch (ZipException e) {
            throw new IOException("Failed to inflate .msch payload: " + msch, e);
        } catch (java.io.EOFException e) {
            throw new IOException("Truncated .msch tile payload for " + msch, e);
        }
    }

    /// Skips one config object written by `TypeIO.writeObject`.
    ///
    /// The type table is fixed by the game's `TypeIO`; an unknown type means the
    /// schematic came from a newer build than this reader understands, so the
    /// preview is abandoned instead of desynchronising the stream.
    ///
    /// @param in compressed schematic stream positioned on a config object
    /// @param depth current nesting depth, `0` for a tile-level config
    /// @throws IOException when the object uses an unknown type, nests deeper
    ///     than [#MAX_CONFIG_DEPTH], or the stream ends
    private static void skipConfig(DataInputStream in, int depth) throws IOException {
        if (depth > MAX_CONFIG_DEPTH) {
            throw new IOException("Nested .msch config deeper than " + MAX_CONFIG_DEPTH);
        }
        int type = in.readUnsignedByte();
        switch (type) {
            case 0 -> { }
            case 1, 3, 12, 17 -> skipFully(in, 4);
            case 2, 7, 11, 19 -> skipFully(in, 8);
            case 4 -> {
                if (in.readUnsignedByte() != 0) {
                    int length = in.readUnsignedShort();
                    skipFully(in, length);
                }
            }
            case 5, 9, 13 -> skipFully(in, 3);
            case 6 -> skipFully(in, 4L * in.readUnsignedShort());
            case 8 -> skipFully(in, 4L * in.readUnsignedByte());
            case 10, 15, 20 -> skipFully(in, 1);
            case 14, 16 -> {
                int len = in.readInt();
                if (len < 0 || len > 4 * 1024 * 1024) {
                    throw new IOException("Invalid .msch config payload length " + len);
                }
                skipFully(in, len);
            }
            case 18 -> skipFully(in, 8L * in.readUnsignedShort());
            case 21 -> skipFully(in, 4L * in.readUnsignedShort());
            case 22 -> {
                int length = in.readInt();
                if (length < 0 || length > 4096) {
                    throw new IOException("Invalid .msch config array length " + length);
                }
                for (int i = 0; i < length; i++) {
                    skipConfig(in, depth + 1);
                }
            }
            case 23 -> skipFully(in, 2);
            default -> throw new IOException("Unknown .msch config type " + type);
        }
    }

    /// Skips exactly `bytes` bytes, rejecting negative sizes.
    ///
    /// @param in    stream to drain
    /// @param bytes byte count
    /// @throws IOException when the stream ends early or the size is negative
    private static void skipFully(DataInputStream in, long bytes) throws IOException {
        if (bytes < 0) {
            throw new IOException("Invalid .msch config size " + bytes);
        }
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    throw new java.io.EOFException("Truncated .msch config");
                }
                skipped = 1;
            }
            remaining -= skipped;
        }
    }
}
