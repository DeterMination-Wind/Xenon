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
package determination.xenon.mindustry.uuid;

import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.zip.InflaterInputStream;

import determination.xenon.mindustry.save.DataTransaction;

/**
 * Read-modify-write helper for Mindustry's {@code settings.bin}.
 *
 * <p>Mindustry persists per-player state (nickname, UID, every config
 * toggle) inside this single binary file under {@code <dataDir>/}. The
 * companion {@code uidManager} mod that
 * {@link MindustryPlayerLaunchHook}'s JVM-property approach relies on
 * doesn't ship in vanilla, so the two {@code -D} args are simply ignored
 * — which is exactly the symptom users hit (主菜单"名称："是空的). The
 * only mechanism that works on every variant is to write the values
 * directly into {@code settings.bin} before the game starts.</p>
 *
 * <h2>Binary format (Arc {@code Settings.saveValues})</h2>
 * <pre>
 *   int                              # entry count
 *   for each entry:
 *     writeUTF(key)                  # 2-byte length + UTF-8 bytes
 *     byte type
 *     value:
 *       0 boolean → 1 byte
 *       1 int     → 4 bytes
 *       2 long    → 8 bytes
 *       3 float   → 4 bytes
 *       4 String  → writeUTF
 *       5 byte[]  → int length + bytes
 * </pre>
 */
public final class MindustrySettingsBin {

    /** Filename Mindustry reads on startup. */
    public static final String FILE_NAME = "settings.bin";
    /** Filename Mindustry falls back to if the primary is corrupt. */
    public static final String BACKUP_NAME = "settings_backup.bin";
    /** Folder holding Mindustry's periodic timestamped settings snapshots. */
    public static final String BACKUP_FOLDER_NAME = "settings_backups";

    /** Whether {@code settings.bin} exists on disk. */
    public enum ReadStatus {
        /** No {@code settings.bin} in the data directory yet. */
        MISSING,
        /** The file exists and every entry was parsed. */
        OK
    }

    /**
     * Outcome of one {@link #read(Path)} call.
     *
     * @param status whether the file was missing or parsed successfully
     * @param values every entry in file order; empty when {@code status} is {@link ReadStatus#MISSING}
     */
    public record ReadResult(ReadStatus status, LinkedHashMap<String, Object> values) {
    }

    private static final byte TYPE_BOOL = 0;
    private static final byte TYPE_INT = 1;
    private static final byte TYPE_LONG = 2;
    private static final byte TYPE_FLOAT = 3;
    private static final byte TYPE_STRING = 4;
    private static final byte TYPE_BYTES = 5;

    /// How many times one write/rename cycle is retried before the caller sees
    /// the failure. Windows antivirus scanners and the game itself hold short
    /// read handles on `settings.bin`, which makes a single rename fail with
    /// "access denied" for a few milliseconds.
    private static final int WRITE_ATTEMPTS = 3;

    /// Backoff before retry number {@code n} is {@code n * RETRY_DELAY_MILLIS}.
    private static final long RETRY_DELAY_MILLIS = 10L;

    private MindustrySettingsBin() {}

    /**
     * Set {@code name} and {@code uuid} in {@code <dataDir>/settings.bin},
     * preserving every other entry. Creates a brand-new two-entry file
     * if {@code settings.bin} doesn't exist yet (first launch).
     *
     * <p>Best-effort: any IO / parse failure is logged and swallowed — a
     * stale name in-game is preferable to refusing to launch.</p>
     */
    public static void setPlayerProfile(Path dataDir, String uid, String nickname) {
        if (dataDir == null) return;
        if ((uid == null || uid.isBlank()) && (nickname == null || nickname.isBlank())) return;
        LinkedHashMap<String, Object> values = new LinkedHashMap<>();
        if (uid != null && !uid.isBlank()) values.put("uuid", uid);
        if (nickname != null && !nickname.isBlank()) values.put("name", nickname);
        // Forced player nickname flag — set by Mindustry when the user
        // edits their name in-game, but harmless to preserve / true.
        values.putIfAbsent("name-forced", Boolean.TRUE);
        putValues(dataDir, values);
    }

