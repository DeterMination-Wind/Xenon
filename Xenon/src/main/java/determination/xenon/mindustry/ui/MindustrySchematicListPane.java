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
import com.jfoenix.controls.JFXListView;
import com.jfoenix.controls.JFXTextField;
import determination.xenon.mindustry.migrate.CrossInstanceResourceCopyService.ResourceKind;
import determination.xenon.mindustry.schematic.SchematicBlueprint;
import determination.xenon.mindustry.schematic.SchematicManager;
import determination.xenon.mindustry.schematic.SchematicPreview;
import determination.xenon.mindustry.schematic.SchematicReader;
import determination.xenon.mindustry.schematic.SchematicSummary;
import determination.xenon.mindustry.schematic.SchematicWriter;
import determination.xenon.task.Schedulers;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.FXUtils;
import determination.xenon.ui.SVG;
import determination.xenon.ui.construct.AdvancedListItem;
import determination.xenon.ui.construct.DialogCloseEvent;
import determination.xenon.ui.construct.MessageDialogPane;
import determination.xenon.ui.construct.PageAware;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.TextArea;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.FileChooser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/// Per-instance Mindustry schematic manager.
@NotNullByDefault
public final class MindustrySchematicListPane extends BorderPane implements PageAware {

    /// Directory that stores Mindustry `.msch` files for this instance.
    private final Path schematicsDir;

    /// Disk-backed manager for import, export, delete, and listing.
    private final SchematicManager manager;

    /// Status label for loading and visible item counts.
    private final Label status = new Label();

    /// Search box filtering the virtualized schematic list.
    private final JFXTextField search = new JFXTextField();

    /// Virtualized list of schematic summaries.
    private final JFXListView<SchematicSummary> list = new JFXListView<>();

    /// Last fully scanned schematic list before search filtering.
    private @Unmodifiable List<SchematicSummary> allItems = List.of();
    private final ResourceListShell paginationShell;

    /// Selected schematic files for cross-instance copy.
    private final Set<Path> selectedFiles = new LinkedHashSet<>();

    private final JFXButton selectAll;
    private final JFXButton clearSelection;
    private final JFXButton copyToInstance;

    /// Rendered thumbnails keyed by schematic file, rebuilt with each scan.
    private final Map<Path, WritableImage> previews = new HashMap<>();

    /// Thumbnail edge length in pixels.
    private static final int PREVIEW_SIZE = 44;

    /// Cheap directory fingerprint recorded by the last scan; `Long.MIN_VALUE`
    /// before the first one. Rendering thumbnails is the expensive part, so a
    /// tab switch only rescans when the folder actually changed.
    private volatile long lastScanSignature = Long.MIN_VALUE;

