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
import com.jfoenix.controls.JFXRadioButton;
import determination.xenon.mindustry.DataLease;
import determination.xenon.mindustry.MindustryImportFlow;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.migrate.CrossInstanceResourceCopyService;
import determination.xenon.mindustry.migrate.CrossInstanceResourceCopyService.CopyMode;
import determination.xenon.mindustry.migrate.CrossInstanceResourceCopyService.CopyPlan;
import determination.xenon.mindustry.migrate.CrossInstanceResourceCopyService.CopyResult;
import determination.xenon.mindustry.migrate.CrossInstanceResourceCopyService.ResourceKind;
import determination.xenon.mindustry.save.FullDataBackup;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.setting.Profiles;
import determination.xenon.task.Schedulers;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.construct.DialogCloseEvent;
import determination.xenon.ui.construct.MessageDialogPane;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.VBox;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/// Unified dialog for copying selected resources (mods, saves, maps, or schematics)
/// to another Mindustry instance with Fill / Update / Overwrite modes and live preview.
@NotNullByDefault
public final class MindustryResourceCopyDialog {

    private record TargetOption(MindustryVersion version, Path versionRoot, Path targetDir, Path trashRoot) {
        DataLease acquire(Path source) throws IOException {
            return DataLease.acquire(source.getParent(), versionRoot, targetDir.getParent());
        }

        /// Plan against the actual ZIP contents so Fill / Update can see existing resources.
        void ensureActive(ResourceKind kind) throws IOException {
            if (!Files.isDirectory(versionRoot)
                    || !MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, version)
                    .toAbsolutePath().normalize().equals(targetDir.getParent())) {
                throw new IOException(i18n("xenon.mindustry.migrate.changed"));
            }
            Path dataDir = MindustryLaunchSaveService.ensureLaunchDataDir(versionRoot, version);
            if (!kind.resolveDir(dataDir).toAbsolutePath().normalize().equals(targetDir)) {
                throw new IOException("The target archive changed during resource copy");
            }
        }

