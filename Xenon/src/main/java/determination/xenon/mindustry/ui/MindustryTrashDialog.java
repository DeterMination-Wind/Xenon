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
import com.jfoenix.controls.JFXDialogLayout;
import determination.xenon.mindustry.trash.MindustryTrashService;
import determination.xenon.mindustry.trash.MindustryTrashService.BatchDeleteResult;
import determination.xenon.mindustry.trash.MindustryTrashService.BatchRestoreResult;
import determination.xenon.mindustry.trash.MindustryTrashService.Entry;
import determination.xenon.mindustry.trash.MindustryTrashService.RestoreConflictPolicy;
import determination.xenon.mindustry.trash.MindustryTrashService.SortOrder;
import determination.xenon.setting.Profile;
import determination.xenon.setting.Profiles;
import determination.xenon.task.Schedulers;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.FXUtils;
import determination.xenon.ui.construct.DialogCloseEvent;
import determination.xenon.ui.construct.MessageDialogPane;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.ToggleButton;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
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

/// Recycle-bin browser supporting batch restore, batch permanent delete,
/// multi-kind filtering, unified sorting, and missing-payload indicators.
@NotNullByDefault
public final class MindustryTrashDialog {

    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private static final class DialogState {
        final JFXDialogLayout layout;
        final MindustryTrashService service;
        final @Nullable Profile profile;
        List<Entry> allEntries = List.of();
        Map<Path, Boolean> restorableMap = Map.of();
        final Set<String> selectedKinds = new LinkedHashSet<>();
        final Set<Path> selectedEntryDirs = new LinkedHashSet<>();
        SortOrder sortOrder = SortOrder.NEWEST_FIRST;

        DialogState(JFXDialogLayout layout, MindustryTrashService service, @Nullable Profile profile) {
            this.layout = layout;
            this.service = service;
            this.profile = profile;
        }
    }

    /// Opens the trash browser for one root.
    ///
    /// @param profile profile whose version list is refreshed after restore, or `null`
    /// @param root    root whose `.trash/` is shown
    public static void show(@Nullable Profile profile, Path root) {
        MindustryTrashService service = new MindustryTrashService(root);
        JFXDialogLayout layout = new JFXDialogLayout();
        layout.setPrefWidth(680);
        layout.setHeading(new Label(i18n("xenon.trash.title")));
        layout.setBody(new Label(i18n("message.doing")));
        JFXButton close = new JFXButton(i18n("button.close"));
        close.getStyleClass().add("dialog-accept");
        close.setOnAction(e -> layout.fireEvent(new DialogCloseEvent()));
        layout.setActions(close);
        Controllers.dialog(layout);
        reload(new DialogState(layout, service, profile));
    }

    private static void reload(DialogState state) {
        Schedulers.io().execute(() -> {
            try {
                List<Entry> entries = state.service.list();
                Map<Path, Boolean> canRestore = new LinkedHashMap<>(entries.size());
                for (Entry entry : entries) {
                    canRestore.put(entry.directory(), state.service.canRestore(entry));
                }
                Platform.runLater(() -> {
                    state.allEntries = entries;
                    state.restorableMap = canRestore;
                    Set<Path> validDirs = canRestore.keySet();
                    state.selectedEntryDirs.retainAll(validDirs);
                    render(state);
                });
            } catch (IOException e) {
                LOG.warning("Cannot list the recycle bin", e);
                Platform.runLater(() -> state.layout.setBody(new Label(e.getMessage())));
            }
        });
    }