    /**
     * Merge launcher-provided values into {@code <dataDir>/settings.bin}.
     *
     * <p>Existing entries are preserved unless their keys are present in
     * {@code values}. The backup file is updated after the primary write so
     * Mindustry's own recovery path observes the same values.</p>
     */
    public static void putValues(Path dataDir, Map<String, Object> values) {
        if (dataDir == null || values == null || values.isEmpty()) return;
        try {
            putValuesOrThrow(dataDir, values);
        } catch (IOException ex) {
            Logger.LOG.warning("Failed to write Mindustry settings.bin in " + dataDir
                    + ": " + ex.getMessage());
        }
    }

    /**
     * Merge launcher-provided values into {@code <dataDir>/settings.bin}.
     *
     * <p>Unlike {@link #putValues(Path, Map)}, this method reports IO
     * failures to the caller. Use it for launch-time state that must be
     * persisted before the game starts.</p>
     *
     * Damaged and suspiciously small files require a separate, explicit recovery.
     */
    public static synchronized void putValuesOrThrow(Path dataDir, Map<String, Object> values) throws IOException {
        if (dataDir == null || values == null || values.isEmpty()) return;
        Files.createDirectories(dataDir);
        LinkedHashMap<String, Object> entries = readForUpdate(dataDir);
        entries.putAll(values);
        writePair(dataDir, entries);
        Logger.LOG.info("Mindustry settings.bin updated with " + values.size() + " launcher value(s)");
    }

    private static boolean hasArcBackups(Path directory) throws IOException {
        Path folder = directory.resolve(BACKUP_FOLDER_NAME);
        if (Files.notExists(folder)) return false;
        try (var stream = Files.list(folder)) {
            return stream.anyMatch(Files::isRegularFile);
        }
    }

    /**
     * Reads only a validated primary. Never implicitly promote a recovery file.
     */
    public static LinkedHashMap<String, Object> readForUpdate(Path dataDir) throws IOException {
        DataTransaction.check(dataDir);
        Path file = dataDir.resolve(FILE_NAME);
        Path backup = dataDir.resolve(BACKUP_NAME);
        if (Files.notExists(file) && Files.notExists(backup)
                && !hasArcBackups(dataDir)
                && MindustrySettingsBackups.list(dataDir).isEmpty()) {
            return new LinkedHashMap<>();
        }
        return SettingsRecovery.checked(dataDir);
    }

    /**
     * Replaces every entry in {@code settings.bin}, then mirrors the result
     * into {@code settings_backup.bin}.
     *
     * <p>Unlike {@link #putValuesOrThrow(Path, Map)}, entries absent from
     * {@code values} are removed. Use this for restores that must reproduce a
     * previously captured file exactly.</p>
     *
     * @param dataDir Mindustry data directory that owns {@code settings.bin}
     * @param values complete entry set to persist
     * @throws IOException when the directory is not writable or a value uses an unsupported type
     */
    public static synchronized void replaceWith(Path dataDir, Map<String, Object> values) throws IOException {
        if (dataDir == null || values == null) return;
        Files.createDirectories(dataDir);
        writePair(dataDir, values);
    }

    /// Writes one entry set to an arbitrary file, without touching a data directory.
    ///
    /// Used to materialise a sanitized `settings.bin` for `.xenon` export: the
    /// archive must carry a valid settings file, but the live one must not be
    /// modified and no backup chain may be created next to it.
    ///
    /// @param file   destination file, overwritten atomically where supported
    /// @param values complete entry set to persist
    /// @throws IOException when the parent folder is not writable or a value
    ///     uses an unsupported type
    public static void writeFile(Path file, Map<String, Object> values) throws IOException {
        if (file == null || values == null) return;
        @Nullable Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        writeAtomically(file, values);
    }

    /**
     * Read every entry from {@code <dataDir>/settings.bin}. Plain Arc
     * settings and Arc's optional zlib-compressed settings are both
     * supported.
     *
     * <p>Read-only callers (mod scanning, health checks) keep working on a
     * corrupt file: the backup chain is consulted first, and only when
     * nothing parses does the result fall back to an empty map.</p>
     */
    public static LinkedHashMap<String, Object> readValues(Path dataDir) {
        if (dataDir == null) return new LinkedHashMap<>();
        try {
            return readFileOrThrow(dataDir.resolve(FILE_NAME));
        } catch (IOException ex) {
            // Read-only callers keep working on an unrecoverable file;
            // writers must use putValuesOrThrow so they can refuse to clobber it.
            var fallback = tryReadBackups(dataDir);
            if (fallback != null) return fallback;
            Logger.LOG.warning("Failed to parse settings.bin (" + ex.getMessage()
                    + ") — treating it as empty for read-only callers");
            return new LinkedHashMap<>();
        }
    }

