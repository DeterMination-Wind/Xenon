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
package determination.xenon.mindustry.migrate;

import determination.xenon.mindustry.DataLease;
import determination.xenon.mindustry.save.DataTransaction;
import determination.xenon.mindustry.trash.MindustryTrashService;
import determination.xenon.util.platform.OperatingSystem;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;

/// Unified cross-instance resource copy engine shared by Mods, Saves, Maps, and Schematics.
///
/// Supports three explicit copy modes:
/// - [CopyMode#FILL]: copies only items missing from the target directory; never overwrites
///   an existing or concurrently created target file.
/// - [CopyMode#UPDATE]: copies selected items, moving any colliding target file into the
///   target instance's [MindustryTrashService] before atomic replacement.
/// - [CopyMode#OVERWRITE]: stages all selected files first, moves every existing resource of
///   the same [ResourceKind] in the target directory into [MindustryTrashService], and then
///   atomically publishes the staged files (rolling back on failure).
///
/// Every copied file is streamed to a unique `.part` sibling, verified against the source
/// file's size and last-modified timestamp before and after streaming, and published atomically.
@NotNullByDefault
public final class CrossInstanceResourceCopyService {

    private static final int BUFFER_SIZE = 64 * 1024;
    private static final boolean CASE_INSENSITIVE_FS =
            OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS
                    || OperatingSystem.CURRENT_OS == OperatingSystem.MACOS;

    private CrossInstanceResourceCopyService() {
    }

    /// Supported Mindustry resource kinds for cross-instance copying.
    public enum ResourceKind {
        /// Mods (`mods/*.jar`, `mods/*.zip`).
        MODS("mods", "mod", List.of(".jar", ".zip")),
        /// Saves (`saves/*.msav`).
        SAVES("saves", "save", List.of(".msav")),
        /// Custom maps (`maps/*.msav`).
        MAPS("maps", "map", List.of(".msav")),
        /// Schematics (`schematics/*.msch`).
        SCHEMATICS("schematics", "schematic", List.of(".msch"));

        private final String subDirName;
        private final String trashKind;
        private final List<String> extensions;

        ResourceKind(String subDirName, String trashKind, List<String> extensions) {
            this.subDirName = subDirName;
            this.trashKind = trashKind;
            this.extensions = extensions;
        }

        /// Subdirectory name under a Mindustry data directory.
        public String subDirName() {
            return subDirName;
        }

        /// Entry kind label stored in [MindustryTrashService].
        public String trashKind() {
            return trashKind;
        }

        /// Resolves this resource kind's directory under an instance data directory.
        public Path resolveDir(Path dataDir) {
            return dataDir.resolve(subDirName);
        }

        /// Returns `true` when `path` is a non-symlink regular file matching this kind's extensions.
        public boolean matchesFile(Path path) {
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            @Nullable Path fileName = path.getFileName();
            if (fileName == null) {
                return false;
            }
            String lower = fileName.toString().toLowerCase(Locale.ROOT);
            for (String ext : extensions) {
                if (lower.endsWith(ext)) {
                    return true;
                }
            }
            return false;
        }
    }

    /// Copy mode controlling how existing files in the target directory are handled.
    public enum CopyMode {
        /// Copy missing items only; skip existing filenames without touching them.
        FILL,
        /// Copy selected items; move colliding target items to recycle bin before replacing.
        UPDATE,
        /// Move all existing target items of the same kind to recycle bin, then write selected items.
        OVERWRITE
    }

    /// Immutable dry-run copy plan suitable for previewing before execution.
    public record CopyPlan(Path sourceDir,
                           Path targetDir,
                           ResourceKind kind,
                           CopyMode mode,
                           @Unmodifiable List<Path> toCopy,
                           @Unmodifiable List<Path> toReplace,
                           @Unmodifiable List<Path> toSkip,
                           @Unmodifiable List<Path> toEvict,
                           long totalBytes) {

        /// Total number of source files that will be written to `targetDir`.
        public int totalToWrite() {
            return toCopy.size() + toReplace.size();
        }
    }

    /// Summary returned after executing a [CopyPlan].
    public record CopyResult(CopyMode mode,
                             int copiedCount,
                             int replacedCount,
                             int skippedCount,
                             int evictedCount,
                             @Unmodifiable List<MindustryTrashService.Entry> trashedEntries,
                             @Unmodifiable List<String> failures) {

        /// Whether every planned item completed without error.
        public boolean isSuccess() {
            return failures.isEmpty();
        }
    }