    private static void render(DialogState state) {
        Label hint = new Label(i18n("xenon.trash.hint"));
        hint.getStyleClass().add("subtitle-label");
        hint.setWrapText(true);

        // Kind filter chips + sort dropdown.
        Set<String> availableKinds = new LinkedHashSet<>();
        for (Entry entry : state.allEntries) {
            availableKinds.add(entry.kind().toLowerCase(Locale.ROOT));
        }
        state.selectedKinds.retainAll(availableKinds);

        FlowPane filterRow = new FlowPane(6, 6);
        filterRow.setAlignment(Pos.CENTER_LEFT);
        ToggleButton allChip = new ToggleButton(i18n("xenon.trash.filter.all"));
        allChip.getStyleClass().add("xenon-filter-chip");
        allChip.setSelected(state.selectedKinds.isEmpty());
        allChip.setOnAction(e -> {
            state.selectedKinds.clear();
            render(state);
        });
        filterRow.getChildren().add(allChip);

        for (String kind : availableKinds) {
            ToggleButton chip = new ToggleButton(kindLabel(kind));
            chip.getStyleClass().add("xenon-filter-chip");
            chip.setSelected(state.selectedKinds.contains(kind));
            chip.setOnAction(e -> {
                if (chip.isSelected()) {
                    state.selectedKinds.add(kind);
                } else {
                    state.selectedKinds.remove(kind);
                }
                render(state);
            });
            filterRow.getChildren().add(chip);
        }

        ComboBox<SortOrder> sortBox = new ComboBox<>(FXCollections.observableArrayList(SortOrder.values()));
        sortBox.setValue(state.sortOrder);
        sortBox.setCellFactory(lv -> new ListCell<>() {
            @Override
            protected void updateItem(@Nullable SortOrder item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : sortLabel(item));
            }
        });
        sortBox.setButtonCell(new ListCell<>() {
            @Override
            protected void updateItem(@Nullable SortOrder item, boolean empty) {
                super.updateItem(item, empty);
                setText(empty || item == null ? null : sortLabel(item));
            }
        });
        sortBox.valueProperty().addListener((obs, o, n) -> {
            if (n != null && n != state.sortOrder) {
                state.sortOrder = n;
                render(state);
            }
        });

        HBox.setHgrow(filterRow, Priority.ALWAYS);
        HBox filterBar = new HBox(10, filterRow, sortBox);
        filterBar.setAlignment(Pos.CENTER_LEFT);

        List<Entry> visible = state.service.filterAndSort(state.allEntries, state.selectedKinds, state.sortOrder);

        // Batch actions bar.
        JFXButton selectAllBtn = FXUtils.newRaisedButton(i18n("xenon.trash.select.all"));
        JFXButton clearSelBtn = FXUtils.newRaisedButton(i18n("xenon.trash.select.clear"));
        JFXButton batchRestoreBtn = FXUtils.newRaisedButton(i18n("xenon.trash.batch.restore", 0));
        JFXButton batchDeleteBtn = FXUtils.newRaisedButton(i18n("xenon.trash.batch.delete", 0));

        FlowPane batchBar = new FlowPane(8, 6, selectAllBtn, clearSelBtn, batchRestoreBtn, batchDeleteBtn);
        batchBar.setAlignment(Pos.CENTER_LEFT);

        Map<Path, CheckBox> rowCheckBoxes = new LinkedHashMap<>();
        Runnable syncBatchButtons = () -> {
            int totalSelected = state.selectedEntryDirs.size();
            int restorableSelected = 0;
            for (Path dir : state.selectedEntryDirs) {
                if (Boolean.TRUE.equals(state.restorableMap.get(dir))) {
                    restorableSelected++;
                }
            }
            selectAllBtn.setDisable(visible.isEmpty());
            clearSelBtn.setDisable(totalSelected == 0);
            batchRestoreBtn.setText(i18n("xenon.trash.batch.restore", restorableSelected));
            batchRestoreBtn.setDisable(restorableSelected == 0);
            batchDeleteBtn.setText(i18n("xenon.trash.batch.delete", totalSelected));
            batchDeleteBtn.setDisable(totalSelected == 0);
        };

        selectAllBtn.setOnAction(e -> {
            for (Entry entry : visible) {
                state.selectedEntryDirs.add(entry.directory());
                @Nullable CheckBox cb = rowCheckBoxes.get(entry.directory());
                if (cb != null) {
                    cb.setSelected(true);
                }
            }
            syncBatchButtons.run();
        });
        clearSelBtn.setOnAction(e -> {
            state.selectedEntryDirs.clear();
            for (CheckBox cb : rowCheckBoxes.values()) {
                cb.setSelected(false);
            }
            syncBatchButtons.run();
        });
        batchRestoreBtn.setOnAction(e -> startBatchRestore(state));
        batchDeleteBtn.setOnAction(e -> startBatchDelete(state));

        VBox rows = new VBox(6);
        if (visible.isEmpty()) {
            Label empty = new Label(i18n("xenon.trash.empty"));
            empty.getStyleClass().add("subtitle-label");
            rows.getChildren().add(empty);
        } else {
            for (Entry entry : visible) {
                boolean restorable = Boolean.TRUE.equals(state.restorableMap.get(entry.directory()));
                rows.getChildren().add(buildRow(state, entry, restorable, rowCheckBoxes, syncBatchButtons));
            }
        }
        syncBatchButtons.run();

