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
import com.jfoenix.controls.JFXDialogLayout;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.DataLease;
import determination.xenon.mindustry.save.FullDataBackup;
import determination.xenon.mindustry.modpack.XenonModpackPacker;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.migrate.CrossInstanceResourceCopyService.ResourceKind;
import determination.xenon.mindustry.save.BackupSummary;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.mindustry.save.MindustrySaveArchive;
import determination.xenon.mindustry.save.SaveBackupNotes;
import determination.xenon.mindustry.save.SaveBackupService;
import determination.xenon.mindustry.save.SaveFileReader;
import determination.xenon.mindustry.trash.MindustryTrashService;
import determination.xenon.task.Schedulers;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.FXUtils;
import determination.xenon.ui.SVG;
import determination.xenon.ui.construct.AdvancedListItem;
import determination.xenon.ui.construct.DialogCloseEvent;
import determination.xenon.ui.construct.MessageDialogPane;
import determination.xenon.ui.construct.PageAware;
import determination.xenon.util.DataSizeUnit;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/// Per-instance Mindustry data archive selector.
@NotNullByDefault
public final class MindustrySaveListPane extends BorderPane implements PageAware {

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final XenonGameRepository repository;
    private final MindustryVersion version;
    private final Path versionRoot;
    private final Path archivesDir;
    private final Label status = new Label();
    private final Label launchStatus = new Label();
    private final VBox listBox = new VBox(2);
    private List<MindustrySaveArchive> allArchives = List.of();
    private final ResourceListShell paginationShell;

    /// Bound on the FX thread. Each asynchronous operation captures its own target.
    private SaveBackupService backupService;

    /// Live text filter over the visible backups.
    private final TextField backupFilter = new TextField();

    /// Status label for the backup list.
    private final Label backupStatus = new Label();

    /// Backup rows host.
    private final VBox backupBox = new VBox(2);

    /// Last scanned backup list before filtering.
    private volatile List<BackupSummary> allBackups = List.of();

    /// Notified after the launch target (selected save archive) changed.
    private final @Nullable Runnable onLaunchTargetChanged;

    public MindustrySaveListPane(XenonGameRepository repository, MindustryVersion version, Path versionRoot) {
        this(repository, version, versionRoot, null);
    }

    /// Creates the save pane for one instance.
    ///
    /// @param repository            repository that owns the instance
    /// @param version               instance being managed
    /// @param versionRoot           instance root that holds `saves-archives/`
    /// @param onLaunchTargetChanged callback after the selected launch archive
    ///                              changed, so dependent tabs can re-resolve
    ///                              their effective data directory
    public MindustrySaveListPane(XenonGameRepository repository, MindustryVersion version, Path versionRoot,
                                 @Nullable Runnable onLaunchTargetChanged) {
        this.onLaunchTargetChanged = onLaunchTargetChanged;
        this.repository = repository;
        this.version = version;
        this.versionRoot = versionRoot;
        this.archivesDir = MindustryLaunchSaveService.archivesDir(versionRoot);
        this.backupService = currentBackupService();
        setPadding(new Insets(12));

        Label title = new Label(i18n("xenon.mindustry.save.title"));
        title.getStyleClass().add("title");
        Label hint = new Label(i18n("xenon.mindustry.save.hint", archivesDir.toString()));
        hint.setWrapText(true);

        JFXButton refresh = FXUtils.newRaisedButton(i18n("button.refresh"));
        refresh.setOnAction(e -> reload());
        JFXButton importArchive = FXUtils.newRaisedButton(i18n("xenon.mindustry.save.import"));
        importArchive.setOnAction(e -> chooseAndImport());
        JFXButton openFolder = FXUtils.newRaisedButton(i18n("folder.saves"));
        openFolder.setOnAction(e -> FXUtils.openFolder(archivesDir));
        JFXButton clearLaunch = FXUtils.newRaisedButton(i18n("xenon.mindustry.save.launch.clear"));
        clearLaunch.setOnAction(e -> setLaunchSave(null));
        JFXButton cloud = FXUtils.newRaisedButton(i18n("xenon.cloud.title"));
        cloud.setOnAction(e -> MdtbbsCloudSaveDialog.show(version, versionRoot));
        JFXButton copySaves = FXUtils.newRaisedButton(i18n("xenon.mindustry.save.copy_to_instance"));
        copySaves.setOnAction(e -> copySavesToInstance());

        JFXButton snapshots = FXUtils.newRaisedButton(i18n("xenon.snapshot.title"));
        snapshots.setOnAction(e -> showSnapshots());
        JFXButton exportZip = FXUtils.newRaisedButton(i18n("xenon.snapshot.zip"));
        exportZip.setOnAction(e -> exportPrivate(false));
        JFXButton privatePack = FXUtils.newRaisedButton(i18n("xenon.snapshot.private"));
        privatePack.setOnAction(e -> exportPrivate(true));
        FlowPane toolbar = new FlowPane(8, 6, refresh, importArchive, snapshots, exportZip, privatePack,
                copySaves, cloud, openFolder, clearLaunch);
        if (Files.isDirectory(versionRoot.resolve(".trash"))) {
            JFXButton legacy = new JFXButton(i18n("xenon.snapshot.legacy"));
            legacy.setOnAction(e -> MindustryTrashDialog.show(null, versionRoot));
            toolbar.getChildren().add(legacy);
        }
        toolbar.setAlignment(Pos.CENTER_LEFT);

        VBox header = new VBox(6, title, hint, toolbar, launchStatus, status);
        header.setPadding(new Insets(0, 0, 8, 0));
        setTop(header);

        ScrollPane scroll = new ScrollPane(listBox);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        FXUtils.smoothScrolling(scroll);
        this.paginationShell = new ResourceListShell(scroll, this::renderArchivesPage);

        VBox all = new VBox(10, scroll, buildBackupSection());
        VBox.setVgrow(scroll, Priority.ALWAYS);
        setCenter(all);
        setBottom(paginationShell.getFooterBar());

        reload();
        reloadBackups();
    }

