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
package determination.xenon.mindustry.ui;

import com.jfoenix.controls.JFXButton;
import determination.xenon.mindustry.LaunchOptions;
import determination.xenon.mindustry.MindustryClientRuntimeRegistry;
import determination.xenon.mindustry.MindustryImportFlow;
import determination.xenon.mindustry.MindustryLaunchService;
import determination.xenon.mindustry.MindustryLogFinder;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.cloud.MindustryCloudArchiveInstaller;
import determination.xenon.mindustry.mod.MindustryCrashRecovery;
import determination.xenon.mindustry.modpack.XenonModpackPacker;
import determination.xenon.mindustry.playtime.MindustryPlaytimeStore;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.mindustry.save.SaveBackupService;
import determination.xenon.mindustry.ui.MindustryCloudArchiveService.Outcome;
import determination.xenon.mindustry.DataLease;
import determination.xenon.mindustry.save.FullDataBackup;
import determination.xenon.mindustry.uuid.SettingsRecovery;
import determination.xenon.setting.Profile;
import determination.xenon.setting.Profiles;
import determination.xenon.task.FetchTask;
import determination.xenon.task.Schedulers;
import determination.xenon.task.Task;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.FXUtils;
import determination.xenon.ui.construct.MessageDialogPane;
import determination.xenon.ui.construct.PromptDialogPane;
import determination.xenon.ui.construct.Validator;
import determination.xenon.util.TaskCancellationAction;
import determination.xenon.util.io.FileUtils;
import javafx.application.Platform;
import javafx.stage.FileChooser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/**
 * Routing helper that hands HMCL-style {@code (profile, id)} calls to the
 * Mindustry-specific UI / launch path when {@code id} matches an entry in
 * {@link XenonGameRepository}.
 *
 * <p>Patched into {@code Versions.*} and {@code GameItem} so the existing
 * HMCL UI shell keeps working for any non-Mindustry instances while
 * Mindustry instances detour to the Xenon launcher and
 * {@link MindustryVersionPage}.</p>
 */
@NotNullByDefault
public final class MindustryRoutes {
    private static final int RECENT_LINE_DISPLAY_LIMIT = 12;
    private static final Map<String, CopyOnWriteArrayList<Runnable>> MOD_PANE_REFRESH_LISTENERS =
            new ConcurrentHashMap<>();

    /// Reloads retain the original pid and timer. Instance roots distinguish
    /// same-named installations in different profiles.
    private static final Map<Path, SessionStart> ACTIVE_SESSIONS = new ConcurrentHashMap<>();

    /// Restrict a development restart to the process that requested it.
    private static final Map<Path, PendingRestart> DEV_RESTARTS = new ConcurrentHashMap<>();

    /// Cover IO before and after the runtime registry owns a live child process.
    private static final Set<Path> PREPARING = ConcurrentHashMap.newKeySet();
    private static final Map<Path, DataLease> LEASES = new ConcurrentHashMap<>();
    private static final Set<Path> FINISHING = ConcurrentHashMap.newKeySet();

    @NotNullByDefault
    private record SessionStart(long pid, Instant time) {
    }

    @NotNullByDefault
    private record PendingRestart(long pid, XenonGameRepository repository, MindustryVersion version) {
    }

    private MindustryRoutes() {}

    /**
     * True iff {@code id} matches a Mindustry version visible from the
     * currently selected Profile. The Profile-scoped lookup refreshes the
     * selected versions root, so a newly saved manifest is recognized before
     * the HMCL-facing list event arrives.
     *
     * <p>The disk fallback accepts both manifest layouts the launcher
     * has used historically: {@code <id>/version.json} (current) and
     * {@code <id>/<id>.json} (older Xenon installs).</p>
     */
    public static boolean isMindustry(@Nullable String id) {
        return isMindustry(Profiles.getSelectedProfile(), id);
    }

    /** Tests whether an id belongs to the supplied Profile's Mindustry repository. */
    public static boolean isMindustry(@Nullable Profile profile, @Nullable String id) {
        return get(profile, id).isPresent();
    }

    /** Resolves an id from the currently selected Profile. */
    public static Optional<MindustryVersion> get(@Nullable String id) {
        return get(Profiles.getSelectedProfile(), id);
    }

    /** Resolves an id without confusing duplicate ids in another Profile. */
    public static Optional<MindustryVersion> get(@Nullable Profile profile, @Nullable String id) {
        return MindustryImportFlow.findVersion(profile, id);
    }

    /** Export one Mindustry instance as a .xenon zip containing the game jar and data files. */
    public static void exportModpack(MindustryVersion version) {
        XenonGameRepository repo = MindustryImportFlow.repositoryForVersion(version);
        Path dataDir = MindustryLaunchSaveService.resolveLaunchDataDir(repo.getVersionRoot(version), version);
        Controllers.confirm(i18n("modpack.export.scope", dataDir),
                i18n("modpack.export"), MessageDialogPane.MessageType.WARNING,
                () -> chooseModpackTarget(repo, version, dataDir), () -> {});
    }

