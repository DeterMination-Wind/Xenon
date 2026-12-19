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
import com.jfoenix.controls.JFXComboBox;
import com.jfoenix.controls.JFXDialogLayout;
import determination.xenon.mindustry.MindustryImportFlow;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.install.MigrationPlan;
import determination.xenon.setting.Profiles;
import determination.xenon.task.Schedulers;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.construct.DialogCloseEvent;
import javafx.application.Platform;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.layout.VBox;
import javafx.util.StringConverter;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.List;

import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/// Dialog that copies selected content from another instance into the
/// instance it was opened for.
///
/// Confirm whole-category changes before executing the migration on the IO scheduler.
@NotNullByDefault
public final class MindustryMigrationDialog extends JFXDialogLayout {

    /// Creates the dialog for one target instance.
    ///
    /// @param target the instance that receives the copied data
    public MindustryMigrationDialog(MindustryVersion target) {
        setHeading(new Label(i18n("xenon.mindustry.migrate.title")));

        XenonGameRepository repository = MindustryImportFlow.repositoryForVersion(target);
        List<MindustryVersion> sources = repository.all().stream()
                .filter(version -> !version.getId().equals(target.getId()))
                .toList();

        VBox body = new VBox(10);
        body.setPadding(new javafx.geometry.Insets(0, 0, 8, 0));

        Label sourceLabel = new Label(i18n("xenon.mindustry.migrate.source"));
        JFXComboBox<MindustryVersion> sourceBox = new JFXComboBox<>();
        sourceBox.setConverter(new StringConverter<>() {
            @Override
            public String toString(@Nullable MindustryVersion version) {
                return version == null ? "" : version.getName();
            }

            @Override
            public MindustryVersion fromString(String string) {
                return null;
            }
        });
        sourceBox.getItems().setAll(sources);
        if (!sources.isEmpty()) {
            sourceBox.getSelectionModel().selectFirst();
        }
        sourceBox.setMaxWidth(Double.MAX_VALUE);

        MigrationOptions options = new MigrationOptions();

        Label hint = new Label(i18n("xenon.mindustry.migrate.hint"));
        hint.setWrapText(true);

        Label status = new Label();
        status.setWrapText(true);

        body.getChildren().addAll(sourceLabel, sourceBox, options, hint, status);

        ScrollPane scrollPane = new ScrollPane(body);
        scrollPane.setFitToWidth(true);
        setBody(scrollPane);

        JFXButton run = new JFXButton(i18n("xenon.mindustry.migrate.run"));
        run.getStyleClass().add("dialog-accept");
        JFXButton cancel = new JFXButton(i18n("button.cancel"));
        cancel.getStyleClass().add("dialog-cancel");
        cancel.setOnAction(e -> fireEvent(new DialogCloseEvent()));

        if (sources.isEmpty()) {
            status.setText(i18n("xenon.mindustry.migrate.empty"));
            run.setDisable(true);
        } else {
            run.setOnAction(e -> {
                MindustryVersion source = sourceBox.getValue();
                if (source == null) return;
                boolean separate = options.separate();
                MindustryVersion destination;
                if (separate) {
                    destination = new MindustryVersion();
                    destination.setId(MindustryImportFlow.uniqueId(repository, target.getId() + "-copy"));
                } else {
                    destination = target;
                }
                setDisable(true);
                status.setText(i18n("message.doing"));
                options.preview(repository, source, destination, plan -> {
                    runMigration(repository, target, plan, separate, status);
                }, () -> {
                    setDisable(false);
                    status.setText("");
                });
            });
        }

        setActions(run, cancel);
    }

    /// Copy the destination game only after the user confirmed the proposed isolated id.
    private void runMigration(XenonGameRepository repository, MindustryVersion target, MigrationPlan plan,
                              boolean separate, Label status) {
        var profile = Profiles.getSelectedProfile();
        Schedulers.io().execute(() -> {
            try {
                if (separate) repository.copyVersion(target.getId(), plan.targetId(), false, false);
                var result = plan.execute(repository);
                Platform.runLater(() -> {
                    if (separate && profile != null) {
                        repository.get(plan.targetId()).ifPresent(copy -> MindustryImportFlow.selectVersion(profile, copy));
                    }
                    Controllers.showToast(i18n("xenon.mindustry.migrate.done",
                            result.totalCopied(), result.totalSkipped()));
                    fireEvent(new DialogCloseEvent());
                });
            } catch (IOException | RuntimeException ex) {
                LOG.warning("Instance data migration failed for " + plan.targetId(), ex);
                Platform.runLater(() -> {
                    if (separate && profile != null) Profiles.notifyVersionsChanged(profile);
                    status.setText(i18n("xenon.mindustry.migrate.failed", plan.targetId() + " — " + ex.getMessage()));
                    setDisable(false);
                });
            }
        });
    }
}
