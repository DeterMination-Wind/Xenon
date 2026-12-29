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
import determination.xenon.mindustry.MindustryImportFlow;
import determination.xenon.mindustry.MindustryLaunchScriptWriter;
import determination.xenon.mindustry.MindustryLaunchService;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.MindustryVersionDisplay;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.mindustry.trash.MindustryTrashService;
import determination.xenon.setting.Profile;
import determination.xenon.setting.Profiles;
import determination.xenon.task.Schedulers;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.FXUtils;
import determination.xenon.ui.SVG;
import determination.xenon.ui.animation.TransitionPane;
import determination.xenon.ui.construct.AdvancedListBox;
import determination.xenon.ui.construct.MessageDialogPane;
import determination.xenon.ui.construct.PageAware;
import determination.xenon.ui.construct.TabHeader;
import determination.xenon.ui.decorator.DecoratorAnimatedPage;
import determination.xenon.ui.decorator.DecoratorPage;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyObjectProperty;
import javafx.beans.property.ReadOnlyObjectWrapper;
import javafx.geometry.Insets;
import javafx.scene.control.Label;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;

import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/// Per-instance management page for a Mindustry version. Mirrors HMCL's
/// `VersionPage` layout (left sidebar + transition pane) with Mindustry tabs:
/// Mod / Save / Schematic / Crash / Health / Settings / Dev.
@NotNullByDefault
public final class MindustryVersionPage extends DecoratorAnimatedPage implements DecoratorPage, PageAware {

    private final ReadOnlyObjectWrapper<State> state = new ReadOnlyObjectWrapper<>();

    private final TransitionPane transitionPane = new TransitionPane();
    private final TabHeader tab;
    private final TabHeader.Tab<MindustryModListPane> modTab = new TabHeader.Tab<>("modTab");
    private final TabHeader.Tab<MindustrySaveListPane> saveTab = new TabHeader.Tab<>("saveTab");
    private final TabHeader.Tab<MindustryMapListPane> mapTab = new TabHeader.Tab<>("mapTab");
    private final TabHeader.Tab<MindustrySchematicListPane> schematicTab = new TabHeader.Tab<>("schematicTab");
    private final TabHeader.Tab<MindustryCrashListPane> crashTab = new TabHeader.Tab<>("crashTab");
    private final TabHeader.Tab<MindustryHealthPane> healthTab = new TabHeader.Tab<>("healthTab");
    private final TabHeader.Tab<MindustrySettingsEditorPane> settingsTab =
            new TabHeader.Tab<>("settingsTab");
    private final TabHeader.Tab<MindustryDevPane> devTab = new TabHeader.Tab<>("devTab");

    private final @Nullable Profile profile;
    private final MindustryVersion version;
    private final Path versionRoot;
    private final Path workingDirectory;
    private final Path dataDir;

    /// Data directory the next launch will actually write to; differs from
    /// {@link #dataDir} when a save archive runtime is selected. Recomputed
    /// when the launch target changes so the tabs never keep auditing the
    /// previous directory.
    private Path launchDataDir;
    private final Runnable modPaneRefreshListener = this::refreshModPaneAfterProcessExit;

