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

import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.install.MigrationPlan;
import determination.xenon.mindustry.migrate.InstanceDataMigration.Category;
import determination.xenon.task.Schedulers;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.construct.MessageDialogPane;
import javafx.application.Platform;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.layout.FlowPane;
import javafx.scene.layout.VBox;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.IOException;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static determination.xenon.util.i18n.I18n.i18n;

/// The install wizard and the existing-instance dialog share the same defaults and preview.
@NotNullByDefault
public final class MigrationOptions extends VBox {
    private final ComboBox<String> mode = new ComboBox<>();
    private final ComboBox<String> conflict = new ComboBox<>();
    private final CheckBox fresh = new CheckBox(i18n("xenon.mindustry.migrate.identity"));
    private final Map<Category, CheckBox> categories = new EnumMap<>(Category.class);

    public MigrationOptions() {
        super(6);
        mode.getItems().addAll(i18n("xenon.mindustry.migrate.full"), i18n("xenon.mindustry.migrate.fresh"),
                i18n("xenon.mindustry.migrate.custom"));
        mode.getSelectionModel().selectFirst();
        conflict.getItems().addAll(i18n("xenon.mindustry.migrate.keep"), i18n("xenon.mindustry.migrate.replace"),
                i18n("xenon.mindustry.migrate.separate"));
        conflict.getSelectionModel().selectFirst();

        FlowPane choices = new FlowPane(12, 6);
        for (Category category : Category.values()) {
            CheckBox box = new CheckBox(label(category));
            box.setSelected(true);
            categories.put(category, box);
            choices.getChildren().add(box);
        }
        fresh.disableProperty().bind(categories.get(Category.SETTINGS).selectedProperty().not());
        choices.getChildren().add(fresh);
        choices.visibleProperty().bind(mode.getSelectionModel().selectedIndexProperty().isEqualTo(2));
        choices.managedProperty().bind(choices.visibleProperty());
        getChildren().addAll(new FlowPane(12, 6, mode, conflict), choices);
    }

    /// In the install wizard the new instance itself becomes the isolated destination.
    public boolean separate() {
        return conflict.getSelectionModel().getSelectedIndex() == 2;
    }

    private MigrationPlan.Selection selection() {
        int selected = mode.getSelectionModel().getSelectedIndex();
        boolean replace = conflict.getSelectionModel().getSelectedIndex() == 1;
        if (selected == 0 && !replace) return MigrationPlan.Selection.full();
        EnumSet<Category> chosen = EnumSet.allOf(Category.class);
        if (selected == 2) chosen.removeIf(category -> !categories.get(category).isSelected());
        boolean newIdentity = selected == 1 || selected == 2 && chosen.contains(Category.SETTINGS) && fresh.isSelected();
        return new MigrationPlan.Selection(chosen, newIdentity, replace);
    }

    /// Releasing the preview lease before the prompt keeps cancellation and window closure safe.
    public void preview(XenonGameRepository repository, MindustryVersion source, MindustryVersion target,
                        Consumer<MigrationPlan> accepted, Runnable cancelled) {
        MigrationPlan.Selection selection = selection();
        boolean isolatedCopy = separate();
        Schedulers.io().execute(() -> {
            try {
                MigrationPlan plan = MigrationPlan.preview(repository, source, target, selection);
                Platform.runLater(() -> {
                    if (getScene() == null) {
                        cancelled.run();
                        return;
                    }
                    Controllers.confirm(describe(plan, isolatedCopy), i18n("xenon.mindustry.migrate.title"),
                            MessageDialogPane.MessageType.WARNING, () -> accepted.accept(plan), cancelled);
                });
            } catch (IOException | RuntimeException failure) {
                Platform.runLater(() -> {
                    cancelled.run();
                    if (getScene() != null) Controllers.dialog(i18n("xenon.mindustry.migrate.failed", failure.getMessage()),
                            i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                });
            }
        });
    }

    private static String describe(MigrationPlan plan, boolean separate) {
        var request = plan.request();
        Set<Category> chosen = request.categories();
        String content = i18n("xenon.mindustry.migrate.preview", request.sourceDataDir(), request.targetDataDir(),
                labels(chosen), plan.conflicts().isEmpty() ? i18n("xenon.mindustry.migrate.clear") : labels(plan.conflicts()));
        if (chosen.contains(Category.SETTINGS)) {
            content += "\n" + i18n(request.freshIdentity()
                    ? "xenon.mindustry.migrate.identity" : "xenon.mindustry.migrate.personal");
        }
        if (chosen.contains(Category.SAVES) != chosen.contains(Category.SETTINGS)) {
            content += "\n" + i18n("xenon.mindustry.migrate.partial");
        }
        if (separate) content += "\n" + i18n("xenon.mindustry.migrate.separate");
        if (!plan.conflicts().isEmpty()) {
            content += "\n" + i18n(request.overwrite()
                    ? "xenon.mindustry.migrate.replace_warning" : "xenon.mindustry.migrate.keep");
        }
        return content;
    }

    private static String labels(Set<Category> categories) {
        return categories.stream().sorted().map(MigrationOptions::label).collect(Collectors.joining(", "));
    }

    private static String label(Category category) {
        return i18n("xenon.mindustry.migrate.category." + category.name().toLowerCase(Locale.ROOT));
    }
}