    /**
     * Reads {@code settings.bin} while distinguishing a missing file from a
     * parse failure.
     *
     * <p>A file that exists but cannot be parsed throws instead of returning
     * an empty map, so callers never overwrite user settings with the result
     * of an incomplete parse.</p>
     *
     * @param dataDir Mindustry data directory that owns {@code settings.bin}
     * @return the read status plus every entry in file order
     * @throws IOException when the file exists but its contents cannot be parsed
     */
    public static ReadResult read(Path dataDir) throws IOException {
        if (dataDir == null) {
            return new ReadResult(ReadStatus.MISSING, new LinkedHashMap<>());
        }
        Path file = dataDir.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            return new ReadResult(ReadStatus.MISSING, new LinkedHashMap<>());
        }
        return new ReadResult(ReadStatus.OK, readFileOrThrow(file));
    }

    /**
     * Read a boolean entry from {@code <dataDir>/settings.bin}.
     * Returns {@code defaultValue} when the key is missing, has another
     * type, or the file cannot be parsed.
     */
    public static boolean getBool(Path dataDir, String key, boolean defaultValue) {
        return getBool(readValues(dataDir), key, defaultValue);
    }

    /**
     * Read a boolean entry from a previously loaded settings map.
     * Returns {@code defaultValue} when the key is missing or has another
     * type.
     */
    public static boolean getBool(Map<String, Object> values, String key, boolean defaultValue) {
        if (values == null || key == null) return defaultValue;
        Object value = values.get(key);
        return value instanceof Boolean ? (Boolean) value : defaultValue;
    }

    /**
     * Strictly parses one settings file.
     *
     * <p>Package-private so the backup helpers can validate a snapshot before
     * it is restored over the live file. A missing file and
     * any malformed content throws.</p>
     */
    /// The game may still support these values. Never offer automatic replacement.
    static final class UnsupportedSettings extends IOException {
        UnsupportedSettings(String message) { super(message); }
    }

    static LinkedHashMap<String, Object> readFileOrThrow(Path file) throws IOException {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) throw new IOException("Missing settings file: " + file);
        try (DataInputStream in = new DataInputStream(openSettingsInput(file))) {
            int count = in.readInt();
            if (count > 100_000) throw new UnsupportedSettings("Settings entry limit exceeded: " + count);
            if (count <= 0) {
                throw new IOException("Invalid settings entry count: " + count);
            }
            for (int i = 0; i < count; i++) {
                String key = in.readUTF();
                byte type = in.readByte();
                Object value;
                switch (type) {
                    case TYPE_BOOL:
                        value = in.readBoolean();
                        break;
                    case TYPE_INT:
                        value = in.readInt();
                        break;
                    case TYPE_LONG:
                        value = in.readLong();
                        break;
                    case TYPE_FLOAT:
                        value = in.readFloat();
                        break;
                    case TYPE_STRING:
                        value = in.readUTF();
                        break;
                    case TYPE_BYTES: {
                        int len = in.readInt();
                        if (len > 16 * 1024 * 1024) throw new UnsupportedSettings("Setting exceeds 16 MiB: " + key);
                        if (len < 0) {
                            throw new IOException("Invalid byte-array length " + len + " at key '" + key + "'");
                        }
                        byte[] b = new byte[len];
                        in.readFully(b);
                        value = b;
                        break;
                    }
                    default:
                        // Unknown type — abort so the caller never rewrites
                        // the file from a partial parse.
                        throw new UnsupportedSettings("Unknown setting type " + type
                                + " at key '" + key + "'");
                }
                if (out.put(key, value) != null) throw new IOException("Duplicate settings key");
            }
            int trailing = in.read();
            if (trailing != -1) {
                throw new IOException("Trailing settings data; expected EOF, got " + trailing);
            }
        }
        return out;
    }

    /// Verify both new copies before moving either original. A publication failure
    /// restores the originals or leaves a blocking transaction marker and the old files.
    private static void writePair(Path directory, Map<String, Object> values) throws IOException {
        if (values.isEmpty()) throw new IOException("Arc cannot read empty settings");
        try (DataTransaction transaction = new DataTransaction(directory)) {
            Path stage = transaction.stage(directory);
            Path primary = stage.resolve(FILE_NAME);
            Path backup = stage.resolve(BACKUP_NAME);
            writeAtomically(primary, values);
            Files.copy(primary, backup);
            verifyWritten(backup, values);
            for (String name : List.of(FILE_NAME, BACKUP_NAME)) {
                Path existing = directory.resolve(name);
                if (Files.exists(existing) && !Files.isRegularFile(existing)) {
                    throw new IOException("Invalid settings target: " + existing);
                }
                transaction.replace(directory, stage, name, true);
            }
            transaction.commit();
        }
    }

    /**
     * Tries {@code settings_backup.bin} and the {@code settings_backups/}
     * snapshots, newest first, exactly like Arc's {@code Settings.loadValues}.
     *
     * @param dataDir Mindustry data directory that owns the backups
     * @return the first parseable backup entry set, or {@code null} when none parses
     */
    private static @Nullable LinkedHashMap<String, Object> tryReadBackups(Path dataDir) {
        List<Path> candidates = new ArrayList<>();
        Path backup = dataDir.resolve(BACKUP_NAME);
        if (Files.isRegularFile(backup)) {
            candidates.add(backup);
        }
        Path folder = dataDir.resolve(BACKUP_FOLDER_NAME);
        if (Files.isDirectory(folder)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(folder)) {
                for (Path candidate : stream) {
                    if (Files.isRegularFile(candidate)) {
                        candidates.add(candidate);
                    }
                }
            } catch (IOException ignored) {
                // Unreadable backup folders are skipped; the plain backup file still counts.
            }
        }
        // Arc sorts by latest-modified first before attempting recovery.
        candidates.sort(Comparator.comparingLong(MindustrySettingsBin::lastModifiedMillis).reversed());
        for (Path candidate : candidates) {
            try {
                return readFileOrThrow(candidate);
            } catch (IOException ignored) {
                // Try the next, older snapshot.
            }
        }
        return null;
    }

    /// Returns a file's last-modified time, or `0` when it cannot be read.
    private static long lastModifiedMillis(Path file) {
        try {
            return Files.getLastModifiedTime(file).toMillis();
        } catch (IOException ignored) {
            return 0L;
        }
    }

    private static InputStream openSettingsInput(Path file) throws IOException {
        BufferedInputStream raw = new BufferedInputStream(Files.newInputStream(file));
        try {
            raw.mark(2);
            int first = raw.read();
            int second = raw.read();
            raw.reset();
            if (isZlibHeader(first, second)) {
                return new InflaterInputStream(raw);
            }
            return raw;
        } catch (IOException | RuntimeException e) {
            try {
                raw.close();
            } catch (IOException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    private static boolean isZlibHeader(int first, int second) {
        return first == 0x78
                && (second == 0x01 || second == 0x5e || second == 0x9c || second == 0xda);
    }

    /// Writes one entry set and proves the result by reading it back.
    ///
    /// <p>A single {@code ATOMIC_MOVE} is not enough on Windows: a game or
    /// scanner holding a read handle makes the rename fail, and the previous
    /// fallback replaced the file non-atomically on the first failure. This
    /// method retries the whole write/rename cycle, then parses the file it
    /// just produced and compares it with the requested entries, so a torn or
    /// partially flushed file is reported instead of silently accepted.</p>
    ///
    /// <p>Verification compares by value (arrays included) and runs before
    /// {@code settings_backup.bin} is refreshed, so a failed write never
    /// mirrors itself into Mindustry's recovery copy.</p>
    ///
    /// @param file    destination file
    /// @param entries complete entry set to persist
    /// @throws IOException when every attempt failed or the written file does
    ///     not parse back to {@code entries}
    private static void writeAtomically(Path file, Map<String, Object> entries) throws IOException {
        @Nullable IOException lastFailure = null;
        for (int attempt = 1; attempt <= WRITE_ATTEMPTS; attempt++) {
            try {
                writeOnce(file, entries);
                verifyWritten(file, entries);
                return;
            } catch (IOException ex) {
                lastFailure = ex;

                if (attempt < WRITE_ATTEMPTS) {
                    sleepBeforeRetry(attempt);
                }
            }
        }
        throw new IOException("Cannot write " + file.getFileName() + " after "
                + WRITE_ATTEMPTS + " attempt(s): "
                + (lastFailure == null ? "unknown error" : lastFailure.getMessage()), lastFailure);
    }

    /// One write attempt: stage the bytes next to the target, then rename.
    ///
    /// @param file    destination file
    /// @param entries complete entry set to persist
    /// @throws IOException when staging or naming the file failed
    private static void writeOnce(Path file, Map<String, Object> entries) throws IOException {
        if (entries.isEmpty()) throw new IOException("Arc cannot read empty settings");
        Path tmp = Files.createTempFile(file.toAbsolutePath().getParent(), ".xenon-settings-", ".tmp");
        try {
            try (DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(Files.newOutputStream(tmp,
                            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                            StandardOpenOption.WRITE)))) {
                out.writeInt(entries.size());
                for (Map.Entry<String, Object> e : entries.entrySet()) {
                    out.writeUTF(e.getKey());
                    Object v = e.getValue();
                    if (v instanceof Boolean) {
                        out.writeByte(TYPE_BOOL); out.writeBoolean((Boolean) v);
                    } else if (v instanceof Integer) {
                        out.writeByte(TYPE_INT); out.writeInt((Integer) v);
                    } else if (v instanceof Long) {
                        out.writeByte(TYPE_LONG); out.writeLong((Long) v);
                    } else if (v instanceof Float) {
                        out.writeByte(TYPE_FLOAT); out.writeFloat((Float) v);
                    } else if (v instanceof String) {
                        out.writeByte(TYPE_STRING); out.writeUTF((String) v);
                    } else if (v instanceof byte[]) {
                        byte[] b = (byte[]) v;
                        out.writeByte(TYPE_BYTES);
                        out.writeInt(b.length);
                        out.write(b);
                    } else {
                        throw new IOException("Unsupported settings value type "
                                + v.getClass().getName() + " for key " + e.getKey());
                    }
                }
            }
            verifyWritten(tmp, entries);
            moveWithRetry(tmp, file);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /// Renames the staged file over the target, retrying short-lived refusals.
    ///
    /// @param tmp  staged file
    /// @param file destination
    /// @throws IOException when both the atomic and the plain move kept failing
    private static void moveWithRetry(Path tmp, Path file) throws IOException {
        @Nullable IOException lastFailure = null;
        for (int attempt = 1; attempt <= WRITE_ATTEMPTS; attempt++) {
            try {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
                return;
            } catch (IOException atomicFailed) {
                lastFailure = atomicFailed;
            }
            try {
                // Some filesystems reject ATOMIC_MOVE — fall back to a plain
                // replace. Both writes hit disk; the read-back check below is
                // what turns a torn file into a reported failure.
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException plainFailed) {
                lastFailure = plainFailed;
            }
            if (attempt < WRITE_ATTEMPTS) {
                sleepBeforeRetry(attempt);
            }
        }
        throw lastFailure == null
                ? new IOException("Cannot replace " + file.getFileName())
                : lastFailure;
    }

    /// Confirms the file on disk parses back to exactly {@code entries}.
    ///
    /// @param file    written file
    /// @param entries expected entry set
    /// @throws IOException when the file is unreadable or differs
    private static void verifyWritten(Path file, Map<String, Object> entries) throws IOException {
        LinkedHashMap<String, Object> written = readFileOrThrow(file);
        if (!sameEntries(entries, written)) {
            throw new IOException("settings.bin read-back mismatch after write: expected "
                    + entries.size() + " value(s), read " + written.size());
        }
    }

    /// Compares two entry maps by value, treating {@code byte[]} as content.
    ///
    /// @param expected requested entries
    /// @param actual   entries parsed back from disk
    /// @return whether every key and value matches
    private static boolean sameEntries(Map<String, Object> expected, Map<String, Object> actual) {
        if (!expected.keySet().equals(actual.keySet())) {
            return false;
        }
        for (Map.Entry<String, Object> entry : expected.entrySet()) {
            Object a = entry.getValue();
            Object b = actual.get(entry.getKey());
            if (a instanceof byte[] left && b instanceof byte[] right) {
                if (!Arrays.equals(left, right)) {
                    return false;
                }
            } else if (!Objects.equals(a, b)) {
                return false;
            }
        }
        return true;
    }

    private static void sleepBeforeRetry(int attempt) {
        try {
            Thread.sleep(RETRY_DELAY_MILLIS * attempt);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
