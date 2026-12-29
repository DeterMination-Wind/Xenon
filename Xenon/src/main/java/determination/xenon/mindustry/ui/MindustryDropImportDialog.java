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
import determination.xenon.mindustry.DataLease;
import determination.xenon.mindustry.MindustryImportFlow;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.mod.MindustryModManager;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.task.Schedulers;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.construct.DialogCloseEvent;
import determination.xenon.ui.construct.MessageDialogPane;
import javafx.application.Platform;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.layout.VBox;
import javafx.util.StringConverter;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/// Confirmation dialog for drag-and-drop or file-association imports of
/// `.msav` (maps), `.msch` (schematics), and `.zip`/`.jar` (mods) that lets
/// the user switch the target Mindustry instance directly in the dialog.
@NotNullByDefault
public final class MindustryDropImportDialog {

    private MindustryDropImportDialog() {}

    /// Shows the target-instance selector dialog for `files`.
    ///
    /// @param files         dropped or externally opened files
    /// @param defaultTarget pre-selected instance, or `null` to select the first available
    /// @param onDone        optional FX-thread callback invoked after import completes
    public static void show(List<Path> files,
                            @Nullable MindustryVersion defaultTarget,
                            @Nullable Runnable onDone) {
        if (files.isEmpty()) {
            return;
        }
        XenonGameRepository repo = MindustryImportFlow.currentRepository();
        repo.refresh();
        List<MindustryVersion> instances = List.copyOf(repo.all());
        if (instances.isEmpty()) {
            Controllers.showToast(i18n("xenon.drop_import.no_instances"));
            return;
        }

        JFXDialogLayout layout = new JFXDialogLayout();
        layout.setPrefWidth(480);
        layout.setHeading(new Label(i18n("xenon.drop_import.title")));

        Label summary = new Label(i18n("xenon.drop_import.summary", files.size()));
        summary.setWrapText(true);

        ComboBox<MindustryVersion> targetBox = new ComboBox<>();
        targetBox.setMaxWidth(Double.MAX_VALUE);
        targetBox.getItems().setAll(instances);
        targetBox.setConverter(new StringConverter<>() {
            @Override
            public String toString(@Nullable MindustryVersion v) {
                return v == null ? "" : v.getName() + " (" + v.getVariant().getDisplayName() + ")";
            }

            @Override
            public MindustryVersion fromString(String s) {
                throw new UnsupportedOperationException();
            }
        });
        if (defaultTarget != null && defaultTarget.getId() != null) {
            MindustryVersion matched = repo.get(defaultTarget.getId()).orElse(instances.get(0));
            targetBox.setValue(matched);
        } else {
            targetBox.getSelectionModel().selectFirst();
        }

        VBox body = new VBox(10, summary, new Label(i18n("xenon.drop_import.target_label")), targetBox);
        layout.setBody(body);

        JFXButton confirm = new JFXButton(i18n("button.ok"));
        confirm.getStyleClass().add("dialog-accept");
        JFXButton cancel = new JFXButton(i18n("button.cancel"));
        cancel.getStyleClass().add("dialog-cancel");
        cancel.setOnAction(e -> layout.fireEvent(new DialogCloseEvent()));

        confirm.setOnAction(e -> {
            @Nullable MindustryVersion chosen = targetBox.getValue();
            if (chosen == null) {
                return;
            }
            layout.fireEvent(new DialogCloseEvent());
            importIntoInstance(repo, chosen, files, onDone);
        });

        layout.setActions(cancel, confirm);
        Controllers.dialog(layout);
    }

    private static void importIntoInstance(XenonGameRepository repo,
                                           MindustryVersion target,
                                           List<Path> files,
                                           @Nullable Runnable onDone) {
        Schedulers.io().execute(() -> {
            Path versionRoot = repo.getVersionRoot(target);
            Path dataDir = MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, target);
            MindustryModManager modManager = new MindustryModManager(dataDir.resolve("mods"), dataDir);
            int imported = 0;
            List<String> errors = new ArrayList<>();

            try (var lease = DataLease.acquire(dataDir)) {
                for (Path file : files) {
                    if (!Files.isRegularFile(file)) {
                        continue;
                    }
                    String name = file.getFileName().toString();
                    String lower = name.toLowerCase(Locale.ROOT);
                    try {
                        if (lower.endsWith(".msav")) {
                            Path mapsDir = dataDir.resolve("maps");
                            Files.createDirectories(mapsDir);
                            Files.copy(file, mapsDir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
                            imported++;
                        } else if (lower.endsWith(".msch")) {
                            Path schemDir = dataDir.resolve("schematics");
                            Files.createDirectories(schemDir);
                            Files.copy(file, schemDir.resolve(name), StandardCopyOption.REPLACE_EXISTING);
                            imported++;
                        } else if (lower.endsWith(".zip") || lower.endsWith(".jar")) {
                            modManager.install(file, name);
                            imported++;
                        } else {
                            errors.add(name + ": unsupported resource type");
                        }
                    } catch (IOException ex) {
                        LOG.warning("Failed to drop-import " + name + " into " + target.getId(), ex);
                        errors.add(name + ": " + ex.getMessage());
                    }
                }
            } catch (IOException ex) {
                errors.add(ex.getMessage());
            }

            int finalImported = imported;
            Platform.runLater(() -> {
                if (!errors.isEmpty()) {
                    Controllers.dialog(String.join("\n", errors),
                            i18n("xenon.drop_import.title"), MessageDialogPane.MessageType.ERROR);
                } else if (finalImported > 0) {
                    Controllers.showToast(i18n("xenon.drop_import.done", finalImported, target.getName()));
                }
                if (onDone != null) {
                    onDone.run();
                }
            });
        });
    }
}