        String displayLabel() {
            String build = version.getBuild() > 0 ? " (v" + version.getBuild() + ")" : "";
            return version.getName() + build;
        }
    }

    private MindustryResourceCopyDialog() {
    }

    /// Opens the cross-instance copy dialog for the selected files.
    ///
    /// @param sourceDir     source resource directory (`mods/`, `saves/`, `maps/`, or `schematics/`)
    /// @param kind          resource kind
    /// @param selectedFiles files selected by the user inside `sourceDir`
    /// @param onCompleted   optional callback invoked on the FX thread after a copy finishes
    public static void show(Path sourceDir,
                            ResourceKind kind,
                            List<Path> selectedFiles,
                            @Nullable Runnable onCompleted) {
        if (selectedFiles.isEmpty()) {
            Controllers.showToast(i18n("xenon.mindustry.copy.select_first"));
            return;
        }

        Path normSource = sourceDir.toAbsolutePath().normalize();
        List<Path> filesCopy = List.copyOf(selectedFiles);

        JFXDialogLayout layout = new JFXDialogLayout();
        layout.setPrefWidth(540);
        layout.setHeading(new Label(i18n("xenon.mindustry.copy.title", kindLabel(kind))));

        Label summaryLabel = new Label(i18n("xenon.mindustry.copy.selected_count", filesCopy.size(), kindLabel(kind)));
        summaryLabel.getStyleClass().add("subtitle-label");

        Label targetTitle = new Label(i18n("xenon.mindustry.copy.target.label"));
        ComboBox<TargetOption> targetBox = new ComboBox<>();
        targetBox.setMaxWidth(Double.MAX_VALUE);
        targetBox.setPromptText(i18n("message.doing"));
        targetBox.setDisable(true);
        targetBox.setCellFactory(lv -> new ListCell<>() {
            @Override
            protected void updateItem(@Nullable TargetOption item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.displayLabel());
            }
        });
        targetBox.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(@Nullable TargetOption item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : item.displayLabel());
            }
        });

        Label modeTitle = new Label(i18n("xenon.mindustry.copy.mode.label"));
        ToggleGroup modeGroup = new ToggleGroup();
        JFXRadioButton fillBtn = new JFXRadioButton(i18n("xenon.mindustry.copy.mode.fill"));
        fillBtn.setToggleGroup(modeGroup);
        fillBtn.setUserData(CopyMode.FILL);
        fillBtn.setSelected(true);
        Label fillHint = new Label(i18n("xenon.mindustry.copy.mode.fill.desc"));
        fillHint.getStyleClass().add("subtitle-label");
        fillHint.setWrapText(true);
        fillHint.setPadding(new Insets(0, 0, 4, 24));

        JFXRadioButton updateBtn = new JFXRadioButton(i18n("xenon.mindustry.copy.mode.update"));
        updateBtn.setToggleGroup(modeGroup);
        updateBtn.setUserData(CopyMode.UPDATE);
        Label updateHint = new Label(i18n("xenon.mindustry.copy.mode.update.desc"));
        updateHint.getStyleClass().add("subtitle-label");
        updateHint.setWrapText(true);
        updateHint.setPadding(new Insets(0, 0, 4, 24));

        JFXRadioButton overwriteBtn = new JFXRadioButton(i18n("xenon.mindustry.copy.mode.overwrite"));
        overwriteBtn.setToggleGroup(modeGroup);
        overwriteBtn.setUserData(CopyMode.OVERWRITE);
        Label overwriteHint = new Label(i18n("xenon.mindustry.copy.mode.overwrite.desc"));
        overwriteHint.getStyleClass().add("subtitle-label");
        overwriteHint.setWrapText(true);
        overwriteHint.setPadding(new Insets(0, 0, 0, 24));

        VBox modeBox = new VBox(2, fillBtn, fillHint, updateBtn, updateHint, overwriteBtn, overwriteHint);

        Label previewLabel = new Label(i18n("xenon.mindustry.copy.preview.loading"));
        previewLabel.setWrapText(true);
        previewLabel.setMaxWidth(Double.MAX_VALUE);
        VBox previewBox = new VBox(previewLabel);
        previewBox.setPadding(new Insets(10, 12, 10, 12));
        previewBox.getStyleClass().addAll("xenon-copy-preview", "xenon-copy-preview-fill");

        VBox body = new VBox(10, summaryLabel, targetTitle, targetBox, modeTitle, modeBox, previewBox);
        body.setPadding(new Insets(4, 0, 0, 0));
        layout.setBody(body);

        JFXButton cancelBtn = new JFXButton(i18n("button.cancel"));
        cancelBtn.getStyleClass().add("dialog-cancel");
        cancelBtn.setOnAction(e -> layout.fireEvent(new DialogCloseEvent()));

        JFXButton confirmBtn = new JFXButton(i18n("xenon.mindustry.copy.confirm"));
        confirmBtn.getStyleClass().add("dialog-accept");
        confirmBtn.setDisable(true);

        layout.setActions(cancelBtn, confirmBtn);

        final CopyPlan[] currentPlan = new CopyPlan[1];
        AtomicInteger planGen = new AtomicInteger();

        Runnable recomputePlan = () -> {
            int gen = planGen.incrementAndGet();
            currentPlan[0] = null;
            @Nullable TargetOption target = targetBox.getValue();
            if (target == null) {
                confirmBtn.setDisable(true);
                return;
            }
            CopyMode mode = modeGroup.getSelectedToggle() == null
                    ? CopyMode.FILL
                    : (CopyMode) modeGroup.getSelectedToggle().getUserData();
            applyPreviewStyle(previewBox, mode);
            previewLabel.setText(i18n("xenon.mindustry.copy.preview.loading"));
            confirmBtn.setDisable(true);
            Schedulers.io().execute(() -> {
                try {
                    CopyPlan plan;
                    synchronized (planGen) {
                        if (gen != planGen.get()) return;
                        try (var lease = target.acquire(normSource)) {
                            target.ensureActive(kind);
                            plan = CrossInstanceResourceCopyService.plan(normSource, target.targetDir(), kind, filesCopy, mode);
                        }
                    }
                    Platform.runLater(() -> {
                        if (gen != planGen.get()) {
                            return;
                        }
                        currentPlan[0] = plan;
                        previewLabel.setText(formatPreview(plan, target.displayLabel()));
                        confirmBtn.setDisable(plan.totalToWrite() == 0);
                    });
                } catch (Exception ex) {
                    Platform.runLater(() -> {
                        if (gen != planGen.get()) {
                            return;
                        }
                        currentPlan[0] = null;
                        previewLabel.setText(ex.getMessage() == null ? ex.toString() : ex.getMessage());
                        confirmBtn.setDisable(true);
                    });
                }
            });
        };

        targetBox.valueProperty().addListener((obs, o, n) -> recomputePlan.run());
        modeGroup.selectedToggleProperty().addListener((obs, o, n) -> recomputePlan.run());

        confirmBtn.setOnAction(e -> {
            @Nullable CopyPlan plan = currentPlan[0];
            @Nullable TargetOption target = targetBox.getValue();
            if (plan == null || target == null) {
                return;
            }
            // Lock all controls while the copy executes.
            confirmBtn.setDisable(true);
            cancelBtn.setDisable(true);
            targetBox.setDisable(true);
            fillBtn.setDisable(true);
            updateBtn.setDisable(true);
            overwriteBtn.setDisable(true);
            previewLabel.setText(i18n("xenon.mindustry.copy.running"));

            Schedulers.io().execute(() -> {
                try (var lease = target.acquire(normSource)) {
                    target.ensureActive(kind);
                    if (!plan.toReplace().isEmpty() || !plan.toEvict().isEmpty()) {
                        FullDataBackup.protect(target.versionRoot(), target.targetDir().getParent(), "resource-copy");
                    }
                    CopyResult result = CrossInstanceResourceCopyService.executeLeased(plan, target.trashRoot());
                    Platform.runLater(() -> {
                        layout.fireEvent(new DialogCloseEvent());
                        showResultDialog(result, target.displayLabel());
                        if (onCompleted != null) {
                            onCompleted.run();
                        }
                    });
                } catch (IOException | RuntimeException ex) {
                    LOG.warning("Cross-instance resource copy failed", ex);
                    Platform.runLater(() -> {
                        cancelBtn.setDisable(false);
                        targetBox.setDisable(false);
                        fillBtn.setDisable(false);
                        updateBtn.setDisable(false);
                        overwriteBtn.setDisable(false);
                        recomputePlan.run();
                        Controllers.dialog(ex.getMessage(),
                                i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                    });
                }
            });
        });

        Controllers.dialog(layout);

        // Discover candidate target instances off the FX thread.
        Schedulers.io().execute(() -> {
            List<TargetOption> options = discoverTargets(normSource, kind);
            Platform.runLater(() -> {
                if (options.isEmpty()) {
                    targetBox.setPromptText(i18n("xenon.mindustry.copy.no_target"));
                    previewLabel.setText(i18n("xenon.mindustry.copy.no_target"));
                    confirmBtn.setDisable(true);
                    return;
                }
                targetBox.setItems(FXCollections.observableArrayList(options));
                targetBox.setDisable(false);
                targetBox.getSelectionModel().selectFirst();
            });
        });
    }

    private static List<TargetOption> discoverTargets(Path normSource, ResourceKind kind) {
        List<TargetOption> options = new ArrayList<>();
        List<MindustryVersion> versions = MindustryImportFlow.visibleVersions(Profiles.getSelectedProfile());
        for (MindustryVersion v : versions) {
            try {
                XenonGameRepository repo = MindustryImportFlow.repositoryForVersion(v);
                Path versionRoot = repo.getVersionRoot(v);
                Path effectiveDataDir = MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, v);
                Path candidateDir = kind.resolveDir(effectiveDataDir).toAbsolutePath().normalize();
                if (isSameDirQuietly(normSource, candidateDir)) {
                    continue;
                }
                options.add(new TargetOption(v, versionRoot, candidateDir, repo.getVersionsRoot().getParent()));
            } catch (Exception ex) {
                LOG.warning("Skipping candidate target instance " + v.getId() + ": " + ex.getMessage());
            }
        }
        return options;
    }

    private static boolean isSameDirQuietly(Path a, Path b) {
        if (a.equals(b)) {
            return true;
        }
        try {
            if (Files.exists(a) && Files.exists(b) && Files.isSameFile(a, b)) {
                return true;
            }
        } catch (IOException ignored) {
        }
        return false;
    }

    private static void applyPreviewStyle(VBox previewBox, CopyMode mode) {
        previewBox.getStyleClass().removeAll(
                "xenon-copy-preview-fill",
                "xenon-copy-preview-update",
                "xenon-copy-preview-overwrite");
        switch (mode) {
            case FILL -> previewBox.getStyleClass().add("xenon-copy-preview-fill");
            case UPDATE -> previewBox.getStyleClass().add("xenon-copy-preview-update");
            case OVERWRITE -> previewBox.getStyleClass().add("xenon-copy-preview-overwrite");
        }
    }

    private static String formatPreview(CopyPlan plan, String targetName) {
        String sizeText = formatBytes(plan.totalBytes());
        return switch (plan.mode()) {
            case FILL -> i18n("xenon.mindustry.copy.preview.fill",
                    targetName, plan.toCopy().size(), plan.toSkip().size(), sizeText);
            case UPDATE -> i18n("xenon.mindustry.copy.preview.update",
                    targetName, plan.toCopy().size(), plan.toReplace().size(), sizeText);
            case OVERWRITE -> i18n("xenon.mindustry.copy.preview.overwrite",
                    targetName, plan.toEvict().size(), plan.toCopy().size(), sizeText);
        };
    }

    private static void showResultDialog(CopyResult result, String targetName) {
        StringBuilder sb = new StringBuilder();
        sb.append(i18n("xenon.mindustry.copy.result.summary",
                targetName,
                result.copiedCount(),
                result.replacedCount(),
                result.skippedCount(),
                result.evictedCount(),
                result.trashedEntries().size()));
        if (!result.failures().isEmpty()) {
            sb.append("\n\n").append(i18n("xenon.mindustry.copy.result.failures", result.failures().size()));
            int shown = Math.min(8, result.failures().size());
            for (int i = 0; i < shown; i++) {
                sb.append("\n- ").append(result.failures().get(i));
            }
        }
        MessageDialogPane.MessageType type = result.isSuccess()
                ? MessageDialogPane.MessageType.INFO
                : MessageDialogPane.MessageType.WARNING;
        Controllers.dialog(sb.toString(), i18n("xenon.mindustry.copy.result.title"), type);
    }

    private static String kindLabel(ResourceKind kind) {
        return switch (kind) {
            case MODS -> i18n("xenon.mindustry.copy.kind.mods");
            case SAVES -> i18n("xenon.mindustry.copy.kind.saves");
            case MAPS -> i18n("xenon.mindustry.copy.kind.maps");
            case SCHEMATICS -> i18n("xenon.mindustry.copy.kind.schematics");
        };
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.2f MiB", bytes / (1024.0 * 1024.0));
    }
}
