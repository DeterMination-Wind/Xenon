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
import com.jfoenix.controls.JFXCheckBox;
import com.jfoenix.controls.JFXTextField;
import determination.xenon.mindustry.map.MapResourceAnalyzer;
import determination.xenon.mindustry.map.MapResourceStats;
import determination.xenon.mindustry.map.ModResourceLayer;
import determination.xenon.mindustry.migrate.CrossInstanceResourceCopyService;
import determination.xenon.mindustry.migrate.CrossInstanceResourceCopyService.ResourceKind;
import determination.xenon.mindustry.trash.MindustryTrashService;
import determination.xenon.task.Schedulers;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.FXUtils;
import determination.xenon.ui.construct.MessageDialogPane;
import determination.xenon.ui.construct.PageAware;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.CheckBox;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/// Per-instance custom maps manager (`maps/*.msav`) supporting seven-category
/// resource & terrain statistics (effective-area denominator + mod attribute
/// fallback), multi-select, pagination/back-to-top, cross-instance copy,
/// import, and recycle-bin deletion.
@NotNullByDefault
public final class MindustryMapListPane extends BorderPane implements PageAware {

    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private record MapItem(
            Path file,
            String name,
            long size,
            Instant modified,
            @Nullable MapResourceStats stats
    ) {}

    private final Path dataDir;
    private final Path mapsDir;
    private final Path trashRoot;
    private final Label status = new Label();
    private final JFXTextField search = new JFXTextField();
    private final VBox listBox = new VBox(2);
    private final ScrollPane scroll;
    private final ResourceListShell shell;
    private final Set<Path> selectedFiles = new LinkedHashSet<>();
    private final Map<Path, CheckBox> rowCheckBoxes = new LinkedHashMap<>();
    private List<MapItem> allMaps = List.of();
    private List<MapItem> visibleMaps = List.of();

    private final JFXButton selectAll;
    private final JFXButton clearSelection;
    private final JFXButton copyToInstance;
    private final JFXButton batchDelete;

    /// Creates a custom map manager for one instance data directory.
    ///
    /// @param dataDir   effective instance data directory owning `maps/`
    /// @param trashRoot root directory that owns `.trash/`
    public MindustryMapListPane(Path dataDir, Path trashRoot) {
        this.dataDir = dataDir;
        this.mapsDir = dataDir.resolve("maps");
        this.trashRoot = trashRoot;
        setPadding(new Insets(12));

        Label title = new Label(i18n("xenon.mindustry.map.title"));
        title.getStyleClass().add("title");
        Label hint = new Label(i18n("xenon.mindustry.map.hint", mapsDir.toString()));
        hint.setWrapText(true);

        JFXButton refresh = FXUtils.newRaisedButton(i18n("button.refresh"));
        refresh.setOnAction(e -> reload());
        JFXButton importBtn = FXUtils.newRaisedButton(i18n("xenon.mindustry.map.import"));
        importBtn.setOnAction(e -> chooseAndImport());
        JFXButton openFolder = FXUtils.newRaisedButton(i18n("xenon.mindustry.map.open_folder"));
        openFolder.setOnAction(e -> FXUtils.openFolder(mapsDir));

        HBox toolbar = new HBox(8, refresh, importBtn, openFolder);
        toolbar.setAlignment(Pos.CENTER_LEFT);

        selectAll = FXUtils.newRaisedButton(i18n("xenon.mindustry.modlist.select.all"));
        selectAll.setOnAction(e -> selectVisible(true));
        clearSelection = FXUtils.newRaisedButton(i18n("xenon.mindustry.modlist.select.clear"));
        clearSelection.setOnAction(e -> clearAllSelection());
        copyToInstance = FXUtils.newRaisedButton(i18n("xenon.mindustry.copy.button", 0));
        copyToInstance.setOnAction(e -> openCopyDialog());
        batchDelete = FXUtils.newRaisedButton(i18n("xenon.mindustry.modlist.batch.delete", 0));
        batchDelete.setOnAction(e -> confirmBatchDelete());

        FlowPane batchBar = new FlowPane(8, 6, selectAll, clearSelection, copyToInstance, batchDelete);
        batchBar.setAlignment(Pos.CENTER_LEFT);

        scroll = new ScrollPane(listBox);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.setVbarPolicy(ScrollPane.ScrollBarPolicy.AS_NEEDED);
        FXUtils.smoothScrolling(scroll);

        shell = new ResourceListShell(scroll, this::rebuildList);

        search.setPromptText(i18n("xenon.mindustry.map.search"));
        search.textProperty().addListener((obs, o, n) -> {
            shell.resetToFirstPage();
            rebuildList();
        });

        VBox header = new VBox(6, title, hint, toolbar, batchBar, search, status);
        header.setPadding(new Insets(0, 0, 8, 0));
        setTop(header);
        setCenter(scroll);
        setBottom(shell.getFooterBar());

        updateBatchBar();
        reload();
    }

