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

import determination.xenon.mindustry.DataDirectoryPolicy;
import determination.xenon.mindustry.MindustryImportFlow;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.download.MindustryRemoteVersion;
import determination.xenon.mindustry.ui.MigrationOptions;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.wizard.WizardController;
import determination.xenon.ui.wizard.WizardPage;
import determination.xenon.util.SettingsMap;
import javafx.geometry.Insets;
import javafx.scene.control.Button;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.RadioButton;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.control.ToggleGroup;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.util.StringConverter;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.Locale;

import static determination.xenon.util.i18n.I18n.i18n;

/**
 * Step 3 of the Xenon install wizard: name the new version and choose
 * a {@link DataDirectoryPolicy}. Defaults skew toward isolation —
 * cross-version save corruption is the failure mode users notice last
 * and complain about most.
 */
@NotNullByDefault
public final class IsolationPage extends VBox implements WizardPage {
    private final WizardController controller;
    private final TextField idField;
    private final ToggleGroup policyGroup;
    private final RadioButton isolated;
    private final RadioButton global;
    private final RadioButton custom;
    private final TextField customDir;
    private final Label beIsolationBanner = new Label();
    private final CheckBox copyToggle;
    private final ComboBox<MindustryVersion> copySourceBox;

    public IsolationPage(WizardController controller) {
        this.controller = controller;
        setSpacing(10);
        setPadding(new Insets(16));

        VBox body = new VBox(10, new Label(i18n("xenon.install.isolation.title")));
        ScrollPane scroll = new ScrollPane(body);
        scroll.setFitToWidth(true);
        VBox.setVgrow(scroll, Priority.ALWAYS);
        getChildren().add(scroll);

        idField = new TextField();
        idField.setPromptText(i18n("xenon.install.isolation.id.prompt"));
        body.getChildren().addAll(new Label(i18n("xenon.install.isolation.id.label")), idField);

        policyGroup = new ToggleGroup();
        isolated = new RadioButton(i18n("xenon.install.isolation.isolated"));
        isolated.setToggleGroup(policyGroup);
        isolated.setSelected(true);
        global = new RadioButton(i18n("xenon.install.isolation.global"));
        global.setToggleGroup(policyGroup);
        custom = new RadioButton(i18n("xenon.install.isolation.custom"));
        custom.setToggleGroup(policyGroup);

        customDir = new TextField();
        customDir.setPromptText(i18n("xenon.install.isolation.custom.prompt"));
        customDir.disableProperty().bind(custom.selectedProperty().not());

        beIsolationBanner.setWrapText(true);
        beIsolationBanner.getStyleClass().add("card");
        beIsolationBanner.setPadding(new Insets(8, 12, 8, 12));
        beIsolationBanner.setManaged(false);
        beIsolationBanner.setVisible(false);
        body.getChildren().addAll(new Label(i18n("xenon.install.isolation.policy.label")),
                beIsolationBanner, isolated, global, custom, customDir);

        // Optional: seed the new instance from an existing one. The copy runs
        // after the instance directory is created, see XenonInstallWizardProvider.
        copyToggle = new CheckBox(i18n("xenon.install.isolation.copy"));
        copySourceBox = new ComboBox<>();
        copySourceBox.setConverter(new StringConverter<>() {
            @Override
            public String toString(@Nullable MindustryVersion version) {
                return version == null ? "" : version.getName();
            }

            @Override
            public MindustryVersion fromString(String string) {
                return null;
            }
        });
        copySourceBox.setMaxWidth(320);
        copySourceBox.disableProperty().bind(copyToggle.selectedProperty().not());
        MigrationOptions migration = new MigrationOptions();
        VBox copyPanel = new VBox(6, copySourceBox, migration);
        copyPanel.visibleProperty().bind(copyToggle.selectedProperty());
        copyPanel.managedProperty().bind(copyPanel.visibleProperty());
        body.getChildren().addAll(copyToggle, copyPanel);

        Button next = new Button(i18n("wizard.next"));
        next.setDefaultButton(true);
        next.setOnAction(e -> {
            SettingsMap settings = controller.getSettings();
            WizardKeys.resetDestination(settings);
            String id = idField.getText() == null ? "" : idField.getText().trim();
            if (!XenonGameRepository.isValidId(id)) {
                Controllers.showToast(i18n("install.new_game.malformed"));
                idField.requestFocus();
                return;
            }
            determination.xenon.mindustry.XenonGameRepository repository =
                    MindustryImportFlow.currentRepository();
            repository.refresh();
            if (repository.has(id) || Files.exists(repository.getVersionRoot(id), LinkOption.NOFOLLOW_LINKS)) {
                Controllers.showToast(i18n("install.new_game.already_exists"));
                idField.requestFocus();
                return;
            }
            boolean copy = copyToggle.isSelected();
            MindustryVersion source = copySourceBox.getValue();
            if (copy && source == null) {
                Controllers.showToast(i18n("xenon.mindustry.migrate.choose_source"));
                copySourceBox.requestFocus();
                return;
            }
            DataDirectoryPolicy policy = isolated.isSelected() || copy && migration.separate()
                    ? DataDirectoryPolicy.ISOLATED : global.isSelected() ? DataDirectoryPolicy.GLOBAL
                    : DataDirectoryPolicy.CUSTOM;
            MindustryVersion target = new MindustryVersion();
            target.setId(id);
            target.setDataDirPolicy(policy);
            if (policy == DataDirectoryPolicy.CUSTOM) {
                String dir = customDir.getText() == null ? "" : customDir.getText().trim();
                if (dir.isEmpty()) {
                    customDir.requestFocus();
                    return;
                }
                target.setCustomDataDir(dir);
                settings.put(WizardKeys.CUSTOM_DATA_DIR, dir);
            }
            settings.put(WizardKeys.VERSION_ID, id);
            settings.put(WizardKeys.DATA_DIR_POLICY, policy);
            if (!copy) {
                controller.onNext();
                return;
            }
            setDisable(true);
            migration.preview(repository, source, target, plan -> {
                setDisable(false);
                var pages = controller.getPages();
                if (pages.isEmpty() || pages.get(pages.size() - 1) != this) return;
                settings.put(WizardKeys.COPY_PLAN, plan);
                controller.onNext();
            }, () -> setDisable(false));
        });
        HBox bottom = new HBox(8, next);
        getChildren().add(bottom);
    }