    /// Whether the constructor's first scan is still the current snapshot.
    private boolean firstShow = true;

    /// Rescans archives and backups whenever the tab becomes active.
    ///
    /// The game writes new `.msav` files and the launcher's own auto-backup
    /// runs after an exit, so a cached list went stale as soon as the user
    /// switched tabs and came back. The constructor already ran the first
    /// scan, so the first activation is skipped.
    @Override
    public void onPageShown() {
        if (firstShow) {
            firstShow = false;
            return;
        }
        reload();
        reloadBackups();
    }

    /// Copies all `.msav` save files in this instance's `saves/` directory to another instance.
    private void copySavesToInstance() {
        Path savesDir = backupService.getSavesDir();
        Schedulers.io().execute(() -> {
            List<Path> files = new ArrayList<>();
            if (Files.isDirectory(savesDir)) {
                try (DirectoryStream<Path> stream = Files.newDirectoryStream(savesDir)) {
                    for (Path entry : stream) {
                        if (Files.isRegularFile(entry) && entry.getFileName().toString()
                                .toLowerCase(Locale.ROOT).endsWith(".msav")) {
                            files.add(entry);
                        }
                    }
                } catch (IOException ex) {
                    LOG.warning("Failed to list saves in " + savesDir, ex);
                    Platform.runLater(() -> Controllers.dialog(
                            ex.getMessage(), i18n("message.error"), MessageDialogPane.MessageType.ERROR));
                    return;
                }
            }
            Platform.runLater(() -> {
                if (files.isEmpty()) {
                    Controllers.showToast(i18n("xenon.mindustry.save.copy_empty"));
                    return;
                }
                MindustryResourceCopyDialog.show(savesDir, ResourceKind.SAVES, files, null);
            });
        });
    }

    private void reload() {
        status.setText(i18n("xenon.mindustry.save.loading"));
        listBox.getChildren().clear();
        Schedulers.io().execute(() -> {
            try {
                List<MindustrySaveArchive> archives = MindustryLaunchSaveService.listArchives(versionRoot);
                Platform.runLater(() -> populate(archives));
            } catch (IOException ex) {
                LOG.warning("Failed to scan Mindustry save archives", ex);
                Platform.runLater(() -> status.setText(
                        i18n("xenon.mindustry.save.failed") + " " + ex.getMessage()));
            }
        });
    }

    /// Builds the local `saves/backups/` section: toolbar, filter, rows.
    ///
    /// @return section root
    private javafx.scene.Node buildBackupSection() {
        Label title = new Label(i18n("xenon.mindustry.backup.title"));
        title.getStyleClass().add("title");

        JFXButton backupNow = FXUtils.newRaisedButton(i18n("xenon.mindustry.backup.now"));
        backupNow.setOnAction(e -> backupAllSaves());
        JFXButton refresh = FXUtils.newRaisedButton(i18n("button.refresh"));
        refresh.setOnAction(e -> reloadBackups());
        JFXButton openFolder = FXUtils.newRaisedButton(i18n("xenon.mindustry.backup.open"));
        openFolder.setOnAction(e -> FXUtils.openFolder(backupService.getBackupsDir()));

        backupFilter.setPromptText(i18n("xenon.mindustry.backup.filter"));
        backupFilter.textProperty().addListener((obs, old, value) -> rebuildBackupList());
        HBox.setHgrow(backupFilter, Priority.ALWAYS);

        HBox toolbar = new HBox(8, backupNow, refresh, openFolder, backupFilter);
        toolbar.setAlignment(Pos.CENTER_LEFT);
        return new VBox(6, title, toolbar, backupStatus, backupBox);
    }