    private static void chooseModpackTarget(XenonGameRepository repo, MindustryVersion version, Path dataDir) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(i18n("modpack.export"));
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(i18n("modpack"), "*.xenon"));
        chooser.setInitialFileName(version.getId() + ".xenon");
        Path selected = FileUtils.toPath(FXUtils.showSaveDialog(chooser, Controllers.getStage()));
        if (selected == null) {
            return;
        }
        Path output = "xenon".equalsIgnoreCase(FileUtils.getExtension(selected))
                ? selected
                : selected.resolveSibling(selected.getFileName().toString() + ".xenon");

        Task<XenonModpackPacker.XenonModpackManifest> exportTask =
                new Task<XenonModpackPacker.XenonModpackManifest>() {
                    private long lastWritten;

                    @Override
                    public void execute() throws Exception {
                        java.util.function.BooleanSupplier cancelled = this::isCancelled;
                        XenonModpackPacker.ExportMonitor monitor =
                                new XenonModpackPacker.ExportMonitor() {
                                    @Override
                                    public void update(long writtenBytes, long totalBytes) {
                                        updateProgress(writtenBytes, totalBytes);
                                        FetchTask.recordDownloadedBytes(writtenBytes - lastWritten);
                                        lastWritten = writtenBytes;
                                    }

                                    @Override
                                    public boolean isCancelled() {
                                        return cancelled.getAsBoolean();
                                    }
                                };
                        if (!dataDir.equals(MindustryLaunchSaveService.resolveLaunchDataDir(
                                repo.getVersionRoot(version), version))) {
                            throw new IllegalStateException(i18n("xenon.mindustry.launch.data_busy"));
                        }
                        try (var lease = DataLease.acquire(repo.getVersionRoot(version), dataDir)) {
                            setResult(XenonModpackPacker.pack(repo, version, output, monitor, true));
                        }
                    }
                }.setName(i18n("modpack.export"));
        Task<?> export = exportTask.whenComplete(Schedulers.javafx(), (manifest, exception) -> {
            if (exception == null) {
                Controllers.showToast(i18n("message.success") + ": " + output);
                if (manifest != null && !manifest.removedSettingsKeys.isEmpty()) {
                    Controllers.showToast(i18n("modpack.export.sanitized",
                            manifest.removedSettingsKeys.size()));
                }
            } else if (exception instanceof CancellationException) {
                Controllers.showToast(i18n("message.cancelled"));
            } else {
                LOG.warning("Failed to export Xenon modpack " + output, exception);
                Controllers.dialog(exception.getMessage(),
                        i18n("message.error"), MessageDialogPane.MessageType.ERROR);
            }
        }).setName(i18n("modpack.export"));
        Controllers.taskDialog(export, i18n("modpack.export"), TaskCancellationAction.NORMAL);
    }

    /// Open the per-version Mindustry management page.
    ///
    /// @param profile the profile that owns the instance and whose list is
    ///                refreshed after a delete, or {@code null} when the page
    ///                was opened without a selected profile
    /// @param version the instance to manage
    public static void openVersionPage(@Nullable Profile profile, MindustryVersion version) {
        Controllers.navigate(new MindustryVersionPage(profile, version));
    }

    /**
     * Renames one Mindustry instance after asking for a new id.
     *
     * <p>Mindustry instances share {@code <gameDir>/versions} with HMCL's
     * Minecraft repository, but HMCL's rename only understands
     * {@code <id>.json}/{@code <id>.jar} and would leave {@code version.json}
     * pointing at the previous id and jar. The move is therefore performed on
     * the owning {@link XenonGameRepository}, which rewrites the manifest.</p>
     *
     * @param profile the Profile that owns the instance
     * @param id the current instance id
     * @return a future completed with the new instance id
     */
    public static CompletableFuture<String> renameVersion(Profile profile, String id) {
        Optional<MindustryVersion> found = get(profile, id);
        if (profile == null || found.isEmpty()) {
            CompletableFuture<String> failed = new CompletableFuture<>();
            failed.completeExceptionally(new IllegalArgumentException("Mindustry instance not found: " + id));
            return failed;
        }

        MindustryVersion version = found.get();
        String currentId = version.getId() == null || version.getId().isBlank() ? id : version.getId();
        XenonGameRepository repo = MindustryImportFlow.repositoryForVersion(version);
        repo.refresh();

        return Controllers.prompt(i18n("version.manage.rename.message"), (input, handler) -> {
            String targetId = input == null ? "" : input.trim();
            if (!XenonGameRepository.isValidId(targetId)) {
                handler.reject(i18n("install.new_game.malformed"));
                return;
            }
            if (targetId.equals(currentId)) {
                handler.resolve();
                return;
            }
            if (!targetId.equalsIgnoreCase(currentId) && repo.has(targetId)) {
                handler.reject(i18n("install.new_game.already_exists"));
                return;
            }
            handler.resolve();

            Task<?> rename = Task.supplyAsync(Schedulers.io(), () -> {
                Path root = repo.getVersionRoot(currentId);
                Path data = MindustryLaunchSaveService.resolveLaunchDataDir(root, version);
                if (!reserveEdit(root, data)) {
                    throw new IOException(i18n("xenon.mindustry.launch.data_busy"));
                }
                try {
                    if (!repo.renameVersion(currentId, targetId)) {
                        throw new IOException("Unable to rename Mindustry instance " + currentId);
                    }
                    return targetId;
                } finally {
                    finishPreparation(root, data);
                }
            }).setName(i18n("version.manage.rename"));

            rename.whenComplete(Schedulers.javafx(), (result, exception) -> {
                if (exception != null) {
                    LOG.warning("Failed to rename Mindustry instance " + currentId + " to " + targetId, exception);
                    Controllers.dialog(i18n("version.manage.rename.fail") + "\n" + messageOf(exception),
                            i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                    return;
                }
                moveModPaneRefreshListeners(currentId, targetId);
                profile.setSelectedVersion(targetId);
                Profiles.notifyVersionsChanged(profile);
                Controllers.showToast(i18n("message.success"));
            }).start();
        }, currentId,
                new Validator(i18n("install.new_game.malformed"), XenonGameRepository::isValidId),
                new Validator(i18n("install.new_game.already_exists"), name -> name != null
                        && (name.equals(currentId) || !repo.has(name))));
    }

    /// Duplicates one Mindustry instance from the HMCL version-management flow.
    ///
    /// @param profile the Profile that owns the instance
    /// @param id the source instance id
    public static void duplicateVersion(Profile profile, String id) {
        Optional<MindustryVersion> found = get(profile, id);
        if (found.isEmpty()) {
            Controllers.dialog(i18n("version.not_exist"), i18n("message.error"),
                    MessageDialogPane.MessageType.ERROR);
            return;
        }
        MindustryVersion version = found.get();
        MindustryImportFlow.repositoryForVersion(version).refresh();
        duplicateVersion(version);
    }

    /// Asks for a new instance id, then copies the instance on a background task.
    ///
    /// The instance directory is always copied. The game data checkbox is only
    /// offered when the effective data directory lives inside the instance
    /// directory; `GLOBAL`/`CUSTOM` instances share their data directory and
    /// show a hint instead. `settings.bin` follows the global
    /// duplicate-instance-settings option so duplicates can receive a fresh
    /// player identity.
    ///
    /// @param version the instance to duplicate
    public static void duplicateVersion(MindustryVersion version) {
        @Nullable String currentId = version.getId();
        if (currentId == null || currentId.isBlank()) {
            Controllers.dialog(i18n("version.not_exist"), i18n("message.error"),
                    MessageDialogPane.MessageType.ERROR);
            return;
        }

        XenonGameRepository repo = MindustryImportFlow.repositoryForVersion(version);
        repo.refresh();

        @Nullable Profile profile = Profiles.getSelectedProfile();

        String baseId = currentId + "-copy";
        String defaultId = MindustryImportFlow.uniqueId(repo, baseId);
        for (int i = 2; repo.has(defaultId); i++) {
            defaultId = MindustryImportFlow.uniqueId(repo, baseId + "-" + i);
        }

        Path versionRoot = repo.getVersionRoot(version);
        PromptDialogPane.Builder builder = new PromptDialogPane.Builder(
                i18n("xenon.mindustry.instance.duplicate.title"), (res, handler) -> {
            String targetId = ((PromptDialogPane.Builder.StringQuestion) res.get(1)).getValue();
            boolean copyData = Boolean.TRUE.equals(((PromptDialogPane.Builder.BooleanQuestion) res.get(2)).getValue());
            boolean fresh = Boolean.TRUE.equals(((PromptDialogPane.Builder.BooleanQuestion) res.get(3)).getValue());
            handler.resolve();
            if (ACTIVE_SESSIONS.containsKey(versionRoot)) {
                Controllers.showToast(i18n("xenon.mindustry.launch.data_busy"));
                return;
            }
            startDuplicateTask(profile, repo, currentId, targetId, copyData, !fresh);
        })
                .addQuestion(new PromptDialogPane.Builder.HintQuestion(
                        i18n("xenon.mindustry.instance.duplicate.prompt", version.getName())))
                .addQuestion(new PromptDialogPane.Builder.StringQuestion(null, defaultId,
                        new Validator(i18n("install.new_game.malformed"), XenonGameRepository::isValidId),
                        new Validator(i18n("install.new_game.already_exists"), name -> name != null
                                && !repo.has(name))));
        builder.addQuestion(new PromptDialogPane.Builder.BooleanQuestion(
                i18n("xenon.mindustry.instance.duplicate.data"), true));
        builder.addQuestion(new PromptDialogPane.Builder.BooleanQuestion(
                i18n("xenon.duplicate.fresh"), !determination.xenon.setting.ConfigHolder.globalConfig()
                .isDuplicateInstanceCopiesSettings()));
        Controllers.prompt(builder);
    }

    /// Runs {@link XenonGameRepository#copyVersion} off the FX thread and updates the UI.
    private static void startDuplicateTask(@Nullable Profile profile, XenonGameRepository repo,
                                           String currentId, String targetId, boolean copyData, boolean copySettings) {
        Task<MindustryVersion> copy = Task.supplyAsync(Schedulers.io(),
                        () -> repo.copyVersion(currentId, targetId, copyData, copySettings))
                .setName(i18n("xenon.mindustry.instance.duplicate.title"));
        copy.whenComplete(Schedulers.javafx(), (result, exception) -> {
            if (exception != null) {
                LOG.warning("Failed to duplicate Mindustry instance " + currentId + " to " + targetId,
                        exception);
                String message = exception.getMessage() != null
                        ? exception.getMessage()
                        : exception.toString();
                Controllers.dialog(i18n("xenon.mindustry.instance.duplicate.failed", message),
                        i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                return;
            }
            if (profile != null) {
                profile.setSelectedVersion(targetId);
                Profiles.notifyVersionsChanged(profile);
            }
            Controllers.showToast(i18n("message.success"));
        }).start();
    }

    /** Moves the mod pane refresh callbacks when an instance id changes. */
    private static void moveModPaneRefreshListeners(String from, String to) {
        if (from.equals(to)) {
            return;
        }
        CopyOnWriteArrayList<Runnable> listeners = MOD_PANE_REFRESH_LISTENERS.remove(from);
        if (listeners != null && !listeners.isEmpty()) {
            MOD_PANE_REFRESH_LISTENERS.merge(to, listeners, (existing, moved) -> {
                existing.addAllAbsent(moved);
                return existing;
            });
        }
    }

    /** Register a visible mod pane refresh callback for one Mindustry instance id. */
    public static void addModPaneRefreshListener(String id, Runnable listener) {
        MOD_PANE_REFRESH_LISTENERS
                .computeIfAbsent(id, ignored -> new CopyOnWriteArrayList<>())
                .addIfAbsent(listener);
    }

    /** Remove a previously registered mod pane refresh callback. */
    public static void removeModPaneRefreshListener(String id, Runnable listener) {
        CopyOnWriteArrayList<Runnable> listeners = MOD_PANE_REFRESH_LISTENERS.get(id);
        if (listeners == null) {
            return;
        }
        listeners.remove(listener);
        if (listeners.isEmpty()) {
            MOD_PANE_REFRESH_LISTENERS.remove(id, listeners);
        }
    }

    /// Spawns the Mindustry process for `version` via [XenonLauncher].
    ///
    /// @param version instance to launch
    public static void launch(MindustryVersion version) {
        launch(version, null);
    }

    /// Spawns the Mindustry process for `version` with an optional direct-connect
    /// server address (`host:port`).
    ///
    /// @param version              instance to launch
    /// @param directConnectAddress optional server address (`host:port`), or `null`
    public static void launch(MindustryVersion version, @Nullable String directConnectAddress) {
        XenonGameRepository repo = MindustryImportFlow.repositoryForVersion(version);
        Path versionRootCheck = repo.getVersionRoot(version);
        var guard = MindustryLaunchService.assessLaunchGuard(versionRootCheck, version);
        if (guard.requiresPrompt()) {
            String promptKey = switch (guard.status()) {
                case BE_ISOLATION_REQUIRED -> "xenon.launch.guard.be_isolation";
                case SHARED_DOWNGRADE_RISK -> guard.sharingReason()
                        == determination.xenon.mindustry.SharedDataDirectoryGuard.SharingReason.LEGACY_NO_DATA_DIR_OVERRIDE
                        ? "xenon.launch.guard.legacy_downgrade"
                        : "xenon.launch.guard.shared_downgrade";
                case SHARED_UPGRADE_RISK -> guard.sharingReason()
                        == determination.xenon.mindustry.SharedDataDirectoryGuard.SharingReason.LEGACY_NO_DATA_DIR_OVERRIDE
                        ? "xenon.launch.guard.legacy_upgrade"
                        : "xenon.launch.guard.shared_upgrade";
                case SAFE -> "";
            };
            if (!promptKey.isEmpty()) {
                String prevDesc = guard.previous() == null
                        ? "?"
                        : guard.previous().variant().getDisplayName() + " b" + guard.previous().build();
                String nextDesc = version.getVariant().getDisplayName() + " b" + version.getBuild();
                Controllers.confirm(
                        i18n(promptKey, prevDesc, nextDesc),
                        i18n("xenon.launch.guard.title"),
                        () -> launchConfirmed(repo, version, directConnectAddress),
                        null);
                return;
            }
        }
        launchConfirmed(repo, version, directConnectAddress);
    }

    private static void launchConfirmed(XenonGameRepository repo,
                                        MindustryVersion version,
                                        @Nullable String directConnectAddress) {
        Schedulers.io().execute(() -> {
            try {
                Path versionRoot = repo.getVersionRoot(version);
                Path effectiveDataDir = MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, version);
                if (!beginPreparation(versionRoot, effectiveDataDir)) {
                    return;
                }
                try {
                    MindustryLaunchService.preflight(versionRoot, version);
                    if (!syncCloudArchiveBeforeLaunch(version, versionRoot)) {
                        return;
                    }
                    if (MindustryCrashRecovery.pending(effectiveDataDir)) {
                        Platform.runLater(() -> confirmCrashRecoveryLaunch(repo, version, versionRoot,
                                effectiveDataDir, directConnectAddress));
                        return;
                    }
                    spawnClient(repo, version, versionRoot, directConnectAddress);
                } finally {
                    finishPreparation(versionRoot, effectiveDataDir);
                }
            } catch (Throwable ex) {
                LOG.warning("Mindustry launch failed", ex);
                Platform.runLater(() -> {
                    if (ex instanceof SettingsRecovery || ex instanceof MindustryLaunchSaveService.ChangedArchive) {
                        confirmRepair(repo, version, ex, directConnectAddress);
                        return;
                    }
                    if (MindustryJavaMissingPrompt.showIfMissing(ex)) {
                        return;
                    }
                    Controllers.dialog(
                            i18n("xenon.mindustry.launch.failed") + "\n\n" + ex.getMessage(),
                            i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                });
            }
        });
    }

    private static void confirmRepair(XenonGameRepository repo, MindustryVersion version, Throwable problem,
                                      @Nullable String address) {
        Path root = repo.getVersionRoot(version);
        Path data = MindustryLaunchSaveService.resolveLaunchDataDir(root, version);
        String selected = version.getLaunchSaveFile();
        String message;
        if (problem instanceof SettingsRecovery recovery) {
            if (recovery.candidate() == null) {
                Controllers.dialog(i18n("xenon.recovery.missing", recovery.preserved()),
                        i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                return;
            }
            message = i18n("xenon.recovery.confirm", recovery.before(), recovery.after(),
                    recovery.candidate(), recovery.preserved());
        } else {
            message = i18n("xenon.recovery.archive", selected, data);
        }
        java.util.function.Consumer<String> repair = action -> Schedulers.io().execute(() -> {
            try (var lease = DataLease.acquire(root, data)) {
                if (!data.equals(MindustryLaunchSaveService.resolveLaunchDataDir(root, version))) return;
                if (problem instanceof MindustryLaunchSaveService.ChangedArchive changed) changed.check(root, selected);
                if (problem instanceof SettingsRecovery recovery) {
                    if (!data.equals(recovery.directory())) return;
                    recovery.confirm();
                } else if ("keep".equals(action)) {
                    MindustryLaunchSaveService.keepRuntime(root, selected);
                } else if ("separate".equals(action)) {
                    var archive = MindustryLaunchSaveService.importArchive(root,
                            MindustryLaunchSaveService.archivesDir(root).resolve(selected));
                    version.setLaunchSaveFile(archive.file().getFileName().toString());
                    try {
                        repo.save(version);
                    } catch (IOException | RuntimeException failed) {
                        version.setLaunchSaveFile(selected);
                        throw failed;
                    }
                } else {
                    FullDataBackup.protect(root, data, "switch-zip");
                    MindustryLaunchSaveService.prepare(root, version.resolveDataDir(root), selected);
                }
            } catch (IOException failure) {
                Platform.runLater(() -> Controllers.dialog(failure.getMessage(), i18n("message.error"),
                        MessageDialogPane.MessageType.ERROR));
                return;
            }
            Platform.runLater(() -> launch(version, address));
        });
        if (problem instanceof SettingsRecovery) {
            Controllers.confirm(message, i18n("message.warning"), MessageDialogPane.MessageType.WARNING,
                    () -> repair.accept("recover"), () -> {});
        } else {
            Controllers.dialog(new MessageDialogPane.Builder(message, i18n("message.warning"),
                    MessageDialogPane.MessageType.WARNING)
                    .addAction(i18n("xenon.recovery.keep"), () -> repair.accept("keep"))
                    .addAction(i18n("xenon.recovery.separate"), () -> repair.accept("separate"))
                    .addAction(i18n("xenon.recovery.switch"), () -> repair.accept("switch"))
                    .addCancel(null).build());
        }
    }

    /// The registry covers live processes, the set covers IO before launch.
    /// Reserve both paths so two different instances sharing data cannot
    /// restore over each other while starting.
    private static boolean beginPreparation(Path root, Path dataDir) {
        if (reservePaths(root, dataDir, false)) {
            return true;
        }
        boolean busy = isReserved(root, dataDir);
        Platform.runLater(() -> Controllers.showToast(i18n(busy
                ? "xenon.mindustry.launch.data_busy" : "xenon.mindustry.launch.already_running")));
        return false;
    }

    /// A rename or delete cannot race a launch, a development restart, or
    /// a backup that may still be writing to the original instance folder.
    static boolean reserveEdit(Path root, Path dataDir) {
        return reservePaths(root, dataDir, true);
    }

    /// Only release once both the launch callback and any post-exit work have completed.
    private static void releaseIfIdle(Path root) {
        var registry = MindustryClientRuntimeRegistry.shared();
        synchronized (registry) {
            if (registry.handleFor(root) == null && !PREPARING.contains(root) && !FINISHING.contains(root)) {
                DataLease lease = LEASES.remove(root);
                if (lease != null) lease.close();
            }
        }
    }

    private static boolean isReserved(Path root, Path dataDir) {
        return PREPARING.contains(root) || PREPARING.contains(dataDir)
                || FINISHING.contains(root) || FINISHING.contains(dataDir);
    }

    private static boolean reservePaths(Path root, Path dataDir, boolean editing) {
        MindustryClientRuntimeRegistry registry = MindustryClientRuntimeRegistry.shared();
        synchronized (registry) {
            if (isReserved(root, dataDir) || (editing && ACTIVE_SESSIONS.containsKey(root))
                    || registry.handleFor(root) != null || registry.isDataDirRunning(dataDir)) {
                return false;
            }
            try {
                LEASES.put(root, DataLease.acquire(root, dataDir));
            } catch (IOException busy) {
                LOG.warning("Cannot reserve game directory " + dataDir, busy);
                return false;
            }
            PREPARING.add(root);
            PREPARING.add(dataDir);
            return true;
        }
    }

    /// Releases the reservation on failures and after a process takes ownership.
    static void finishPreparation(Path root, Path dataDir) {
        synchronized (MindustryClientRuntimeRegistry.shared()) {
            PREPARING.remove(root);
            PREPARING.remove(dataDir);
            releaseIfIdle(root);
        }
    }

    /// Restarts an instance for the development workflow.
    ///
    /// A live process is destroyed and relaunched on exit; a stopped instance
    /// is spawned directly. The relaunch skips cloud sync, automatic backups and
    /// abnormal-exit dialogs, and the playtime session keeps spanning the run.
    ///
    /// @param version instance to restart
    public static void restartForDevelopment(MindustryVersion version) {
        String id = version.getId();
        if (id == null || id.isBlank()) {
            return;
        }
        XenonGameRepository repo = MindustryImportFlow.repositoryForVersion(version);
        Path versionRoot = repo.getVersionRoot(version);
        MindustryClientRuntimeRegistry registry = MindustryClientRuntimeRegistry.shared();
        synchronized (registry) {
            MindustryClientRuntimeRegistry.RuntimeHandle handle = registry.handleFor(versionRoot);
            if (handle != null) {
                if (DEV_RESTARTS.putIfAbsent(versionRoot, new PendingRestart(handle.pid(), repo, version)) == null) {
                    handle.destroy();
                }
                return;
            }
        }
        startDevelopmentClient(repo, version, versionRoot);
    }

    /// A failed restart ends the still-open session and its backup timer.
    private static void startDevelopmentClient(XenonGameRepository repo, MindustryVersion version, Path root) {
        Schedulers.io().execute(() -> {
            try {
                Path dataDir = MindustryLaunchSaveService.resolveLaunchDataDir(root, version);
                if (!beginPreparation(root, dataDir)) {
                    if (MindustryClientRuntimeRegistry.shared().handleFor(root) == null) {
                        closePlaytimeSession(root, version.getId());
                    }
                    return;
                }
                try {
                    spawnClient(repo, version, root, null);
                } finally {
                    finishPreparation(root, dataDir);
                }
            } catch (Throwable ex) {
                closePlaytimeSession(root, version.getId());
                LOG.warning("Development restart failed", ex);
                reportDevRestartFailure(ex);
            }
        });
    }

    /// Tells the user that a development restart could not start the game.
    ///
    /// The restart runs from a process-exit callback, so there is no caller
    /// left to show the exception: without this dialog the rebuild looked like
    /// it succeeded and the game simply never came back.
    ///
    /// @param error failure raised while spawning the replacement
    private static void reportDevRestartFailure(Throwable error) {
        Platform.runLater(() -> {
            if (MindustryJavaMissingPrompt.showIfMissing(error)) {
                return;
            }
            Controllers.dialog(
                    i18n("xenon.mindustry.launch.dev_restart_failed") + "\n\n" + messageOf(error),
                    i18n("message.error"), MessageDialogPane.MessageType.ERROR);
        });
    }

    /// Whether an instance is currently being restarted by the dev workflow.
    ///
    /// @param id instance id
    /// @return whether the next exit belongs to a development restart
    public static boolean isDevRestarting(String id) {
        return id != null && DEV_RESTARTS.values().stream()
                .anyMatch(pending -> id.equals(pending.version().getId()));
    }

    /// Capture only the fields used for exit processing. A profile switch or
    /// an edit to the selected ZIP must not redirect a running session.
    static MindustryVersion exitPolicy(MindustryVersion version, Path versionRoot) {
        MindustryVersion copy = new MindustryVersion();
        copy.setId(version.getId());
        copy.setName(version.getName());
        copy.setBuild(version.getBuild());
        copy.setRepositoryRoot(versionRoot.getParent());
        copy.setDataDirPolicy(version.getDataDirPolicy());
        copy.setCustomDataDir(version.getCustomDataDir());
        copy.setLaunchSaveFile(version.getLaunchSaveFile());
        copy.setCloudMode(version.getCloudMode());
        copy.setCloudAutoSync(version.isCloudAutoSync());
        copy.bindCloudArchive(version.getCloudArchiveOwner(), version.getCloudArchiveSlotId());
        copy.setAutoBackupEnabled(version.isAutoBackupEnabled());
        copy.setAutoBackupMinMinutes(version.getAutoBackupMinMinutes());
        copy.setAutoBackupKeep(version.getAutoBackupKeep());
        copy.setBackupBudgetMiB(version.getBackupBudgetMiB());
        return copy;
    }

    /// Keep both paths reserved until the backup and any automatic upload
    /// finish. A rapid relaunch must not restore over a running upload.
    private static void finishGameData(MindustryVersion policy, Path root, Instant startedAt,
                                       MindustryClientRuntimeRegistry.Exited exit) {
        Duration elapsed = Duration.between(startedAt, Instant.now());
        Path dataDir = exit.dataDir().toAbsolutePath().normalize();
        boolean upload = canUpload(policy, root, exit);
        FINISHING.add(root);
        FINISHING.add(dataDir);
        CompletableFuture.runAsync(() -> {
            try {
                if (exit.exitCode() == 0 && !exit.terminationRequested()) {
                    FullDataBackup.automatic(root, dataDir, policy);
                }
                SaveBackupService.backupAfterExit(policy, dataDir, elapsed);
            } catch (IOException e) {
                LOG.warning("Automatic save backup failed for " + policy.getId(), e);
                Platform.runLater(() -> Controllers.dialog(i18n("xenon.backup.failed", e.getMessage()),
                        i18n("message.error"), MessageDialogPane.MessageType.ERROR));
                return;
            }
            if (upload) {
                syncCloudArchiveAfterExit(policy, root);
            }
        }, Schedulers.io()).whenComplete((unused, error) -> {
            synchronized (MindustryClientRuntimeRegistry.shared()) {
                FINISHING.remove(root);
                FINISHING.remove(dataDir);
                releaseIfIdle(root);
            }
            if (error != null) {
                LOG.warning("Post-exit tasks failed for " + policy.getId(), error);
            }
        });
    }

    /// Missing Mods after a restore require explicit attention before playing.
    /// A network outage still permits an offline launch.
    private static boolean checkCloudRestore(Path dataDir) {
        try {
            List<String> pending = MindustryCloudArchiveInstaller.pendingMods(dataDir);
            if (pending.isEmpty()) return true;
            Platform.runLater(() -> Controllers.dialog(
                    i18n("xenon.cloud.archive.missing", String.join(", ", pending)),
                    i18n("message.warning"), MessageDialogPane.MessageType.WARNING));
        } catch (IOException error) {
            Platform.runLater(() -> Controllers.dialog(
                    i18n("xenon.cloud.archive.failed", MdtbbsMessages.describe(error)),
                    i18n("message.error"), MessageDialogPane.MessageType.ERROR));
        }
        return false;
    }

    private static boolean syncCloudArchiveBeforeLaunch(MindustryVersion version, Path versionRoot) {
        Path dataDir = MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, version);
        if (!checkCloudRestore(dataDir)) return false;
        if (!version.isCloudAutoSync() || DEV_RESTARTS.containsKey(versionRoot)) {
            return true;
        }
        try {
            MindustryCloudArchiveService service = new MindustryCloudArchiveService(
                    CommunityServices.cloudSaves(), version, versionRoot);
            var result = service.preLaunch();
            if (result.outcome() == Outcome.RESTORED) {
                if (!result.missingMods().isEmpty()) {
                    Platform.runLater(() -> Controllers.dialog(
                            i18n("xenon.cloud.archive.missing", String.join(", ", result.missingMods())),
                            i18n("message.warning"), MessageDialogPane.MessageType.WARNING));
                    return false;
                }
                Platform.runLater(() -> Controllers.showToast(
                        i18n("xenon.cloud.archive.restored")));
            } else if (result.outcome() == Outcome.CONFLICT) {
                Platform.runLater(() -> Controllers.confirm(i18n("xenon.cloud.archive.conflict"),
                        i18n("xenon.cloud.title"), () -> MdtbbsCloudSaveDialog.show(version, versionRoot), null));
                return false;
            }
        } catch (IOException e) {
            LOG.warning("Cloud archive pre-launch sync failed", e);
            if (!checkCloudRestore(dataDir)) return false;
            Platform.runLater(() -> Controllers.showToast(
                    i18n("xenon.cloud.archive.failed", MdtbbsMessages.describe(e))));
        }
        return true;
    }

    /// Only upload from the same directory used by the exiting process.
    static boolean canUpload(MindustryVersion version, Path versionRoot,
                             MindustryClientRuntimeRegistry.Exited exit) {
        return exit.allowsCloudUpload() && version.isCloudAutoSync()
                && version.getCloudMode() == MindustryVersion.CloudMode.INSTANCE_ARCHIVE
                && !version.getCloudArchiveSlotId().isBlank()
                && MindustryCloudArchiveService.supportsArchive(version)
                && exit.id().equals(version.getId())
                && versionRoot.toAbsolutePath().normalize().getParent().equals(version.getRepositoryRoot())
                && MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, version)
                        .toAbsolutePath().normalize().equals(exit.dataDir().toAbsolutePath().normalize());
    }

    /// Uploads the instance archive after a normal exit.
    private static void syncCloudArchiveAfterExit(MindustryVersion version, Path versionRoot) {
        try {
            MindustryCloudArchiveService service = new MindustryCloudArchiveService(
                    CommunityServices.cloudSaves(), version, versionRoot);
            var result = service.postExit();
            if (result.outcome() == Outcome.UPLOADED) {
                Platform.runLater(() -> Controllers.showToast(
                        i18n("xenon.cloud.archive.uploaded")));
            } else if (result.outcome() == Outcome.CONFLICT) {
                Platform.runLater(() -> Controllers.showToast(
                        i18n("xenon.cloud.archive.conflict")));
            }
        } catch (IOException e) {
            LOG.warning("Cloud archive post-exit sync failed", e);
            Platform.runLater(() -> Controllers.showToast(
                    i18n("xenon.cloud.archive.failed", MdtbbsMessages.describe(e))));
        }
    }

    /// Builds launch options, materializing the save runtime as a side effect.
    ///
    /// <p>{@link MindustryLaunchService#buildLaunchOptions} validates the
    /// archive selection and runs {@link MindustryLaunchSaveService#prepare},
    /// so callers that write marker files or crash-recovery snapshots must
    /// build first: a rebuild after those writes would wipe them out.</p>
    ///
    /// @param repo repository that owns the instance
    /// @param version instance descriptor to launch
    /// @return immutable options for the client process
    /// @throws Exception when the jar, Java runtime, or save runtime cannot be prepared
    private static LaunchOptions buildClientOptions(XenonGameRepository repo,
                                                    MindustryVersion version) throws Exception {
        return buildClientOptions(repo, version, null);
    }

    private static LaunchOptions buildClientOptions(XenonGameRepository repo,
                                                    MindustryVersion version,
                                                    @Nullable String directConnectAddress) throws Exception {
        return MindustryLaunchService.buildLaunchOptions(repo, version,
                determination.xenon.mindustry.CurrentPlayerProfile.current(),
                directConnectAddress);
    }

    /// Starts the client process for already-built launch options.
    ///
    /// @param version instance descriptor that owns the process
    /// @param versionRoot instance root directory used for event routing
    /// @param opts options returned by [#buildClientOptions]
    /// @throws Exception when the runtime registry cannot start the process
    private static void startClientProcess(MindustryVersion version, Path versionRoot,
                                           LaunchOptions opts) throws Exception {
        String id = version.getId();
        MindustryVersion policy = exitPolicy(version, versionRoot);
        MindustryClientRuntimeRegistry.shared().launch(versionRoot, id, opts,
                event -> onClientEvent(versionRoot, policy, event),
                line -> LOG.info("[mindustry] " + line),
                line -> LOG.warning("[mindustry] " + line), MindustryImportFlow.repositoryForVersion(version));
    }

    /// Builds launch options and spawns the client process.
    private static void spawnClient(XenonGameRepository repo, MindustryVersion version,
                                    Path versionRoot) throws Exception {
        spawnClient(repo, version, versionRoot, null);
    }

    /// Builds launch options and spawns the client process.
    private static void spawnClient(XenonGameRepository repo, MindustryVersion version,
                                    Path versionRoot,
                                    @Nullable String directConnectAddress) throws Exception {
        LaunchOptions opts = buildClientOptions(repo, version, directConnectAddress);
        startClientProcess(version, versionRoot, opts);
    }

    /// Offers safe mode or a raw launch after an interrupted previous run.
    private static void confirmCrashRecoveryLaunch(XenonGameRepository repo, MindustryVersion version,
                                                   Path versionRoot, Path effectiveDataDir,
                                                   @Nullable String directConnectAddress) {
        Controllers.dialog(new MessageDialogPane.Builder(
                i18n("xenon.mindustry.modlist.crash.message"),
                i18n("xenon.mindustry.modlist.crash.title"),
                MessageDialogPane.MessageType.WARNING)
                .addAction(i18n("xenon.mindustry.modlist.crash.safe"),
                        () -> startSafeModeLaunch(repo, version, versionRoot, effectiveDataDir,
                                directConnectAddress))
                .addAction(i18n("xenon.mindustry.modlist.crash.asis"),
                        () -> startRawLaunch(repo, version, versionRoot, effectiveDataDir,
                                directConnectAddress))
                .addCancel(null)
                .build());
    }

    /// Snapshots and disables every mod, then launches, so the game's own
    /// recovery never runs and the launcher keeps owning the mod state.
    private static void startSafeModeLaunch(XenonGameRepository repo, MindustryVersion version,
                                            Path versionRoot, Path effectiveDataDir,
                                            @Nullable String directConnectAddress) {
        Schedulers.io().execute(() -> {
            if (!effectiveDataDir.equals(MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, version))) {
                Platform.runLater(() -> Controllers.showToast(i18n("xenon.mindustry.launch.data_busy")));
                return;
            }
            if (!beginPreparation(versionRoot, effectiveDataDir)) {
                return;
            }
            try {
                // Materialize the runtime before writing state: prepare() may
                // rebuild the data directory, which would discard a snapshot
                // (and re-extract a stale launchid.dat) written any earlier.
                LaunchOptions opts = buildClientOptions(repo, version, directConnectAddress);
                MindustryCrashRecovery.takeOver(effectiveDataDir);
                startClientProcess(version, versionRoot, opts);
                Platform.runLater(() -> Controllers.showToast(
                        i18n("xenon.mindustry.modlist.crash.safe.done")));
            } catch (Throwable ex) {
                LOG.warning("Mindustry crash-recovery safe mode failed", ex);
                Platform.runLater(() -> {
                    if (MindustryJavaMissingPrompt.showIfMissing(ex)) {
                        return;
                    }
                    Controllers.dialog(
                            i18n("xenon.mindustry.modlist.crash.safe.failed") + "\n\n" + ex.getMessage(),
                            i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                });
            } finally {
                finishPreparation(versionRoot, effectiveDataDir);
            }
        });
    }

    /// Launches with the current configuration after clearing the failed-launch
    /// marker, so the game does not mass-disable mods behind the user's back.
    private static void startRawLaunch(XenonGameRepository repo, MindustryVersion version, Path versionRoot,
                                       Path effectiveDataDir,
                                       @Nullable String directConnectAddress) {
        Schedulers.io().execute(() -> {
            if (!effectiveDataDir.equals(MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, version))) {
                Platform.runLater(() -> Controllers.showToast(i18n("xenon.mindustry.launch.data_busy")));
                return;
            }
            if (!beginPreparation(versionRoot, effectiveDataDir)) {
                return;
            }
            try {
                // Build first so a runtime rebuild cannot resurrect the
                // archive's launchid.dat after the marker was cleared.
                LaunchOptions opts = buildClientOptions(repo, version, directConnectAddress);
                Files.deleteIfExists(effectiveDataDir.resolve(MindustryCrashRecovery.LAUNCH_MARKER_NAME));
                startClientProcess(version, versionRoot, opts);
            } catch (Throwable ex) {
                LOG.warning("Mindustry launch failed", ex);
                Platform.runLater(() -> {
                    if (MindustryJavaMissingPrompt.showIfMissing(ex)) {
                        return;
                    }
                    Controllers.dialog(
                            i18n("xenon.mindustry.launch.failed") + "\n\n" + ex.getMessage(),
                            i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                });
            } finally {
                finishPreparation(versionRoot, effectiveDataDir);
            }
        });
    }

    private static void onClientEvent(Path versionRoot, MindustryVersion policy,
                                      MindustryClientRuntimeRegistry.ClientEvent event) {
        if (event instanceof MindustryClientRuntimeRegistry.Started started) {
            LOG.info("Mindustry process started: id=" + started.id() + ", pid=" + started.pid());
            CommunityServices.presence().publishPlaying(started.id(), null, null);
            if (ACTIVE_SESSIONS.putIfAbsent(versionRoot, new SessionStart(started.pid(), Instant.now())) == null) {
                openPlaytimeSession(versionRoot, started.id(), started.pid());
            }
        } else if (event instanceof MindustryClientRuntimeRegistry.AlreadyRunning alreadyRunning) {
            LOG.info("Ignored duplicate Mindustry launch request for " + alreadyRunning.id()
                    + ", pid=" + alreadyRunning.pid());
            Platform.runLater(() -> Controllers.showToast(i18n("xenon.mindustry.launch.already_running")));
        } else if (event instanceof MindustryClientRuntimeRegistry.Exited exited) {
            LOG.info("Mindustry process exited: id=" + exited.id() + ", pid=" + exited.pid()
                    + ", code=" + exited.exitCode());
            PendingRestart restart = DEV_RESTARTS.remove(versionRoot);
            if (restart != null && restart.pid() == exited.pid()) {
                releaseIfIdle(versionRoot);
                startDevelopmentClient(restart.repository(), restart.version(), versionRoot);
                return;
            }
            if (exited.reloadExit()) {
                return;
            }
            SessionStart session = closePlaytimeSession(versionRoot, exited.id());
            if (session != null) {
                finishGameData(policy, versionRoot, session.time(), exited);
            } else {
                releaseIfIdle(versionRoot);
            }
            refreshOpenModPanes(exited.id());
            if (exited.exitCode() != 0 && !exited.terminationRequested()) {
                Platform.runLater(() -> Controllers.dialog(new MessageDialogPane.Builder(
                                (exited.exitCode() == -1 ? i18n("xenon.launch.exit_unknown")
                                        : i18n("xenon.mindustry.launch.exited_abnormally", exited.exitCode()))
                                        + formatRecentLines(exited.recentLines()),
                                i18n("message.error"), MessageDialogPane.MessageType.ERROR)
                        .addAction(i18n("xenon.mindustry.launch.open_log"),
                                () -> openLastLog(exited.dataDir(), exited.launchLogFile()))
                        .ok(null)
                        .build()));
            }
        } else if (event instanceof MindustryClientRuntimeRegistry.WindowlessProcessTerminated terminated) {
            LOG.warning("Terminated windowless Mindustry process: id=" + terminated.id()
                    + ", pid=" + terminated.pid());
            DEV_RESTARTS.remove(versionRoot);
            if (!terminated.relaunching()) {
                closePlaytimeSession(versionRoot, terminated.id());
            }
            Platform.runLater(() -> {
                if (terminated.relaunching()) {
                    Controllers.showToast(i18n("xenon.mindustry.launch.windowless.relaunching"));
                } else {
                    Controllers.dialog(
                            i18n("xenon.mindustry.launch.windowless") + formatRecentLines(terminated.recentLines()),
                            i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                }
            });
        } else if (event instanceof MindustryClientRuntimeRegistry.NoVisibleWindow noWindow) {
            LOG.warning("Mindustry process has no visible window: id=" + noWindow.id()
                    + ", pid=" + noWindow.pid());
            Platform.runLater(() -> {
                MindustryClientRuntimeRegistry.RuntimeHandle handle =
                        MindustryClientRuntimeRegistry.shared().handleFor(versionRoot);
                MessageDialogPane.Builder builder = new MessageDialogPane.Builder(
                        i18n("xenon.mindustry.launch.no_window")
                                + formatRecentLines(noWindow.recentLines()),
                        i18n("xenon.mindustry.launch.no_window.title"),
                        MessageDialogPane.MessageType.WARNING)
                        .addAction(i18n("xenon.mindustry.launch.open_log"),
                                () -> openLastLog(noWindow.dataDir(), noWindow.launchLogFile()));
                if (handle != null && handle.isAlive() && handle.pid() == noWindow.pid()) {
                    builder.addAction(i18n("xenon.mindustry.launch.end_process"), handle::forceDestroy);
                }
                builder.ok(null);
                Controllers.dialog(builder.build());
            });
        } else if (event instanceof MindustryClientRuntimeRegistry.LaunchFailed failed) {
            LOG.warning("Mindustry runtime launch failed: id=" + failed.id(), failed.error());
            // A relaunch may fail before the replacement starts; close the
            // still-open session so it cannot absorb a later play run.
            closePlaytimeSession(versionRoot, failed.id());
            releaseIfIdle(versionRoot);
            if (failed.replacement()) {
                // The caller that started the original run already returned, so
                // nothing else reports this one: the game just vanished after
                // "reloading mods".
                Platform.runLater(() -> Controllers.dialog(
                        i18n("xenon.mindustry.launch.reload_failed") + "\n\n"
                                + messageOf(failed.error()),
                        i18n("message.error"), MessageDialogPane.MessageType.ERROR));
            }
        }
    }

    /// Records the start of one play session on the IO scheduler.
    ///
    /// @param versionRoot instance root that owns the playtime log
    /// @param id Mindustry instance id the session belongs to
    /// @param pid process id reported by the [MindustryClientRuntimeRegistry.Started] event
    private static void openPlaytimeSession(Path versionRoot, String id, long pid) {
        Schedulers.io().execute(() -> {
            try {
                new MindustryPlaytimeStore(versionRoot).recordStart(pid, System.currentTimeMillis());
            } catch (IOException ex) {
                LOG.warning("Failed to record Mindustry playtime start for " + id, ex);
            }
        });
    }

    /// Closes the open play session of `id` on the IO scheduler.
    ///
    /// Does nothing when no session is open and never throws.
    ///
    /// @param versionRoot instance root that owns the playtime log
    /// @param id Mindustry instance id whose session is closed
    private static @Nullable SessionStart closePlaytimeSession(Path versionRoot, String id) {
        SessionStart session = ACTIVE_SESSIONS.remove(versionRoot);
        if (session == null) {
            return null;
        }
        if (ACTIVE_SESSIONS.isEmpty()) {
            CommunityServices.presence().clearPlaying();
        }
        Schedulers.io().execute(() -> {
            try {
                new MindustryPlaytimeStore(versionRoot)
                        .recordEnd(session.pid(), System.currentTimeMillis());
            } catch (IOException ex) {
                LOG.warning("Failed to record Mindustry playtime end for " + id, ex);
            }
        });
        return session;
    }

    private static void refreshOpenModPanes(String id) {
        CopyOnWriteArrayList<Runnable> listeners = MOD_PANE_REFRESH_LISTENERS.get(id);
        if (listeners == null || listeners.isEmpty()) {
            return;
        }
        Platform.runLater(() -> {
            for (Runnable listener : listeners) {
                try {
                    listener.run();
                } catch (RuntimeException ex) {
                    LOG.warning("Mindustry mod pane refresh listener failed for " + id, ex);
                }
            }
        });
    }

    private static String formatRecentLines(List<String> recentLines) {
        if (recentLines.isEmpty()) {
            return "";
        }
        int start = Math.max(0, recentLines.size() - RECENT_LINE_DISPLAY_LIMIT);
        StringBuilder builder = new StringBuilder("\n\n")
                .append(i18n("xenon.mindustry.launch.recent_logs"));
        for (int i = start; i < recentLines.size(); i++) {
            builder.append('\n').append(recentLines.get(i));
        }
        return builder.toString();
    }

    /// Opens the best available log of the Mindustry process that just exited.
    ///
    /// The game's own `last_log.txt` is preferred; when the JVM died before
    /// Mindustry installed its file logger (or the file is missing), the
    /// launcher-captured output of this very launch is shown instead.
    private static void openLastLog(Path dataDir, @Nullable Path launchLogFile) {
        @Nullable Path log = MindustryLogFinder.resolveLog(dataDir, launchLogFile, null);
        if (log == null) {
            LOG.warning("Mindustry produced no log for data directory " + dataDir
                    + " (launcher log " + launchLogFile + ")");
            FXUtils.openFolder(dataDir);
            Controllers.showToast(i18n("xenon.mindustry.logs.last_log.missing"));
            return;
        }
        FXUtils.openFile(log);
    }

    /// Describes a failed launch without ever returning `null`.
    ///
    /// @param error failure to describe
    /// @return the exception message, or its simple class name when it has none
    private static String messageOf(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    /// Confirm + delete a Mindustry version (clears its data dir as well).
    ///
    /// After the delete succeeds the profile's version list is rebuilt on the
    /// FX thread, so a selection pointing at the removed id is re-pointed by
    /// {@link Profiles#notifyVersionsChanged(Profile)}.
    ///
    /// @param profile the profile whose list is refreshed
    /// @param version the instance to delete
    public static void deleteVersion(Profile profile, MindustryVersion version) {
        XenonGameRepository repo = MindustryImportFlow.repositoryForVersion(version);
        String id = version.getId();
        JFXButton confirm = new JFXButton(i18n("button.delete"));
        confirm.getStyleClass().add("dialog-error");
        confirm.setOnAction(e -> Schedulers.io().execute(() -> {
            try {
                Path root = repo.getVersionRoot(id);
                Path data = MindustryLaunchSaveService.resolveLaunchDataDir(root, version);
                if (!reserveEdit(root, data)) {
                    throw new IOException(i18n("xenon.mindustry.launch.data_busy"));
                }
                try {
                    repo.delete(id);
                } finally {
                    finishPreparation(root, data);
                }
                Platform.runLater(() -> {
                    Controllers.showToast(i18n("message.success"));
                    Profiles.notifyVersionsChanged(profile);
                });
            } catch (Throwable ex) {
                LOG.warning("Failed to delete Mindustry version " + version.getId(), ex);
                Platform.runLater(() -> Controllers.dialog(ex.getMessage(),
                        i18n("message.error"), MessageDialogPane.MessageType.ERROR));
            }
        }));
        Controllers.confirmAction(
                i18n("xenon.mindustry.versions.delete.confirm", version.getName()),
                i18n("message.warning"), MessageDialogPane.MessageType.WARNING, confirm);
    }
}
