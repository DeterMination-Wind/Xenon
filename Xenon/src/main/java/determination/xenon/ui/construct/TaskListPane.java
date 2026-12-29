/*
 * Xenon Launcher
 * Copyright (C) 2021-2026  Xenon contributors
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
package determination.xenon.ui.construct;

import com.jfoenix.controls.JFXListView;
import com.jfoenix.controls.JFXProgressBar;
import javafx.application.Platform;
import javafx.beans.WeakListener;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.DoubleBinding;
import javafx.beans.property.*;
import javafx.beans.value.ChangeListener;
import javafx.beans.value.ObservableValue;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ProgressIndicator;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.StackPane;
import determination.xenon.java.JavaInstallTask;
import determination.xenon.task.Task;
import determination.xenon.task.TaskExecutor;
import determination.xenon.task.TaskListener;
import determination.xenon.ui.FXUtils;
import determination.xenon.ui.SVG;
import determination.xenon.util.FXThread;
import determination.xenon.util.io.TransferProgressFormatter;
import javafx.scene.control.Hyperlink;
import javafx.scene.layout.VBox;
import org.jetbrains.annotations.NotNull;

import java.lang.ref.WeakReference;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

import static determination.xenon.ui.FXUtils.runInFX;
import static determination.xenon.util.Lang.tryCast;
import static determination.xenon.util.i18n.I18n.i18n;

public final class TaskListPane extends StackPane {
    private static final Insets DEFAULT_PROGRESS_NODE_PADDING = new Insets(0, 0, 4, 0);
    private static final Insets STAGED_PROGRESS_NODE_PADDING = new Insets(0, 0, 4, 26);

    private TaskExecutor executor;
    private final JFXListView<Node> listView = new JFXListView<>();
    private final Map<Task<?>, ProgressListNode> nodes = new HashMap<>();
    private final Map<String, StageNode> stageNodes = new HashMap<>();
    private final ObjectProperty<Insets> progressNodePadding = new SimpleObjectProperty<>(Insets.EMPTY);
    private final DoubleProperty cellWidth = new SimpleDoubleProperty();

    public TaskListPane() {
        listView.setPadding(new Insets(12, 0, 0, 0));
        listView.setCellFactory(l -> new Cell());
        listView.setSelectionModel(null);
        FXUtils.onChangeAndOperate(listView.widthProperty(), width -> {
            double w = width.doubleValue();
            cellWidth.set(w <= 12.0 ? w : w - 12.0);
        });

        getChildren().setAll(listView);
    }

    @FXThread
    private void addStagesHints(@NotNull Collection<Task.StagesHint> hints) {
        for (Task.StagesHint hint : hints) {
            StageNode node = stageNodes.get(hint.stage());

            if (node == null) {
                node = new StageNode(hint.stage());
                stageNodes.put(hint.stage(), node);
                listView.getItems().add(node);
            }
            for (String stage : hint.aliases()) {
                stageNodes.put(stage, node);
            }
        }
    }

    @FXThread
    private void updateProgressNodePadding() {
        progressNodePadding.set(stageNodes.isEmpty() ? DEFAULT_PROGRESS_NODE_PADDING : STAGED_PROGRESS_NODE_PADDING);
    }

    public void setExecutor(TaskExecutor executor) {
        this.executor = executor;
        executor.addTaskListener(new TaskListener() {
            @Override
            public void onStart() {
                Platform.runLater(() -> {
                    stageNodes.clear();
                    listView.getItems().clear();
                    addStagesHints(executor.getHints());
                    updateProgressNodePadding();
                });
            }

            @Override
            public void onReady(Task<?> task) {
                if (task instanceof Task.StagesHintTask) {
                    Platform.runLater(() -> {
                        addStagesHints(((Task<?>.StagesHintTask) task).getHints());
                        updateProgressNodePadding();
                    });
                }

                if (task.getStage() != null) {
                    Platform.runLater(() -> {
                        StageNode node = stageNodes.get(task.getStage());
                        if (node != null)
                            node.begin();
                    });
                }
            }

            @Override
            public void onRunning(Task<?> task) {
                if (!task.getSignificance().shouldShow() || task.getName() == null)
                    return;

                if (task instanceof JavaInstallTask) {
                    task.setName(i18n("java.installing"));
                }

                Platform.runLater(() -> {
                    ProgressListNode node = new ProgressListNode(task);
                    nodes.put(task, node);
                    StageNode stageNode = stageNodes.get(task.getInheritedStage());
                    listView.getItems().add(listView.getItems().indexOf(stageNode) + 1, node);
                });
            }

            @Override
            public void onFinished(Task<?> task) {
                Platform.runLater(() -> {
                    if (task.getStage() != null) {
                        StageNode stageNode = stageNodes.get(task.getStage());
                        if (stageNode != null)
                            stageNode.succeed();
                    }

                    ProgressListNode node = nodes.remove(task);
                    if (node != null) {
                        node.unbind();
                        listView.getItems().remove(node);
                    }
                });
            }

            @Override
            public void onFailed(Task<?> task, Throwable throwable) {
                if (task.getStage() != null) {
                    Platform.runLater(() -> {
                        StageNode stageNode = stageNodes.get(task.getStage());
                        if (stageNode != null)
                            stageNode.fail();
                    });
                }
                Platform.runLater(() -> {
                    ProgressListNode node = nodes.remove(task);
                    if (node != null) {
                        node.setThrowable(throwable);
                    }
                });
            }

            @Override
            public void onPropertiesUpdate(Task<?> task) {
                if (task instanceof Task.CountTask) {
                    runInFX(() -> {
                        StageNode stageNode = stageNodes.get(((Task<?>.CountTask) task).getCountStage());
                        if (stageNode != null)
                            stageNode.count();
                    });

                    return;
                }

                if (task.getStage() != null) {
                    int total = tryCast(task.getProperties().get("total"), Integer.class).orElse(0);
                    runInFX(() -> {
                        StageNode stageNode = stageNodes.get(task.getStage());
                        if (stageNode != null)
                            stageNode.addTotal(total);
                    });
                }
            }
        });
    }

    private final class Cell extends ListCell<Node> {
        private static final double STATUS_ICON_SIZE = 14;
        private static final Insets PROGRESS_BAR_MARGIN = new Insets(2, 0, 0, 0);

        private final BorderPane pane = new BorderPane();
        private final StackPane left = new StackPane();
        private final Label title = new Label();
        private final Label message = new Label();
        private final JFXProgressBar bar = new JFXProgressBar();
        private final Hyperlink diagToggle = new Hyperlink();
        private final Label diagLabel = new Label();
        private final VBox bottomBox = new VBox(2, bar, diagToggle, diagLabel);

        private WeakReference<StageNode> prevStageNodeRef;
        private StatusChangeListener statusChangeListener;

        private Cell() {
            setPadding(new Insets(0, 0, 4, 0));

            prefWidthProperty().bind(cellWidth);

            FXUtils.setLimitHeight(left, STATUS_ICON_SIZE);
            FXUtils.setLimitWidth(left, STATUS_ICON_SIZE);

            BorderPane.setAlignment(left, Pos.CENTER_LEFT);
            BorderPane.setMargin(left, new Insets(0, 12, 0, 0));
            BorderPane.setAlignment(title, Pos.CENTER_LEFT);
            pane.setCenter(title);

            DoubleBinding barWidth = Bindings.createDoubleBinding(() -> {
                Insets padding = pane.getPadding();
                Insets insets = pane.getInsets();
                return pane.getWidth() - padding.getLeft() - padding.getRight() - insets.getLeft() - insets.getRight();
            }, pane.paddingProperty(), pane.widthProperty());
            bar.minWidthProperty().bind(barWidth);
            bar.prefWidthProperty().bind(barWidth);
            bar.maxWidthProperty().bind(barWidth);
            BorderPane.setMargin(bar, PROGRESS_BAR_MARGIN);
            diagToggle.setPadding(Insets.EMPTY);
            diagToggle.setFocusTraversable(false);
            diagLabel.setWrapText(true);
            diagLabel.setStyle("-fx-font-size: 11px; -fx-opacity: 0.8;");

            setGraphic(pane);
        }

        private void updateLeftIcon(StageNode.Status status) {
            left.getChildren().setAll(status.svg.createIcon(STATUS_ICON_SIZE));
        }

        @Override
        protected void updateItem(Node item, boolean empty) {
            super.updateItem(item, empty);

            pane.paddingProperty().unbind();
            title.textProperty().unbind();
            message.textProperty().unbind();
            diagLabel.textProperty().unbind();
            diagLabel.visibleProperty().unbind();
            diagLabel.managedProperty().unbind();
            diagToggle.textProperty().unbind();
            diagToggle.visibleProperty().unbind();
            diagToggle.managedProperty().unbind();
            diagToggle.setOnAction(null);

            bar.setSmoothProgress(false);
            bar.progressProperty().unbind();
            StageNode prevStageNode;
            if (prevStageNodeRef != null && (prevStageNode = prevStageNodeRef.get()) != null)
                prevStageNode.status.removeListener(statusChangeListener);

            if (item instanceof ProgressListNode progressListNode) {
                title.setText(progressListNode.title);
                message.textProperty().bind(progressListNode.message);
                bar.progressProperty().bind(progressListNode.progress);
                diagLabel.textProperty().unbind();
                diagLabel.textProperty().bind(progressListNode.diagnosticSummary);
                diagToggle.visibleProperty().unbind();
                diagToggle.managedProperty().unbind();
                diagToggle.visibleProperty().bind(progressListNode.diagnosticSummary.isNotEmpty());
                diagToggle.managedProperty().bind(progressListNode.diagnosticSummary.isNotEmpty());
                diagToggle.textProperty().unbind();
                diagToggle.textProperty().bind(Bindings.when(progressListNode.diagnosticExpanded)
                        .then(i18n("xenon.task.diagnostic.hide"))
                        .otherwise(i18n("xenon.task.diagnostic.show")));
                diagToggle.setOnAction(e -> progressListNode.diagnosticExpanded.set(
                        !progressListNode.diagnosticExpanded.get()));
                diagLabel.visibleProperty().unbind();
                diagLabel.managedProperty().unbind();
                diagLabel.visibleProperty().bind(
                        progressListNode.diagnosticExpanded.and(progressListNode.diagnosticSummary.isNotEmpty()));
                diagLabel.managedProperty().bind(
                        progressListNode.diagnosticExpanded.and(progressListNode.diagnosticSummary.isNotEmpty()));

                pane.paddingProperty().bind(progressNodePadding);
                pane.setLeft(null);
                pane.setRight(message);
                pane.setBottom(bottomBox);
            } else if (item instanceof StageNode stageNode) {
                title.textProperty().bind(stageNode.title);
                message.setText("");
                bar.setProgress(ProgressIndicator.INDETERMINATE_PROGRESS);

                pane.setPadding(Insets.EMPTY);
                pane.setLeft(left);
                pane.setRight(message);
                pane.setBottom(null);

                updateLeftIcon(stageNode.status.get());
                if (statusChangeListener == null)
                    statusChangeListener = new StatusChangeListener(this);
                stageNode.status.addListener(statusChangeListener);
                prevStageNodeRef = new WeakReference<>(stageNode);
            } else { // item == null
                title.setText("");
                message.setText("");
                bar.setProgress(ProgressIndicator.INDETERMINATE_PROGRESS);
                pane.setPadding(Insets.EMPTY);
                pane.setLeft(null);
                pane.setRight(null);
                pane.setBottom(null);
            }

            bar.setSmoothProgress(true);
        }
    }

    private static final class StatusChangeListener implements ChangeListener<StageNode.Status>, WeakListener {

        private final WeakReference<Cell> cellRef;

        private StatusChangeListener(Cell cell) {
            this.cellRef = new WeakReference<>(cell);
        }

        @Override
        public boolean wasGarbageCollected() {
            return cellRef.get() == null;
        }

        @Override
        public void changed(ObservableValue<? extends StageNode.Status> observable,
                            StageNode.Status oldValue,
                            StageNode.Status newValue) {
            Cell cell = cellRef.get();
            if (cell == null) {
                if (observable != null)
                    observable.removeListener(this);
                return;
            }
            cell.updateLeftIcon(newValue);
        }
    }

    private static abstract class Node {

    }

    private static final class StageNode extends Node {
        private int runningTasksCount = 0;

        private enum Status {
            WAITING(SVG.MORE_HORIZ),
            RUNNING(SVG.ARROW_FORWARD),
            SUCCESS(SVG.CHECK),
            FAILED(SVG.CLOSE);

            private final SVG svg;

            Status(SVG svg) {
                this.svg = svg;
            }
        }

        private final ObjectProperty<Status> status = new SimpleObjectProperty<>(Status.WAITING);
        private final StringProperty title = new SimpleStringProperty();
        private final String message;
        private int count = 0;
        private int total = 0;

        private StageNode(String stage) {
            String stageKey;
            String stageValue;

            int idx = stage.indexOf(':');
            if (idx >= 0) {
                stageKey = stage.substring(0, idx);
                stageValue = stage.substring(idx + 1);
            } else {
                stageKey = stage;
                stageValue = null;
            }

            message = i18n(stageKey);

            title.set(message);
        }

        private void begin() {
            runningTasksCount++;
            if (status.get() == Status.WAITING || status.get() == Status.SUCCESS) {
                status.set(Status.RUNNING);
            }
        }

        public void succeed() {
            runningTasksCount = Math.max(0, runningTasksCount - 1);

            if (runningTasksCount == 0) {
                status.set(Status.SUCCESS);
            }
        }

        public void fail() {
            runningTasksCount = Math.max(0, runningTasksCount - 1);
            status.set(Status.FAILED);
        }

        public void count() {
            updateCounter(++count, total);
        }

        public void addTotal(int n) {
            this.total += n;
            updateCounter(count, total);
        }

        public void updateCounter(int count, int total) {
            title.setValue(total > 0
                    ? message + " - " + count + "/" + total
                    : message
            );
        }
    }

    private static final class ProgressListNode extends Node {
        private final String title;
        private final StringProperty message = new SimpleStringProperty("");
        private final DoubleProperty progress = new SimpleDoubleProperty(0.0);
        private final StringProperty diagnosticSummary = new SimpleStringProperty("");
        private final BooleanProperty diagnosticExpanded = new SimpleBooleanProperty(false);
        private final long startedAtMillis = System.currentTimeMillis();

        private ProgressListNode(Task<?> task) {
            this.title = task.getName();
            progress.bind(task.progressProperty());
            if (task.getStage() != null) {
                diagnosticSummary.set("stage=" + task.getStage());
            }
        }

        public void unbind() {
            progress.unbind();
        }

        public void setThrowable(Throwable throwable) {
            unbind();
            String summary = TransferProgressFormatter.summarizeThrowable(throwable);
            long elapsedSec = Math.max(0L, (System.currentTimeMillis() - startedAtMillis) / 1000L);
            message.set(throwable.getLocalizedMessage() != null ? throwable.getLocalizedMessage() : summary);
            diagnosticSummary.set(summary + " (" + TransferProgressFormatter.formatEta(elapsedSec) + ")");
            diagnosticExpanded.set(true);
            progress.set(0.);
        }
    }
}