    /// Creates a schematic pane for one Mindustry data directory.
    public MindustrySchematicListPane(Path dataDir) {
        this.schematicsDir = dataDir.resolve("schematics");
        this.manager = new SchematicManager(schematicsDir);
        setPadding(new Insets(12));

        Label title = new Label(i18n("xenon.mindustry.schematic.title"));
        title.getStyleClass().add("title");
        Label hint = new Label(i18n("xenon.mindustry.schematic.hint", schematicsDir.toString()));
        hint.setWrapText(true);

        JFXButton refresh = FXUtils.newRaisedButton(i18n("button.refresh"));
        refresh.setOnAction(e -> reload());
        JFXButton importFile = FXUtils.newRaisedButton(i18n("xenon.mindustry.schematic.import.file"));
        importFile.setOnAction(e -> chooseAndImport());
        JFXButton importClipboard = FXUtils.newRaisedButton(i18n("xenon.mindustry.schematic.import.clipboard"));
        importClipboard.setOnAction(e -> importFromClipboard());
        JFXButton openFolder = FXUtils.newRaisedButton(i18n("folder.schematics"));
        openFolder.setOnAction(e -> FXUtils.openFolder(schematicsDir));

        search.setPromptText(i18n("xenon.mindustry.schematic.search"));
        search.textProperty().addListener((obs, old, value) -> rebuildList());
        HBox.setHgrow(search, Priority.ALWAYS);

        HBox toolbar = new HBox(8, refresh, importFile, importClipboard, openFolder);
        toolbar.setAlignment(Pos.CENTER_LEFT);

        selectAll = FXUtils.newRaisedButton(i18n("xenon.mindustry.modlist.select.all"));
        selectAll.setOnAction(e -> {
            for (SchematicSummary s : list.getItems()) {
                selectedFiles.add(s.file());
            }
            list.refresh();
            updateBatchButtons();
        });
        clearSelection = FXUtils.newRaisedButton(i18n("xenon.mindustry.modlist.select.clear"));
        clearSelection.setOnAction(e -> {
            selectedFiles.clear();
            list.refresh();
            updateBatchButtons();
        });
        copyToInstance = FXUtils.newRaisedButton(i18n("xenon.mindustry.copy.button", 0));
        copyToInstance.setOnAction(e -> MindustryResourceCopyDialog.show(
                schematicsDir, ResourceKind.SCHEMATICS, List.copyOf(selectedFiles), null));
        FlowPane batchToolbar = new FlowPane(8, 6, selectAll, clearSelection, copyToInstance);
        batchToolbar.setAlignment(Pos.CENTER_LEFT);

        VBox header = new VBox(6, title, hint, toolbar, batchToolbar, search, status);
        header.setPadding(new Insets(0, 0, 8, 0));
        setTop(header);

        list.getStyleClass().addAll("no-padding", "no-horizontal-scrollbar");
        list.setItems(FXCollections.observableArrayList());
        list.setCellFactory(lv -> new SchematicCell());
        list.setFixedCellSize(68);
        list.setPlaceholder(new Label(i18n("xenon.mindustry.schematic.empty")));
        this.paginationShell = new ResourceListShell(
                ResourceListShell.DEFAULT_PAGE_SIZE, this::rebuildList, () -> list.scrollTo(0));
        search.textProperty().addListener((obs, oldVal, newVal) -> paginationShell.resetToFirstPage());
        setCenter(list);
        setBottom(paginationShell.getFooterBar());

        reload();
    }

    /// Rescans only when the folder changed since the last scan.
    ///
    /// Schematics are written by the game while playing, so a cached list went
    /// stale; re-rendering every thumbnail on each tab switch would waste the
    /// IO thread on unchanged content.
    @Override
    public void onPageShown() {
        if (scanSignature() != lastScanSignature) {
            reload();
        }
    }

    /// Fingerprints the schematic folder by name, size and modification time.
    ///
    /// @return the fingerprint, or `Long.MIN_VALUE` when the folder is unreadable
    private long scanSignature() {
        long signature = 17L;
        if (!Files.isDirectory(schematicsDir)) {
            return signature;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(schematicsDir)) {
            long count = 0L;
            long sizes = 0L;
            long stamps = 0L;
            for (Path file : stream) {
                if (!Files.isRegularFile(file)) continue;
                count++;
                try {
                    sizes += Files.size(file);
                    stamps += Files.getLastModifiedTime(file).toMillis();
                } catch (IOException ignored) {
                    // A file that vanishes mid-scan still changes the count.
                }
            }
            signature = signature * 31 + count;
            signature = signature * 31 + sizes;
            signature = signature * 31 + stamps;
        } catch (IOException ex) {
            LOG.debug("Cannot fingerprint " + schematicsDir + ": " + ex.getMessage());
        }
        return signature;
    }

    /// Reloads schematic metadata from disk on the IO scheduler.
    private void reload() {
        status.setText(i18n("xenon.mindustry.schematic.loading"));
        list.getItems().clear();
        Schedulers.io().execute(() -> {
            try {
                long signature = scanSignature();
                List<SchematicSummary> items = manager.list();
                Map<Path, WritableImage> rendered = renderPreviews(items);
                Platform.runLater(() -> {
                    lastScanSignature = signature;
                    previews.clear();
                    previews.putAll(rendered);
                    populate(items);
                });
            } catch (IOException ex) {
                LOG.warning("Failed to scan schematics", ex);
                Platform.runLater(() -> status.setText(
                        i18n("xenon.mindustry.schematic.failed") + " " + ex.getMessage()));
            }
        });
    }

