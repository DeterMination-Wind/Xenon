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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipException;

/// Lossless metadata editor and writer for Mindustry `.msch` schematic files.
///
/// Updates `name`, `description`, and `labels` inside the zlib-compressed tag
/// map while preserving the original format version, dimensions, all unknown
/// tags, and the exact raw bytes of the block dictionary and tile/config
/// payload.
@NotNullByDefault
public final class SchematicWriter {

    /// Standard Mindustry tag key for schematic name.
    public static final String TAG_NAME = "name";

    /// Standard Mindustry tag key for schematic description.
    public static final String TAG_DESCRIPTION = "description";

    /// Standard Mindustry tag key for schematic labels (JSON string array).
    public static final String TAG_LABELS = "labels";

    /// Maximum tag count representable by the unsigned-byte tagCount field.
    private static final int MAX_TAG_COUNT = 255;
    private static final int MAX_COMPRESSED_BYTES = 16 * 1024 * 1024;
    private static final int MAX_DECOMPRESSED_BYTES = 64 * 1024 * 1024;

    private SchematicWriter() {
    }

    /// Parses Mindustry's `labels` tag (a JSON array of strings) into a clean
    /// immutable list.
    ///
    /// Falls back to comma-separated splitting if the stored value is not a
    /// valid JSON array.
    ///
    /// @param raw raw value of the `labels` tag, possibly `null`
    /// @return immutable list of non-blank labels
    public static @Unmodifiable List<String> parseLabels(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String trimmed = raw.trim();
        try {
            JsonElement parsed = JsonParser.parseString(trimmed);
            if (parsed.isJsonArray()) {
                Set<String> out = new LinkedHashSet<>();
                for (JsonElement element : parsed.getAsJsonArray()) {
                    if (element != null && element.isJsonPrimitive()) {
                        String label = element.getAsString().trim();
                        if (!label.isEmpty()) {
                            out.add(label);
                        }
                    }
                }
                return List.copyOf(out);
            }
        } catch (RuntimeException ignored) {
            // Fall through to delimiter split for non-JSON values.
        }
        return parseUserLabels(trimmed);
    }

    /// Splits a user-entered label string (comma, Chinese comma, or newline
    /// separated) into a deduplicated immutable list.
    ///
    /// @param text user input, possibly `null`
    /// @return immutable list of trimmed non-blank labels
    public static @Unmodifiable List<String> parseUserLabels(@Nullable String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        String[] parts = text.split("[,，\\r\\n]+");
        Set<String> out = new LinkedHashSet<>();
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return List.copyOf(out);
    }

    /// Formats a list of labels as Mindustry's JSON array string (`["a","b"]`).
    ///
    /// @param labels label list
    /// @return compact JSON string array
    public static String formatLabels(List<String> labels) {
        Objects.requireNonNull(labels, "labels");
        JsonArray array = new JsonArray();
        Set<String> seen = new LinkedHashSet<>();
        for (String label : labels) {
            if (label == null) {
                continue;
            }
            String trimmed = label.trim();
            if (!trimmed.isEmpty() && seen.add(trimmed)) {
                array.add(trimmed);
            }
        }
        return array.toString();
    }

    /// Encodes raw `.msch` bytes into a standard Base64 Mindustry share code.
    ///
    /// @param rawMsch complete `.msch` bytes
    /// @return Base64 share code without line breaks
    public static String toShareCode(byte[] rawMsch) {
        Objects.requireNonNull(rawMsch, "rawMsch");
        return Base64.getEncoder().encodeToString(rawMsch);
    }

