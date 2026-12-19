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
package determination.xenon.mindustry.install;

import determination.xenon.mindustry.DataLease;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.migrate.InstanceDataMigration;
import determination.xenon.mindustry.migrate.InstanceDataMigration.Category;
import determination.xenon.mindustry.migrate.InstanceDataMigration.Request;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.Set;

import static determination.xenon.util.i18n.I18n.i18n;

/// Captures the two launch targets shown to the user. Both phases run off the FX thread.
/// Never carry an open file lock across an interactive confirmation or a download.
@NotNullByDefault
public record MigrationPlan(String sourceId, String targetId, Request request,
                            @Unmodifiable Set<Category> conflicts) {
    public MigrationPlan {
        conflicts = Set.copyOf(conflicts);
    }

    /// The default includes campaign metadata, controls, player identity and external assets.
    public record Selection(@Unmodifiable Set<Category> categories, boolean freshIdentity, boolean overwrite) {
        public Selection {
            categories = Set.copyOf(categories);
        }

        public static Selection full() {
            return new Selection(EnumSet.allOf(Category.class), false, false);
        }
    }

    /// The target may be a prospective isolated instance with no directory yet.
    public static MigrationPlan preview(XenonGameRepository repo, MindustryVersion source,
                                        MindustryVersion target, Selection selection) throws IOException {
        if (selection.categories().isEmpty()) throw new IOException(i18n("xenon.mindustry.migrate.select"));
        Path sourceRoot = repo.getVersionRoot(source);
        Path targetRoot = repo.getVersionRoot(target);
        Path from = DataLease.canonical(MindustryLaunchSaveService.resolveLaunchDataDir(sourceRoot, source));
        Path to = DataLease.canonical(MindustryLaunchSaveService.resolveLaunchDataDir(targetRoot, target));
        if (from.startsWith(to) || to.startsWith(from)) {
            throw new IOException(i18n("xenon.mindustry.migrate.overlap"));
        }
        Request request = new Request(sourceRoot, from, targetRoot, to,
                selection.categories(), selection.overwrite(), selection.freshIdentity());
        try (var lease = acquire(request)) {
            prepare(request, source, target);
            return new MigrationPlan(sourceRoot.getFileName().toString(), targetRoot.getFileName().toString(),
                    request, InstanceDataMigration.conflicts(request));
        }
    }

    /// Revalidate after confirmation, including switches between ZIPs in the same instance.
    public InstanceDataMigration.Result execute(XenonGameRepository repo) throws IOException {
        try (var lease = acquire(request)) {
            MindustryVersion source = repo.get(sourceId).orElseThrow(MigrationPlan::changed);
            MindustryVersion target = repo.get(targetId).orElseThrow(MigrationPlan::changed);
            if (!repo.getVersionRoot(source).equals(request.sourceVersionRoot())
                    || !repo.getVersionRoot(target).equals(request.targetVersionRoot())
                    || !Files.isDirectory(request.targetVersionRoot())) {
                throw changed();
            }
            prepare(request, source, target);
            if (!conflicts.equals(InstanceDataMigration.conflicts(request))) throw changed();
            return InstanceDataMigration.runLeased(request, null);
        }
    }

    private static DataLease acquire(Request request) throws IOException {
        return DataLease.acquire(request.sourceVersionRoot(), request.sourceDataDir(),
                request.targetVersionRoot(), request.targetDataDir());
    }

    private static void prepare(Request request, MindustryVersion source, MindustryVersion target) throws IOException {
        ensure(request.sourceVersionRoot(), source, request.sourceDataDir());
        ensure(request.targetVersionRoot(), target, request.targetDataDir());
        if (!Files.isDirectory(request.sourceVersionRoot())
                || request.overwrite() && !Files.isDirectory(request.sourceDataDir())) {
            throw changed();
        }
    }

    private static void ensure(Path root, MindustryVersion version, Path expected) throws IOException {
        if (!DataLease.canonical(MindustryLaunchSaveService.resolveLaunchDataDir(root, version)).equals(expected)
                || !DataLease.canonical(MindustryLaunchSaveService.ensureLaunchDataDir(root, version)).equals(expected)) {
            throw changed();
        }
    }

    private static IOException changed() {
        return new IOException(i18n("xenon.mindustry.migrate.changed"));
    }
}
