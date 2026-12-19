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

import determination.xenon.mindustry.download.ProgressCallback;
import determination.xenon.mindustry.playtime.MindustryPlaytimeStore;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import determination.xenon.mindustry.DataLease;
import determination.xenon.mindustry.save.DataTransaction;
import determination.xenon.mindustry.save.FullDataBackup;
import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import determination.xenon.mindustry.uuid.SanitizedSettings;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/// Copies user content between two Mindustry instances.
///
/// Categories map onto the files Mindustry and the launcher keep for one
/// instance: saves (including launcher backups), mods (enabled and disabled
/// archives), schematics, local maps, `settings.bin`, and the launcher's
/// playtime log. Nonempty categories are preserved by default. Overwrite
/// replaces each selected tree in full, including removals.
///
/// The class only takes paths so it stays usable from XenonCore; the UI
/// resolves instances through the repository before calling it.
@NotNullByDefault
public final class InstanceDataMigration {

    /// Content groups that can be copied between instances.
    public enum Category {
        /// `saves/`, including the launcher's `saves/backups/` snapshots.
        SAVES,
        /// `mods/`, including archives disabled with the `.disabled` suffix.
        MODS,
        /// `schematics/`.
        SCHEMATICS,
        /// `maps/` (custom map files).
        MAPS,
        /// Campaign progress, slot names, player identity, server list and preferences.
        SETTINGS,
        /// The launcher's `xenon-playtime.jsonl` in the version root.
        PLAYTIME
    }

    /// One migration request.
    ///
    /// @param sourceVersionRoot instance root of the source instance
    /// @param sourceDataDir     effective data directory of the source instance
    /// @param targetVersionRoot instance root of the target instance
    /// @param targetDataDir     effective data directory of the target instance
    /// @param categories        categories to copy; an empty set copies nothing
    /// @param overwrite         whether same-named files in the target are replaced
    public record Request(Path sourceVersionRoot, Path sourceDataDir,
                          Path targetVersionRoot, Path targetDataDir,
                          Set<Category> categories, boolean overwrite, boolean freshIdentity) {
        public Request(Path sourceVersionRoot, Path sourceDataDir, Path targetVersionRoot, Path targetDataDir,
                       Set<Category> categories, boolean overwrite) {
            this(sourceVersionRoot, sourceDataDir, targetVersionRoot, targetDataDir, categories, overwrite, false);
        }

        public Request {
            categories = Set.copyOf(categories);
        }
    }

    /// Per-category copy statistics of one run.
    ///
    /// @param copied  files written, keyed by category
    /// @param skipped files left untouched because the target already had them
    public record Result(Map<Category, Integer> copied, Map<Category, Integer> skipped) {

        /// Total number of files written.
        public int totalCopied() {
            return copied.values().stream().mapToInt(Integer::intValue).sum();
        }

        /// Total number of files skipped because they already existed.
        public int totalSkipped() {
            return skipped.values().stream().mapToInt(Integer::intValue).sum();
        }
    }

    private InstanceDataMigration() {
    }

    /// Runs one migration.
    ///
    /// @param request  what to copy and where
    /// @param progress optional callback receiving `(filesDone, filesTotal)`
    /// @return per-category statistics
    /// @throws IOException when source and target are the same location, or a copy fails
    public static Result run(Request request, @Nullable ProgressCallback progress) throws IOException {
        try (var lease = DataLease.acquire(request.sourceVersionRoot(), request.sourceDataDir(),
                request.targetVersionRoot(), request.targetDataDir())) {
            return runLeased(request, progress);
        }
    }

    private static List<String> roots(Category category) {
        return switch (category) {
            case SAVES -> List.of("saves", "assetCache", "replays");
            case MODS -> List.of("mods");
            case SCHEMATICS -> List.of("schematics");
            case MAPS -> List.of("maps");
            case SETTINGS -> List.of("settings.bin", "settings_backup.bin", "settings_backups",
                    "settings-backups", "server_list.json");
            case PLAYTIME -> List.of(MindustryPlaytimeStore.FILE_NAME);
        };
    }