        ScrollPane scroll = new ScrollPane(rows);
        scroll.setFitToWidth(true);
        scroll.setPrefViewportHeight(340);
        FXUtils.smoothScrolling(scroll);

        VBox body = new VBox(8, hint, filterBar, batchBar, scroll);
        body.setPadding(new Insets(4, 0, 0, 0));
        state.layout.setBody(body);
    }

    private static HBox buildRow(DialogState state,
                                 Entry entry,
                                 boolean restorable,
                                 Map<Path, CheckBox> rowCheckBoxes,
                                 Runnable syncBatchButtons) {
        JFXCheckBox check = new JFXCheckBox();
        check.setSelected(state.selectedEntryDirs.contains(entry.directory()));
        check.selectedProperty().addListener((obs, o, now) -> {
            if (now) {
                state.selectedEntryDirs.add(entry.directory());
            } else {
                state.selectedEntryDirs.remove(entry.directory());
            }
            syncBatchButtons.run();
        });
        rowCheckBoxes.put(entry.directory(), check);

        Label name = new Label(entry.displayName());
        name.getStyleClass().add("title-label");

        HBox titleLine = new HBox(6, name);
        titleLine.setAlignment(Pos.CENTER_LEFT);
        if (!restorable) {
            Label missingBadge = new Label(i18n("xenon.trash.missing"));
            missingBadge.getStyleClass().add("xenon-trash-missing-badge");
            titleLine.getChildren().add(missingBadge);
        }

        Label meta = new Label(i18n("xenon.trash.meta", kindLabel(entry.kind()), DATE.format(entry.deletedAt())));
        meta.getStyleClass().add("subtitle-label");
        VBox text = new VBox(2, titleLine, meta);
        HBox.setHgrow(text, Priority.ALWAYS);

        JFXButton restore = FXUtils.newRaisedButton(i18n("xenon.trash.restore"));
        restore.setDisable(!restorable);
        restore.setOnAction(e -> startRestoreEntries(state, List.of(entry)));

        // Wrap disabled restore button in an enabled StackPane so hover Tooltip displays reliably.
        StackPane restoreWrapper = new StackPane(restore);
        if (!restorable) {
            Tooltip.install(restoreWrapper, new Tooltip(i18n("xenon.trash.missing.tooltip")));
        }

        JFXButton remove = FXUtils.newRaisedButton(i18n("xenon.trash.delete"));
        remove.setOnAction(e -> Controllers.confirm(
                i18n("xenon.trash.delete.confirm", entry.displayName()),
                i18n("xenon.trash.title"), () -> Schedulers.io().execute(() -> {
                    try {
                        state.service.deletePermanently(entry);
                        Platform.runLater(() -> reload(state));
                    } catch (IOException ex) {
                        Platform.runLater(() -> Controllers.dialog(ex.getMessage(),
                                i18n("message.error"), MessageDialogPane.MessageType.ERROR));
                    }
                }), null));

        HBox actions = new HBox(6, restoreWrapper, remove);
        actions.setAlignment(Pos.CENTER_RIGHT);
        HBox row = new HBox(8, check, text, actions);
        row.setAlignment(Pos.CENTER_LEFT);
        row.setPadding(new Insets(6));
        row.getStyleClass().add("community-reply");
        if (!restorable) {
            row.getStyleClass().add("xenon-trash-row-missing");
        }
        return row;
    }

    private static List<Entry> selectedEntries(DialogState state) {
        List<Entry> result = new ArrayList<>();
        for (Entry entry : state.allEntries) {
            if (state.selectedEntryDirs.contains(entry.directory())) {
                result.add(entry);
            }
        }
        return result;
    }

    private static void startBatchRestore(DialogState state) {
        List<Entry> selected = selectedEntries(state);
        if (selected.isEmpty()) {
            return;
        }
        startRestoreEntries(state, selected);
    }

    private static void startRestoreEntries(DialogState state, List<Entry> targets) {
        Schedulers.io().execute(() -> {
            List<Entry> conflicts = state.service.findRestoreConflicts(targets);
            Platform.runLater(() -> {
                if (conflicts.isEmpty()) {
                    executeBatchRestore(state, targets, RestoreConflictPolicy.SKIP);
                } else {
                    askConflictPolicy(state, targets, conflicts.size());
                }
            });
        });
    }

    private static void askConflictPolicy(DialogState state, List<Entry> targets, int conflictCount) {
        JFXDialogLayout prompt = new JFXDialogLayout();
        prompt.setHeading(new Label(i18n("xenon.trash.conflict.title")));
        Label msg = new Label(i18n("xenon.trash.conflict.message", conflictCount));
        msg.setWrapText(true);
        prompt.setBody(msg);

        JFXButton cancel = new JFXButton(i18n("button.cancel"));
        cancel.getStyleClass().add("dialog-cancel");
        cancel.setOnAction(e -> prompt.fireEvent(new DialogCloseEvent()));

        JFXButton skip = new JFXButton(i18n("xenon.trash.conflict.skip"));
        skip.setOnAction(e -> {
            prompt.fireEvent(new DialogCloseEvent());
            executeBatchRestore(state, targets, RestoreConflictPolicy.SKIP);
        });

        JFXButton overwrite = new JFXButton(i18n("xenon.trash.conflict.overwrite"));
        overwrite.getStyleClass().add("dialog-accept");
        overwrite.setOnAction(e -> {
            prompt.fireEvent(new DialogCloseEvent());
            executeBatchRestore(state, targets, RestoreConflictPolicy.OVERWRITE);
        });

        prompt.setActions(cancel, skip, overwrite);
        Controllers.dialog(prompt);
    }

    private static void executeBatchRestore(DialogState state,
                                            List<Entry> targets,
                                            RestoreConflictPolicy policy) {
        Schedulers.io().execute(() -> {
            List<Path> roots = new java.util.ArrayList<>();
            for (Entry item : targets) {
                Path current = item.original().toAbsolutePath().normalize();
                roots.add(current);
                // Backups, active archives and maps can be three levels below a leased root.
                for (int depth = 0; depth < 3 && current.getParent() != null; depth++) {
                    current = current.getParent();
                    if (current.getFileName() == null) break;
                    roots.add(current);
                }
            }
            BatchRestoreResult result;
            try (var lease = determination.xenon.mindustry.DataLease.acquire(roots.toArray(Path[]::new))) {
                result = state.service.batchRestore(targets, policy);
            } catch (IOException busy) {
                Platform.runLater(() -> Controllers.dialog(busy.getMessage(),
                        i18n("message.error"), MessageDialogPane.MessageType.ERROR));
                return;
            }
            Platform.runLater(() -> {
                if (result.restored() > 0) {
                    Profiles.notifyVersionsChanged(state.profile);
                }
                String summary = i18n("xenon.trash.batch.restore.summary",
                        result.restored(), result.skippedConflict(), result.missingPayload());
                if (!result.errors().isEmpty()) {
                    Controllers.dialog(summary + "\n\n" + String.join("\n", result.errors()),
                            i18n("xenon.trash.title"), MessageDialogPane.MessageType.WARNING);
                } else {
                    Controllers.showToast(summary);
                }
                reload(state);
            });
        });
    }

    private static void startBatchDelete(DialogState state) {
        List<Entry> selected = selectedEntries(state);
        if (selected.isEmpty()) {
            return;
        }
        Controllers.confirm(
                i18n("xenon.trash.batch.delete.confirm", selected.size()),
                i18n("xenon.trash.title"),
                () -> Schedulers.io().execute(() -> {
                    BatchDeleteResult result = state.service.batchDeletePermanently(selected);
                    Platform.runLater(() -> {
                        if (!result.errors().isEmpty()) {
                            Controllers.dialog(String.join("\n", result.errors()),
                                    i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                        } else {
                            Controllers.showToast(i18n("xenon.trash.batch.delete.done", result.deleted()));
                        }
                        reload(state);
                    });
                }),
                null);
    }

    private static String kindLabel(String kind) {
        return switch (kind.toLowerCase(Locale.ROOT)) {
            case "instance" -> i18n("xenon.trash.kind.instance");
            case "save" -> i18n("xenon.trash.kind.save");
            case "backup" -> i18n("xenon.trash.kind.backup");
            case "mod" -> i18n("xenon.trash.kind.mod");
            case "map" -> i18n("xenon.trash.kind.map");
            case "schematic" -> i18n("xenon.trash.kind.schematic");
            default -> kind;
        };
    }

    private static String sortLabel(SortOrder order) {
        return switch (order) {
            case NEWEST_FIRST -> i18n("xenon.trash.sort.newest");
            case OLDEST_FIRST -> i18n("xenon.trash.sort.oldest");
            case NAME_ASC -> i18n("xenon.trash.sort.name");
        };
    }

    private MindustryTrashDialog() {
    }
}
