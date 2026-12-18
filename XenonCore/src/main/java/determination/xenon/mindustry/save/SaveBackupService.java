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

import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.trash.MindustryTrashService;
import determination.xenon.util.io.FileUtils;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Filesystem-side operations on Mindustry {@code .msav} files for the launcher
 * UI: list / backup / restore / rename / delete / export-zip / cross-version copy.
 *
 * <p>The service is bound to one {@code saves/} directory at construction time
 * (i.e. {@code <dataDir>/saves}). Backups land in a sibling
 * {@code saves/backups/} folder so the game itself never sees them as live
 * saves.</p>
 *
 * <p>All mutating methods operate atomically per-file using
 * {@link Files#copy(Path, Path, java.nio.file.CopyOption...)} /
 * {@link Files#move(Path, Path, java.nio.file.CopyOption...)} with
 * {@link StandardCopyOption#REPLACE_EXISTING} where it is explicitly safe
 * to clobber. {@link #rename(Path, String)} refuses to overwrite and raises
 * {@link BackupConflictException}.</p>
 *
 * <p>This service does <em>not</em> cache results — call {@link #list()} again
 * after any mutation if the UI needs a refreshed view.</p>
 */
@NotNullByDefault
public final class SaveBackupService {

    /** Filename suffix Mindustry uses for save files. */
    public static final String MSAV_EXT = ".msav";

    /** Sub-folder of {@code saves/} where {@link #backup(SaveSummary)} drops copies. */
    public static final String BACKUPS_SUBDIR = "backups";

    /// Trash entry kind used for automatic pre-restore protection snapshots.
    public static final String RESTORE_SNAPSHOT_KIND = "restore-snapshot";

    private static final DateTimeFormatter BACKUP_STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    /// Same-second collision counter appended by [#backupWithResult(SaveSummary)].
    private static final java.util.regex.Pattern COLLISION_SUFFIX =
            java.util.regex.Pattern.compile("-\\d{8}-\\d{6}-(\\d+)(?:-local)?\\.msav$");

    /// Serializes note edits, manual promotion and rotation across service instances.
    private static final Object[] BACKUP_LOCKS = Stream.generate(Object::new).limit(64).toArray();

    private final Path savesDir;

    /// Bounded lock striping avoids retaining deleted instances.
    static Object lockFor(Path backupsDir) {
        return BACKUP_LOCKS[Math.floorMod(backupsDir.toAbsolutePath().normalize().hashCode(), BACKUP_LOCKS.length)];
    }

    /// Only freshly created automatic copies have a marker. An interruption
    /// between the copy and marker write leaves a protected, unmarked file.
    static Path automaticMarker(Path backup) {
        return backup.resolveSibling(backup.getFileName() + ".xenon-auto");
    }

    /**
     * @param savesDir absolute or relative path to the {@code saves/} folder of
     *                 a Mindustry data directory (i.e. {@code <.data>/saves}).
     *                 The folder is <em>not</em> required to exist yet — it
     *                 will be created lazily by mutating operations.
     */
    public SaveBackupService(Path savesDir) {
        this.savesDir = Objects.requireNonNull(savesDir, "savesDir").toAbsolutePath().normalize();
    }

    /** @return the {@code saves/} folder this service is bound to. */
    public Path getSavesDir() {
        return savesDir;
    }

    /** @return the {@code saves/backups/} folder backups are written into. */
    public Path getBackupsDir() {
        return savesDir.resolve(BACKUPS_SUBDIR);
    }

    // ---------------------------------------------------------------------
    // Listing
    // ---------------------------------------------------------------------

    /**
     * Scan {@link #getSavesDir()} (non-recursively, excluding the
     * {@link #BACKUPS_SUBDIR backups/} sub-folder) and return a parsed
     * {@link SaveSummary} for every {@code *.msav} file present.
     *
     * <p>Files that fail to parse are <em>logged</em> via
     * {@link Logger#warning(String, Throwable)} and skipped rather than
     * aborting the whole listing — one corrupt save should not break the UI.</p>
     *
     * <p>Results are sorted by {@link SaveSummary#lastModified()} descending
     * (newest first).</p>
     *
     * @return mutable list (caller may sort / filter further); empty if the
     *         saves directory does not exist
     * @throws IOException if the directory exists but cannot be enumerated
     */
    public List<SaveSummary> list() throws IOException {
        if (!Files.isDirectory(savesDir)) {
            return new ArrayList<>();
        }

        List<SaveSummary> out = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(savesDir)) {
            for (Path entry : stream) {
                if (!Files.isRegularFile(entry)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if (!name.toLowerCase(Locale.ROOT).endsWith(MSAV_EXT)) {
                    continue;
                }
                try {
                    out.add(SaveFileReader.readHeader(entry));
                } catch (IOException e) {
                    Logger.LOG.warning("Failed to parse .msav " + entry + ", skipping", e);
                }
            }
        }
        out.sort(Comparator.comparing(SaveSummary::lastModified).reversed());
        return out;
    }

    // ---------------------------------------------------------------------
    // Backup / Restore
    // ---------------------------------------------------------------------

    /// Result of one [backupWithResult(SaveSummary)] call.
    ///
    /// @param file    the backup that represents the save now
    /// @param skipped `true` when an identical newer backup already existed
    @NotNullByDefault
    public record BackupResult(Path file, boolean skipped) {
        /// Validates the required member.
        public BackupResult {
            Objects.requireNonNull(file, "file");
        }
    }

    /**
     * Copy {@code s.file()} into {@link #getBackupsDir()} with a timestamp
     * suffix, preserving the original {@code .msav} extension.
     *
     * <p>Naming: {@code <basename>-<yyyyMMdd-HHmmss>.msav}. If the timestamp
     * collides (same second), a numeric suffix {@code -1}, {@code -2}, ... is
     * appended until a free name is found.</p>
     *
     * <p>When the newest existing backup of the same save already has byte
     * identical content, no copy is written and the existing file is returned:
     * automatic backups run after every long session, and a save the player did
     * not touch would otherwise consume the whole retention window with
     * duplicate files.</p>
     *
     * @param s summary returned from {@link #list()} (or any
     *          {@link SaveSummary} whose {@link SaveSummary#file()} is a
     *          readable {@code .msav})
     * @return path of the written (or reused) backup file
     * @throws IOException if the source cannot be read or the backup folder
     *                     cannot be created / written
     */
    public Path backup(SaveSummary s) throws IOException {
        return backupWithResult(s).file();
    }

    /// Copies {@code s.file()} into the backups folder unless an identical copy
    /// is already the newest backup of that save.
    ///
    /// @param s summary of the live save
    /// @return the backup that represents this save plus whether it was reused
    /// @throws IOException if the source cannot be read or written
    public BackupResult backupWithResult(SaveSummary s) throws IOException {
        synchronized (lockFor(getBackupsDir())) {
            return backupOne(s, false);
        }
    }

    /// Creates a rotation candidate without reclassifying a reused manual or
    /// legacy backup. Manual deduplication of an automatic copy protects it.
    public BackupResult backupAutomatic(SaveSummary s) throws IOException {
        synchronized (lockFor(getBackupsDir())) {
            return backupOne(s, true);
        }
    }

    /// Must run under the folder's mutation lock.
    private BackupResult backupOne(SaveSummary s, boolean automatic) throws IOException {
        Objects.requireNonNull(s, "s");
        Path src = s.file();
        if (!Files.isRegularFile(src)) {
            throw new IOException("Source save does not exist: " + src);
        }

        Path backupsDir = getBackupsDir();
        Files.createDirectories(backupsDir);

        String base = stripExtension(src.getFileName().toString());
        @Nullable Path newest = newestBackup(backupsDir, base);
        return backupWithResult(s, backupsDir, base, newest, automatic);
    }

    /// Backs up every live save in [#getSavesDir()], scanning `backups/` once
    /// to build a per-slot newest-backup index instead of rescanning per save.
    ///
    /// @return one [BackupResult] per save in [#list()] order
    /// @throws IOException when listing, reading, or writing fails
    public List<BackupResult> backupAll() throws IOException {
        return backupAll(list());
    }

    /// Backs up multiple saves with a single `O(B)` scan of `backups/` instead
    /// of scanning the backups directory once per save (`O(S * B)`).
    ///
    /// @param saves live saves to back up
    /// @return one [BackupResult] per input save in order
    /// @throws IOException when any source cannot be read or written
    public List<BackupResult> backupAll(List<SaveSummary> saves) throws IOException {
        synchronized (lockFor(getBackupsDir())) {
            return backupAllLocked(saves);
        }
    }

    /// Deduplicating bulk manual backups must protect reused files just like individual ones.
    private List<BackupResult> backupAllLocked(List<SaveSummary> saves) throws IOException {
        Objects.requireNonNull(saves, "saves");
        if (saves.isEmpty()) {
            return List.of();
        }

        Path backupsDir = getBackupsDir();
        Files.createDirectories(backupsDir);
        Map<String, Path> newestBySlot = newestBackupsBySlot(backupsDir);

        List<BackupResult> results = new ArrayList<>(saves.size());
        for (SaveSummary s : saves) {
            Objects.requireNonNull(s, "s");
            Path src = s.file();
            if (!Files.isRegularFile(src)) {
                throw new IOException("Source save does not exist: " + src);
            }
            String base = stripExtension(src.getFileName().toString());
            BackupResult result = backupWithResult(s, backupsDir, base, newestBySlot.get(base), false);
            newestBySlot.put(base, result.file());
            results.add(result);
        }
        return List.copyOf(results);
    }

    /// Shared single-save backup implementation accepting a pre-resolved newest backup.
    private static BackupResult backupWithResult(SaveSummary s, Path backupsDir,
                                                 String base, @Nullable Path newest, boolean automatic)
            throws IOException {
        Path src = s.file();
        long srcSize = Files.size(src);
        // An ambiguous legacy "-cloud" copy needs its automatic marker
        // to identify the slot. A manual promotion must write a distinct copy.
        boolean promoteLegacy = !automatic && newest != null && base.endsWith("-cloud")
                && !newest.getFileName().toString().endsWith("-local.msav");
        if (newest != null && !promoteLegacy && Files.size(newest) == srcSize
                && sha256(newest).equals(sha256(src))) {
            if (!automatic) {
                Files.deleteIfExists(automaticMarker(newest));
            }
            Logger.LOG.info("Skipped unchanged backup for " + src.getFileName()
                    + " -> " + newest.getFileName());
            return new BackupResult(newest, true);
        }

        Path target = writeBackup(src, backupsDir, base, newest, false, Instant.now());
        if (automatic) {
            Files.writeString(automaticMarker(target), sha256(target), StandardOpenOption.CREATE_NEW);
        }
        Logger.LOG.info("Backed up save " + src.getFileName() + " -> " + target.getFileName());
        return new BackupResult(target, false);
    }

    /// Preserve either side of a cloud conflict without replacing any
    /// local history, even when two restores finish in the same second.
    public Path backupBeforeCloudReplace(Path source, Path localSave, boolean cloudHead) throws IOException {
        Path local = localSave.toAbsolutePath().normalize();
        if (!savesDir.equals(local.getParent())) {
            throw new IOException("Expected a local save in " + savesDir);
        }
        Path backupsDir = getBackupsDir();
        synchronized (lockFor(backupsDir)) {
            Files.createDirectories(backupsDir);
            String base = stripExtension(local.getFileName().toString());
            return writeBackup(source, backupsDir, base, newestBackup(backupsDir, base), cloudHead, Instant.now());
        }
    }

    /// Never reuse a lower counter after rotation. A gap could make a new
    /// file sort before an older one and be removed by the very next prune.
    static Path writeBackup(Path src, Path backupsDir, String base, @Nullable Path newest,
                            boolean cloudHead, Instant now) throws IOException {
        String stamp = BACKUP_STAMP.format(now);
        String prefix = base + (cloudHead ? "-cloud-" : "-") + stamp;
        String suffix = !cloudHead && (base.endsWith("-cloud") || !base.equals(base.trim()))
                ? "-local" + MSAV_EXT : MSAV_EXT;
        int counter = 0;
        if (newest != null) {
            Instant previous = MindustryBackupNaming.timestamp(newest);
            if (previous != null && stamp.equals(BACKUP_STAMP.format(previous))) {
                counter = Math.incrementExact(collisionCounter(newest));
            }
        }
        Path target;
        do {
            target = backupsDir.resolve(prefix + (counter == 0 ? "" : "-" + counter) + suffix);
            counter++;
        } while (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                || Files.exists(automaticMarker(target), LinkOption.NOFOLLOW_LINKS));

        Path tmp = Files.createTempFile(backupsDir, ".xenon-", ".tmp");
        try {
            Files.copy(src, tmp, StandardCopyOption.COPY_ATTRIBUTES, StandardCopyOption.REPLACE_EXISTING);
            // Never replace a backup produced by another process during our copy.
            Files.move(tmp, target);
        } finally {
            Files.deleteIfExists(tmp);
        }
        return target;
    }

    /// Applies the instance policy to the data directory owned by a finished
    /// GUI or CLI process. Unreadable live saves do not prevent other slots
    /// from being protected. A partial backup run never initiates rotation.
    ///
    /// @return number of newly created automatic copies
    public static int backupAfterExit(MindustryVersion version, Path dataDir,
                                      Duration elapsed) throws IOException {
        if (!version.isAutoBackupEnabled() || elapsed.toMinutes() < version.getAutoBackupMinMinutes()) {
            return 0;
        }
        SaveBackupService service = new SaveBackupService(dataDir.resolve("saves"));
        if (!Files.isDirectory(service.getSavesDir())) {
            return 0;
        }
        int created = 0;
        boolean complete = true;
        try (var files = Files.list(service.getSavesDir())) {
            for (Path file : files.filter(path -> path.getFileName().toString()
                    .toLowerCase(Locale.ROOT).endsWith(MSAV_EXT)).toList()) {
                try {
                    if (!service.backupAutomatic(SaveFileReader.readHeaderLenient(file)).skipped()) {
                        created++;
                    }
                } catch (IOException ex) {
                    complete = false;
                    Logger.LOG.warning("Could not back up " + file.getFileName(), ex);
                }
            }
        }
        if (complete) {
            int removed = service.pruneAutomatic(version.getAutoBackupKeep());
            Logger.LOG.info("Automatic save backup for " + version.getId()
                    + ": created " + created + ", pruned " + removed);
        }
        return created;
    }

    /// Removes excess automatic copies only. Manual, legacy and annotated
    /// files never consume the automatic quota. An unreadable notes document
    /// halts the rotation before any backups are removed.
    ///
    /// @param keep number of eligible copies to keep per slot (at least one)
    /// @return number of files removed
    public int pruneAutomatic(int keep) throws IOException {
        if (keep < 1) {
            throw new IllegalArgumentException("At least one automatic backup must be retained");
        }
        Path dir = getBackupsDir();
        synchronized (lockFor(dir)) {
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                return 0;
            }
            Map<String, String> notes = new SaveBackupNotes(dir).loadForMutation();
            Map<String, List<Path>> perSlot = new HashMap<>();
            int removed = 0;
            // listBackups sorts timestamp and numeric collision suffix newest first.
            for (BackupSummary backup : listBackups(notes)) {
                Path file = backup.file();
                Path marker = automaticMarker(file);
                if (notes.containsKey(backup.fileName()) || MindustryBackupNaming.timestamp(file) == null
                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                        || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(marker) != 64) {
                    continue;
                }
                perSlot.computeIfAbsent(backup.slotName(), ignored -> new ArrayList<>()).add(file);
            }
            for (List<Path> candidates : perSlot.values()) {
                if (candidates.size() <= keep) {
                    continue;
                }
                int retained = 0;
                for (Path file : candidates) {
                    Path marker = automaticMarker(file);
                    // Replaced or corrupt files cannot count towards the minimum
                    // number of intact automatic copies retained for this slot.
                    if (!Files.readString(marker).equals(sha256(file))) {
                        continue;
                    }
                    if (++retained <= keep) {
                        continue;
                    }
                    // An interrupted deletion must leave a protected backup.
                    Files.delete(marker);
                    Files.delete(file);
                    removed++;
                    Logger.LOG.info("Pruned automatic save backup " + file.getFileName());
                }
            }
            return removed;
        }
    }

    /// Lists every backup of this saves folder, newest first.
    ///
    /// Notes come from the folder's [SaveBackupNotes] document. Files whose
    /// names carry no stamp fall back to their modification time so a
    /// hand-renamed backup keeps a position in the list.
    ///
    /// @return mutable list sorted by backup time descending
    /// @throws IOException when the backups folder exists but cannot be listed
    public List<BackupSummary> listBackups() throws IOException {
        Path dir = getBackupsDir();
        if (!Files.isDirectory(dir)) {
            return new ArrayList<>();
        }
        return listBackups(new SaveBackupNotes(dir).load());
    }

    /// Lists the folder using the caller's snapshot of the notes document.
    private List<BackupSummary> listBackups(Map<String, String> notes) throws IOException {
        Path dir = getBackupsDir();
        List<BackupSummary> out = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path entry : stream) {
                if (!Files.isRegularFile(entry)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if (!name.toLowerCase(Locale.ROOT).endsWith(MSAV_EXT)) {
                    continue;
                }
                @Nullable String slot = MindustryBackupNaming.slotName(entry);
                String slotName = slot == null ? name : slot;
                @Nullable Instant takenAt = MindustryBackupNaming.timestamp(entry);
                long size;
                try {
                    size = Files.size(entry);
                    if (takenAt == null) {
                        takenAt = Files.getLastModifiedTime(entry).toInstant();
                    }
                } catch (IOException e) {
                    size = -1L;
                }
                out.add(new BackupSummary(entry, slotName, takenAt, size, notes.get(name)));
            }
        }
        out.sort(Comparator.comparing((BackupSummary b) -> b.takenAt(),
                Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(b -> collisionCounter(b.file()), Comparator.reverseOrder())
                .thenComparing(BackupSummary::fileName, Comparator.reverseOrder()));
        return out;
    }

    /// Reads the same-second collision counter out of a backup file name.
    ///
    /// `slot-20261124-101500.msav` yields `0`, `slot-20261124-101500-3.msav`
    /// yields `3`, so two copies written in one second still sort newest-first.
    ///
    /// @param file backup file
    /// @return the counter, or `0` when the name has none
    private static int collisionCounter(Path file) {
        @Nullable Path name = file.getFileName();
        if (name == null) {
            return 0;
        }
        java.util.regex.Matcher matcher = COLLISION_SUFFIX.matcher(name.toString());
        if (!matcher.find()) {
            return 0;
        }
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /// Timestamped backup candidate tracked per slot during a single-pass directory scan.
    private record SlotBackup(Path file, Instant stamp, int counter) {
    }

    /// Scans `backupsDir` once and returns the newest backup file for every save slot.
    private static Map<String, Path> newestBackupsBySlot(Path backupsDir) throws IOException {
        Map<String, SlotBackup> bestBySlot = new HashMap<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(backupsDir)) {
            for (Path entry : stream) {
                if (!Files.isRegularFile(entry)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if (!name.toLowerCase(Locale.ROOT).endsWith(MSAV_EXT)) {
                    continue;
                }
                @Nullable String slot = MindustryBackupNaming.slotName(entry);
                if (slot == null) {
                    continue;
                }
                @Nullable Instant stamp = MindustryBackupNaming.timestamp(entry);
                if (stamp == null) {
                    try {
                        stamp = Files.getLastModifiedTime(entry).toInstant();
                    } catch (IOException ignored) {
                        continue;
                    }
                }
                int counter = collisionCounter(entry);
                SlotBackup current = bestBySlot.get(slot);
                if (current == null || stamp.isAfter(current.stamp())
                        || (stamp.equals(current.stamp()) && counter > current.counter())) {
                    bestBySlot.put(slot, new SlotBackup(entry, stamp, counter));
                }
            }
        }
        Map<String, Path> result = new HashMap<>(bestBySlot.size());
        for (Map.Entry<String, SlotBackup> entry : bestBySlot.entrySet()) {
            result.put(entry.getKey(), entry.getValue().file());
        }
        return result;
    }

    /// Finds the newest backup belonging to one save slot.
    ///
    /// @param backupsDir backups folder
    /// @param base       live save name without its extension
    /// @return the newest matching backup, or `null` when there is none
    private static @Nullable Path newestBackup(Path backupsDir, String base) throws IOException {
        @Nullable Path best = null;
        @Nullable Instant bestStamp = null;
        int bestCounter = -1;
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(backupsDir)) {
            for (Path entry : stream) {
                if (!Files.isRegularFile(entry)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if (!name.toLowerCase(Locale.ROOT).endsWith(MSAV_EXT)) {
                    continue;
                }
                if (!base.equals(MindustryBackupNaming.slotName(entry))) {
                    continue;
                }
                @Nullable Instant stamp = MindustryBackupNaming.timestamp(entry);
                if (stamp == null) {
                    try {
                        stamp = Files.getLastModifiedTime(entry).toInstant();
                    } catch (IOException ignored) {
                        continue;
                    }
                }
                int counter = collisionCounter(entry);
                if (best == null || bestStamp == null || stamp.isAfter(bestStamp)
                        || (stamp.equals(bestStamp) && counter > bestCounter)) {
                    best = entry;
                    bestStamp = stamp;
                    bestCounter = counter;
                }
            }
        }
        return best;
    }

    /// Streaming SHA-256 of one file.
    ///
    /// @param file file to hash
    /// @return lowercase hex digest
    /// @throws IOException when the file cannot be read
    private static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = new BufferedInputStream(Files.newInputStream(file))) {
                byte[] buffer = new byte[64 * 1024];
                while (true) {
                    int read = in.read(buffer);
                    if (read < 0) {
                        break;
                    }
                    digest.update(buffer, 0, read);
                }
            }
            byte[] hash = digest.digest();
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 is unavailable", e);
        }
    }

    /// Effect restoring a backup will have on one file path.
    @NotNullByDefault
    public enum RestoreAction {
        /// The file does not exist at the destination and will be created.
        ADD,
        /// An existing file at the destination will be replaced.
        OVERWRITE,
        /// An existing file at the destination is absent from the backup and will be removed.
        DELETE
    }

    /// Pre-flight inspection entry for one file affected by a restore.
    ///
    /// @param relativePath      path relative to the restore root (or file name for single-file restores)
    /// @param action            whether the file will be added, overwritten, or deleted
    /// @param backupModifiedAt  last-modified time of the backup file, or `null` for [RestoreAction#DELETE]
    /// @param currentModifiedAt last-modified time of the current file, or `null` for [RestoreAction#ADD]
    /// @param modifiedTimeDelta `Duration.between(backupModifiedAt, currentModifiedAt)` when both exist;
    ///                          positive means the current file is newer than the backup
    @NotNullByDefault
    public record RestoreEntry(
            String relativePath,
            RestoreAction action,
            @Nullable Instant backupModifiedAt,
            @Nullable Instant currentModifiedAt,
            @Nullable Duration modifiedTimeDelta) {

        /// Validates required fields.
        public RestoreEntry {
            Objects.requireNonNull(relativePath, "relativePath");
            Objects.requireNonNull(action, "action");
        }
    }

    /// Structured pre-flight plan produced by [#planRestore(Path, Path)].
    ///
    /// @param backup           backup file or directory to restore from
    /// @param target           destination file or directory to restore into
    /// @param entries          all affected files in deterministic path order
    /// @param addedCount       number of files with [RestoreAction#ADD]
    /// @param overwrittenCount number of files with [RestoreAction#OVERWRITE]
    /// @param deletedCount     number of files with [RestoreAction#DELETE]
    @NotNullByDefault
    public record RestorePlan(
            Path backup,
            Path target,
            @Unmodifiable List<RestoreEntry> entries,
            int addedCount,
            int overwrittenCount,
            int deletedCount) {

        /// Validates required fields and wraps entries defensively.
        public RestorePlan {
            Objects.requireNonNull(backup, "backup");
            Objects.requireNonNull(target, "target");
            entries = List.copyOf(entries);
        }

        /// Whether restoring will overwrite or delete any existing save data.
        ///
        /// @return `true` when at least one existing file will be overwritten or deleted
        public boolean hasOverwrites() {
            return overwrittenCount > 0 || deletedCount > 0;
        }

        /// Returns only the entries that overwrite or delete existing data.
        ///
        /// @return unmodifiable list of destructive entries
        public @Unmodifiable List<RestoreEntry> overwrittenEntries() {
            return entries.stream()
                    .filter(entry -> entry.action() != RestoreAction.ADD)
                    .toList();
        }

        /// Whether no files are affected by the restore.
        ///
        /// @return `true` when [#entries()] is empty
        public boolean isEmpty() {
            return entries.isEmpty();
        }
    }

    /// Computes a pre-flight restore plan before overwriting any save data.
    ///
    /// Supports both single-file `.msav` backups and directory-level save
    /// backups. For each affected file, records its relative path, whether it
    /// will be added, overwritten, or deleted, and the modification timestamps
    /// plus time difference (`current - backup`) so callers can warn users
    /// before rolling back recent progress.
    ///
    /// @param backup backup file or directory
    /// @param target destination file or directory
    /// @return structured restore plan
    /// @throws IOException when the backup does not exist or files cannot be inspected
    public RestorePlan planRestore(Path backup, Path target) throws IOException {
        Objects.requireNonNull(backup, "backup");
        Objects.requireNonNull(target, "target");
        Path normBackup = backup.toAbsolutePath().normalize();
        Path normTarget = target.toAbsolutePath().normalize();
        if (!Files.exists(normBackup)) {
            throw new IOException("Backup path does not exist: " + normBackup);
        }

        if (Files.isDirectory(normBackup)) {
            return planDirectoryRestore(normBackup, normTarget);
        }
        return planSingleFileRestore(normBackup, normTarget);
    }

    /// Plans a single-file `.msav` restore.
    private RestorePlan planSingleFileRestore(Path backup, Path target) throws IOException {
        if (!Files.isRegularFile(backup, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Backup file does not exist or is a symbolic link: " + backup);
        }
        if (Files.isDirectory(target)) {
            throw new IOException("Cannot restore single backup file over a directory: " + target);
        }
        String rel = relativeDisplayPath(target);
        Instant backupTime = Files.getLastModifiedTime(backup).toInstant();
        if (Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            Instant currentTime = Files.getLastModifiedTime(target).toInstant();
            Duration delta = Duration.between(backupTime, currentTime);
            RestoreEntry entry = new RestoreEntry(rel, RestoreAction.OVERWRITE, backupTime, currentTime, delta);
            return new RestorePlan(backup, target, List.of(entry), 0, 1, 0);
        }
        RestoreEntry entry = new RestoreEntry(rel, RestoreAction.ADD, backupTime, null, null);
        return new RestorePlan(backup, target, List.of(entry), 1, 0, 0);
    }

    /// Plans a directory-level save tree restore.
    private RestorePlan planDirectoryRestore(Path backupDir, Path targetDir) throws IOException {
        if (Files.exists(targetDir) && !Files.isDirectory(targetDir)) {
            throw new IOException("Cannot restore backup directory over a regular file: " + targetDir);
        }
        if (backupDir.equals(targetDir)) {
            throw new IOException("Backup directory and target directory must not be identical: " + backupDir);
        }
        boolean backupUnderSavesBackups = targetDir.equals(savesDir) && backupDir.startsWith(savesDir.resolve(BACKUPS_SUBDIR));
        if (backupDir.startsWith(targetDir) && !backupUnderSavesBackups) {
            throw new IOException("Backup directory must not reside inside target directory: " + backupDir);
        }
        if (targetDir.startsWith(backupDir)) {
            throw new IOException("Restore target must not reside inside the backup directory: " + targetDir);
        }
        // Path keys use the host's filename comparison. On Windows a case-only
        // difference must produce one overwrite, never an add followed by delete.
        Map<Path, Path> backupFiles = collectFiles(backupDir, targetDir.equals(savesDir));
        if (backupFiles.isEmpty()) {
            throw new IOException("No restorable files in backup directory: " + backupDir);
        }
        Map<Path, Path> targetFiles = Files.isDirectory(targetDir)
                ? collectFiles(targetDir, targetDir.equals(savesDir))
                : Map.of();

        TreeSet<Path> allPaths = new TreeSet<>();
        allPaths.addAll(backupFiles.keySet());
        allPaths.addAll(targetFiles.keySet());

        List<RestoreEntry> entries = new ArrayList<>(allPaths.size());
        int added = 0;
        int overwritten = 0;
        int deleted = 0;

        for (Path relative : allPaths) {
            String rel = relative.toString().replace('\\', '/');
            @Nullable Path src = backupFiles.get(relative);
            @Nullable Path dst = targetFiles.get(relative);
            if (src != null && dst != null) {
                Instant backupTime = Files.getLastModifiedTime(src).toInstant();
                Instant currentTime = Files.getLastModifiedTime(dst).toInstant();
                entries.add(new RestoreEntry(rel, RestoreAction.OVERWRITE,
                        backupTime, currentTime, Duration.between(backupTime, currentTime)));
                overwritten++;
            } else if (src != null) {
                Instant backupTime = Files.getLastModifiedTime(src).toInstant();
                entries.add(new RestoreEntry(rel, RestoreAction.ADD, backupTime, null, null));
                added++;
            } else if (dst != null) {
                Instant currentTime = Files.getLastModifiedTime(dst).toInstant();
                entries.add(new RestoreEntry(rel, RestoreAction.DELETE, null, currentTime, null));
                deleted++;
            }
        }
        return new RestorePlan(backupDir, targetDir, entries, added, overwritten, deleted);
    }

    /**
     * Restore a previously-written backup over a live save slot. The target's
     * parent directory is created if needed; an existing target file at
     * {@code target} is replaced atomically where the platform supports it.
     *
     * @param backup path produced by {@link #backup(SaveSummary)} (or any
     *               readable {@code .msav})
     * @param target destination, typically {@code <savesDir>/<slot>.msav}
     */
    public void restore(Path backup, Path target) throws IOException {
        restore(backup, target, null);
    }

    /// Restores a backup over a live save file or directory, optionally saving
    /// an automatic pre-restore protection snapshot into [MindustryTrashService]
    /// whenever existing save data would be overwritten or deleted.
    ///
    /// @param backup       backup file or directory to restore from
    /// @param target       destination file or directory
    /// @param trashService recycle bin that receives the pre-restore snapshot,
    ///                     or `null` to skip snapshotting
    /// @return the trash entry created for the pre-restore protection snapshot,
    ///         or `null` when nothing existed to overwrite or `trashService` is `null`
    /// @throws IOException when planning, snapshotting, or restoring fails
    public @Nullable MindustryTrashService.Entry restore(
            Path backup,
            Path target,
            @Nullable MindustryTrashService trashService) throws IOException {
        RestorePlan plan = planRestore(backup, target);
        @Nullable MindustryTrashService.Entry snapshotEntry = null;
        if (trashService != null && plan.hasOverwrites()) {
            snapshotEntry = snapshotBeforeRestore(plan, trashService);
        }

        if (Files.isDirectory(plan.backup())) {
            restoreDirectory(plan);
        } else {
            @Nullable Path parent = plan.target().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            restoreFile(plan.backup(), plan.target());
            Logger.LOG.info("Restored save " + plan.backup().getFileName() + " -> " + plan.target());
        }
        return snapshotEntry;
    }

    /// Stages a snapshot directory containing all files about to be overwritten
    /// or deleted and moves it into the recycle bin via [MindustryTrashService].
    private MindustryTrashService.Entry snapshotBeforeRestore(
            RestorePlan plan,
            MindustryTrashService trashService) throws IOException {
        @Nullable Path targetParent = plan.target().getParent();
        Path stagingBase = targetParent != null ? targetParent : savesDir;
        Files.createDirectories(stagingBase);

        String baseName = plan.target().getFileName() == null
                ? "saves"
                : sanitizeForFilename(stripExtension(plan.target().getFileName().toString()));
        String stamp = BACKUP_STAMP.format(LocalDateTime.now().atZone(ZoneId.systemDefault()));
        Path snapshotDir = stagingBase.resolve("restore-snapshot-" + baseName + "-" + stamp);
        for (int attempt = 1; Files.exists(snapshotDir); attempt++) {
            snapshotDir = stagingBase.resolve("restore-snapshot-" + baseName + "-" + stamp + "-" + attempt);
        }

        Files.createDirectories(snapshotDir);
        try {
            if (Files.isDirectory(plan.backup())) {
                for (RestoreEntry entry : plan.overwrittenEntries()) {
                    Path currentFile = resolveWithin(plan.target(), entry.relativePath());
                    if (Files.isRegularFile(currentFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        Path dest = resolveWithin(snapshotDir, entry.relativePath());
                        @Nullable Path destParent = dest.getParent();
                        if (destParent != null) {
                            Files.createDirectories(destParent);
                        }
                        Files.copy(currentFile, dest,
                                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                    }
                }
            } else if (Files.isRegularFile(plan.target())) {
                Path fileName = plan.target().getFileName();
                Path dest = snapshotDir.resolve(fileName == null ? "save" + MSAV_EXT : fileName.toString());
                Files.copy(plan.target(), dest,
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            }
            MindustryTrashService.Entry entry = trashService.trash(snapshotDir, RESTORE_SNAPSHOT_KIND);
            Logger.LOG.info("Saved pre-restore protection snapshot to trash: " + entry.directory());
            return entry;
        } catch (IOException | RuntimeException ex) {
            deleteQuietly(snapshotDir);
            throw ex;
        }
    }

    /// Complete the copy before replacing the live file, so a failed read
    /// or full disk leaves the current save intact.
    private static void restoreFile(Path source, Path target) throws IOException {
        Path tmp = Files.createTempFile(target.getParent(), ".xenon-restore-", ".tmp");
        try {
            Files.copy(source, tmp, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /// Applies a planned directory-level restore.
    private void restoreDirectory(RestorePlan plan) throws IOException {
        Files.createDirectories(plan.target());
        for (RestoreEntry entry : plan.entries()) {
            Path dest = resolveWithin(plan.target(), entry.relativePath());
            if (entry.action() != RestoreAction.DELETE) {
                Path src = resolveWithin(plan.backup(), entry.relativePath());
                @Nullable Path destParent = dest.getParent();
                if (destParent != null) {
                    Files.createDirectories(destParent);
                }
                restoreFile(src, dest);
            }
        }
        // Do not remove any surplus live files until all copies have succeeded.
        for (RestoreEntry entry : plan.entries()) {
            if (entry.action() == RestoreAction.DELETE) {
                Files.deleteIfExists(resolveWithin(plan.target(), entry.relativePath()));
            }
        }
        Logger.LOG.info("Restored save directory " + plan.backup() + " -> " + plan.target());
    }

    private static Path resolveWithin(Path root, String relativePath) throws IOException {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path resolved = normalizedRoot.resolve(relativePath).normalize();
        if (!resolved.startsWith(normalizedRoot)) {
            throw new IOException("Restore path escapes root directory: " + relativePath);
        }
        return resolved;
    }

    /// Collects regular non-symlink files keyed by their native relative paths.
    private static Map<Path, Path> collectFiles(Path root, boolean skipBackupsDir) throws IOException {
        Map<Path, Path> result = new TreeMap<>();
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path file : stream
                    .filter(p -> !Files.isSymbolicLink(p)
                            && Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .toList()) {
                Path relative = root.relativize(file);
                if (skipBackupsDir && relative.getNameCount() > 0
                        && BACKUPS_SUBDIR.equalsIgnoreCase(relative.getName(0).toString())) {
                    continue;
                }
                result.put(relative, file);
            }
        }
        return result;
    }

    /// Formats a target file path relative to [#savesDir] when inside it.
    private String relativeDisplayPath(Path target) {
        if (target.startsWith(savesDir) && !target.equals(savesDir)) {
            return savesDir.relativize(target).toString().replace('\\', '/');
        }
        @Nullable Path name = target.getFileName();
        return name == null ? target.toString() : name.toString();
    }

    /// Best-effort recursive cleanup for an aborted snapshot staging directory.
    private static void deleteQuietly(Path root) {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (IOException ignored) {
            // Cleanup is best-effort after an error.
        }
    }

    // ---------------------------------------------------------------------
    // Rename / Delete
    // ---------------------------------------------------------------------

    /**
     * Rename a save in place. {@code newBaseName} must <em>not</em> include
     * the {@code .msav} extension — it is appended automatically.
     *
     * <p>Refuses to overwrite an existing file: if the target name already
     * exists, a {@link BackupConflictException} is raised and the source
     * file is left untouched.</p>
     *
     * @param msav        the save file to rename (must exist)
     * @param newBaseName new file name without {@code .msav}; must not be
     *                    {@code null}, blank, contain path separators or the
     *                    {@code .msav} extension
     * @throws BackupConflictException if a file with the resolved target name
     *                                 already exists in the same directory
     * @throws IOException             on filesystem errors or invalid
     *                                 {@code newBaseName}
     */
    public void rename(Path msav, String newBaseName) throws IOException {
        Objects.requireNonNull(msav, "msav");
        Objects.requireNonNull(newBaseName, "newBaseName");
        validateBaseName(newBaseName);

        if (!Files.isRegularFile(msav)) {
            throw new IOException("Save file does not exist: " + msav);
        }

        @Nullable Path parent = msav.getParent();
        if (parent == null) {
            throw new IOException("Refusing to rename file with no parent directory: " + msav);
        }

        Path target = parent.resolve(newBaseName + MSAV_EXT);
        if (Files.exists(target)) {
            throw new BackupConflictException(target,
                    "Cannot rename " + msav.getFileName() + " -> " + target.getFileName()
                            + ": target already exists");
        }

        Files.move(msav, target);
        Logger.LOG.info("Renamed save " + msav.getFileName() + " -> " + target.getFileName());
    }

    /**
     * Delete a save file, preferring the platform trash. Missing files are
     * tolerated silently — the operation is idempotent from the caller's
     * perspective.
     */
    public void delete(Path msav) throws IOException {
        Objects.requireNonNull(msav, "msav");
        boolean removed = FileUtils.deleteSafely(msav);
        if (removed) {
            Path absolute = msav.toAbsolutePath().normalize();
            if (getBackupsDir().equals(absolute.getParent())) {
                new SaveBackupNotes(getBackupsDir()).remove(absolute.getFileName().toString());
            }
            Logger.LOG.info("Deleted save " + msav);
        } else {
            Logger.LOG.debug("delete(): nothing to remove at " + msav);
        }
    }

    // ---------------------------------------------------------------------
    // Export
    // ---------------------------------------------------------------------

    /**
     * Wrap a single {@code .msav} file in a zip archive at {@code zipTarget}.
     * The archive contains exactly one entry, named after the source file's
     * basename ({@code <name>.msav}).
     *
     * @param msav      source save file
     * @param zipTarget destination {@code .zip} (overwritten if it exists)
     * @return {@code zipTarget}
     */
    public Path exportZip(Path msav, Path zipTarget) throws IOException {
        Objects.requireNonNull(msav, "msav");
        Objects.requireNonNull(zipTarget, "zipTarget");
        if (!Files.isRegularFile(msav)) {
            throw new IOException("Save file does not exist: " + msav);
        }

        @Nullable Path parent = zipTarget.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        String entryName = msav.getFileName().toString();
        try (OutputStream rawOut = Files.newOutputStream(zipTarget);
             BufferedOutputStream bufOut = new BufferedOutputStream(rawOut);
             ZipOutputStream zip = new ZipOutputStream(bufOut)) {

            ZipEntry entry = new ZipEntry(entryName);
            try {
                entry.setLastModifiedTime(Files.getLastModifiedTime(msav));
            } catch (IOException ignored) {
                // not fatal: zip entries don't strictly need a mtime
            }
            zip.putNextEntry(entry);

            try (InputStream in = Files.newInputStream(msav);
                 BufferedInputStream bin = new BufferedInputStream(in)) {
                bin.transferTo(zip);
            }
            zip.closeEntry();
        }

        Logger.LOG.info("Exported save " + msav.getFileName() + " -> " + zipTarget);
        return zipTarget;
    }

    // ---------------------------------------------------------------------
    // Cross-version copy
    // ---------------------------------------------------------------------

    /**
     * Copy {@code msav} into another version's {@code saves/} directory,
     * tagging the filename with {@code -from-<srcDir-name>} so the user can
     * see where the save came from and so we never overwrite a slot that
     * already exists in the destination.
     *
     * <p>{@code <srcDir-name>} is the simple name of {@code msav}'s parent
     * folder (typically the slot dir of the source data directory). If the
     * tagged name still collides on the destination side, a numeric suffix
     * {@code -1}, {@code -2}, ... is appended until a free name is found —
     * existing destination files are <em>never</em> overwritten.</p>
     *
     * @param msav                 source save file
     * @param otherVersionSavesDir target {@code saves/} folder, typically a
     *                             sibling of {@link #getSavesDir()} belonging
     *                             to another Mindustry version
     * @return absolute path of the written copy
     */
    public Path crossVersionCopy(Path msav, Path otherVersionSavesDir) throws IOException {
        Objects.requireNonNull(msav, "msav");
        Objects.requireNonNull(otherVersionSavesDir, "otherVersionSavesDir");
        if (!Files.isRegularFile(msav)) {
            throw new IOException("Save file does not exist: " + msav);
        }

        Files.createDirectories(otherVersionSavesDir);

        String base = stripExtension(msav.getFileName().toString());
        @Nullable Path srcParent = msav.getParent();
        String tag = (srcParent == null || srcParent.getFileName() == null)
                ? "unknown"
                : sanitizeForFilename(srcParent.getFileName().toString());

        Path target = otherVersionSavesDir.resolve(base + "-from-" + tag + MSAV_EXT);
        for (int attempt = 1; Files.exists(target); attempt++) {
            target = otherVersionSavesDir.resolve(base + "-from-" + tag + "-" + attempt + MSAV_EXT);
        }

        Files.copy(msav, target, StandardCopyOption.COPY_ATTRIBUTES);
        Logger.LOG.info("Cross-version copied " + msav + " -> " + target);
        return target;
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private static String stripExtension(String fileName) {
        if (fileName.toLowerCase(Locale.ROOT).endsWith(MSAV_EXT)) {
            return fileName.substring(0, fileName.length() - MSAV_EXT.length());
        }
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private static void validateBaseName(String name) throws IOException {
        if (name.isBlank()) {
            throw new IOException("New save name must not be blank");
        }
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            throw new IOException("New save name must not contain path separators: " + name);
        }
        if (name.toLowerCase(Locale.ROOT).endsWith(MSAV_EXT)) {
            throw new IOException("New save name must not include the .msav extension: " + name);
        }
    }

    private static String sanitizeForFilename(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            // Allow letters, digits, dot, underscore, dash; replace anything
            // else with '_' so we never produce a path-traversal or
            // FS-illegal token in the output filename.
            if (Character.isLetterOrDigit(c) || c == '.' || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        return sb.length() == 0 ? "unknown" : sb.toString();
    }
}