    @Override
    public void onPageShown() {
        shell.resetToFirstPage();
        reload();
    }

    private void reload() {
        status.setText(i18n("message.doing"));
        Schedulers.io().execute(() -> {
            try {
                ModResourceLayer modLayer = ModResourceLayer.loadFromDataDir(dataDir);
                List<Path> files = CrossInstanceResourceCopyService.listMatchingFiles(mapsDir, ResourceKind.MAPS);
                List<MapItem> items = new ArrayList<>(files.size());
                for (Path f : files) {
                    @Nullable MapResourceStats stats = null;
                    try {
                        stats = MapResourceAnalyzer.analyze(f, modLayer);
                    } catch (IOException | RuntimeException ex) {
                        LOG.debug("Skipping resource analysis for " + f.getFileName() + ": " + ex.getMessage());
                    }
                    items.add(new MapItem(
                            f,
                            f.getFileName().toString(),
                            Files.size(f),
                            Files.getLastModifiedTime(f).toInstant(),
                            stats));
                }
                Platform.runLater(() -> {
                    allMaps = List.copyOf(items);
                    Set<Path> valid = new LinkedHashSet<>();
                    for (MapItem item : allMaps) {
                        valid.add(item.file());
                    }
                    selectedFiles.retainAll(valid);
                    rebuildList();
                });
            } catch (IOException ex) {
                LOG.warning("Failed to list maps in " + mapsDir, ex);
                Platform.runLater(() -> status.setText(ex.getMessage()));
            }
        });
    }

    private void rebuildList() {
        String query = search.getText() == null ? "" : search.getText().trim().toLowerCase(Locale.ROOT);
        List<MapItem> filtered = new ArrayList<>();
        for (MapItem item : allMaps) {
            if (query.isEmpty() || item.name().toLowerCase(Locale.ROOT).contains(query)) {
                filtered.add(item);
            }
        }
        visibleMaps = List.copyOf(filtered);
        List<MapItem> pageSlice = shell.slice(visibleMaps);
        listBox.getChildren().clear();
        rowCheckBoxes.clear();

        if (pageSlice.isEmpty()) {
            Label empty = new Label(i18n("xenon.mindustry.map.empty"));
            empty.getStyleClass().add("subtitle-label");
            empty.setPadding(new Insets(12));
            listBox.getChildren().add(empty);
        } else {
            for (MapItem item : pageSlice) {
                listBox.getChildren().add(buildRow(item));
            }
        }
        status.setText(i18n("xenon.mindustry.map.count", visibleMaps.size(), allMaps.size()));
        updateBatchBar();
    }