    /// Renders thumbnails for the scanned schematics.
    ///
    /// Parsing is the expensive half (inflate + tile walk), so it runs on the IO
    /// thread with the scan. A schematic that cannot be parsed keeps the generic
    /// icon instead of failing the whole list.
    ///
    /// @param items scanned schematics
    /// @return rendered images keyed by file
    private Map<Path, WritableImage> renderPreviews(List<SchematicSummary> items) {
        Map<Path, WritableImage> rendered = new HashMap<>();
        for (SchematicSummary item : items) {
            try {
                SchematicBlueprint blueprint = SchematicReader.readBlueprint(item.file());
                rendered.put(item.file(), toFxImage(SchematicPreview.render(blueprint, PREVIEW_SIZE)));
            } catch (IOException | RuntimeException ex) {
                LOG.debug("No thumbnail for " + item.file().getFileName() + ": " + ex.getMessage());
            }
        }
        return rendered;
    }

    /// Converts a rendered ARGB buffer into a JavaFX image.
    ///
    /// @param image rendered preview
    /// @return JavaFX image ready for an [ImageView]
    private static WritableImage toFxImage(SchematicPreview.Image image) {
        WritableImage fx = new WritableImage(image.width(), image.height());
        fx.getPixelWriter().setPixels(0, 0, image.width(), image.height(),
                PixelFormat.getIntArgbInstance(), image.pixels(), 0, image.width());
        return fx;
    }

    /// Stores a completed scan and applies the current search filter.
    private void populate(List<SchematicSummary> items) {
        allItems = List.copyOf(items);
        Set<Path> valid = new LinkedHashSet<>();
        for (SchematicSummary item : allItems) {
            valid.add(item.file());
        }
        selectedFiles.retainAll(valid);
        rebuildList();
    }

    private void updateBatchButtons() {
        int count = selectedFiles.size();
        copyToInstance.setText(i18n("xenon.mindustry.copy.button", count));
        copyToInstance.setDisable(count == 0);
        clearSelection.setDisable(count == 0);
        selectAll.setDisable(list.getItems().isEmpty());
    }

    /// Rebuilds visible rows from the last scan and current search text.
    private void rebuildList() {
        String q = search.getText() == null
                ? ""
                : search.getText().trim().toLowerCase(Locale.ROOT);
        List<SchematicSummary> visible = new ArrayList<>();
        for (SchematicSummary item : allItems) {
            if (matches(item, q)) {
                visible.add(item);
            }
        }
        list.getItems().setAll(paginationShell.slice(visible));
        status.setText(i18n("xenon.mindustry.schematic.count", visible.size()));
        updateBatchButtons();
    }

    /// Builds a single schematic row for the virtual list.
    private AdvancedListItem buildRow(SchematicSummary s) {
        AdvancedListItem item = new AdvancedListItem();
        item.setMinWidth(0);
        item.setMaxWidth(Double.MAX_VALUE);
        CheckBox check = new CheckBox();
        check.setSelected(selectedFiles.contains(s.file()));
        check.setOnAction(e -> {
            if (check.isSelected()) {
                selectedFiles.add(s.file());
            } else {
                selectedFiles.remove(s.file());
            }
            updateBatchButtons();
        });
        javafx.scene.Node thumbNode;
        @Nullable WritableImage thumbnail = previews.get(s.file());
        if (thumbnail != null) {
            ImageView view = new ImageView(thumbnail);
            view.setFitWidth(PREVIEW_SIZE);
            view.setFitHeight(PREVIEW_SIZE);
            view.setSmooth(false);
            view.setMouseTransparent(true);
            thumbNode = view;
        } else {
            thumbNode = SVG.SCHEMA.createIcon(24);
        }
        HBox leftBox = new HBox(8, check, thumbNode);
        leftBox.setAlignment(Pos.CENTER_LEFT);
        javafx.scene.layout.BorderPane.setMargin(leftBox, new Insets(0, 8, 0, 0));
        javafx.scene.layout.BorderPane.setAlignment(leftBox, Pos.CENTER);
        item.setLeftGraphic(leftBox);
        String name = s.name().isEmpty() ? s.file().getFileName().toString() : s.name();
        item.setTitle(name + "  ·  " + s.width() + "×" + s.height());
        String baseSubtitle = s.description().isEmpty() ? s.file().getFileName().toString() : s.description();
        List<String> labels = SchematicWriter.parseLabels(s.tags().get(SchematicWriter.TAG_LABELS));
        item.setSubtitle(labels.isEmpty()
                ? baseSubtitle
                : baseSubtitle + "  ·  " + String.join(", ", labels));

        HBox actions = new HBox(4);
        actions.setAlignment(Pos.CENTER_RIGHT);
        actions.setMinWidth(Region.USE_PREF_SIZE);
        actions.setMaxWidth(Region.USE_PREF_SIZE);
        JFXButton edit = FXUtils.newRaisedButton(i18n("xenon.mindustry.schematic.edit"));
        edit.setOnAction(e -> showEditMetadataDialog(s));
        JFXButton copy = FXUtils.newRaisedButton(i18n("xenon.mindustry.schematic.copy"));
        copy.setOnAction(e -> Schedulers.io().execute(() -> {
            try {
                String b64 = manager.exportBase64(s.file());
                Platform.runLater(() -> {
                    ClipboardContent cc = new ClipboardContent();
                    cc.putString(b64);
                    Clipboard.getSystemClipboard().setContent(cc);
                    Controllers.showToast(i18n("xenon.mindustry.schematic.copy.done"));
                });
            } catch (IOException ex) {
                Platform.runLater(() -> showError(ex));
            }
        }));
        JFXButton export = FXUtils.newRaisedButton(i18n("xenon.mindustry.schematic.export"));
        export.setOnAction(e -> exportAs(s));
        JFXButton delete = FXUtils.newRaisedButton(i18n("button.delete"));
        delete.setOnAction(e -> Schedulers.io().execute(() -> {
            try (var lease = determination.xenon.mindustry.DataLease.acquire(schematicsDir.getParent())) {
                manager.delete(s.file());
                Platform.runLater(this::reload);
            } catch (IOException ex) {
                Platform.runLater(() -> showError(ex));
            }
        }));
        actions.getChildren().setAll(edit, copy, export, delete);
        item.setRightGraphic(actions);
        return item;
    }