    /// Updates `name`, `description`, and/or `labels` in raw `.msch` bytes while
    /// keeping the format version, dimensions, all unknown tags, and the entire
    /// block/tile/config payload byte-for-byte identical.
    ///
    /// Any `null` metadata parameter leaves that tag untouched.
    ///
    /// @param rawMsch     original `.msch` file bytes
    /// @param name        new `name` tag value, or `null` to keep unchanged
    /// @param description new `description` tag value, or `null` to keep unchanged
    /// @param labels      new `labels` list, or `null` to keep unchanged
    /// @return rewritten `.msch` bytes
    /// @throws IOException if the input is not a valid `.msch` payload or the
    ///     resulting tag count exceeds 255
    public static byte[] updateMetadata(byte[] rawMsch,
                                        @Nullable String name,
                                        @Nullable String description,
                                        @Nullable List<String> labels) throws IOException {
        Objects.requireNonNull(rawMsch, "rawMsch");
        if (rawMsch.length < SchematicReader.MAGIC.length + 1) {
            throw new IOException("Truncated .msch header (" + rawMsch.length + " bytes)");
        }
        if (rawMsch.length > MAX_COMPRESSED_BYTES) {
            throw new IOException("Schematic payload exceeds maximum allowed size (" + MAX_COMPRESSED_BYTES + " bytes)");
        }
        for (int i = 0; i < SchematicReader.MAGIC.length; i++) {
            if (rawMsch[i] != SchematicReader.MAGIC[i]) {
                throw new IOException("Invalid .msch magic at byte " + i);
            }
        }
        int version = rawMsch[SchematicReader.MAGIC.length] & 0xFF;
        if (version > SchematicReader.CURRENT_VERSION) {
            throw new IOException("Unknown .msch version " + version
                    + " (this build supports up to " + SchematicReader.CURRENT_VERSION + ")");
        }

        short width;
        short height;
        Map<String, String> tags;
        byte[] remainingPayload;

        ByteArrayInputStream compressed = new ByteArrayInputStream(
                rawMsch,
                SchematicReader.MAGIC.length + 1,
                rawMsch.length - SchematicReader.MAGIC.length - 1);
        try (DataInputStream in = new DataInputStream(new InflaterInputStream(compressed))) {
            try {
                width = in.readShort();
                height = in.readShort();
                int tagCount = in.readUnsignedByte();
                tags = new LinkedHashMap<>(Math.max(8, tagCount * 2));
                for (int i = 0; i < tagCount; i++) {
                    String key = in.readUTF();
                    String value = in.readUTF();
                    tags.put(key, value);
                }
                remainingPayload = readBoundedBytes(in, MAX_DECOMPRESSED_BYTES);
            } catch (EOFException e) {
                throw new IOException("Truncated .msch stream", e);
            }
        } catch (ZipException e) {
            throw new IOException("Failed to inflate .msch payload", e);
        }

        if (name != null) {
            tags.put(TAG_NAME, name);
        }
        if (description != null) {
            tags.put(TAG_DESCRIPTION, description);
        }
        if (labels != null) {
            tags.put(TAG_LABELS, formatLabels(labels));
        }

        if (tags.size() > MAX_TAG_COUNT) {
            throw new IOException("Too many .msch tags (" + tags.size() + " > " + MAX_TAG_COUNT + ")");
        }

        ByteArrayOutputStream output = new ByteArrayOutputStream(rawMsch.length + 64);
        output.write(SchematicReader.MAGIC);
        output.write(version);
        try (DataOutputStream out = new DataOutputStream(new DeflaterOutputStream(output))) {
            out.writeShort(width);
            out.writeShort(height);
            out.writeByte(tags.size());
            for (Map.Entry<String, String> entry : tags.entrySet()) {
                try {
                    out.writeUTF(entry.getKey());
                    out.writeUTF(entry.getValue());
                } catch (java.io.UTFDataFormatException e) {
                    throw new IOException("Schematic tag '" + entry.getKey()
                            + "' exceeds .msch 65,535-byte UTF limit", e);
                }
            }
            out.write(remainingPayload);
        }
        return output.toByteArray();
    }

    /// Atomically updates metadata of an on-disk `.msch` file and returns the
    /// refreshed [SchematicSummary].
    ///
    /// @param mschFile    path to an existing `.msch` file
    /// @param name        new `name` tag value, or `null` to keep unchanged
    /// @param description new `description` tag value, or `null` to keep unchanged
    /// @param labels      new `labels` list, or `null` to keep unchanged
    /// @return updated header summary read back from disk
    /// @throws IOException if reading, rewriting, or replacing the file fails
    public static SchematicSummary updateMetadata(Path mschFile,
                                                  @Nullable String name,
                                                  @Nullable String description,
                                                  @Nullable List<String> labels) throws IOException {
        Objects.requireNonNull(mschFile, "mschFile");
        if (Files.size(mschFile) > MAX_COMPRESSED_BYTES) {
            throw new IOException("Schematic file exceeds maximum allowed size (" + MAX_COMPRESSED_BYTES + " bytes)");
        }
        byte[] original = Files.readAllBytes(mschFile);
        byte[] rewritten = updateMetadata(original, name, description, labels);
        writeAtomically(mschFile, rewritten);
        return SchematicReader.readHeader(mschFile);
    }

    /// Rewrites metadata in memory from an on-disk `.msch` file and returns the
    /// updated Base64 share code without modifying the file on disk.
    ///
    /// @param mschFile    path to an existing `.msch` file
    /// @param name        new `name` tag value, or `null` to keep unchanged
    /// @param description new `description` tag value, or `null` to keep unchanged
    /// @param labels      new `labels` list, or `null` to keep unchanged
    /// @return updated Base64 share code
    /// @throws IOException if reading or rewriting fails
    public static String exportUpdatedShareCode(Path mschFile,
                                                @Nullable String name,
                                                @Nullable String description,
                                                @Nullable List<String> labels) throws IOException {
        Objects.requireNonNull(mschFile, "mschFile");
        byte[] original = Files.readAllBytes(mschFile);
        byte[] rewritten = updateMetadata(original, name, description, labels);
        return toShareCode(rewritten);
    }

    /// Writes `bytes` to `target` via a sibling temporary file and atomic move.
    private static void writeAtomically(Path target, byte[] bytes) throws IOException {
        Path normalized = target.toAbsolutePath().normalize();
        @Nullable Path parent = normalized.getParent();
        if (parent == null) {
            throw new IOException("Target path has no parent directory: " + target);
        }
        Files.createDirectories(parent);
        Path tmp = Files.createTempFile(parent, ".schematic-edit-", ".tmp");
        try {
            Files.write(tmp, bytes);
            try {
                Files.move(tmp, normalized, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, normalized, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    /// Returns a human-readable copy of `labels` suitable for joining in UI text fields.
    ///
    /// @param summary schematic summary
    /// @return immutable list of parsed labels
    public static @Unmodifiable List<String> readLabels(SchematicSummary summary) {
        Objects.requireNonNull(summary, "summary");
        return parseLabels(summary.tags().get(TAG_LABELS));
    }

    private static byte[] readBoundedBytes(java.io.InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("Decompressed .msch payload exceeds limit (" + maxBytes + " bytes)");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }
}