    private HBox buildRow(MapItem item) {
        JFXCheckBox check = new JFXCheckBox();
        check.setSelected(selectedFiles.contains(item.file()));
        check.selectedProperty().addListener((obs, oldVal, now) -> {
            if (now) {
                selectedFiles.add(item.file());
            } else {
                selectedFiles.remove(item.file());
            }
            updateBatchBar();
        });
        rowCheckBoxes.put(item.file(), check);

        Label name = new Label(item.name());
        name.getStyleClass().add("title-label");

        StringBuilder metaText = new StringBuilder(formatSize(item.size()))
                .append(" · ")
                .append(STAMP.format(item.modified()));
        @Nullable MapResourceStats stats = item.stats();
        if (stats != null) {
            metaText.append(" · ").append(stats.formatCompactSummary());
        }
        Label meta = new Label(metaText.toString());
        meta.getStyleClass().add("subtitle-label");
        VBox info = new VBox(2, name, meta);
        HBox.setHgrow(info, Priority.ALWAYS);

        JFXButton detailBtn = FXUtils.newRaisedButton(i18n("xenon.mindustry.map.stats.button"));
        detailBtn.setDisable(stats == null);
        detailBtn.setOnAction(e -> {
            if (stats != null) {
                showResourceDetails(item.name(), stats);
            }
        });

        JFXButton deleteBtn = FXUtils.newRaisedButton(i18n("button.delete"));
        deleteBtn.setOnAction(e -> confirmDelete(List.of(item.file())));

        HBox row = new HBox(8, check, info, detailBtn, deleteBtn);
        row.setAlignment(Pos.CENTER_LEFT);
        row.setPadding(new Insets(6, 8, 6, 8));
        row.getStyleClass().add("community-reply");
        return row;
    }

    private void showResourceDetails(String mapName, MapResourceStats stats) {
        StringBuilder sb = new StringBuilder();
        sb.append(i18n("xenon.mindustry.map.stats.effective",
                stats.width(), stats.height(), stats.effectiveTiles(), stats.totalTiles(), stats.solidWallTiles()))
                .append("\n\n");
        appendCategory(sb, i18n("xenon.mindustry.map.stats.floor_ores"), stats.floorOres(), stats, false);
        appendCategory(sb, i18n("xenon.mindustry.map.stats.wall_ores"), stats.wallOres(), stats, false);
        appendCategory(sb, i18n("xenon.mindustry.map.stats.mineable_floors"), stats.mineableFloors(), stats, false);
        appendCategory(sb, i18n("xenon.mindustry.map.stats.liquid_floors"), stats.liquidFloors(), stats, false);
        appendCategory(sb, i18n("xenon.mindustry.map.stats.attribute_floors"), stats.attributeFloors(), stats, true);
        sb.append(String.format(Locale.ROOT, "• %s: %d (%.1f%%)%n",
                i18n("xenon.mindustry.map.stats.buildable"),
                stats.buildableTiles(), stats.percentOfEffective(stats.buildableTiles())));
        sb.append(String.format(Locale.ROOT, "• %s: %d (%.1f%%)%n",
                i18n("xenon.mindustry.map.stats.core"),
                stats.coreTiles(), stats.percentOfEffective(stats.coreTiles())));
        Controllers.dialog(sb.toString(),
                i18n("xenon.mindustry.map.stats.title", mapName),
                MessageDialogPane.MessageType.INFO);
    }

    private static void appendCategory(StringBuilder sb, String title, Map<String, Long> items,
                                       MapResourceStats stats, boolean isAttributeCategory) {
        long total = 0L;
        for (long v : items.values()) {
            total += v;
        }
        sb.append(String.format(Locale.ROOT, "• %s: %d (%.1f%%)%n",
                title, total, stats.percentOfEffective(total)));
        for (Map.Entry<String, Long> entry : items.entrySet()) {
            String key = entry.getKey();
            String customTag = isAttributeCategory && MapResourceStats.isCustomAttribute(key) ? " [mod]" : "";
            sb.append(String.format(Locale.ROOT, "    - %s%s: %d (%.1f%%)%n",
                    key, customTag, entry.getValue(), stats.percentOfEffective(entry.getValue())));
        }
    }