    /// Creates the management page for one instance.
    ///
    /// @param profile the profile that owns the instance and whose version
    ///                list is refreshed after the instance is deleted, or
    ///                `null` when the page was opened without one
    /// @param version the instance to manage
    public MindustryVersionPage(@Nullable Profile profile, MindustryVersion version) {
        this.profile = profile;
        this.version = version;
        XenonGameRepository repo = MindustryImportFlow.repositoryForVersion(version);
        this.versionRoot = repo.getVersionRoot(version);
        this.workingDirectory = version.resolveWorkingDirectory(versionRoot);
        this.dataDir = version.resolveDataDir(versionRoot);
        this.launchDataDir = MindustryLaunchSaveService.resolveLaunchDataDir(
                versionRoot, dataDir, version.getLaunchSaveFile());

        // The mod tab follows the effective launch directory: with a save
        // archive selected the game reads mods and settings from the runtime
        // copy, so managing the base `.data` directory would be a silent no-op.
        modTab.setNodeSupplier(() -> new MindustryModListPane(launchDataDir, version, versionRoot));
        saveTab.setNodeSupplier(() -> new MindustrySaveListPane(repo, version, versionRoot,
                this::onLaunchTargetChanged));
        mapTab.setNodeSupplier(() -> new MindustryMapListPane(launchDataDir, repo.getVersionsRoot().getParent()));
        schematicTab.setNodeSupplier(() -> new MindustrySchematicListPane(launchDataDir));
        crashTab.setNodeSupplier(() -> new MindustryCrashListPane(launchDataDir, versionRoot, version.getVariant()));
        // The health report audits the same directory the next launch reads:
        // with a save archive selected that is the runtime copy, not `dataDir`.
        healthTab.setNodeSupplier(() -> new MindustryHealthPane(version, versionRoot, launchDataDir));
        settingsTab.setNodeSupplier(() -> new MindustrySettingsEditorPane(
                launchDataDir, version.getId(), !launchDataDir.equals(dataDir), repo));
        devTab.setNodeSupplier(() -> new MindustryDevPane(version, launchDataDir));

        tab = new TabHeader(transitionPane, modTab, saveTab, mapTab, schematicTab, crashTab, healthTab,
                settingsTab, devTab);
        tab.select(modTab);

        boolean beV9 = MindustryVersionDisplay.isV9BleedingEdge(version.getVariant(), version.getBuildType());
        String sidebarTitle = beV9
                ? version.getName() + " · " + i18n("xenon.mindustry.era.v9_preview")
                : version.getName();

        AdvancedListBox sideBar = new AdvancedListBox()
                .startCategory(sidebarTitle)
                .addNavigationDrawerTab(tab, modTab, i18n("xenon.mindustry.modlist.title"), SVG.EXTENSION, SVG.EXTENSION_FILL)
                .addNavigationDrawerTab(tab, saveTab, i18n("xenon.mindustry.save.title"), SVG.ARCHIVE, SVG.ARCHIVE_FILL)
                .addNavigationDrawerTab(tab, mapTab, i18n("xenon.mindustry.map.title"), SVG.EXPLORE)
                .addNavigationDrawerTab(tab, schematicTab, i18n("xenon.mindustry.schematic.title"), SVG.SCHEMA, SVG.SCHEMA_FILL)
                .addNavigationDrawerTab(tab, crashTab, i18n("xenon.mindustry.logs.title"), SVG.SCRIPT)
                .addNavigationDrawerTab(tab, healthTab, i18n("xenon.mindustry.health.title"), SVG.CHECK, SVG.CHECK_CIRCLE)
                .addNavigationDrawerTab(tab, settingsTab, i18n("xenon.mindustry.settings.title"), SVG.SETTINGS, SVG.SETTINGS_FILL)
                .addNavigationDrawerTab(tab, devTab, i18n("xenon.dev.title"), SVG.SCRIPT);
        VBox.setVgrow(sideBar, Priority.ALWAYS);

        AdvancedListBox toolbar = new AdvancedListBox()
                .addNavigationDrawerItem(i18n("xenon.game_update.title"), SVG.CHECK,
                        () -> GameUpdateDialog.show(repo, version))
                .addNavigationDrawerItem(i18n("version.launch.test"), SVG.ROCKET_LAUNCH, this::launch)
                .addNavigationDrawerItem(i18n("xenon.mindustry.safe_mode.toggle"), SVG.EXTENSION, this::toggleSafeNoModsMode)
                .addNavigationDrawerItem(i18n("settings.game.exploration"), SVG.FOLDER_OPEN, () -> FXUtils.openFolder(workingDirectory))
                .addNavigationDrawerItem(i18n("xenon.mindustry.migrate.button"), SVG.CONTENT_COPY, this::migrateFromInstance)
                .addNavigationDrawerItem(i18n("version.manage.duplicate"), SVG.CONTENT_COPY, this::duplicateVersion)
                .addNavigationDrawerItem(i18n("modpack.export"), SVG.OUTPUT, () -> MindustryRoutes.exportModpack(version))
                .addNavigationDrawerItem(i18n("xenon.dev.export_script"), SVG.SCRIPT, this::exportLaunchScript)
                .addNavigationDrawerItem(i18n("xenon.trash.title"), SVG.DELETE, this::openTrash)
                .addNavigationDrawerItem(i18n("xenon.group.title"), SVG.FOLDER_OPEN, this::editGroup)
                .addNavigationDrawerItem(i18n("version.manage.remove"), SVG.DELETE, this::deleteVersion);
        toolbar.getStyleClass().add("advanced-list-box-clear-padding");
        FXUtils.setLimitHeight(toolbar, 40 * 11 + 12 * 2);

        setLeft(sideBar, toolbar);
        if (beV9) {
            Label banner = new Label(i18n(MindustryVersionDisplay.BE_V9_WARNING_KEY));
            banner.setWrapText(true);
            banner.getStyleClass().add("card");
            banner.setPadding(new Insets(8, 12, 8, 12));
            banner.setMaxWidth(Double.MAX_VALUE);
            VBox.setMargin(banner, new Insets(10, 12, 0, 12));
            VBox.setVgrow(transitionPane, Priority.ALWAYS);
            VBox center = new VBox(banner, transitionPane);
            setCenter(center);
        } else {
            setCenter(transitionPane);
        }

        StringBuilder titleBuilder = new StringBuilder(version.getName());
        if (beV9) {
            titleBuilder.append(" · ").append(i18n("xenon.mindustry.era.v9_preview"));
        }
        if (!version.getGroup().isBlank()) {
            titleBuilder.append(" · ").append(version.getGroup());
        }
        state.set(State.fromTitle(i18n("version.manage.manage.title", titleBuilder.toString()), -1));
    }

