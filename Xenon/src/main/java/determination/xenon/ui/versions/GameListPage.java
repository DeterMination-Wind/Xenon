/*
 * Xenon Launcher
 * Copyright (C) 2020-2026  Xenon contributors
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
package determination.xenon.ui.versions;

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXListView;
import com.jfoenix.controls.JFXTextField;
import javafx.animation.PauseTransition;
import javafx.beans.binding.Bindings;
import javafx.beans.property.*;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.Skin;
import javafx.scene.control.SkinBase;
import javafx.scene.input.KeyCode;
import javafx.scene.input.KeyEvent;
import javafx.scene.layout.*;
import javafx.util.Duration;
import determination.xenon.setting.Profile;
import determination.xenon.setting.Profiles;
import determination.xenon.ui.*;
import determination.xenon.ui.animation.ContainerAnimations;
import determination.xenon.ui.animation.TransitionPane;
import determination.xenon.ui.construct.AdvancedListBox;
import determination.xenon.ui.construct.AdvancedListItem;
import determination.xenon.ui.construct.ComponentList;
import determination.xenon.ui.construct.SpinnerPane;
import determination.xenon.ui.decorator.DecoratorAnimatedPage;
import determination.xenon.ui.decorator.DecoratorPage;
import determination.xenon.ui.profile.ProfileListItem;
import determination.xenon.ui.profile.ProfilePage;
import determination.xenon.util.FXThread;
import determination.xenon.util.javafx.MappedObservableList;

import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static determination.xenon.ui.FXUtils.*;
import static determination.xenon.ui.ToolbarListPageSkin.createToolbarButton2;
import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.javafx.ExtendedProperties.createSelectedItemPropertyFor;

public class GameListPage extends DecoratorAnimatedPage implements DecoratorPage {
    private final ReadOnlyObjectWrapper<State> state = new ReadOnlyObjectWrapper<>(State.fromTitle(i18n("version.manage")));
    private final ListProperty<Profile> profiles = new SimpleListProperty<>(FXCollections.observableArrayList());
    @SuppressWarnings("FieldCanBeLocal")
    private final ObservableList<ProfileListItem> profileListItems;
    private final ObjectProperty<Profile> selectedProfile;

    public GameListPage() {
        profileListItems = MappedObservableList.create(profilesProperty(), profile -> {
            ProfileListItem item = new ProfileListItem(profile);
            FXUtils.setLimitWidth(item, 200);
            return item;
        });
        selectedProfile = createSelectedItemPropertyFor(profileListItems, Profile.class);

        {
            ScrollPane pane = new ScrollPane();
            VBox.setVgrow(pane, Priority.ALWAYS);
            {
                AdvancedListItem addProfileItem = new AdvancedListItem();
                addProfileItem.getStyleClass().add("navigation-drawer-item");
                addProfileItem.setTitle(i18n("profile.new"));
                addProfileItem.setLeftIcon(SVG.ADD_CIRCLE);
                addProfileItem.setOnAction(e -> Controllers.navigate(new ProfilePage(null)));

                pane.setFitToWidth(true);
                VBox wrapper = new VBox();
                wrapper.getStyleClass().add("advanced-list-box-content");
                VBox box = new VBox();
                box.setFillWidth(true);
                Bindings.bindContent(box.getChildren(), profileListItems);
                wrapper.getChildren().setAll(box, addProfileItem);
                pane.setContent(wrapper);
            }

            AdvancedListBox bottomLeftCornerList = new AdvancedListBox()
                    .addNavigationDrawerItem(i18n("install.new_game"), SVG.ADD_CIRCLE, Versions::addNewGame);
            FXUtils.setLimitHeight(bottomLeftCornerList, 40 + 12 * 2);
            setLeft(pane, bottomLeftCornerList);
        }

        setCenter(new GameList());
    }

    public ObjectProperty<Profile> selectedProfileProperty() {
        return selectedProfile;
    }

    public ObservableList<Profile> getProfiles() {
        return profiles.get();
    }

    public ListProperty<Profile> profilesProperty() {
        return profiles;
    }

    public void setProfiles(ObservableList<Profile> profiles) {
        this.profiles.set(profiles);
    }

    @Override
    public ReadOnlyObjectProperty<State> stateProperty() {
        return state.getReadOnlyProperty();
    }

    private static class GameList extends ListPageBase<GameListItem> {
        private final WeakListenerHolder listenerHolder = new WeakListenerHolder();

        private final ObservableList<GameListItem> sourceList = FXCollections.observableArrayList();
        private final FilteredList<GameListItem> filteredList = new FilteredList<>(sourceList);

        public GameList() {
            setItems(filteredList);

            Profiles.registerVersionsListener(this::loadVersions);

            setOnFailedAction(e -> Controllers.navigate(Controllers.getDownloadPage()));
        }

        @FXThread
        private void loadVersions(Profile profile) {
            listenerHolder.clear();
            setLoading(true);
            setFailedReason(null);

            java.util.List<GameListItem> versionItems = new java.util.ArrayList<>();
            try {
                for (determination.xenon.mindustry.MindustryVersion v :
                        determination.xenon.mindustry.MindustryImportFlow.visibleVersions(profile)) {
                    versionItems.add(new GameListItem(profile, v.getId()));
                }
            } catch (Throwable ex) {
                determination.xenon.util.logging.Logger.LOG
                        .warning("Failed to enumerate Mindustry versions for game list", ex);
            }

            sourceList.setAll(versionItems);

            if (versionItems.isEmpty()) {
                setFailedReason(i18n("version.empty.hint"));
            }

            setLoading(false);
        }

        private Predicate<GameListItem> createPredicate(String searchText) {
            if (searchText == null || searchText.isEmpty()) {
                return item -> true;
            }

            if (searchText.startsWith("regex:")) {
                String regex = searchText.substring("regex:".length());
                try {
                    Pattern pattern = Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
                    return item -> pattern.matcher(item.id).find();
                } catch (PatternSyntaxException e) {
                    return item -> false;
                }
            } else if (searchText.startsWith("group:")) {
                // Mindustry-only filter: `group:<name>` matches the instance
                // group, and `group:` (empty) lists ungrouped instances.
                String group = searchText.substring("group:".length()).trim();
                return item -> item.mindustryGroup().equalsIgnoreCase(group);
            } else {
                return item -> item.id.toLowerCase(Locale.ROOT).contains(searchText.toLowerCase(Locale.ROOT));
            }
        }

        public void refreshList() {
            loadVersions(Profiles.getSelectedProfile());
        }

        @Override
        protected Skin<?> createDefaultSkin() {
            return new GameListSkin(this);
        }

        private static class GameListSkin extends SkinBase<GameList> {
            private final TransitionPane toolbarPane;
            private final HBox searchBar;
            private final HBox toolbarNormal;

            private final JFXTextField searchField;

            public GameListSkin(GameList skinnable) {
                super(skinnable);

                StackPane pane = new StackPane();
                pane.setPadding(new Insets(10));
                pane.getStyleClass().addAll("notice-pane");

                ComponentList root = new ComponentList();
                root.getStyleClass().add("no-padding");
                JFXListView<GameListItem> listView = new JFXListView<>();

                {
                    toolbarPane = new TransitionPane();

                    searchBar = new HBox();
                    toolbarNormal = new HBox();

                    searchBar.setAlignment(Pos.CENTER);
                    searchBar.setPadding(new Insets(0, 5, 0, 5));
                    searchField = new JFXTextField();
                    searchField.setPromptText(i18n("search"));
                    HBox.setHgrow(searchField, Priority.ALWAYS);
                    PauseTransition pause = new PauseTransition(Duration.millis(100));
                    pause.setOnFinished(e -> {
                        skinnable.filteredList.setPredicate(skinnable.createPredicate(searchField.getText()));
                        listView.scrollTo(0);
                    });
                    searchField.textProperty().addListener((observable, oldValue, newValue) -> {
                        pause.setRate(1);
                        pause.playFromStart();
                    });

                    JFXButton closeSearchBar = createToolbarButton2(null, SVG.CLOSE, () -> {
                        changeToolbar(toolbarNormal);
                        searchField.clear();
                        listView.scrollTo(0);
                    });

                    onEscPressed(searchField, closeSearchBar::fire);

                    searchBar.getChildren().setAll(searchField, closeSearchBar);

                    toolbarNormal.getChildren().setAll(
                            createToolbarButton2(i18n("button.refresh"), SVG.REFRESH, () -> {
                                skinnable.refreshList();
                                listView.scrollTo(0);
                            }),
                            createToolbarButton2(i18n("search"), SVG.SEARCH, () -> changeToolbar(searchBar)),
                            createToolbarButton2(i18n("xenon.gamelist.batch_group"), SVG.FOLDER_OPEN,
                                    () -> batchAssignGroup(skinnable, listView)),
                            createToolbarButton2(i18n("xenon.gamelist.batch_delete"), SVG.DELETE,
                                    () -> batchDeleteInstances(skinnable, listView)));

                    toolbarPane.setContent(toolbarNormal, ContainerAnimations.FADE);

                    FXUtils.setOverflowHidden(toolbarPane, 8);

                    root.getContent().add(toolbarPane);
                }

                {
                    SpinnerPane center = new SpinnerPane();
                    ComponentList.setVgrow(center, Priority.ALWAYS);
                    center.loadingProperty().bind(skinnable.loadingProperty());
                    center.failedReasonProperty().bind(skinnable.failedReasonProperty());

                    listView.getSelectionModel().setSelectionMode(javafx.scene.control.SelectionMode.MULTIPLE);
                    listView.setCellFactory(x -> new GameListCell());
                    listView.setItems(skinnable.getItems());

                    ignoreEvent(listView, KeyEvent.KEY_PRESSED, e -> e.getCode() == KeyCode.ESCAPE);

                    center.setContent(listView);
                    root.getContent().add(center);
                }

                pane.getChildren().setAll(root);
                getChildren().setAll(pane);
            }

            private static void batchAssignGroup(GameList skinnable, JFXListView<GameListItem> listView) {
                java.util.List<GameListItem> selected = java.util.List.copyOf(
                        listView.getSelectionModel().getSelectedItems());
                if (selected.isEmpty()) {
                    Controllers.showToast(i18n("xenon.gamelist.batch_select_hint"));
                    return;
                }
                Controllers.prompt(i18n("xenon.gamelist.batch_group.prompt", selected.size()), (groupName, handler) -> {
                    determination.xenon.mindustry.XenonGameRepository repo =
                            determination.xenon.mindustry.MindustryImportFlow.currentRepository();
                    java.util.List<String> failures = new java.util.ArrayList<>();
                    int updated = 0;
                    String trimmed = groupName == null ? "" : groupName.trim();
                    for (GameListItem item : selected) {
                        try {
                            var opt = repo.get(item.id);
                            if (opt.isPresent()) {
                                var ver = opt.get();
                                ver.setGroup(trimmed);
                                repo.save(ver);
                                updated++;
                            }
                        } catch (Exception ex) {
                            determination.xenon.util.logging.Logger.LOG.warning(
                                    "Failed to update group for instance " + item.id, ex);
                            failures.add(item.id + ": " + ex.getMessage());
                        }
                    }
                    handler.resolve();
                    if (!failures.isEmpty()) {
                        Controllers.dialog(String.join("\n", failures),
                                i18n("xenon.gamelist.batch_group"),
                                determination.xenon.ui.construct.MessageDialogPane.MessageType.ERROR);
                    } else if (updated > 0) {
                        Controllers.showToast(i18n("xenon.gamelist.batch_group.done", updated));
                    }
                    skinnable.refreshList();
                    listView.scrollTo(0);
                }, "");
            }

            private static void batchDeleteInstances(GameList skinnable, JFXListView<GameListItem> listView) {
                java.util.List<GameListItem> selected = java.util.List.copyOf(
                        listView.getSelectionModel().getSelectedItems());
                if (selected.isEmpty()) {
                    Controllers.showToast(i18n("xenon.gamelist.batch_select_hint"));
                    return;
                }
                Controllers.confirm(
                        i18n("xenon.gamelist.batch_delete.confirm", selected.size()),
                        i18n("xenon.gamelist.batch_delete"),
                        () -> {
                            determination.xenon.mindustry.XenonGameRepository repo =
                                    determination.xenon.mindustry.MindustryImportFlow.currentRepository();
                            java.util.List<String> failures = new java.util.ArrayList<>();
                            int removed = 0;
                            for (GameListItem item : selected) {
                                try {
                                    repo.delete(item.id);
                                    removed++;
                                } catch (Exception ex) {
                                    determination.xenon.util.logging.Logger.LOG.warning(
                                            "Failed to delete instance " + item.id, ex);
                                    failures.add(item.id + ": " + ex.getMessage());
                                }
                            }
                            if (!failures.isEmpty()) {
                                Controllers.dialog(String.join("\n", failures),
                                        i18n("xenon.gamelist.batch_delete"),
                                        determination.xenon.ui.construct.MessageDialogPane.MessageType.ERROR);
                            } else if (removed > 0) {
                                Controllers.showToast(i18n("xenon.gamelist.batch_delete.done", removed));
                            }
                            skinnable.refreshList();
                            listView.scrollTo(0);
                        },
                        null);
            }

            private void changeToolbar(HBox newToolbar) {
                Node oldToolbar = toolbarPane.getCurrentNode();
                if (newToolbar != oldToolbar) {
                    toolbarPane.setContent(newToolbar, ContainerAnimations.FADE);
                    if (newToolbar == searchBar) {
                        runInFX(searchField::requestFocus);
                    }
                }
            }
        }
    }
}