    /// Scans `saves/backups/` and repopulates the list.
    private void reloadBackups() {
        SaveBackupService selectedService = backupService;
        backupStatus.setText(i18n("xenon.mindustry.backup.loading"));
        Schedulers.io().execute(() -> {
            try {
                List<BackupSummary> backups = selectedService.listBackups();
                Platform.runLater(() -> {
                    if (selectedService != backupService) return;
                    allBackups = backups;
                    rebuildBackupList();
                });
            } catch (IOException ex) {
                LOG.warning("Failed to scan save backups", ex);
                Platform.runLater(() -> {
                    if (selectedService == backupService) {
                        backupStatus.setText(i18n("xenon.mindustry.backup.failed") + " " + ex.getMessage());
                    }
                });
            }
        });
    }

    /// Rebuilds visible backup rows from the last scan and the filter text.
    private void rebuildBackupList() {
        String query = backupFilter.getText() == null
                ? ""
                : backupFilter.getText().trim().toLowerCase(Locale.ROOT);
        List<BackupSummary> visible = new ArrayList<>();
        for (BackupSummary backup : allBackups) {
            if (matchesBackup(backup, query)) {
                visible.add(backup);
            }
        }
        backupBox.getChildren().clear();
        if (visible.isEmpty()) {
            Label empty = new Label(i18n("xenon.mindustry.backup.empty"));
            empty.setPadding(new Insets(6));
            backupBox.getChildren().add(empty);
        } else {
            for (BackupSummary backup : visible) {
                backupBox.getChildren().add(buildBackupRow(backup));
            }
        }
        backupStatus.setText(i18n("xenon.mindustry.backup.count", visible.size()));
    }

    /// Whether a backup matches the filter by slot name, timestamp or note.
    ///
    /// @param backup backup row
    /// @param query  lowercase query, empty for "everything"
    /// @return `true` when the row should be visible
    private static boolean matchesBackup(BackupSummary backup, String query) {
        if (query.isEmpty()) return true;
        if (backup.slotName().toLowerCase(Locale.ROOT).contains(query)) return true;
        if (backup.fileName().toLowerCase(Locale.ROOT).contains(query)) return true;
        @Nullable String note = backup.note();
        if (note != null && note.toLowerCase(Locale.ROOT).contains(query)) return true;
        return backup.takenAt() != null
                && STAMP.format(backup.takenAt()).toLowerCase(Locale.ROOT).contains(query);
    }

    /// Builds one backup row with restore / note / delete actions.
    ///
    /// @param backup backup row
    /// @return row node
    private AdvancedListItem buildBackupRow(BackupSummary backup) {
        AdvancedListItem item = new AdvancedListItem();
        item.setLeftIcon(SVG.ARCHIVE);
        item.setTitle(backup.slotName() + "  ·  "
                + (backup.takenAt() == null ? backup.fileName() : STAMP.format(backup.takenAt())));
        String size = backup.size() < 0 ? "?" : DataSizeUnit.format(backup.size());
        @Nullable String note = backup.note();
        item.setSubtitle(note == null
                ? i18n("xenon.mindustry.backup.subtitle", size, backup.fileName())
                : i18n("xenon.mindustry.backup.subtitle.note", size, backup.fileName(), note));

        HBox actions = new HBox(4);
        JFXButton restore = FXUtils.newRaisedButton(i18n("xenon.mindustry.backup.restore"));
        restore.setOnAction(e -> confirmRestoreBackup(backup));
        JFXButton editNote = FXUtils.newRaisedButton(i18n("xenon.mindustry.backup.note"));
        editNote.setOnAction(e -> editNote(backup, note));
        JFXButton delete = FXUtils.newRaisedButton(i18n("button.delete"));
        delete.setOnAction(e -> deleteBackup(backup));
        actions.getChildren().setAll(restore, editNote, delete);
        item.setRightGraphic(actions);
        return item;
    }