    @Override
    public ReadOnlyObjectProperty<State> stateProperty() {
        return state.getReadOnlyProperty();
    }

    @Override
    public void onPageShown() {
        MindustryRoutes.addModPaneRefreshListener(version.getId(), modPaneRefreshListener);
        tab.onPageShown();
    }

    @Override
    public void onPageHidden() {
        MindustryRoutes.removeModPaneRefreshListener(version.getId(), modPaneRefreshListener);
        tab.onPageHidden();
    }

    private void launch() {
        MindustryRoutes.launch(version);
    }

    private void toggleSafeNoModsMode() {
        boolean next = !version.isSafeNoModsMode();
        version.setSafeNoModsMode(next);
        try {
            XenonGameRepository repo = MindustryImportFlow.repositoryForVersion(version);
            repo.save(version);
            Controllers.showToast(i18n(next
                    ? "xenon.mindustry.safe_mode.enabled"
                    : "xenon.mindustry.safe_mode.disabled"));
            if (modTab.isInitialized()) {
                modTab.getNode().refreshSafeModeBanner();
            }
        } catch (IOException ex) {
            LOG.warning("Failed to persist safe no-mods mode for " + version.getId(), ex);
            Controllers.dialog(ex.getMessage(), i18n("message.error"), MessageDialogPane.MessageType.ERROR);
        }
    }

    /// Opens the cross-instance data migration dialog for this instance.
    private void migrateFromInstance() {
        Controllers.dialog(new MindustryMigrationDialog(version));
    }

    /// Opens the duplicate-instance dialog that copies this instance to a new id.
    private void duplicateVersion() {
        MindustryRoutes.duplicateVersion(version);
    }

    private void refreshModPaneAfterProcessExit() {
        if (modTab.isInitialized()) {
            modTab.getNode().refreshFromDisk();
        }
    }

    /// Rebuilds every tab that depends on the effective launch data directory.
    ///
    /// Selecting or clearing a save archive changes where the game reads mods
    /// and `settings.bin` from. Without this callback the already-created tab
    /// nodes kept pointing at the old directory and silently edited/audited
    /// the wrong files until the instance page was reopened.
    private void onLaunchTargetChanged() {
        launchDataDir = MindustryLaunchSaveService.resolveLaunchDataDir(
                versionRoot, dataDir, version.getLaunchSaveFile());
        invalidateTabNode(modTab);
        invalidateTabNode(mapTab);
        invalidateTabNode(schematicTab);
        invalidateTabNode(crashTab);
        invalidateTabNode(healthTab);
        invalidateTabNode(settingsTab);
        invalidateTabNode(devTab);
    }