    private void selectVisible(boolean select) {
        for (MapItem item : visibleMaps) {
            if (select) {
                selectedFiles.add(item.file());
            } else {
                selectedFiles.remove(item.file());
            }
            @Nullable CheckBox cb = rowCheckBoxes.get(item.file());
            if (cb != null) {
                cb.setSelected(select);
            }
        }
        updateBatchBar();
    }

    private void clearAllSelection() {
        selectedFiles.clear();
        for (CheckBox cb : rowCheckBoxes.values()) {
            cb.setSelected(false);
        }
        updateBatchBar();
    }

    private void updateBatchBar() {
        int count = selectedFiles.size();
        selectAll.setDisable(visibleMaps.isEmpty());
        clearSelection.setDisable(count == 0);
        copyToInstance.setText(i18n("xenon.mindustry.copy.button", count));
        copyToInstance.setDisable(count == 0);
        batchDelete.setText(i18n("xenon.mindustry.modlist.batch.delete", count));
        batchDelete.setDisable(count == 0);
    }

    private void openCopyDialog() {
        MindustryResourceCopyDialog.show(mapsDir, ResourceKind.MAPS, List.copyOf(selectedFiles), null);
    }

    private void confirmBatchDelete() {
        if (selectedFiles.isEmpty()) {
            return;
        }
        confirmDelete(List.copyOf(selectedFiles));
    }

    private void confirmDelete(List<Path> targets) {
        Controllers.confirm(
                i18n("xenon.mindustry.map.delete.confirm", targets.size()),
                i18n("xenon.mindustry.map.title"),
                () -> Schedulers.io().execute(() -> {
                    MindustryTrashService trash = new MindustryTrashService(trashRoot);
                    int deleted = 0;
                    List<String> errors = new ArrayList<>();
                    for (Path file : targets) {
                        try (var lease = determination.xenon.mindustry.DataLease.acquire(mapsDir.getParent())) {
                            trash.trash(file, ResourceKind.MAPS.trashKind());
                            deleted++;
                        } catch (IOException ex) {
                            errors.add(file.getFileName() + ": " + ex.getMessage());
                        }
                    }
                    int finalDeleted = deleted;
                    Platform.runLater(() -> {
                        if (!errors.isEmpty()) {
                            Controllers.dialog(String.join("\n", errors),
                                    i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                        } else if (finalDeleted > 0) {
                            Controllers.showToast(i18n("xenon.mindustry.map.deleted", finalDeleted));
                        }
                        reload();
                    });
                }),
                null);
    }

    private void chooseAndImport() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(i18n("xenon.mindustry.map.import"));
        chooser.getExtensionFilters().add(new FileChooser.ExtensionFilter("Mindustry Map (*.msav)", "*.msav"));
        @Nullable List<File> files = chooser.showOpenMultipleDialog(Controllers.getStage());
        if (files == null || files.isEmpty()) {
            return;
        }
        Schedulers.io().execute(() -> {
            try (var lease = determination.xenon.mindustry.DataLease.acquire(mapsDir.getParent())) {
                Files.createDirectories(mapsDir);
                int imported = 0;
                for (File f : files) {
                    Path dst = mapsDir.resolve(f.getName());
                    Files.copy(f.toPath(), dst, StandardCopyOption.REPLACE_EXISTING);
                    imported++;
                }
                int count = imported;
                Platform.runLater(() -> {
                    Controllers.showToast(i18n("xenon.mindustry.map.imported", count));
                    reload();
                });
            } catch (IOException ex) {
                LOG.warning("Failed to import maps", ex);
                Platform.runLater(() -> Controllers.dialog(ex.getMessage(),
                        i18n("message.error"), MessageDialogPane.MessageType.ERROR));
            }
        });
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024L) {
            return bytes + " B";
        }
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0);
        }
        return String.format(Locale.ROOT, "%.2f MiB", bytes / (1024.0 * 1024.0));
    }
}