    /// Builds a dry-run [CopyPlan] without modifying the filesystem.
    public static CopyPlan plan(Path sourceDir,
                                Path targetDir,
                                ResourceKind kind,
                                List<Path> selectedFiles,
                                CopyMode mode) throws IOException {
        Objects.requireNonNull(sourceDir, "sourceDir");
        Objects.requireNonNull(targetDir, "targetDir");
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(selectedFiles, "selectedFiles");
        Objects.requireNonNull(mode, "mode");

        Path normSource = sourceDir.toAbsolutePath().normalize();
        Path normTarget = targetDir.toAbsolutePath().normalize();
        if (isSameDirectory(normSource, normTarget)) {
            throw new IllegalArgumentException("Source and target directories must differ: " + normSource);
        }

        Map<String, Path> uniqueSelected = new LinkedHashMap<>();
        for (Path raw : selectedFiles) {
            Path normalized = raw.toAbsolutePath().normalize();
            if (!normSource.equals(normalized.getParent())) {
                throw new IllegalArgumentException("Selected file is outside source directory: " + normalized);
            }
            if (!kind.matchesFile(normalized)) {
                continue;
            }
            String key = fileNameKey(normalized.getFileName().toString());
            uniqueSelected.putIfAbsent(key, normalized);
        }

        List<Path> existingTargetFiles = listMatchingFiles(normTarget, kind);
        Map<String, Path> targetByName = new LinkedHashMap<>();
        for (Path targetFile : existingTargetFiles) {
            targetByName.put(fileNameKey(targetFile.getFileName().toString()), targetFile);
        }

        List<Path> toCopy = new ArrayList<>();
        List<Path> toReplace = new ArrayList<>();
        List<Path> toSkip = new ArrayList<>();
        List<Path> toEvict = mode == CopyMode.OVERWRITE ? new ArrayList<>(existingTargetFiles) : List.of();
        long totalBytes = 0L;

        for (Map.Entry<String, Path> entry : uniqueSelected.entrySet()) {
            String key = entry.getKey();
            Path src = entry.getValue();
            boolean existsInTarget = targetByName.containsKey(key);
            switch (mode) {
                case FILL -> {
                    if (existsInTarget) {
                        toSkip.add(src);
                    } else {
                        toCopy.add(src);
                        totalBytes += Files.size(src);
                    }
                }
                case UPDATE -> {
                    if (existsInTarget) {
                        toReplace.add(src);
                    } else {
                        toCopy.add(src);
                    }
                    totalBytes += Files.size(src);
                }
                case OVERWRITE -> {
                    toCopy.add(src);
                    totalBytes += Files.size(src);
                }
            }
        }

        return new CopyPlan(
                normSource,
                normTarget,
                kind,
                mode,
                List.copyOf(toCopy),
                List.copyOf(toReplace),
                List.copyOf(toSkip),
                List.copyOf(toEvict),
                totalBytes);
    }

    private static boolean isSameDirectory(Path normSource, Path normTarget) throws IOException {
        if (normSource.equals(normTarget)) {
            return true;
        }
        if (CASE_INSENSITIVE_FS && normSource.toString().equalsIgnoreCase(normTarget.toString())) {
            return true;
        }
        if (Files.exists(normSource) && Files.exists(normTarget)) {
            if (Files.isSameFile(normSource, normTarget)) {
                return true;
            }
            return normSource.toRealPath().equals(normTarget.toRealPath());
        }
        return false;
    }

    /// Executes a previously computed [CopyPlan], moving any replaced or evicted target files
    /// into a [MindustryTrashService] rooted at `targetTrashRoot`.
    public static CopyResult execute(CopyPlan plan, Path targetTrashRoot) throws IOException {
        try (var lease = DataLease.acquire(plan.sourceDir().getParent(), plan.targetDir().getParent())) {
            return executeLeased(plan, targetTrashRoot);
        }
    }

    /// Used when materializing an archive or taking a snapshot requires the same leases.
    public static CopyResult executeLeased(CopyPlan plan, Path targetTrashRoot) throws IOException {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(targetTrashRoot, "targetTrashRoot");

        if (isSameDirectory(plan.sourceDir(), plan.targetDir())) {
            throw new IllegalArgumentException("Source and target directories must differ: " + plan.sourceDir());
        }
        DataTransaction.check(plan.sourceDir().getParent());
        DataTransaction.check(plan.targetDir().getParent());
        if (Files.isSymbolicLink(plan.sourceDir()) || Files.isSymbolicLink(plan.targetDir())) {
            throw new IOException("Cannot copy linked resource directories");
        }
        if (plan.mode() == CopyMode.OVERWRITE && plan.toCopy().isEmpty()) {
            throw new IOException("No valid resources selected");
        }
        Files.createDirectories(plan.targetDir());
        MindustryTrashService trash = new MindustryTrashService(targetTrashRoot);

        return switch (plan.mode()) {
            case FILL -> executeFill(plan);
            case UPDATE -> executeUpdate(plan, trash);
            case OVERWRITE -> executeOverwrite(plan, trash);
        };
    }

