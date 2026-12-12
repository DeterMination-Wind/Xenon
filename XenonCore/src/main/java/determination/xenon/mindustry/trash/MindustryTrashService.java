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
package determination.xenon.mindustry.trash;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/// Local recycle bin for deleted instances, saves, backups, mods, maps, and schematics.
///
/// Deletions move either a directory tree or a single file (including symlinks,
/// without following them) into `<root>/.trash/<kind>-<stamp>-<uid>-<name>/` with
/// a `manifest.json` naming the original path. Directory entries keep their files
/// directly inside the entry directory (for backward compatibility); single-file
/// entries store their payload under `payload/<filename>` and record `"payload"`
/// in `manifest.json`.
///
/// Same-volume moves are atomic; across volumes the payload is copied to a sibling
/// temporary path first and only renamed into place after the copy completes.
/// [#canRestore] is the single authoritative predicate for whether an entry's
/// underlying payload is still present and contained within its trash entry.
@NotNullByDefault
public final class MindustryTrashService {

    /// Manifest file inside every trash entry.
    public static final String MANIFEST = "manifest.json";

    /// Subdirectory holding the payload for single-file trash entries.
    private static final String PAYLOAD_DIR = "payload";

    /// Timestamp format for trash directories.
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneId.systemDefault());

    private final Path trashRoot;

    /// Creates a service under one root.
    ///
    /// @param root root that owns `.trash/`
    public MindustryTrashService(Path root) {
        this.trashRoot = root.toAbsolutePath().normalize().resolve(".trash");
    }

    /// Returns the `.trash` directory managed by this service.
    public Path getTrashRoot() {
        return trashRoot;
    }

    /// Conflict resolution policy when restoring an entry whose original path already exists.
    public enum RestoreConflictPolicy {
        /// Refuse to overwrite and throw an [IOException].
        FAIL,
        /// Leave the existing file/directory untouched and keep the trash entry.
        SKIP,
        /// Replace the existing file/directory safely (rolling back if the move fails).
        OVERWRITE
    }

    /// Outcome of restoring a single trash entry.
    public enum RestoreOutcome {
        /// Entry was restored to its original path and removed from trash.
        RESTORED,
        /// Entry was skipped because its original path already exists and policy is [RestoreConflictPolicy#SKIP].
        SKIPPED_CONFLICT,
        /// Entry could not be restored because its payload was missing from disk.
        MISSING_PAYLOAD
    }

    /// Ordering options for listing trash entries.
    public enum SortOrder {
        /// Newest deleted entries first (default).
        NEWEST_FIRST,
        /// Oldest deleted entries first.
        OLDEST_FIRST,
        /// Alphabetical by original file/directory name (case-insensitive).
        NAME_ASC
    }

    /// One trash entry.
    ///
    /// @param directory           entry directory inside `.trash/`
    /// @param original            original path before deletion
    /// @param deletedAt           deletion time
    /// @param kind                entry kind (`instance`, `save`, `backup`, `mod`, `map`, `schematic`, ...)
    /// @param payloadRelativePath relative path to payload inside `directory` for single-file entries,
    ///                            or `null` for directory entries
    /// @param hadContent          whether a directory entry had at least one child when trashed
    public record Entry(Path directory,
                        Path original,
                        Instant deletedAt,
                        String kind,
                        @Nullable String payloadRelativePath,
                        boolean hadContent) {

        /// Backward-compatible constructor for directory entries.
        public Entry(Path directory, Path original, Instant deletedAt, String kind) {
            this(directory, original, deletedAt, kind, null, true);
        }

        /// Display name of the original file or directory.
        public String displayName() {
            @Nullable Path name = original.getFileName();
            return name == null ? original.toString() : name.toString();
        }
    }

    /// Summary of a batch restore operation.
    ///
    /// @param restored        number of entries restored
    /// @param skippedConflict number of entries skipped due to existing destination
    /// @param missingPayload  number of entries whose underlying file/directory was externally removed
    /// @param errors          per-entry error messages for unexpected I/O failures
    public record BatchRestoreResult(int restored,
                                     int skippedConflict,
                                     int missingPayload,
                                     @Unmodifiable List<String> errors) {
    }

    /// Summary of a batch permanent-delete operation.
    ///
    /// @param deleted number of entries permanently removed
    /// @param errors  per-entry error messages for failures
    public record BatchDeleteResult(int deleted, @Unmodifiable List<String> errors) {
    }

    /// Moves a file or directory into `.trash/` and writes its manifest.
    ///
    /// Symlinks (including broken symlinks and symlinks to directories) are never
    /// followed and are always stored as single-file entries. If writing `manifest.json`
    /// fails after moving the source, the source is rolled back to its original path
    /// so user data is never destroyed or orphaned.
    ///
    /// @param source file or directory tree to delete
    /// @param kind   entry kind
    /// @return the created entry
    /// @throws IOException when the source does not exist or cannot be moved
    public Entry trash(Path source, String kind) throws IOException {
        Path absolute = source.toAbsolutePath().normalize();
        if (!Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("path does not exist: " + absolute);
        }
        Files.createDirectories(trashRoot);
        String safeKind = sanitizeKind(kind);
        @Nullable Path baseFileName = absolute.getFileName();
        String baseName = baseFileName == null ? "root" : sanitizeFileName(baseFileName.toString());
        String uid = UUID.randomUUID().toString().substring(0, 8);
        String name = safeKind + "-" + STAMP.format(Instant.now()) + "-" + uid + "-" + baseName;
        Path directory = trashRoot.resolve(name).normalize();
        if (!directory.startsWith(trashRoot) || directory.equals(trashRoot)) {
            throw new IOException("Refusing trash entry path outside trash root: " + directory);
        }
        int suffix = 1;
        while (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            directory = trashRoot.resolve(name + "-" + suffix++).normalize();
        }

        Instant deletedAt = Instant.now();
        if (Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS)) {
            boolean hadContent = directoryHasChildren(absolute);
            moveTree(absolute, directory);
            try {
                writeManifest(directory, absolute, safeKind, deletedAt, null, hadContent);
                return new Entry(directory, absolute, deletedAt, safeKind, null, hadContent);
            } catch (IOException ex) {
                try {
                    moveTree(directory, absolute);
                } catch (IOException rollbackEx) {
                    ex.addSuppressed(rollbackEx);
                }
                throw ex;
            }
        }

        // Single regular file or symlink: wrap inside entryDir/payload/<filename>
        // so manifest.json lives beside payload/ without colliding with the file itself.
        Path payloadDir = directory.resolve(PAYLOAD_DIR);
        Files.createDirectories(payloadDir);
        String originalName = baseFileName == null ? "file" : baseFileName.toString();
        String payloadRel = PAYLOAD_DIR + "/" + originalName;
        Path payloadTarget = payloadDir.resolve(originalName);
        boolean payloadMoved = false;
        boolean manifestWritten = false;
        try {
            moveTree(absolute, payloadTarget);
            payloadMoved = true;
            writeManifest(directory, absolute, safeKind, deletedAt, payloadRel, true);
            manifestWritten = true;
            return new Entry(directory, absolute, deletedAt, safeKind, payloadRel, true);
        } catch (IOException ex) {
            if (payloadMoved && !manifestWritten) {
                try {
                    moveTree(payloadTarget, absolute);
                    payloadMoved = false;
                } catch (IOException rollbackEx) {
                    ex.addSuppressed(rollbackEx);
                }
            }
            throw ex;
        } finally {
            // Only delete the wrapper directory if the user's payload is NOT still inside it.
            if (!manifestWritten && !payloadMoved) {
                try {
                    deleteTree(directory);
                } catch (IOException ignored) {
                }
            }
        }
    }

    /// Lists the current entries, newest first.
    ///
    /// Entries whose `manifest.json` still exists remain listed even if their
    /// underlying payload was externally deleted; callers should check [#canRestore].
    ///
    /// @return trash entries
    /// @throws IOException when the trash directory cannot be listed
    public List<Entry> list() throws IOException {
        if (!Files.isDirectory(trashRoot)) {
            return List.of();
        }
        List<Entry> entries = new ArrayList<>();
        try (Stream<Path> stream = Files.list(trashRoot)) {
            for (Path child : stream.toList()) {
                if (!Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                @Nullable Entry entry = readManifest(child);
                if (entry != null) {
                    entries.add(entry);
                }
            }
        }
        entries.sort(Comparator.comparing(Entry::deletedAt).reversed());
        return List.copyOf(entries);
    }

    /// Filters `entries` by selected `kinds` (empty set = all kinds) and sorts by `order`.
    ///
    /// @param entries source list
    /// @param kinds   selected kinds to keep (case-insensitive), or empty for all
    /// @param order   sort order
    /// @return filtered and sorted immutable list
    public @Unmodifiable List<Entry> filterAndSort(List<Entry> entries,
                                                   Set<String> kinds,
                                                   SortOrder order) {
        Set<String> normalizedKinds = new HashSet<>();
        for (String k : kinds) {
            if (!k.isBlank()) {
                normalizedKinds.add(k.trim().toLowerCase(Locale.ROOT));
            }
        }
        List<Entry> filtered = new ArrayList<>(entries.size());
        for (Entry e : entries) {
            if (normalizedKinds.isEmpty()
                    || normalizedKinds.contains(e.kind().toLowerCase(Locale.ROOT))) {
                filtered.add(e);
            }
        }
        Comparator<Entry> cmp = switch (order) {
            case NEWEST_FIRST -> Comparator.comparing(Entry::deletedAt).reversed();
            case OLDEST_FIRST -> Comparator.comparing(Entry::deletedAt);
            case NAME_ASC -> Comparator.comparing(e -> e.displayName().toLowerCase(Locale.ROOT));
        };
        filtered.sort(cmp);
        return List.copyOf(filtered);
    }

    /// Checks whether an entry's underlying payload is still present and contained
    /// inside its trash entry directory.
    ///
    /// @param entry trash entry
    /// @return `true` when the payload can be restored
    public boolean canRestore(Entry entry) {
        Path entryDir = entry.directory().toAbsolutePath().normalize();
        if (!Files.isDirectory(entryDir, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        @Nullable String payloadRel = entry.payloadRelativePath();
        if (payloadRel != null && !payloadRel.isBlank()) {
            Path payload = entryDir.resolve(payloadRel).normalize();
            if (!payload.startsWith(entryDir)
                    || payload.equals(entryDir)
                    || payload.equals(entryDir.resolve(MANIFEST))) {
                return false;
            }
            if (!Files.exists(payload, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            // Verify real parent containment so a symlinked payload/ directory cannot escape entryDir.
            try {
                Path realEntryDir = entryDir.toRealPath();
                @Nullable Path parent = payload.getParent();
                if (parent == null) {
                    return false;
                }
                Path realParent = parent.toRealPath();
                return realParent.startsWith(realEntryDir);
            } catch (IOException ex) {
                return false;
            }
        }
        if (!entry.hadContent()) {
            return true;
        }
        try (Stream<Path> children = Files.list(entryDir)) {
            return children.anyMatch(p -> !MANIFEST.equals(p.getFileName().toString()));
        } catch (IOException ex) {
            return false;
        }
    }

    /// Returns the subset of `entries` whose restoration would collide with either
    /// an already-existing file/directory on disk or an earlier restorable entry
    /// targeting the same original path within the batch.
    ///
    /// @param entries candidate entries to restore
    /// @return entries that have a destination conflict
    public @Unmodifiable List<Entry> findRestoreConflicts(List<Entry> entries) {
        List<Entry> conflicts = new ArrayList<>();
        Set<Path> seenTargets = new HashSet<>();
        for (Entry entry : entries) {
            if (!canRestore(entry)) {
                continue;
            }
            Path normTarget = entry.original().toAbsolutePath().normalize();
            boolean existsOnDisk = Files.exists(normTarget, LinkOption.NOFOLLOW_LINKS);
            boolean duplicateInBatch = !seenTargets.add(normTarget);
            if (existsOnDisk || duplicateInBatch) {
                conflicts.add(entry);
            }
        }
        return List.copyOf(conflicts);
    }

    /// Moves one entry back to its original path, failing if the destination already exists.
    ///
    /// @param entry entry returned by [#list]
    /// @throws IOException when the payload is missing, the original path already exists,
    ///                     or the move fails
    public void restore(Entry entry) throws IOException {
        RestoreOutcome outcome = restore(entry, RestoreConflictPolicy.FAIL);
        if (outcome == RestoreOutcome.MISSING_PAYLOAD) {
            throw new IOException("trash payload is missing: " + entry.directory());
        }
    }

    /// Moves one entry back to its original path using the specified conflict policy.
    ///
    /// @param entry  entry returned by [#list]
    /// @param policy how to handle an existing file or directory at `entry.original()`
    /// @return the restore outcome
    /// @throws IOException when restoring fails or `policy == FAIL` on an existing destination
    public RestoreOutcome restore(Entry entry, RestoreConflictPolicy policy) throws IOException {
        if (!canRestore(entry)) {
            return RestoreOutcome.MISSING_PAYLOAD;
        }
        Path target = entry.original().toAbsolutePath().normalize();
        @Nullable Path targetName = target.getFileName();
        if (targetName == null) {
            throw new IOException("cannot restore to filesystem root: " + target);
        }
        boolean targetExists = Files.exists(target, LinkOption.NOFOLLOW_LINKS);
        if (targetExists) {
            if (policy == RestoreConflictPolicy.FAIL) {
                throw new IOException("destination already exists: " + target);
            }
            if (policy == RestoreConflictPolicy.SKIP) {
                return RestoreOutcome.SKIPPED_CONFLICT;
            }
        }

        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        @Nullable Path backup = null;
        if (targetExists) {
            backup = target.resolveSibling(
                    ".xenon-restore-bak-" + UUID.randomUUID().toString().substring(0, 8) + "-" + targetName);
            moveTree(target, backup);
        }

        boolean restored = false;
        try {
            @Nullable String payloadRel = entry.payloadRelativePath();
            if (payloadRel != null && !payloadRel.isBlank()) {
                Path payload = entry.directory().toAbsolutePath().normalize().resolve(payloadRel).normalize();
                if (!Files.exists(payload, LinkOption.NOFOLLOW_LINKS)) {
                    rollbackBackup(backup, target);
                    backup = null;
                    return RestoreOutcome.MISSING_PAYLOAD;
                }
                moveTree(payload, target);
                restored = true;
                cleanupQuietly(entry.directory());
            } else {
                Path manifestPath = entry.directory().resolve(MANIFEST);
                byte[] manifestBytes = Files.exists(manifestPath, LinkOption.NOFOLLOW_LINKS)
                        ? Files.readAllBytes(manifestPath)
                        : null;
                Files.deleteIfExists(manifestPath);
                try {
                    moveTree(entry.directory(), target);
                    restored = true;
                } catch (IOException moveEx) {
                    if (manifestBytes != null && Files.isDirectory(entry.directory(), LinkOption.NOFOLLOW_LINKS)) {
                        try {
                            Files.write(manifestPath, manifestBytes);
                        } catch (IOException ignored) {
                        }
                    }
                    throw moveEx;
                }
            }
        } catch (NoSuchFileException missing) {
            if (!restored && backup != null) {
                rollbackBackup(backup, target);
                backup = null;
            }
            return RestoreOutcome.MISSING_PAYLOAD;
        } catch (IOException ex) {
            if (!restored && backup != null) {
                try {
                    rollbackBackup(backup, target);
                    backup = null;
                } catch (IOException rbEx) {
                    ex.addSuppressed(rbEx);
                }
            }
            throw ex;
        } finally {
            if (restored && backup != null) {
                cleanupQuietly(backup);
            }
        }
        return RestoreOutcome.RESTORED;
    }

    /// Restores multiple entries using a unified conflict policy.
    ///
    /// @param entries entries to restore
    /// @param policy  conflict resolution policy
    /// @return batch summary
    public BatchRestoreResult batchRestore(List<Entry> entries, RestoreConflictPolicy policy) {
        int restored = 0;
        int skippedConflict = 0;
        int missingPayload = 0;
        List<String> errors = new ArrayList<>();
        for (Entry entry : entries) {
            try {
                RestoreOutcome outcome = restore(entry, policy);
                switch (outcome) {
                    case RESTORED -> restored++;
                    case SKIPPED_CONFLICT -> skippedConflict++;
                    case MISSING_PAYLOAD -> missingPayload++;
                }
            } catch (IOException ex) {
                errors.add(entry.displayName() + ": " + ex.getMessage());
            }
        }
        return new BatchRestoreResult(restored, skippedConflict, missingPayload, List.copyOf(errors));
    }

    /// Permanently removes one trash entry.
    ///
    /// @param entry entry to delete
    /// @throws IOException when deletion fails
    public void deletePermanently(Entry entry) throws IOException {
        deleteTree(entry.directory());
    }

    /// Permanently removes multiple trash entries, collecting any per-entry errors.
    ///
    /// @param entries entries to remove
    /// @return batch summary
    public BatchDeleteResult batchDeletePermanently(List<Entry> entries) {
        int deleted = 0;
        List<String> errors = new ArrayList<>();
        for (Entry entry : entries) {
            try {
                deleteTree(entry.directory());
                deleted++;
            } catch (IOException ex) {
                errors.add(entry.displayName() + ": " + ex.getMessage());
            }
        }
        return new BatchDeleteResult(deleted, List.copyOf(errors));
    }

    private static void rollbackBackup(@Nullable Path backup, Path target) throws IOException {
        if (backup == null || !Files.exists(backup, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            deleteTree(target);
        }
        moveTree(backup, target);
    }

    private static void cleanupQuietly(Path path) {
        try {
            deleteTree(path);
        } catch (IOException ex) {
            Logger.LOG.warning("MindustryTrashService: non-fatal cleanup failed for "
                    + path + ": " + ex.getMessage());
        }
    }

    private static void writeManifest(Path directory,
                                      Path original,
                                      String kind,
                                      Instant deletedAt,
                                      @Nullable String payloadRel,
                                      boolean hadContent) throws IOException {
        JsonObject json = new JsonObject();
        json.addProperty("original", original.toString());
        json.addProperty("kind", kind);
        json.addProperty("deletedAt", deletedAt.toString());
        json.addProperty("hadContent", hadContent);
        if (payloadRel != null) {
            json.addProperty("payload", payloadRel);
        }
        Files.writeString(directory.resolve(MANIFEST), json.toString(), StandardCharsets.UTF_8);
    }

    private static @Nullable Entry readManifest(Path directory) {
        Path manifest = directory.resolve(MANIFEST);
        if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            JsonObject json = JsonParser.parseString(
                    Files.readString(manifest, StandardCharsets.UTF_8)).getAsJsonObject();
            String original = json.get("original").getAsString();
            String kind = json.has("kind") ? json.get("kind").getAsString() : "unknown";
            Instant deletedAt = json.has("deletedAt")
                    ? Instant.parse(json.get("deletedAt").getAsString())
                    : Instant.EPOCH;
            @Nullable String payloadRel = json.has("payload") && !json.get("payload").isJsonNull()
                    ? json.get("payload").getAsString()
                    : null;
            boolean hadContent = !json.has("hadContent") || json.get("hadContent").getAsBoolean();
            return new Entry(directory, Path.of(original), deletedAt, kind, payloadRel, hadContent);
        } catch (Exception ex) {
            Logger.LOG.warning("MindustryTrashService: skipping unreadable manifest "
                    + manifest + ": " + ex.getMessage());
            return null;
        }
    }

    private static boolean directoryHasChildren(Path dir) throws IOException {
        try (Stream<Path> s = Files.list(dir)) {
            return s.findAny().isPresent();
        }
    }

    private static String sanitizeKind(String raw) {
        String trimmed = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        String cleaned = sb.toString().replaceAll("^_+|_+$", "");
        return cleaned.isEmpty() ? "item" : cleaned;
    }

    private static String sanitizeFileName(String raw) {
        String cleaned = raw.replaceAll("[^a-zA-Z0-9._-]", "_");
        while (cleaned.contains("..")) {
            cleaned = cleaned.replace("..", "_");
        }
        return cleaned.isEmpty() ? "item" : cleaned;
    }

    private static void moveTree(Path source, Path target) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
            return;
        } catch (AtomicMoveNotSupportedException | DirectoryNotEmptyException ignored) {
            // Fall through to plain move or cross-volume staged copy.
        }
        try {
            Files.move(source, target);
            return;
        } catch (IOException crossVolume) {
            // Cross-volume fallback: copy into sibling temp first, then rename, then delete source.
            Path staging = target.resolveSibling(
                    ".xenon-move-tmp-" + UUID.randomUUID().toString().substring(0, 8));
            boolean moved = false;
            try {
                copyTreeNoFollow(source, staging);
                try {
                    Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(staging, target);
                }
                moved = true;
            } finally {
                if (!moved) {
                    cleanupQuietly(staging);
                }
            }
            deleteTree(source);
        }
    }

    private static void copyTreeNoFollow(Path source, Path target) throws IOException {
        if (Files.isSymbolicLink(source)) {
            Files.createSymbolicLink(target, Files.readSymbolicLink(source));
            return;
        }
        if (!Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            Files.copy(source, target, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES);
            return;
        }
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Path rel = source.relativize(dir);
                Files.createDirectories(target.resolve(rel));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path dst = target.resolve(source.relativize(file));
                if (attrs.isSymbolicLink()) {
                    Files.createSymbolicLink(dst, Files.readSymbolicLink(file));
                } else {
                    Files.copy(file, dst, LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void deleteTree(Path path) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(path);
            return;
        }
        Files.walkFileTree(path, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.deleteIfExists(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, @Nullable IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.deleteIfExists(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