    /// Opens a file chooser and imports the selected `.msch` file.
    private void chooseAndImport() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(i18n("xenon.mindustry.schematic.import.file"));
        chooser.getExtensionFilters().add(
                new FileChooser.ExtensionFilter("Mindustry schematic (*.msch)", "*.msch"));
        @Nullable java.io.File f = chooser.showOpenDialog(Controllers.getStage());
        if (f == null) return;
        Schedulers.io().execute(() -> {
            try (var lease = determination.xenon.mindustry.DataLease.acquire(schematicsDir.getParent())) {
                manager.importFile(f.toPath());
                Platform.runLater(this::reload);
            } catch (IOException ex) {
                LOG.warning("Failed to import schematic " + f, ex);
                Platform.runLater(() -> showError(ex));
            }
        });
    }

    /// Imports a schematic from the current system clipboard text.
    private void importFromClipboard() {
        @Nullable String s = Clipboard.getSystemClipboard().getString();
        if (s == null || s.isBlank()) {
            Controllers.dialog(i18n("xenon.mindustry.schematic.import.clipboard.empty"),
                    i18n("message.warning"), MessageDialogPane.MessageType.WARNING);
            return;
        }
        Schedulers.io().execute(() -> {
            try (var lease = determination.xenon.mindustry.DataLease.acquire(schematicsDir.getParent())) {
                manager.importBase64(s);
                Platform.runLater(this::reload);
            } catch (IOException ex) {
                Platform.runLater(() -> showError(ex));
            }
        });
    }

    /// Opens a modal dialog to edit a schematic's name, description, and labels
    /// and writes the updated metadata back to the `.msch` file losslessly.
    private void showEditMetadataDialog(SchematicSummary summary) {
        JFXDialogLayout layout = new JFXDialogLayout();
        layout.setHeading(new Label(i18n("xenon.mindustry.schematic.edit.title")));

        Label nameLabel = new Label(i18n("xenon.mindustry.schematic.edit.name"));
        JFXTextField nameField = new JFXTextField(summary.name());
        nameField.setPromptText(i18n("xenon.mindustry.schematic.edit.name"));

        Label descLabel = new Label(i18n("xenon.mindustry.schematic.edit.description"));
        TextArea descField = new TextArea(summary.description());
        descField.setWrapText(true);
        descField.setPrefRowCount(3);

        Label labelsLabel = new Label(i18n("xenon.mindustry.schematic.edit.labels"));
        List<String> existingLabels = SchematicWriter.parseLabels(
                summary.tags().get(SchematicWriter.TAG_LABELS));
        JFXTextField labelsField = new JFXTextField(String.join(", ", existingLabels));
        labelsField.setPromptText(i18n("xenon.mindustry.schematic.edit.labels.prompt"));

        VBox body = new VBox(8, nameLabel, nameField, descLabel, descField, labelsLabel, labelsField);
        body.setPadding(new Insets(4, 0, 0, 0));
        body.setPrefWidth(420);
        layout.setBody(body);

        JFXButton cancel = new JFXButton(i18n("button.cancel"));
        cancel.setOnAction(e -> layout.fireEvent(new DialogCloseEvent()));

        JFXButton save = new JFXButton(i18n("xenon.mindustry.schematic.edit.save"));
        save.getStyleClass().add("dialog-accept");
        save.setDefaultButton(true);
        save.setOnAction(e -> {
            String newName = nameField.getText() == null ? "" : nameField.getText().trim();
            String newDesc = descField.getText() == null ? "" : descField.getText();
            List<String> newLabels = SchematicWriter.parseUserLabels(labelsField.getText());
            layout.fireEvent(new DialogCloseEvent());
            Schedulers.io().execute(() -> {
                try (var lease = determination.xenon.mindustry.DataLease.acquire(schematicsDir.getParent())) {
                    manager.updateMetadata(summary.file(), newName, newDesc, newLabels);
                    Platform.runLater(() -> {
                        Controllers.showToast(i18n("xenon.mindustry.schematic.edit.done"));
                        reload();
                    });
                } catch (IOException | RuntimeException ex) {
                    LOG.warning("Failed to update schematic metadata for " + summary.file(), ex);
                    Platform.runLater(() -> showError(ex));
                }
            });
        });

        layout.setActions(cancel, save);
        Controllers.dialog(layout);
    }

    /// Exports the selected schematic to a user-chosen file.
    private void exportAs(SchematicSummary s) {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(i18n("xenon.mindustry.schematic.export"));
        chooser.setInitialFileName(s.file().getFileName().toString());
        chooser.getExtensionFilters().add(
                new FileChooser.ExtensionFilter("Mindustry schematic (*.msch)", "*.msch"));
        @Nullable java.io.File f = chooser.showSaveDialog(Controllers.getStage());
        if (f == null) return;
        Schedulers.io().execute(() -> {
            try {
                manager.exportFile(s.file(), f.toPath());
                Platform.runLater(() -> Controllers.showToast(i18n("xenon.mindustry.schematic.export.done")));
            } catch (IOException ex) {
                Platform.runLater(() -> showError(ex));
            }
        });
    }

    /// Shows an error dialog for schematic operations.
    private void showError(Throwable ex) {
        Controllers.dialog(ex.getMessage(), i18n("message.error"), MessageDialogPane.MessageType.ERROR);
    }

    /// Returns whether a schematic summary matches the current lowercase query.
    private static boolean matches(SchematicSummary summary, String q) {
        if (q.isEmpty()) return true;
        if (contains(summary.name(), q)) return true;
        if (contains(summary.description(), q)) return true;
        if (contains(summary.file().getFileName().toString(), q)) return true;
        for (Map.Entry<String, String> entry : summary.tags().entrySet()) {
            if (contains(entry.getKey(), q) || contains(entry.getValue(), q)) {
                return true;
            }
        }
        return false;
    }

    /// Performs a null-tolerant lowercase substring check.
    private static boolean contains(@Nullable String text, String q) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(q);
    }

    /// Recyclable virtual-list cell for schematic summaries.
    private final class SchematicCell extends ListCell<SchematicSummary> {
        /// Creates a schematic cell whose width is bound to the list viewport.
        SchematicCell() {
            setText(null);
            FXUtils.limitCellWidth(list, this);
        }

        /// Prevents long row content from increasing the virtual list viewport width.
        @Override
        protected double computePrefWidth(double height) {
            return 0;
        }

        /// Updates the visible row graphic for the current schematic summary.
        @Override
        protected void updateItem(@Nullable SchematicSummary summary, boolean empty) {
            super.updateItem(summary, empty);
            setText(null);
            setGraphic(empty || summary == null ? null : buildRow(summary));
        }
    }
}