    private static CopyResult executeFill(CopyPlan plan) {
        int copied = 0;
        int skipped = plan.toSkip().size();
        List<String> failures = new ArrayList<>();

        for (Path src : plan.toCopy()) {
            String name = src.getFileName().toString();
            Path dst = plan.targetDir().resolve(name);
            if (Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) {
                skipped++;
                continue;
            }
            Path part = null;
            try {
                part = stageVerifiedPart(src, plan.targetDir(), name);
                atomicPublishNoReplace(part, dst);
                part = null;
                copied++;
            } catch (FileAlreadyExistsException raced) {
                deleteQuietly(part);
                skipped++;
            } catch (IOException ex) {
                deleteQuietly(part);
                failures.add(name + ": " + messageOf(ex));
            }
        }
        return new CopyResult(CopyMode.FILL, copied, 0, skipped, 0, List.of(), List.copyOf(failures));
    }

    private static CopyResult executeUpdate(CopyPlan plan, MindustryTrashService trash) {
        int copied = 0;
        int replaced = 0;
        List<MindustryTrashService.Entry> trashed = new ArrayList<>();
        List<String> failures = new ArrayList<>();

        List<Path> ordered = new ArrayList<>(plan.toCopy().size() + plan.toReplace().size());
        ordered.addAll(plan.toCopy());
        ordered.addAll(plan.toReplace());

        int missing = plan.toCopy().size();
        for (Path src : ordered) {
            boolean newFile = missing-- > 0;
            String name = src.getFileName().toString();
            Path dst = plan.targetDir().resolve(name);
            Path part = null;
            MindustryTrashService.Entry trashedOld = null;
            try {
                part = stageVerifiedPart(src, plan.targetDir(), name);
                if (newFile) {
                    atomicPublishNoReplace(part, dst);
                    part = null;
                    copied++;
                    continue;
                }
                if (!plan.kind().matchesFile(dst)) throw new IOException("Destination changed: " + dst);
                trashedOld = trash.trash(dst, plan.kind().trashKind());
                atomicPublishNoReplace(part, dst);
                part = null;
                trashed.add(trashedOld);
                replaced++;
            } catch (IOException ex) {
                deleteQuietly(part);
                if (trashedOld != null) {
                    try {
                        trash.restore(trashedOld, MindustryTrashService.RestoreConflictPolicy.FAIL);
                    } catch (IOException rollbackEx) {
                        ex.addSuppressed(rollbackEx);
                    }
                }
                failures.add(name + ": " + messageOf(ex));
            }
        }
        return new CopyResult(CopyMode.UPDATE, copied, replaced, 0, 0,
                List.copyOf(trashed), List.copyOf(failures));
    }

    private static CopyResult executeOverwrite(CopyPlan plan, MindustryTrashService trash) {
        List<Path> stagedSources = new ArrayList<>(plan.toCopy().size());
        List<Path> stagedParts = new ArrayList<>(plan.toCopy().size());
        List<String> failures = new ArrayList<>();

        for (Path src : plan.toCopy()) {
            String name = src.getFileName().toString();
            try {
                Path part = stageVerifiedPart(src, plan.targetDir(), name);
                stagedSources.add(src);
                stagedParts.add(part);
            } catch (IOException ex) {
                failures.add(name + ": " + messageOf(ex));
            }
        }
        if (!failures.isEmpty()) {
            for (Path part : stagedParts) {
                deleteQuietly(part);
            }
            return new CopyResult(CopyMode.OVERWRITE, 0, 0, 0, 0, List.of(), List.copyOf(failures));
        }

        List<MindustryTrashService.Entry> evicted = new ArrayList<>();
        try {
            List<Path> liveTargets = listMatchingFiles(plan.targetDir(), plan.kind());
            if (!liveTargets.equals(plan.toEvict())) {
                throw new IOException("Destination contents changed since preview");
            }
            for (Path existing : liveTargets) {
                evicted.add(trash.trash(existing, plan.kind().trashKind()));
            }
        } catch (IOException ex) {
            for (Path part : stagedParts) {
                deleteQuietly(part);
            }
            restoreAllQuietly(trash, evicted);
            failures.add("evict: " + messageOf(ex));
            return new CopyResult(CopyMode.OVERWRITE, 0, 0, 0, 0, List.of(), List.copyOf(failures));
        }

        List<Path> published = new ArrayList<>(stagedParts.size());
        for (int i = 0; i < stagedParts.size(); i++) {
            Path part = stagedParts.get(i);
            String name = stagedSources.get(i).getFileName().toString();
            Path dst = plan.targetDir().resolve(name);
            try {
                atomicPublishNoReplace(part, dst);
                published.add(dst);
            } catch (IOException ex) {
                failures.add(name + ": " + messageOf(ex));
                for (int j = i; j < stagedParts.size(); j++) {
                    deleteQuietly(stagedParts.get(j));
                }
                for (Path pub : published) {
                    deleteQuietly(pub);
                }
                restoreAllQuietly(trash, evicted);
                return new CopyResult(CopyMode.OVERWRITE, 0, 0, 0, 0, List.of(), List.copyOf(failures));
            }
        }

        return new CopyResult(CopyMode.OVERWRITE, published.size(), 0, 0, evicted.size(),
                List.copyOf(evicted), List.of());
    }