    @Override
    public void onNavigate(SettingsMap settings) {
        WizardKeys.resetDestination(settings);
        MindustryRemoteVersion ver = settings.get(WizardKeys.REMOTE_VERSION);
        if (ver != null && (idField.getText() == null || idField.getText().isEmpty())) {
            idField.setText(ver.getVariant().name().toLowerCase(Locale.ROOT) + "-" + ver.getBuild());
        }
        boolean isBe = ver != null && ver.getVariant() == determination.xenon.mindustry.VersionVariant.BE;
        boolean noDataDirSupport = ver != null
                && !determination.xenon.mindustry.download.VersionCompatibilityFilter.supportsDataDirIsolation(
                        ver.getVariant(), ver.getBuild());
        if (isBe) {
            isolated.setSelected(true);
            global.setDisable(true);
            beIsolationBanner.setText(i18n("xenon.install.isolation.be_enforced"));
            beIsolationBanner.setManaged(true);
            beIsolationBanner.setVisible(true);
        } else if (noDataDirSupport) {
            global.setDisable(false);
            beIsolationBanner.setText(i18n("xenon.install.isolation.legacy_no_override"));
            beIsolationBanner.setManaged(true);
            beIsolationBanner.setVisible(true);
        } else {
            global.setDisable(false);
            beIsolationBanner.setManaged(false);
            beIsolationBanner.setVisible(false);
        }
        determination.xenon.mindustry.XenonGameRepository repository =
                MindustryImportFlow.currentRepository();
        repository.refresh();
        MindustryVersion previous = copySourceBox.getValue();
        copySourceBox.getItems().setAll(repository.all());
        if (previous != null && previous.getId() != null) {
            copySourceBox.setValue(repository.get(previous.getId()).orElse(null));
        }
    }

    @Override
    public String getTitle() {
        return i18n("xenon.install.isolation.title");
    }
}