    /// Backs up every live save, skipping ones already backed up unchanged.
    private void exportPrivate(boolean pack) {
        Path data = backupService.getSavesDir().getParent();
        Controllers.confirm(i18n("xenon.snapshot.privacy", data), i18n("message.warning"),
                MessageDialogPane.MessageType.WARNING, () -> {
                    String extension = pack ? ".xenon" : ".zip";
                    FileChooser chooser = new FileChooser();
                    chooser.setTitle(i18n(pack ? "xenon.snapshot.private" : "xenon.snapshot.zip"));
                    chooser.setInitialFileName(version.getId() + "-backup" + extension);
                    chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter(extension, "*" + extension));
                    File output = FXUtils.showSaveDialog(chooser, Controllers.getStage());
                    if (output == null) return;
                    snapshotJob(data, () -> {
                        if (pack) {
                            determination.xenon.mindustry.uuid.MindustrySettingsBin.readForUpdate(data);
                            XenonModpackPacker.pack(repository, version, output.toPath(),
                                    XenonModpackPacker.ExportMonitor.NONE, false);
                        } else {
                            FullDataBackup.exportZip(data, output.toPath());
                        }
                    });
                }, () -> {});
    }

    @FunctionalInterface
    private interface SnapshotJob {
        void run() throws IOException;
    }

    private void snapshotJob(Path data, SnapshotJob job) {
        setDisable(true);
        Schedulers.io().execute(() -> {
            try (var lease = DataLease.acquire(versionRoot, data)) {
                if (!data.equals(MindustryLaunchSaveService.ensureLaunchDataDir(versionRoot, version))) {
                    throw new IOException(i18n("xenon.mindustry.launch.data_busy"));
                }
                job.run();
                Platform.runLater(() -> {
                    Controllers.showToast(i18n("message.success"));
                    refreshSelection();
                });
            } catch (IOException | RuntimeException failed) {
                Platform.runLater(() -> showError(failed));
            } finally {
                Platform.runLater(() -> setDisable(false));
            }
        });
    }

    private void showSnapshots() {
        Path data = backupService.getSavesDir().getParent();
        Schedulers.io().execute(() -> {
            try {
                List<Path> snapshots = FullDataBackup.list(versionRoot, data);
                Platform.runLater(() -> snapshotDialog(data, snapshots));
            } catch (IOException failed) {
                Platform.runLater(() -> showError(failed));
            }
        });
    }

    private void snapshotDialog(Path data, List<Path> snapshots) {
        JFXDialogLayout dialog = new JFXDialogLayout();
        dialog.setHeading(new Label(i18n("xenon.snapshot.title")));
        Label hint = new Label(i18n("xenon.snapshot.scope", data));
        hint.setWrapText(true);
        TextField keep = new TextField(Integer.toString(version.getAutoBackupKeep()));
        TextField budget = new TextField(Integer.toString(version.getBackupBudgetMiB()));
        keep.setPrefColumnCount(4);
        budget.setPrefColumnCount(6);
        JFXButton save = FXUtils.newRaisedButton(i18n("button.save"));
        save.setOnAction(e -> {
            try {
                int count = Integer.parseInt(keep.getText());
                int size = Integer.parseInt(budget.getText());
                if (count < 1 || size < 1) throw new NumberFormatException();
                dialog.fireEvent(new DialogCloseEvent());
                snapshotJob(data, () -> {
                    int oldCount = version.getAutoBackupKeep();
                    int oldSize = version.getBackupBudgetMiB();
                    version.setAutoBackupKeep(count);
                    version.setBackupBudgetMiB(size);
                    try {
                        repository.save(version);
                    } catch (IOException | RuntimeException failure) {
                        version.setAutoBackupKeep(oldCount);
                        version.setBackupBudgetMiB(oldSize);
                        throw failure;
                    }
                });
            } catch (NumberFormatException invalid) {
                Controllers.showToast(i18n("xenon.snapshot.positive"));
            }
        });
        VBox rows = new VBox(8, hint, new HBox(8, new Label(i18n("xenon.snapshot.keep")), keep,
                new Label("MiB"), budget, save));
        for (Path snapshot : snapshots) {
            String name = snapshot.getFileName().toString();
            Label label = new Label(formatInstant(Instant.ofEpochMilli(Long.parseLong(name.substring(0, 13))))
                    + "  ·  " + i18n("xenon.snapshot." + name.split("-")[1]));
            JFXButton restore = FXUtils.newRaisedButton(i18n("xenon.mindustry.backup.restore"));
            restore.setOnAction(e -> Controllers.confirm(i18n("xenon.snapshot.replace", snapshot, data),
                    i18n("message.warning"), MessageDialogPane.MessageType.WARNING, () -> {
                        dialog.fireEvent(new DialogCloseEvent());
                        snapshotJob(data, () -> FullDataBackup.restore(versionRoot, data, snapshot));
                    }, () -> {}));
            JFXButton pin = FXUtils.newRaisedButton(i18n(Files.exists(snapshot.resolve("pinned"))
                    ? "xenon.snapshot.unpin" : "xenon.snapshot.pin"));
            pin.setOnAction(e -> {
                dialog.fireEvent(new DialogCloseEvent());
                snapshotJob(data, () -> {
                    Path flag = snapshot.resolve("pinned");
                    if (!Files.deleteIfExists(flag)) Files.createFile(flag);
                });
            });
            HBox row = new HBox(8, label, restore);
            if (name.contains("-auto-")) row.getChildren().add(pin);
            rows.getChildren().add(row);
        }
        ScrollPane scroll = new ScrollPane(rows);
        scroll.setFitToWidth(true);
        scroll.setPrefViewportHeight(340);
        dialog.setBody(scroll);
        JFXButton manual = FXUtils.newRaisedButton(i18n("xenon.snapshot.create"));
        manual.setOnAction(e -> {
            dialog.fireEvent(new DialogCloseEvent());
            snapshotJob(data, () -> FullDataBackup.manual(versionRoot, data));
        });
        JFXButton close = new JFXButton(i18n("button.close"));
        close.setOnAction(e -> dialog.fireEvent(new DialogCloseEvent()));
        dialog.setActions(manual, close);
        Controllers.dialog(dialog);
    }

    private void backupAllSaves() {
        SaveBackupService selectedService = backupService;
        Path savesDir = selectedService.getSavesDir();
        Schedulers.io().execute(() -> {
            int written = 0;
            int skipped = 0;
            List<String> failures = new ArrayList<>();
            try (var lease = DataLease.acquire(versionRoot, savesDir.getParent())) {
                if (!MindustryLaunchSaveService.ensureLaunchDataDir(versionRoot, version)
                        .equals(savesDir.getParent())) {
                    return;
                }
                if (!java.nio.file.Files.isDirectory(savesDir)) {
                    Platform.runLater(() -> Controllers.showToast(
                            i18n("xenon.mindustry.backup.none")));
                    return;
                }
                try (var stream = java.nio.file.Files.list(savesDir)) {
                    for (Path save : stream.filter(path -> path.getFileName().toString()
                            .toLowerCase(Locale.ROOT).endsWith(".msav")).toList()) {
                        try {
                            SaveBackupService.BackupResult result =
                                    selectedService.backupWithResult(SaveFileReader.readHeaderLenient(save));
                            if (result.skipped()) {
                                skipped++;
                            } else {
                                written++;
                            }
                        } catch (IOException unreadable) {
                            // One corrupt or locked save must not stop the batch.
                            failures.add(save.getFileName() + " " + unreadable.getMessage());
                            LOG.warning("Skipping unreadable save " + save.getFileName(), unreadable);
                        }
                    }
                }
                int finalWritten = written;
                int finalSkipped = skipped;
                Platform.runLater(() -> {
                    String report = i18n("xenon.backup.counts", finalWritten, finalSkipped, failures.size());
                    if (failures.isEmpty()) Controllers.showToast(report);
                    else Controllers.dialog(report + "\n" + String.join("\n", failures),
                            i18n("message.warning"), MessageDialogPane.MessageType.WARNING);
                    reloadBackups();
                });
            } catch (IOException ex) {
                Platform.runLater(() -> showError(ex));
            }
        });
    }

    /// Computes a pre-flight restore plan and asks the user to confirm before overwriting.
    ///
    /// @param backup backup to restore
    private void confirmRestoreBackup(BackupSummary backup) {
        SaveBackupService selectedService = backupService;
        Path target = selectedService.getSavesDir().resolve(backup.slotName() + SaveBackupService.MSAV_EXT);
        Schedulers.io().execute(() -> {
            try {
                SaveBackupService.RestorePlan plan = selectedService.planRestore(backup.file(), target);
                Platform.runLater(() -> {
                    if (selectedService == backupService) showRestorePlanDialog(backup, plan);
                });
            } catch (IOException ex) {
                Platform.runLater(() -> showError(ex));
            }
        });
    }

    /// Displays the restore pre-flight summary, affected files, time delta, and snapshot notice.
    private void showRestorePlanDialog(BackupSummary backup, SaveBackupService.RestorePlan plan) {
        JFXDialogLayout layout = new JFXDialogLayout();
        layout.setHeading(new Label(i18n("xenon.mindustry.backup.restore.plan.title")));

        Label summary = new Label(i18n("xenon.mindustry.backup.restore.plan.summary",
                backup.fileName(), plan.overwrittenCount(), plan.addedCount(), plan.deletedCount()));
        summary.setWrapText(true);

        VBox rows = new VBox(6);
        for (SaveBackupService.RestoreEntry entry : plan.entries()) {
            rows.getChildren().add(buildRestorePlanRow(entry));
        }
        ScrollPane scroll = new ScrollPane(rows);
        scroll.setFitToWidth(true);
        scroll.setPrefViewportHeight(160);

        VBox body = new VBox(8, summary);
        if (plan.hasOverwrites()) {
            Label snapshotHint = new Label(i18n("xenon.mindustry.backup.restore.plan.snapshot_hint"));
            snapshotHint.setWrapText(true);
            body.getChildren().add(snapshotHint);
        }
        body.getChildren().add(scroll);
        body.setPadding(new Insets(0, 0, 8, 0));
        layout.setBody(body);

        JFXButton confirm = new JFXButton(i18n("xenon.mindustry.backup.restore.plan.confirm"));
        confirm.getStyleClass().add("dialog-accept");
        confirm.setOnAction(event -> {
            layout.fireEvent(new DialogCloseEvent());
            executeRestoreBackup(backup, plan.target());
        });
        JFXButton cancel = new JFXButton(i18n("button.cancel"));
        cancel.getStyleClass().add("dialog-cancel");
        cancel.setOnAction(event -> layout.fireEvent(new DialogCloseEvent()));
        layout.setActions(confirm, cancel);

        Controllers.dialog(layout);
    }

    /// Builds one entry row inside the restore pre-flight dialog.
    private static VBox buildRestorePlanRow(SaveBackupService.RestoreEntry entry) {
        String actionLabel = i18n("xenon.mindustry.backup.restore.plan.action."
                + entry.action().name().toLowerCase(Locale.ROOT));
        Label title = new Label("[" + actionLabel + "]  " + entry.relativePath());
        title.getStyleClass().add("title-label");

        String detailText;
        if (entry.action() == SaveBackupService.RestoreAction.OVERWRITE) {
            String backupStamp = formatInstant(entry.backupModifiedAt());
            String currentStamp = formatInstant(entry.currentModifiedAt());
            String deltaText = formatDelta(entry.modifiedTimeDelta());
            detailText = i18n("xenon.mindustry.backup.restore.plan.entry.overwrite",
                    backupStamp, currentStamp, deltaText);
        } else if (entry.action() == SaveBackupService.RestoreAction.ADD) {
            detailText = i18n("xenon.mindustry.backup.restore.plan.entry.add",
                    formatInstant(entry.backupModifiedAt()));
        } else {
            detailText = i18n("xenon.mindustry.backup.restore.plan.entry.delete",
                    formatInstant(entry.currentModifiedAt()));
        }
        Label detail = new Label(detailText);
        detail.getStyleClass().add("subtitle-label");
        detail.setWrapText(true);

        VBox row = new VBox(2, title, detail);
        row.setPadding(new Insets(6));
        row.getStyleClass().add("community-reply");
        return row;
    }

    /// Executes the confirmed restore, automatically sending a protection snapshot to the recycle bin.
    private void executeRestoreBackup(BackupSummary backup, Path target) {
        SaveBackupService selectedService = backupService;
        if (!target.getParent().equals(selectedService.getSavesDir())) return;
        Schedulers.io().execute(() -> {
            try (var lease = DataLease.acquire(versionRoot, target.getParent().getParent())) {
                FullDataBackup.protect(versionRoot, target.getParent().getParent(), "restore-save");
                MindustryTrashService trash = new MindustryTrashService(trashRoot());
                @Nullable MindustryTrashService.Entry snapshot =
                        selectedService.restore(backup.file(), target, trash);
                boolean protectedInTrash = snapshot != null;
                Platform.runLater(() -> {
                    Controllers.showToast(i18n(protectedInTrash
                            ? "xenon.mindustry.backup.restored.snapshot"
                            : "xenon.mindustry.backup.restored.created",
                            backup.fileName()));
                    reloadBackups();
                });
            } catch (IOException ex) {
                Platform.runLater(() -> showError(ex));
            }
        });
    }

    /// Resolves the root that owns `.trash/` for pre-restore protection snapshots.
    private Path trashRoot() {
        @Nullable Path parent = repository.getVersionsRoot().getParent();
        return parent != null ? parent : versionRoot;
    }

    /// Formats a nullable timestamp for the restore plan dialog.
    private static String formatInstant(@Nullable Instant instant) {
        return instant == null ? "-" : STAMP.format(instant);
    }

    /// Formats the modification time difference (`current - backup`) for display.
    private static String formatDelta(@Nullable Duration delta) {
        if (delta == null || delta.isZero()) {
            return i18n("xenon.mindustry.backup.restore.plan.delta.same");
        }
        String span = formatDuration(delta.abs());
        return delta.isNegative()
                ? i18n("xenon.mindustry.backup.restore.plan.delta.older", span)
                : i18n("xenon.mindustry.backup.restore.plan.delta.newer", span);
    }

    /// Formats a non-negative duration as a compact human-readable span.
    private static String formatDuration(Duration duration) {
        long seconds = duration.getSeconds();
        if (seconds < 60) {
            return i18n("xenon.mindustry.backup.restore.plan.unit.seconds", Math.max(1L, seconds));
        }
        long minutes = seconds / 60;
        if (minutes < 60) {
            return i18n("xenon.mindustry.backup.restore.plan.unit.minutes", minutes);
        }
        long hours = minutes / 60;
        long remMinutes = minutes % 60;
        if (hours < 24) {
            return remMinutes == 0
                    ? i18n("xenon.mindustry.backup.restore.plan.unit.hours", hours)
                    : i18n("xenon.mindustry.backup.restore.plan.unit.hours_minutes", hours, remMinutes);
        }
        long days = hours / 24;
        long remHours = hours % 24;
        return remHours == 0
                ? i18n("xenon.mindustry.backup.restore.plan.unit.days", days)
                : i18n("xenon.mindustry.backup.restore.plan.unit.days_hours", days, remHours);
    }

    /// Edits the note of one backup.
    ///
    /// @param backup  backup row
    /// @param current current note, or `null`
    private void editNote(BackupSummary backup, @Nullable String current) {
        Controllers.prompt(i18n("xenon.mindustry.backup.note.prompt"),
                (input, handler) -> {
                    try (var lease = DataLease.acquire(versionRoot, backup.file().getParent().getParent().getParent())) {
                        new SaveBackupNotes(backup.file().getParent()).put(backup.fileName(), input);
                        handler.resolve();
                        reloadBackups();
                    } catch (IOException ex) {
                        handler.reject(ex.getMessage());
                    }
                }, current == null ? "" : current);
    }

    /// Deletes one backup file and its note.
    ///
    /// @param backup backup to delete
    private void deleteBackup(BackupSummary backup) {
        Schedulers.io().execute(() -> {
            try (var lease = DataLease.acquire(versionRoot, backup.file().getParent().getParent().getParent())) {
                new MindustryTrashService(trashRoot()).trash(backup.file(), "backup");
                new SaveBackupNotes(backup.file().getParent()).remove(backup.fileName());
                Platform.runLater(this::reloadBackups);
            } catch (IOException ex) {
                Platform.runLater(() -> showError(ex));
            }
        });
    }

    private void populate(List<MindustrySaveArchive> archives) {
        allArchives = List.copyOf(archives);
        updateLaunchStatus();
        status.setText(i18n("xenon.mindustry.save.count", allArchives.size()));
        renderArchivesPage();
    }

    private void renderArchivesPage() {
        listBox.getChildren().clear();
        List<MindustrySaveArchive> pageItems = paginationShell.slice(allArchives);
        if (pageItems.isEmpty()) {
            Label empty = new Label(i18n("xenon.mindustry.save.empty"));
            empty.setPadding(new Insets(8));
            listBox.getChildren().add(empty);
            return;
        }
        for (MindustrySaveArchive archive : pageItems) {
            listBox.getChildren().add(buildRow(archive));
        }
    }

    private AdvancedListItem buildRow(MindustrySaveArchive archive) {
        AdvancedListItem item = new AdvancedListItem();
        item.setLeftIcon(SVG.ARCHIVE);
        String fileName = archive.file().getFileName().toString();
        boolean launchSelected = fileName.equals(version.getLaunchSaveFile());
        String title = fileName;
        if (launchSelected) {
            title += "  [" + i18n("xenon.mindustry.save.launch.selected") + "]";
        }
        item.setTitle(title);
        item.setSubtitle(summary(archive));

        HBox actions = new HBox(4);
        JFXButton launch = FXUtils.newRaisedButton(launchSelected
                ? i18n("xenon.mindustry.save.launch.selected")
                : i18n("xenon.mindustry.save.launch.use"));
        launch.setDisable(launchSelected);
        launch.setOnAction(e -> {
            if (!archive.hasSettings() || archive.sectors() == 0) {
                Controllers.confirm(i18n("xenon.snapshot.partial", archive.hasSettings() ? 1 : 0, archive.sectors()),
                        i18n("message.warning"), MessageDialogPane.MessageType.WARNING,
                        () -> setLaunchSave(fileName), () -> {});
            } else {
                setLaunchSave(fileName);
            }
        });
        JFXButton delete = FXUtils.newRaisedButton(i18n("button.delete"));
        delete.setOnAction(e -> deleteArchive(fileName));
        actions.getChildren().setAll(launch, delete);
        item.setRightGraphic(actions);
        return item;
    }

    private String summary(MindustrySaveArchive archive) {
        return (!archive.hasSettings() || archive.sectors() == 0 ? i18n("xenon.snapshot.incomplete") + "  ·  " : "")
                + DataSizeUnit.format(archive.size())
                + "  ·  "
                + STAMP.format(archive.lastModified())
                + "  ·  "
                + i18n("xenon.mindustry.save.archive.contents",
                archive.maps(), archive.sectors(), archive.replays(), archive.mods());
    }

    private void chooseAndImport() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(i18n("xenon.mindustry.save.import"));
        chooser.getExtensionFilters().add(
                new FileChooser.ExtensionFilter(i18n("xenon.mindustry.save.archive"), "*.zip"));
        @Nullable File selected = FXUtils.showOpenDialog(chooser, Controllers.getStage());
        if (selected == null) {
            return;
        }

        Schedulers.io().execute(() -> {
            try (var lease = DataLease.acquire(versionRoot, MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, version))) {
                MindustrySaveArchive imported = MindustryLaunchSaveService.importArchive(versionRoot, selected.toPath());
                Platform.runLater(() -> {
                    Controllers.showToast(i18n("xenon.mindustry.save.import.done",
                            imported.file().getFileName().toString()));
                    reload();
                });
            } catch (IOException ex) {
                LOG.warning("Failed to import Mindustry save archive " + selected, ex);
                Platform.runLater(() -> showError(ex));
            }
        });
    }

    private void deleteArchive(String fileName) {
        setDisable(true);
        Schedulers.io().execute(() -> {
            try (var lease = DataLease.acquire(versionRoot, MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, version))) {
                if (fileName.equals(version.getLaunchSaveFile())) {
                    persistSelection(null);
                }
                Path archive = versionRoot.resolve(MindustryLaunchSaveService.ARCHIVES_DIR)
                        .resolve(fileName);
                if (java.nio.file.Files.exists(archive)) {
                    new MindustryTrashService(trashRoot()).trash(archive, "save");
                }
            } catch (IOException ex) {
                Platform.runLater(() -> showError(ex));
            } finally {
                Platform.runLater(this::refreshSelection);
            }
        });
    }

    private void updateLaunchStatus() {
        @Nullable String selected = version.getLaunchSaveFile();
        launchStatus.setText(selected == null || selected.isBlank()
                ? i18n("xenon.mindustry.save.launch.none")
                : i18n("xenon.mindustry.save.launch.current", selected));
    }

    private void setLaunchSave(@Nullable String fileName) {
        setDisable(true);
        Schedulers.io().execute(() -> {
            try (var lease = DataLease.acquire(versionRoot, MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, version),
                    MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, version.resolveDataDir(versionRoot), fileName))) {
                if (fileName != null && !fileName.isBlank()) {
                    Path target = MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot,
                            version.resolveDataDir(versionRoot), fileName);
                    determination.xenon.mindustry.MindustryLaunchService.checkSteamTarget(versionRoot, version, target);
                    // A changed archive is resolved explicitly on launch, never silently rebuilt.
                    if (Files.notExists(target)) {
                        MindustryLaunchSaveService.prepare(versionRoot, version.resolveDataDir(versionRoot), fileName);
                    }
                }
                persistSelection(fileName);
                Platform.runLater(() -> Controllers.showToast(i18n("message.success")));
            } catch (IOException | RuntimeException ex) {
                Platform.runLater(() -> showError(ex));
            } finally {
                Platform.runLater(this::refreshSelection);
            }
        });
    }

    /// Keep the in-memory selection consistent if the descriptor cannot be saved.
    private void persistSelection(@Nullable String fileName) throws IOException {
        @Nullable String previous = version.getLaunchSaveFile();
        version.setLaunchSaveFile(fileName);
        try {
            repository.save(version);
        } catch (IOException | RuntimeException ex) {
            version.setLaunchSaveFile(previous);
            throw ex;
        }
    }

    /// Bind manual actions to the same physical saves directory as the game.
    private SaveBackupService currentBackupService() {
        return new SaveBackupService(MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, version)
                .resolve("saves"));
    }

    /// Retire old backup rows before an asynchronous rescan of the new target.
    private void refreshSelection() {
        setDisable(false);
        SaveBackupService next = currentBackupService();
        if (!next.getSavesDir().equals(backupService.getSavesDir())) {
            backupService = next;
            allBackups = List.of();
            backupBox.getChildren().clear();
            if (onLaunchTargetChanged != null) {
                onLaunchTargetChanged.run();
            }
        }
        updateLaunchStatus();
        reload();
        reloadBackups();
    }

    private void showError(Throwable ex) {
        Controllers.dialog(ex.getMessage(), i18n("message.error"), MessageDialogPane.MessageType.ERROR);
    }
}