    private static void restoreAllQuietly(MindustryTrashService trash,
                                          List<MindustryTrashService.Entry> entries) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            try {
                trash.restore(entries.get(i), MindustryTrashService.RestoreConflictPolicy.FAIL);
            } catch (IOException ignored) {
            }
        }
    }

    private static Path stageVerifiedPart(Path src, Path targetDir, String fileName) throws IOException {
        if (Files.isSymbolicLink(src) || !Files.isRegularFile(src, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Source is not a regular file: " + src);
        }
        BasicFileAttributes before = Files.readAttributes(src, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        long expectedSize = before.size();
        FileTime expectedMtime = before.lastModifiedTime();

        Path part = targetDir.resolve(
                ".xenon-copy-" + UUID.randomUUID().toString().substring(0, 8) + "-" + fileName + ".part");
        boolean ok = false;
        try {
            long written = 0L;
            try (InputStream in = Files.newInputStream(src, LinkOption.NOFOLLOW_LINKS);
                 OutputStream out = Files.newOutputStream(part,
                         StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                byte[] buf = new byte[BUFFER_SIZE];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (n == 0) {
                        continue;
                    }
                    out.write(buf, 0, n);
                    written += n;
                }
            }
            long actualSize = Files.size(part);
            BasicFileAttributes after = Files.readAttributes(src, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (written != expectedSize || actualSize != expectedSize
                    || after.size() != expectedSize
                    || !after.lastModifiedTime().equals(expectedMtime)) {
                throw new IOException("Length or source stability check failed for " + fileName
                        + " (expected=" + expectedSize + ", written=" + written + ", actual=" + actualSize + ")");
            }
            ok = true;
            return part;
        } finally {
            if (!ok) {
                deleteQuietly(part);
            }
        }
    }

    private static void atomicPublishNoReplace(Path part, Path dst) throws IOException {
        try {
            Files.createLink(dst, part);
            deleteQuietly(part);
            return;
        } catch (FileAlreadyExistsException exists) {
            throw exists;
        } catch (UnsupportedOperationException | SecurityException | IOException linkUnsupported) {
            if (Files.exists(dst, LinkOption.NOFOLLOW_LINKS)) {
                throw new FileAlreadyExistsException(dst.toString());
            }
            Files.move(part, dst);
        }
    }

    /// Lists all regular non-symlink files matching `kind` in `dir`, sorted by name.
    public static @Unmodifiable List<Path> listMatchingFiles(Path dir, ResourceKind kind) throws IOException {
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(kind::matchesFile)
                    .map(p -> p.toAbsolutePath().normalize())
                    .sorted(Comparator.comparing(p -> p.getFileName().toString().toLowerCase(Locale.ROOT)))
                    .toList();
        }
    }

    private static String fileNameKey(String fileName) {
        return CASE_INSENSITIVE_FS ? fileName.toLowerCase(Locale.ROOT) : fileName;
    }

    private static void deleteQuietly(@Nullable Path path) {
        if (path == null) {
            return;
        }
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
        }
    }

    private static String messageOf(Throwable ex) {
        return ex.getMessage() == null || ex.getMessage().isBlank()
                ? ex.getClass().getSimpleName()
                : ex.getMessage();
    }
}