    /// Drops a tab's cached node so its supplier rebuilds it on next selection.
    ///
    /// The currently displayed tab is left alone: rebuilding a node that the
    /// transition pane is showing would detach the live control.
    ///
    /// @param target tab whose node should be rebuilt
    private void invalidateTabNode(TabHeader.Tab<?> target) {
        if (target.isInitialized() && target != tab.getSelectionModel().getSelectedItem()) {
            target.setNode(null);
        }
    }

    /// Prompts for the single-level instance group.
    private void editGroup() {
        Controllers.prompt(i18n("xenon.group.prompt"),
                (input, handler) -> {
                    String group = input == null ? "" : input.trim();
                    version.setGroup(group);
                    Schedulers.io().execute(() -> {
                        try {
                            MindustryImportFlow.repositoryForVersion(version).save(version);
                            Platform.runLater(() -> {
                                handler.resolve();
                                Controllers.showToast(i18n("xenon.group.saved",
                                        group.isBlank() ? i18n("xenon.group.none") : group));
                            });
                        } catch (IOException e) {
                            Platform.runLater(() -> handler.reject(e.getMessage()));
                        }
                    });
                }, version.getGroup());
    }

    /// Opens the local recycle bin for deleted instances.
    private void openTrash() {
        MindustryTrashDialog.show(profile, MindustryImportFlow.repositoryForVersion(version)
                .getVersionsRoot().getParent());
    }

    /// Exports a standalone launch script for this instance.
    private void exportLaunchScript() {
        javafx.stage.FileChooser chooser = new javafx.stage.FileChooser();
        chooser.setTitle(i18n("xenon.dev.export_script"));
        boolean windows = determination.xenon.util.platform.OperatingSystem.CURRENT_OS
                == determination.xenon.util.platform.OperatingSystem.WINDOWS;
        String extension = windows ? "*.bat" : "*.sh";
        chooser.getExtensionFilters().setAll(
                new javafx.stage.FileChooser.ExtensionFilter(extension, extension));
        chooser.setInitialFileName(version.getName() + (windows ? ".bat" : ".sh"));
        @Nullable java.io.File file = FXUtils.showSaveDialog(chooser, Controllers.getStage());
        if (file == null) {
            return;
        }
        Path target = file.toPath();
        Schedulers.io().execute(() -> {
            try {
                var options = MindustryLaunchService.scriptOptions(
                        MindustryImportFlow.repositoryForVersion(version), version);
                if (windows) {
                    MindustryLaunchScriptWriter.writeWindows(target, options);
                } else {
                    MindustryLaunchScriptWriter.writeUnix(target, options);
                }
                Platform.runLater(() -> Controllers.showToast(
                        i18n("xenon.dev.export_script.done", target.toString())));
            } catch (Exception e) {
                LOG.warning("Cannot export a launch script", e);
                Platform.runLater(() -> Controllers.dialog(e.getMessage(),
                        i18n("message.error"), MessageDialogPane.MessageType.ERROR));
            }
        });
    }

    /// Moves this instance to the recycle bin, then refreshes the owning
    /// profile's version list so the removed row disappears and the selection
    /// is re-pointed.
    private void deleteVersion() {
        JFXButton confirm = new JFXButton(i18n("button.delete"));
        confirm.getStyleClass().add("dialog-error");
        confirm.setOnAction(e -> Schedulers.io().execute(() -> {
            try {
                XenonGameRepository repository = MindustryImportFlow.repositoryForVersion(version);
                Path root = repository.getVersionRoot(version);
                Path data = MindustryLaunchSaveService.resolveLaunchDataDir(root, version);
                if (!MindustryRoutes.reserveEdit(root, data)) throw new java.io.IOException(i18n("xenon.mindustry.launch.data_busy"));
                try {
                    new MindustryTrashService(repository.getVersionsRoot().getParent()).trash(root, "instance");
                } finally {
                    MindustryRoutes.finishPreparation(root, data);
                }
                repository.refresh();
                Platform.runLater(() -> {
                    Controllers.showToast(i18n("message.success"));
                    Profiles.notifyVersionsChanged(profile);
                    fireEvent(new determination.xenon.ui.construct.PageCloseEvent());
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