    /// Saves and settings form one generation. In preserve mode skip both on either conflict.
    public static Set<Category> conflicts(Request request) {
        Set<Category> conflicts = EnumSet.noneOf(Category.class);
        for (Category category : request.categories()) {
            Path base = category == Category.PLAYTIME ? request.targetVersionRoot() : request.targetDataDir();
            if (roots(category).stream().anyMatch(name -> {
                Path file = base.resolve(name);
                if (!Files.isDirectory(file)) return !Files.notExists(file);
                try (var stream = Files.list(file)) {
                    return stream.findAny().isPresent();
                } catch (IOException failed) {
                    return true;
                }
            })) conflicts.add(category);
        }
        if (conflicts.contains(Category.SETTINGS) || conflicts.contains(Category.SAVES)) {
            conflicts.add(Category.SAVES);
            conflicts.add(Category.SETTINGS);
            conflicts.retainAll(request.categories());
        }
        return conflicts;
    }

    /// Used when the caller also materializes the launch ZIP under the same lease.
    public static Result runLeased(Request request, @Nullable ProgressCallback progress) throws IOException {
        Path source = DataLease.canonical(request.sourceDataDir());
        Path target = DataLease.canonical(request.targetDataDir());
        if (target.startsWith(source) || source.startsWith(target)) {
            throw new IOException("Source and target data directories overlap");
        }
        DataTransaction.check(source);
        Set<Category> categories = EnumSet.noneOf(Category.class);
        categories.addAll(request.categories());
        Map<Category, Integer> copied = new EnumMap<>(Category.class);
        Map<Category, Integer> skipped = new EnumMap<>(Category.class);
        for (Category category : categories) {
            copied.put(category, 0);
            skipped.put(category, 0);
        }
        Set<Category> existing = conflicts(request);
        if (request.overwrite() && !existing.isEmpty()) {
            FullDataBackup.protect(request.targetVersionRoot(), target, "migration");
            if (existing.contains(Category.PLAYTIME)) {
                Path journal = request.targetVersionRoot().resolve(MindustryPlaytimeStore.FILE_NAME);
                Path folder = Files.createDirectories(request.targetVersionRoot()
                        .resolve(FullDataBackup.DIRECTORY).resolve("playtime"));
                Path saved = Files.createTempFile(folder, "before-migration-", ".jsonl");
                Files.copy(journal, saved, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                if (Files.mismatch(journal, saved) != -1) throw new IOException("Playtime backup mismatch");
            }
        }
        Set<Category> blocked = request.overwrite() ? Set.of() : existing;
        List<PlannedCopy> planned = plan(request, categories);
        if (categories.contains(Category.SETTINGS) && !blocked.contains(Category.SETTINGS)) {
            var settings = MindustrySettingsBin.readForUpdate(source);
            if (settings.isEmpty() && Files.isDirectory(source.resolve("saves"))) {
                throw new IOException("Missing source settings.bin");
            }
        }
        try (DataTransaction tx = new DataTransaction(target)) {
            Path stage = tx.stage(target);
            Path journal = tx.stage(request.targetVersionRoot());
            int done = 0;
            for (PlannedCopy item : planned) {
                Category category = item.category();
                if (blocked.contains(category)) {
                    skipped.merge(category, 1, Integer::sum);
                } else {
                    Path out = category == Category.PLAYTIME ? journal.resolve(MindustryPlaytimeStore.FILE_NAME)
                            : stage.resolve(request.targetDataDir().relativize(item.target()));
                    Files.createDirectories(out.getParent());
                    if (category == Category.SETTINGS && request.freshIdentity()) {
                        if (out.endsWith("settings.bin")) {
                            var kept = SanitizedSettings.filter(MindustrySettingsBin.readForUpdate(source)).values();
                            if (!kept.isEmpty()) MindustrySettingsBin.writeFile(out, kept);
                        }
                        if (!Files.exists(out)) skipped.merge(category, 1, Integer::sum);
                        else copied.merge(category, 1, Integer::sum);
                    } else {
                        if (Files.isSymbolicLink(item.source())) throw new IOException("Linked data: " + item.source());
                        Files.copy(item.source(), out);
                        if (Files.mismatch(item.source(), out) != -1) throw new IOException("Source changed: " + item.source());
                        copied.merge(category, 1, Integer::sum);
                    }
                }
                report(progress, ++done, planned.size());
            }
            if (Files.exists(stage.resolve("settings.bin"))) {
                MindustrySettingsBin.readForUpdate(stage);
                if (!request.freshIdentity()) {
                    Files.copy(stage.resolve("settings.bin"), stage.resolve("settings_backup.bin"));
                }
            }
            if (!request.overwrite() && !existing.containsAll(conflicts(request))) {
                throw new IOException("Migration destination changed");
            }
            for (Category category : categories) {
                if (blocked.contains(category)) continue;
                for (String name : roots(category)) {
                    boolean history = category == Category.PLAYTIME;
                    Path base = history ? request.targetVersionRoot() : target;
                    Path dest = base.resolve(name);
                    boolean emptyFolder = Files.isDirectory(dest) && !Files.isSymbolicLink(dest)
                            && !conflicts(request).contains(category);
                    tx.replace(base, history ? journal : stage, name, request.overwrite() || emptyFolder);
                }
            }
            tx.commit();
        }
        return new Result(Map.copyOf(copied), Map.copyOf(skipped));
    }

    private record PlannedCopy(Path source, Path target, Category category) {
    }

    /// Builds the copy list for one request.
    private static List<PlannedCopy> plan(Request request, Set<Category> categories) throws IOException {
        List<PlannedCopy> out = new ArrayList<>();
        for (Category category : categories) {
            switch (category) {
                case SAVES -> {
                    for (String name : roots(category)) {
                        planTree(request.sourceDataDir().resolve(name), request.targetDataDir().resolve(name), category, out);
                    }
                }
                case MODS -> planTree(request.sourceDataDir().resolve("mods"),
                        request.targetDataDir().resolve("mods"), category, out);
                case SCHEMATICS -> planTree(request.sourceDataDir().resolve("schematics"),
                        request.targetDataDir().resolve("schematics"), category, out);
                case MAPS -> planTree(request.sourceDataDir().resolve("maps"),
                        request.targetDataDir().resolve("maps"), category, out);
                case SETTINGS -> {
                    Path servers = request.sourceDataDir().resolve("server_list.json");
                    if (Files.isRegularFile(servers)) out.add(new PlannedCopy(servers,
                            request.targetDataDir().resolve("server_list.json"), category));
                    Path source = request.sourceDataDir().resolve("settings.bin");
                    if (Files.isRegularFile(source)) {
                        out.add(new PlannedCopy(source,
                                request.targetDataDir().resolve("settings.bin"), Category.SETTINGS));
                    }
                }
                case PLAYTIME -> {
                    Path source = request.sourceVersionRoot().resolve(MindustryPlaytimeStore.FILE_NAME);
                    if (Files.isRegularFile(source)) {
                        out.add(new PlannedCopy(source,
                                request.targetVersionRoot().resolve(MindustryPlaytimeStore.FILE_NAME),
                                Category.PLAYTIME));
                    }
                }
                default -> throw new IllegalStateException("Unhandled category " + category);
            }
        }
        return out;
    }

    /// Adds every regular file under `sourceDir` to the copy list.
    private static void planTree(Path sourceDir, Path targetDir, Category category,
                                 List<PlannedCopy> out) throws IOException {
        if (!Files.isDirectory(sourceDir)) {
            return;
        }
        for (Path source : listFiles(sourceDir)) {
            out.add(new PlannedCopy(source, targetDir.resolve(sourceDir.relativize(source)), category));
        }
    }

    /// Lists every regular file under `directory`.
    private static List<Path> listFiles(Path directory) throws IOException {
        try (Stream<Path> stream = Files.walk(directory)) {
            List<Path> files = new ArrayList<>();
            Path base = DataLease.canonical(directory);
            for (Path path : stream.toList()) {
                if (Files.isSymbolicLink(path) || !DataLease.canonical(path).startsWith(base)) {
                    throw new IOException("Linked migration data: " + path);
                }
                if (Files.isRegularFile(path)) files.add(path);
            }
            return files;
        }
    }

    /// Reports progress while staging files.
    private static void report(@Nullable ProgressCallback progress, int done, int total) {
        if (progress != null && total > 0) {
            progress.onProgress(Math.min(done, total), total);
        }
    }
}
