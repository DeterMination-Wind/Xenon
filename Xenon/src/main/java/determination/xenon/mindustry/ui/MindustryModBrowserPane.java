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
import com.jfoenix.controls.JFXListView;
import com.jfoenix.controls.JFXTextField;
import determination.xenon.mindustry.MindustryImportFlow;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.download.GitHubAsset;
import determination.xenon.mindustry.download.GitHubRelease;
import determination.xenon.mindustry.download.GitHubReleaseClient;
import determination.xenon.mindustry.download.MindustryDownloadSource;
import determination.xenon.mindustry.download.HighStarModCache;
import determination.xenon.mindustry.download.MirrorDownloader;
import determination.xenon.mindustry.mod.GitHubDirectInstaller;
import determination.xenon.mindustry.mod.MindustryGameModNaming;
import determination.xenon.mindustry.mod.MindustryLocalMod;
import determination.xenon.mindustry.mod.MindustryModInstallState;
import determination.xenon.mindustry.mod.MindustryModManager;
import determination.xenon.mindustry.mod.MindustryModParser;
import determination.xenon.mindustry.mod.MindustryModRanking;
import determination.xenon.mindustry.mod.MindustryModRankingRepository;
import determination.xenon.mindustry.mod.MindustryModVersion;
import determination.xenon.mindustry.mod.MindustryModsIndexRepository;
import determination.xenon.mindustry.mod.MindustryRemoteMod;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.setting.Profiles;
import determination.xenon.task.Schedulers;
import determination.xenon.task.Task;
import determination.xenon.task.TaskExecutor;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.FXUtils;
import determination.xenon.ui.SVG;
import determination.xenon.ui.construct.MessageDialogPane;
import determination.xenon.ui.construct.PageAware;
import determination.xenon.ui.construct.RipplerContainer;
import determination.xenon.ui.construct.StableTextWidth;
import determination.xenon.ui.construct.TwoLineListItem;
import determination.xenon.util.TaskCancellationAction;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.Tooltip;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.util.Duration;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import static determination.xenon.ui.FXUtils.newToggleButton4;
import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/**
 * HMCL-style browser for the {@code Anuken/MindustryMods} community
 * index.
 *
 * <p>Cache-first: on construction, we asynchronously load the on-disk
 * cache (if any) on the IO scheduler so the FX thread stays responsive, then
 * fire an async refresh in the background. A successful refresh swaps
 * the list contents in-place; a failed refresh leaves the cached list
 * visible and surfaces the error in the status label.</p>
 *
 * <p>Rows render as {@link TwoLineListItem} cards inside a
 * {@link JFXListView} for the same look-and-feel HMCL ships.</p>
 */
public final class MindustryModBrowserPane extends BorderPane implements PageAware {

    private static final DateTimeFormatter DATE = DateTimeFormatter
            .ofPattern("yyyy-MM-dd")
            .withZone(ZoneId.systemDefault());

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private final MindustryModsIndexRepository repo =
            new MindustryModsIndexRepository(MindustryImportFlow.cachesDirectory());
    private final GitHubReleaseClient client =
            new GitHubReleaseClient(MindustryImportFlow.cachesDirectory());
    private final MindustryModRankingRepository rankingRepo =
            new MindustryModRankingRepository(MindustryImportFlow.cachesDirectory());

    private final JFXTextField search = new JFXTextField();
    private final ComboBox<BrowseMode> mode = new ComboBox<>();
    private final ComboBox<MindustryVersion> targetVersion = new ComboBox<>();
    private final Label status = new Label();
    /// Shown while the recommendation snapshot is missing so the stars
    /// fallback is not mistaken for the curated order.
    private final Label rankingHint = new Label();
    private final JFXListView<MindustryRemoteMod> listView = new JFXListView<>();

    /// Most recent recommendation snapshot; empty until the cache or network
    /// provides one. Replaced only on the FX thread.
    private MindustryModRanking ranking = MindustryModRanking.empty();
    /// Guards against a slower initial cache read overwriting fresher network data.
    private boolean modsLoadedFromNetwork;
    private boolean rankingLoadedFromNetwork;

    /// The three ways the browser can order the same remote index.
    private enum BrowseMode {
        /// Xenon's maintenance-first recommendation order.
        RECOMMENDED("xenon.mindustry.mod.browser.mode.recommended"),
        /// Data-index community heat order.
        POPULAR("xenon.mindustry.mod.browser.mode.popular"),
        /// Every mod, ordered by stars; this is the legacy behavior.
        ALL("xenon.mindustry.mod.browser.mode.all");

        private final String i18nKey;

        BrowseMode(String i18nKey) {
            this.i18nKey = i18nKey;
        }

        /// Translation key shown in the mode combo box.
        private String i18nKey() {
            return i18nKey;
        }
    }

    private final ObservableList<MindustryRemoteMod> all = FXCollections.observableArrayList();
    /// Lower-cased search haystack per mod (name, repo, author, description).
    private final Map<MindustryRemoteMod, String> lowerHaystack = new HashMap<>();
    /// Whitespace-normalized description per mod, computed once per index load.
    private final Map<MindustryRemoteMod, String> oneLineDescription = new HashMap<>();
    /// Debounce timer for the search field.
    private final PauseTransition searchPause = new PauseTransition(Duration.millis(300));
    /// Install state per game-normalized mod name for the selected target version.
    private final Map<String, MindustryModInstallState> installedState = new HashMap<>();
    /// Target instance the state map belongs to, or `null` before the first scan.
    private @Nullable String installedStateTargetId;
    /// Generation counter used to discard scans for a target the user left.
    private long installedScanGeneration;
    /// State shown for rows whose mod is absent from the target instance.
    private static final MindustryModInstallState NOT_INSTALLED =
            new MindustryModInstallState(MindustryModInstallState.State.NOT_INSTALLED, null);

    public MindustryModBrowserPane() {
        setPadding(new Insets(12));

        // ---- header / toolbar ----
        Label title = new Label(i18n("xenon.mindustry.mod.browser.title"));
        title.getStyleClass().add("title");
        Label hint = new Label(i18n("xenon.mindustry.mod.browser.hint"));
        hint.setWrapText(true);

        search.setPromptText(i18n("xenon.mindustry.mod.browser.search"));
        HBox.setHgrow(search, Priority.ALWAYS);
        // Debounce keystrokes so a burst of typing filters once instead of
        // rebuilding the visible list on every character.
        search.textProperty().addListener((obs, o, n) -> searchPause.playFromStart());
        searchPause.setOnFinished(e -> rebuildList());

        // Browse-mode selector. Defaults to Xenon's recommendation order; the
        // legacy stars order stays available as "all".
        mode.getStyleClass().add("jfx-combo-box");
        mode.setPrefWidth(136);
        mode.setItems(FXCollections.observableArrayList(BrowseMode.values()));
        mode.setConverter(new javafx.util.StringConverter<>() {
            @Override
            public String toString(BrowseMode value) {
                return value == null ? "" : i18n(value.i18nKey());
            }

            @Override
            public BrowseMode fromString(String value) {
                return null;
            }
        });
        mode.getSelectionModel().select(BrowseMode.RECOMMENDED);
        mode.getSelectionModel().selectedItemProperty().addListener(
                (obs, oldMode, newMode) -> {
                    rebuildList();
                    listView.refresh();
                });

        // Pick up HMCL's JFoenix combo-box look without using JFXComboBox —
        // JFXComboBox crashes on JavaFX 25 (arrowButtonHandle == null in
        // its skin). The HMCL CSS keys off this style class.
        targetVersion.getStyleClass().add("jfx-combo-box");
        targetVersion.setPromptText(i18n("xenon.mindustry.mod.browser.target"));
        targetVersion.getSelectionModel().selectedItemProperty().addListener(
                (obs, oldVersion, newVersion) -> {
                    refreshInstalledStates();
                    listView.refresh();
                });
        targetVersion.setConverter(new javafx.util.StringConverter<>() {
            @Override
            public String toString(MindustryVersion v) {
                return v == null ? "" : (v.getName() == null ? v.getId() : v.getName());
            }

            @Override
            public MindustryVersion fromString(String s) {
                return null;
            }
        });

        JFXButton refresh = FXUtils.newRaisedButton(i18n("xenon.mindustry.mod.browser.refresh"));
        refresh.setOnAction(e -> {
            reloadAsync();
            refreshInstalledStates();
        });

        Hyperlink methodology = new Hyperlink(
                i18n("xenon.mindustry.mod.browser.methodology"));
        methodology.setVisited(false);
        methodology.setOnAction(e -> showMethodologyDialog());

        HBox toolbar = new HBox(8, search, mode, targetVersion, refresh, methodology);
        toolbar.setAlignment(Pos.CENTER_LEFT);

        rankingHint.setWrapText(true);
        rankingHint.setManaged(false);
        rankingHint.setVisible(false);

        VBox header = new VBox(6, title, hint, toolbar, rankingHint, status);
        header.setPadding(new Insets(0, 0, 8, 0));
        setTop(header);

        // ---- list ----
        listView.getStyleClass().add("no-padding");
        listView.setItems(FXCollections.observableArrayList());
        listView.setCellFactory(lv -> new ModCell());
        // Disable horizontal scrolling: cells must fit the viewport
        // width, with title/subtitle Labels shrinking + ellipsising
        // instead of pushing a horizontal scrollbar.
        listView.lookupAll(".scroll-bar").forEach(n -> {
            if (n instanceof javafx.scene.control.ScrollBar
                    && ((javafx.scene.control.ScrollBar) n).getOrientation()
                            == javafx.geometry.Orientation.HORIZONTAL) {
                n.setVisible(false);
                n.setManaged(false);
            }
        });
        // The lookup above misses the bar before the skin is built; do it
        // again on the first layout pass via skinProperty.
        listView.skinProperty().addListener((obs, o, n) -> {
            if (n != null) {
                javafx.application.Platform.runLater(() -> {
                    for (javafx.scene.Node sb : listView.lookupAll(".scroll-bar")) {
                        if (sb instanceof javafx.scene.control.ScrollBar
                                && ((javafx.scene.control.ScrollBar) sb).getOrientation()
                                        == javafx.geometry.Orientation.HORIZONTAL) {
                            sb.setVisible(false);
                            sb.setManaged(false);
                        }
                    }
                });
            }
        });
        setCenter(listView);

        refreshTargetVersions();

        // Cache-first: load on-disk cache asynchronously off the FX thread so
        // the UI renders immediately, then trigger the background network refresh.
        status.setText(i18n("xenon.mindustry.mod.browser.loading"));
        Schedulers.io().execute(() -> {
            MindustryModRanking cachedRanking = MindustryModRanking.empty();
            try {
                cachedRanking = rankingRepo.loadCache();
            } catch (Throwable ex) {
                LOG.warning("Failed to load cached mod ranking", ex);
            }
            List<MindustryRemoteMod> cachedMods = List.of();
            try {
                cachedMods = repo.loadCache();
            } catch (Throwable ex) {
                LOG.warning("Failed to load cached mindustry-mods index", ex);
            }
            MindustryModRanking finalRanking = cachedRanking;
            List<MindustryRemoteMod> finalMods = cachedMods;
            Platform.runLater(() -> {
                if (!rankingLoadedFromNetwork) {
                    ranking = finalRanking;
                    updateRankingHint();
                }
                if (!modsLoadedFromNetwork && !finalMods.isEmpty()) {
                    setMods(finalMods);
                    status.setText(i18n("xenon.mindustry.mod.browser.cache.loaded", finalMods.size()));
                }
                reloadAsync();
            });
        });
    }

    // ------------------------------------------------------------------
    // Data refresh
    // ------------------------------------------------------------------

    private void refreshTargetVersions() {
        List<MindustryVersion> versions = new ArrayList<>(
                MindustryImportFlow.visibleVersions(Profiles.getSelectedProfile()));
        // Preserve the user's selection across reloads (selectFirst() only
        // when nothing was selected before — otherwise re-pick by id).
        MindustryVersion previous = targetVersion.getSelectionModel().getSelectedItem();
        targetVersion.setItems(FXCollections.observableArrayList(versions));
        if (versions.isEmpty()) return;
        if (previous != null) {
            for (MindustryVersion v : versions) {
                if (v.getId().equals(previous.getId())) {
                    targetVersion.getSelectionModel().select(v);
                    return;
                }
            }
        }
        targetVersion.getSelectionModel().selectFirst();
    }

    @Override
    public void onPageShown() {
        // The browser pane is cached by TabHeader, so its constructor only
        // ran once. Re-pull the Mindustry instance list every time the tab
        // becomes visible — otherwise users who install a Mindustry version
        // *after* opening the download page see an empty target dropdown.
        refreshTargetVersions();
        // The installed set may have changed while the tab was hidden (the mod
        // list page can enable, disable or delete archives).
        refreshInstalledStates();
    }

    private void reloadAsync() {
        // Don't blow away the cached rows — leave them visible while we
        // refresh, swap atomically when the new payload arrives.
        boolean haveExisting = !all.isEmpty();
        if (!haveExisting) {
            status.setText(i18n("xenon.mindustry.mod.browser.loading"));
        } else {
            status.setText(i18n("xenon.mindustry.mod.browser.refreshing", all.size()));
        }
        Schedulers.io().execute(() -> {
            try {
                List<MindustryRemoteMod> mods = repo.refresh();
                Platform.runLater(() -> {
                    modsLoadedFromNetwork = true;
                    setMods(mods);
                    status.setText(i18n("xenon.mindustry.mod.browser.count", mods.size()));
                });
            } catch (Throwable ex) {
                LOG.warning("Failed to refresh mindustry-mods index", ex);
                Platform.runLater(() -> {
                    if (haveExisting) {
                        // Keep the cached list, just note the refresh failed.
                        status.setText(i18n("xenon.mindustry.mod.browser.refresh.failed",
                                all.size(), ex.getMessage()));
                    } else {
                        status.setText(i18n("xenon.mindustry.mod.browser.failed")
                                + " " + ex.getMessage());
                    }
                });
            }
        });
        reloadRankingAsync();
    }

    /// Refreshes the recommendation snapshot independently of the mod index.
    ///
    /// A failure keeps the previous snapshot (or the stars fallback when there
    /// is none) and never surfaces a dialog; the ranking is an optional
    /// ordering layer, not a prerequisite for browsing mods.
    private void reloadRankingAsync() {
        Schedulers.io().execute(() -> {
            try {
                MindustryModRanking refreshed = rankingRepo.refresh();
                Platform.runLater(() -> {
                    rankingLoadedFromNetwork = true;
                    ranking = refreshed;
                    updateRankingHint();
                    rebuildList();
                    listView.refresh();
                });
            } catch (Throwable error) {
                LOG.warning("Failed to refresh mod ranking", error);
                Platform.runLater(this::updateRankingHint);
            }
        });
    }

    /// Shows the stars-fallback note only while no ranked snapshot exists.
    private void updateRankingHint() {
        boolean missing = !ranking.hasRankedEntries();
        rankingHint.setText(missing
                ? i18n("xenon.mindustry.mod.browser.recommend.unavailable")
                : "");
        rankingHint.setManaged(missing);
        rankingHint.setVisible(missing);
    }

    // ------------------------------------------------------------------
    // List rendering / filtering
    // ------------------------------------------------------------------

    /// Replaces the index contents and rebuilds the precomputed search data.
    ///
    /// The haystack and the single-line description are computed once per
    /// index load instead of on every cell render.
    private void setMods(List<MindustryRemoteMod> mods) {
        lowerHaystack.clear();
        oneLineDescription.clear();
        for (MindustryRemoteMod mod : mods) {
            lowerHaystack.put(mod, buildHaystack(mod));
            String description = mod.getDescription();
            oneLineDescription.put(mod,
                    description == null ? "" : WHITESPACE.matcher(description).replaceAll(" ").trim());
        }
        all.setAll(mods);
        rebuildList();
        // Remote tags just changed, so every row's update state may have
        // changed with them.
        refreshInstalledStates();
    }

    // ------------------------------------------------------------------
    // Installed-state scan
    // ------------------------------------------------------------------

    /// Recomputes which remote rows are already present in the selected target
    /// instance.
    ///
    /// The scan reads `mods/` on the IO scheduler and swaps the resulting map
    /// on the FX thread. A newer scan (target change, tab shown, refresh)
    /// invalidates an in-flight one, so rows never mix two target instances.
    private void refreshInstalledStates() {
        MindustryVersion target = targetVersion.getSelectionModel().getSelectedItem();
        long generation = ++installedScanGeneration;
        if (target == null) {
            installedState.clear();
            installedStateTargetId = null;
            listView.refresh();
            return;
        }
        String targetId = target.getId();

        List<MindustryRemoteMod> snapshot = List.copyOf(all);
        if (snapshot.isEmpty()) {
            installedState.clear();
            installedStateTargetId = targetId;
            listView.refresh();
            return;
        }
        XenonGameRepository repo = MindustryImportFlow.repositoryForVersion(target);
        Path versionRoot = repo.getVersionRoot(target);
        Path modsDir = MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, target).resolve("mods");

        Schedulers.io().execute(() -> {
            Map<String, MindustryLocalMod> local;
            try {
                local = new MindustryModManager(modsDir).byInternalName();
            } catch (Throwable ex) {
                LOG.warning("Failed to scan installed mods in " + modsDir, ex);
                local = Map.of();
            }
            Map<String, MindustryModInstallState> states = new HashMap<>();
            for (MindustryRemoteMod mod : snapshot) {
                String key = MindustryGameModNaming.keyName(mod.getName());
                if (key.isEmpty()) {
                    continue;
                }
                MindustryLocalMod installed = local.get(key);
                states.put(key, MindustryModInstallState.resolve(
                        mod.getLatestTag(),
                        installed == null ? List.of() : List.of(installed)));
            }
            Map<String, MindustryModInstallState> result = states;
            Platform.runLater(() -> {
                MindustryVersion current = targetVersion.getSelectionModel().getSelectedItem();
                if (generation != installedScanGeneration
                        || current == null
                        || !Objects.equals(current.getId(), target.getId())) {
                    return;
                }
                installedState.clear();
                installedState.putAll(result);
                installedStateTargetId = targetId;
                listView.refresh();
            });
        });
    }

    /// Builds the lower-cased search haystack for one mod.
    private static String buildHaystack(MindustryRemoteMod mod) {
        StringBuilder builder = new StringBuilder();
        appendHaystack(builder, mod.displayName());
        appendHaystack(builder, mod.getRepo());
        appendHaystack(builder, mod.getAuthor());
        appendHaystack(builder, mod.getDescription());
        return builder.toString();
    }

    /// Appends one lower-cased field to a haystack, separated from the previous
    /// field so a query can never match across field boundaries.
    private static void appendHaystack(StringBuilder builder, @Nullable String value) {
        if (value == null) return;
        if (builder.length() > 0) builder.append('\u0000');
        builder.append(value.toLowerCase(Locale.ROOT));
    }

    /**
     * Repos that should always sort first when the search box is empty and the
     * legacy "all" order is selected. The recommendation order is intentionally
     * not overridden by this editorial list.
     *
     * <p>Match is case-insensitive on full {@code owner/repo}; entries that
     * aren't in the upstream index are silently skipped.</p>
     */
    private static final List<String> PINNED_REPOS = List.of(
            "determination-wind/neon",
            "blackdeluxecat/mi2-utilities-java",
            "dustdustry/dpsheatmap",
            "dustdustry/patcheditor"
    );

    /// Returns whether a repo belongs to the editorial pin list.
    private static boolean isPinned(@Nullable String repo) {
        if (repo == null) return false;
        for (String pin : PINNED_REPOS) {
            if (pin.equalsIgnoreCase(repo)) return true;
        }
        return false;
    }

    /// Recommendation order: ranked entries first, then the stars tie-break.
    private int compareRecommended(MindustryRemoteMod left, MindustryRemoteMod right) {
        int leftRank = recommendationRank(left, false);
        int rightRank = recommendationRank(right, false);
        if (leftRank != rightRank) return Integer.compare(leftRank, rightRank);
        return compareStars(left, right);
    }

    /// Community-heat order: data-index heat rank first, then stars.
    private int comparePopular(MindustryRemoteMod left, MindustryRemoteMod right) {
        int leftRank = recommendationRank(left, true);
        int rightRank = recommendationRank(right, true);
        if (leftRank != rightRank) return Integer.compare(leftRank, rightRank);
        return compareStars(left, right);
    }

    /// Stars order shared by the "all" mode and both tie-breakers.
    private static int compareStars(MindustryRemoteMod left, MindustryRemoteMod right) {
        int stars = Integer.compare(right.getStars(), left.getStars());
        if (stars != 0) return stars;
        return left.displayName().compareToIgnoreCase(right.displayName());
    }

    /// Reads one rank from the current snapshot; absent ranks sort last.
    ///
    /// @param mod     remote row
    /// @param popular `true` for the community-heat rank, `false` for the
    ///                recommendation rank
    /// @return a positive rank, or [`Integer#MAX_VALUE`]
    private int recommendationRank(MindustryRemoteMod mod, boolean popular) {
        return ranking.findByRepo(mod.getRepo())
                .map(entry -> popular ? entry.popularRank() : entry.rank())
                .filter(rank -> rank > 0)
                .orElse(Integer.MAX_VALUE);
    }

    /// Rebuilds the visible list for the current search text and browse mode.
    ///
    /// In recommendation mode (the default, and the only mode without a search
    /// query) only ranked entries are shown, so the tab stays a curated list.
    /// A search query broadens it to every matching mod; unranked rows follow
    /// the ranked ones. The legacy "all" mode keeps the four editorial pins.
    private void rebuildList() {
        String q = search.getText() == null ? "" : search.getText().trim().toLowerCase(Locale.ROOT);
        BrowseMode selected = mode.getSelectionModel().getSelectedItem();
        if (selected == null) selected = BrowseMode.RECOMMENDED;
        boolean searching = !q.isEmpty();
        boolean hasRanking = ranking.hasRankedEntries();

        List<MindustryRemoteMod> sorted = new ArrayList<>(all);
        switch (selected) {
            case RECOMMENDED -> {
                if (hasRanking) {
                    sorted.sort(this::compareRecommended);
                    if (!searching) {
                        sorted.removeIf(mod -> recommendationRank(mod, false) == Integer.MAX_VALUE);
                    }
                } else {
                    sorted.sort(MindustryModBrowserPane::compareStars);
                }
            }
            case POPULAR -> {
                if (hasRanking) {
                    sorted.sort(this::comparePopular);
                } else {
                    sorted.sort(MindustryModBrowserPane::compareStars);
                }
            }
            case ALL -> sorted.sort(MindustryModBrowserPane::compareStars);
        }

        List<MindustryRemoteMod> pinnedHits = new ArrayList<>();
        if (selected == BrowseMode.ALL && !searching) {
            for (String pin : PINNED_REPOS) {
                MindustryRemoteMod hit = findByRepo(sorted, pin);
                if (hit != null) {
                    pinnedHits.add(hit);
                    sorted.remove(hit);
                }
            }
        }

        List<MindustryRemoteMod> visible = new ArrayList<>(pinnedHits);
        for (MindustryRemoteMod mod : sorted) {
            if (!matches(mod, q)) continue;
            visible.add(mod);
            if (visible.size() >= 200) break;
        }
        listView.getItems().setAll(visible);
    }

    /// Case-insensitive {@code owner/repo} lookup.
    private static MindustryRemoteMod findByRepo(List<MindustryRemoteMod> mods, String ownerRepo) {
        for (MindustryRemoteMod m : mods) {
            if (m.getRepo() != null && m.getRepo().equalsIgnoreCase(ownerRepo)) {
                return m;
            }
        }
        return null;
    }

    private boolean matches(MindustryRemoteMod mod, String q) {
        if (q.isEmpty()) return true;
        String haystack = lowerHaystack.get(mod);
        return haystack != null && haystack.contains(q);
    }

    /// Shows the current recommendation weights and upstream data source.
    private void showMethodologyDialog() {
        MindustryModRanking.Methodology methodology = ranking.methodology();
        String body = i18n("xenon.mindustry.mod.browser.methodology.body",
                (int) Math.round(methodology.popularityWeight() * 100),
                (int) Math.round(methodology.activityWeight() * 100),
                (int) Math.round(methodology.freshnessWeight() * 100),
                (int) Math.round(methodology.compatibilityWeight() * 100),
                methodology.latestGameVersion() == null ? "?" : methodology.latestGameVersion(),
                methodology.source() == null ? "" : methodology.source());
        Controllers.dialog(body,
                i18n("xenon.mindustry.mod.browser.methodology.title"),
                MessageDialogPane.MessageType.INFO);
    }

    // ------------------------------------------------------------------
    // Install
    // ------------------------------------------------------------------

    private void install(MindustryRemoteMod mod) {
        installInternal(mod, null);
    }

    /**
     * "Install an older version" entry point — fetches the recent
     * releases for {@code mod}, lets the user pick one, then runs the
     * normal instance-picker → download pipeline against that specific
     * release.
     */
    private void installHistorical(MindustryRemoteMod mod) {
        if (mod.getRepo() == null || mod.getRepo().isBlank()) {
            Controllers.dialog("This mod has no GitHub repo to download from.",
                    i18n("message.error"), MessageDialogPane.MessageType.ERROR);
            return;
        }
        String label = mod.displayName();
        Controllers.showToast(i18n("xenon.mindustry.mod.browser.history.loading", label));
        Schedulers.io().execute(() -> {
            try {
                List<GitHubRelease> releases = client.listReleases(mod.getRepo(), 30);
                Platform.runLater(() -> {
                    if (releases == null || releases.isEmpty()) {
                        Controllers.dialog(
                                i18n("xenon.mindustry.mod.browser.history.empty", label),
                                i18n("message.warning"),
                                MessageDialogPane.MessageType.WARNING);
                        return;
                    }
                    showReleasePickerDialog(mod, releases);
                });
            } catch (Throwable ex) {
                LOG.warning("Failed to list releases for " + mod.getRepo(), ex);
                Platform.runLater(() -> {
                    if (GitHubRateLimitPrompt.showIfRateLimited(ex)) {
                        return;
                    }
                    Controllers.dialog(
                            i18n("xenon.mindustry.mod.browser.history.failed", label,
                                    ex.getMessage() == null ? ex.toString() : ex.getMessage()),
                            i18n("message.error"),
                            MessageDialogPane.MessageType.ERROR);
                });
            }
        });
    }

    private void installInternal(MindustryRemoteMod mod, GitHubRelease release) {
        if (mod.getRepo() == null || mod.getRepo().isBlank()) {
            Controllers.dialog("This mod has no GitHub repo to download from.",
                    i18n("message.error"), MessageDialogPane.MessageType.ERROR);
            return;
        }
        List<MindustryVersion> instances = new ArrayList<>(
                MindustryImportFlow.visibleVersions(Profiles.getSelectedProfile()));
        if (instances.isEmpty()) {
            Controllers.dialog(i18n("xenon.mindustry.mod.browser.target.none"),
                    i18n("message.error"), MessageDialogPane.MessageType.WARNING);
            return;
        }
        showInstancePickerDialog(mod, instances, release);
    }

    /**
     * Modal dialog with a {@link JFXListView} of every release returned
     * by GitHub for this repo (newest first). Tag + publish date in the
     * row, "(prerelease)" suffix when applicable.
     */
    private void showReleasePickerDialog(MindustryRemoteMod mod, List<GitHubRelease> releases) {
        com.jfoenix.controls.JFXDialogLayout layout = new com.jfoenix.controls.JFXDialogLayout();
        layout.setHeading(new Label(i18n("xenon.mindustry.mod.browser.history.title", mod.displayName())));

        com.jfoenix.controls.JFXListView<GitHubRelease> list = new com.jfoenix.controls.JFXListView<>();
        list.setItems(FXCollections.observableArrayList(releases));
        list.setCellFactory(lv -> new ListCell<>() {
            private final Label textLabel = new Label();
            private final Label typeBadge = new Label();
            private final HBox row = new HBox(8, textLabel, typeBadge);

            {
                row.setAlignment(Pos.CENTER_LEFT);
                typeBadge.getStyleClass().add("tag");
                typeBadge.setMinWidth(Label.USE_PREF_SIZE);
                typeBadge.setManaged(false);
                typeBadge.setVisible(false);
            }

            @Override protected void updateItem(GitHubRelease r, boolean empty) {
                super.updateItem(r, empty);
                if (empty || r == null) {
                    setText(null);
                    setGraphic(null);
                    return;
                }
                StringBuilder sb = new StringBuilder();
                sb.append(r.getTagName() == null ? r.getName() : r.getTagName());
                if (r.getPublishedAt() != null) {
                    sb.append("  ·  ").append(DATE.format(r.getPublishedAt()));
                }
                if (r.isPrerelease()) sb.append("  (prerelease)");
                textLabel.setText(sb.toString());
                @Nullable String badgeText = formatModTypeBadge(mod.resolveModType(r));
                boolean showType = badgeText != null;
                typeBadge.setText(showType ? badgeText : "");
                typeBadge.setManaged(showType);
                typeBadge.setVisible(showType);
                setText(null);
                setGraphic(row);
            }
        });
        list.getSelectionModel().selectFirst();
        list.setPrefHeight(360);

        VBox body = new VBox(8,
                new Label(i18n("xenon.mindustry.mod.browser.history.hint")),
                list);
        body.setPadding(new Insets(4, 0, 0, 0));
        layout.setBody(body);

        JFXButton cancel = new JFXButton(i18n("button.cancel"));
        cancel.setOnAction(e -> layout.fireEvent(
                new determination.xenon.ui.construct.DialogCloseEvent()));
        JFXButton next = new JFXButton(i18n("xenon.mindustry.mod.browser.history.pick"));
        next.getStyleClass().add("dialog-accept");
        next.setDefaultButton(true);
        next.disableProperty().bind(list.getSelectionModel()
                .selectedItemProperty().isNull());
        next.setOnAction(e -> {
            GitHubRelease picked = list.getSelectionModel().getSelectedItem();
            layout.fireEvent(new determination.xenon.ui.construct.DialogCloseEvent());
            if (picked != null) installInternal(mod, picked);
        });
        list.setOnMouseClicked(e -> {
            if (e.getClickCount() == 2 && list.getSelectionModel().getSelectedItem() != null) {
                next.fire();
            }
        });

        layout.setActions(cancel, next);
        Controllers.dialog(layout);
    }

    /// Formats a normalized `modType` (`java`, `js`, `json`) as a localized badge label.
    private static @Nullable String formatModTypeBadge(@Nullable String modType) {
        if (modType == null) {
            return null;
        }
        return switch (modType) {
            case MindustryModVersion.MOD_TYPE_JAVA -> i18n("xenon.mindustry.mod.type.java");
            case MindustryModVersion.MOD_TYPE_JS -> i18n("xenon.mindustry.mod.type.js");
            case MindustryModVersion.MOD_TYPE_JSON -> i18n("xenon.mindustry.mod.type.json");
            default -> null;
        };
    }

    /**
     * Modal dialog asking which Mindustry instance the mod should be
     * installed into. Defaults to the toolbar selection so single-instance
     * users still get a one-click flow (Confirm + Enter to accept).
     */
    private void showInstancePickerDialog(MindustryRemoteMod mod, List<MindustryVersion> instances,
                                          GitHubRelease specificRelease) {
        com.jfoenix.controls.JFXDialogLayout layout = new com.jfoenix.controls.JFXDialogLayout();
        String headingKey = specificRelease == null
                ? "xenon.mindustry.mod.browser.pick.title"
                : "xenon.mindustry.mod.browser.pick.title.version";
        String tag = specificRelease == null ? "" :
                (specificRelease.getTagName() == null ? specificRelease.getName() : specificRelease.getTagName());
        layout.setHeading(new Label(specificRelease == null
                ? i18n(headingKey, mod.displayName())
                : i18n(headingKey, mod.displayName(), tag)));

        com.jfoenix.controls.JFXListView<MindustryVersion> instanceList =
                new com.jfoenix.controls.JFXListView<>();
        instanceList.setItems(FXCollections.observableArrayList(instances));
        instanceList.setCellFactory(lv -> new ListCell<>() {
            @Override protected void updateItem(MindustryVersion v, boolean empty) {
                super.updateItem(v, empty);
                if (empty || v == null) { setText(null); return; }
                String name = v.getName() == null ? v.getId() : v.getName();
                String channel = v.getVariant() == null ? "" : v.getVariant().name();
                setText(name + (channel.isEmpty() ? "" : "  ·  " + channel));
            }
        });
        // Pre-select whatever the toolbar showed; users who didn't touch the
        // toolbar still get a sensible default.
        MindustryVersion preselect = targetVersion.getSelectionModel().getSelectedItem();
        if (preselect != null) instanceList.getSelectionModel().select(preselect);
        else instanceList.getSelectionModel().selectFirst();
        instanceList.setPrefHeight(Math.min(360, 44 * Math.max(2, instances.size()) + 12));

        VBox body = new VBox(8,
                new Label(i18n("xenon.mindustry.mod.browser.pick.hint")),
                instanceList);
        body.setPadding(new Insets(4, 0, 0, 0));
        layout.setBody(body);

        JFXButton cancel = new JFXButton(i18n("button.cancel"));
        cancel.setOnAction(e -> layout.fireEvent(
                new determination.xenon.ui.construct.DialogCloseEvent()));
        JFXButton ok = new JFXButton(i18n("xenon.mindustry.mod.browser.install"));
        ok.getStyleClass().add("dialog-accept");
        ok.setDefaultButton(true);
        ok.disableProperty().bind(instanceList.getSelectionModel()
                .selectedItemProperty().isNull());
        ok.setOnAction(e -> {
            MindustryVersion picked = instanceList.getSelectionModel().getSelectedItem();
            layout.fireEvent(new determination.xenon.ui.construct.DialogCloseEvent());
            if (picked != null) {
                // Sync the toolbar dropdown so a follow-up install on the
                // same row defaults to the same target.
                targetVersion.getSelectionModel().select(picked);
                runInstallPipeline(mod, picked, specificRelease);
            }
        });
        // Double-click a row = pick + confirm.
        instanceList.setOnMouseClicked(e -> {
            if (e.getClickCount() == 2 && instanceList.getSelectionModel().getSelectedItem() != null) {
                ok.fire();
            }
        });

        layout.setActions(cancel, ok);
        Controllers.dialog(layout);
    }

    /** Build and start the three-stage install task pipeline. */
    private void runInstallPipeline(MindustryRemoteMod mod, MindustryVersion target) {
        runInstallPipeline(mod, target, null);
    }

    /**
     * Same as {@link #runInstallPipeline(MindustryRemoteMod, MindustryVersion)}
     * but installs a specific past release instead of the latest. {@code
     * specificRelease == null} means "use whatever /releases/latest
     * returns" (the default behaviour).
     */
    private void runInstallPipeline(MindustryRemoteMod mod, MindustryVersion target,
                                    GitHubRelease specificRelease) {
        String label = mod.displayName();
        String ownerRepo = mod.getRepo();

        // Resolve target dirs eagerly — they don't need a Task wrapper and
        // we want any IO failure here to surface synchronously.
        XenonGameRepository xrepo = MindustryImportFlow.repositoryForVersion(target);
        Path versionRoot = xrepo.getVersionRoot(target);
        Path dataDir = MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, target);
        Path modsDir = dataDir.resolve("mods");

        // Stage 1: hit GitHub /releases/latest and collect every asset worth
        // trying, in the order the download stage should try them. Wrapped in
        // a Task so the dialog can show "Resolving..." before the bar starts.
        Task<AssetPick> resolve = Task.supplyAsync(Schedulers.io(), () -> {
            GitHubRelease release = specificRelease != null
                    ? specificRelease
                    : client.getLatestRelease(ownerRepo);
            if (release == null) {
                throw new IOException("No published releases for " + ownerRepo);
            }
            List<AssetCandidate> candidates = new ArrayList<>();
            for (GitHubAsset asset : GitHubDirectInstaller.pickAssets(release.getAssets())) {
                String directDownloadUrl = asset.getDownloadUrl();
                String primaryDownloadUrl = directDownloadUrl;
                if (MindustryDownloadSource.current().allowsDomesticArtifacts()
                        && HighStarModCache.shouldTryCacheFirst(mod.getStars(), directDownloadUrl)) {
                    String cacheUrl = HighStarModCache.toCacheUrl(directDownloadUrl);
                    if (cacheUrl != null) {
                        primaryDownloadUrl = cacheUrl;
                    }
                }
                candidates.add(new AssetCandidate(asset, primaryDownloadUrl, directDownloadUrl));
            }
            if (candidates.isEmpty()) {
                throw new IOException("No installable .zip/.jar asset in "
                        + ownerRepo + " release " + release.getTagName());
            }
            return new AssetPick(candidates, ownerRepo, release.getTagName());
        }).setName(i18n("xenon.mindustry.mod.browser.task.resolve", label));

        // Stage 2: download the candidates in order and keep the first one
        // that really is a Mindustry mod archive. Releases that publish a
        // bundle zip next to the mod jar therefore still install a loadable
        // mod instead of dumping an unloadable archive into mods/.
        Task<DownloadedAsset> download = resolve.thenComposeAsync(Schedulers.io(), pick ->
                new ModDownloadTask(pick, label));

        // Stage 3: capture the pre-install findings, copy the downloaded
        // archive into <dataDir>/mods/ under its release asset name, and
        // report only what the install introduced. The staging file is
        // deleted regardless of outcome.
        Task<InstallOutcome> install = download.thenComposeAsync(Schedulers.io(), downloaded ->
                Task.supplyAsync(Schedulers.io(), () -> {
                    try (var lease = determination.xenon.mindustry.DataLease.acquire(versionRoot, dataDir)) {
                        if (!MindustryLaunchSaveService.ensureLaunchDataDir(versionRoot, target).equals(dataDir)) {
                            throw new IOException("The target archive changed during installation");
                        }
                        Files.createDirectories(modsDir);
                        List<MindustryCompatibility.Issue> before =
                                MindustryCompatibility.forInstanceOrEmpty(target, versionRoot, dataDir);
                        MindustryModManager.InstallResult result = new MindustryModManager(modsDir)
                                .install(downloaded.file(), downloaded.asset().getName());
                        List<MindustryCompatibility.Issue> after =
                                MindustryCompatibility.forInstanceOrEmpty(target, versionRoot, dataDir);
                        return new InstallOutcome(
                                MindustryCompatibility.newlyIntroduced(before, after),
                                result.replacedFiles());
                    } finally {
                        try { Files.deleteIfExists(downloaded.file()); } catch (IOException ignored) {}
                    }
                }).setName(i18n("xenon.mindustry.mod.browser.task.install", label)));

        // Toast on success (with the destination so the user knows where it
        // landed) / dialog on failure.
        String targetName = target.getName() == null ? target.getId() : target.getName();
        Task<Void> pipeline = install.whenComplete(Schedulers.javafx(), (outcome, ex) -> {
            if (ex == null) {
                Controllers.showToast(i18n("xenon.mindustry.mod.browser.installed.into",
                        label, targetName));
                if (outcome != null && !outcome.replacedFiles().isEmpty()) {
                    Controllers.showToast(i18n("xenon.mindustry.mod.browser.replaced",
                            joinFileNames(outcome.replacedFiles())));
                }
                if (outcome != null && !outcome.issues().isEmpty()) {
                    MindustryCompatibility.showIssues(
                            i18n("xenon.mindustry.install.compat.title"), outcome.issues());
                }
                // The archive is on disk now; refresh the Install/Update/
                // Installed button state without waiting for a tab switch.
                refreshInstalledStates();
            } else {
                String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                LOG.warning("Failed to install mod " + ownerRepo + " into " + target.getId(), ex);
                if (!GitHubRateLimitPrompt.showIfRateLimited(ex)) {
                    Controllers.dialog(
                            i18n("xenon.mindustry.mod.browser.install.failed", label, msg),
                            i18n("message.error"), MessageDialogPane.MessageType.ERROR);
                }
            }
        }).setName(i18n("xenon.mindustry.mod.browser.installing", label));

        TaskExecutor executor = pipeline.executor();
        // TaskCancellationAction.NORMAL is a no-op runnable, which means
        // pressing Cancel calls executor.cancel() but never closes the
        // dialog. MirrorDownloader.downloadStream blocks inside
        // http.send(); HttpClient ignores interrupts, so the task stays
        // alive and onStop never fires. Close the dialog explicitly so
        // the user gets out immediately — the in-flight HTTP read can
        // finish on its own thread, the finally block deletes staging.
        TaskCancellationAction cancel = new TaskCancellationAction(it ->
                it.fireEvent(new determination.xenon.ui.construct.DialogCloseEvent()));
        Controllers.taskDialog(executor,
                i18n("xenon.mindustry.mod.browser.installing.into", label, targetName),
                cancel);
        executor.start();
    }

    /** One release asset plus the URLs the download stage should try for it. */
    private static final class AssetCandidate {
        final GitHubAsset asset;
        final String primaryDownloadUrl;
        final String fallbackDownloadUrl;

        AssetCandidate(GitHubAsset asset, String primaryDownloadUrl, String fallbackDownloadUrl) {
            this.asset = asset;
            this.primaryDownloadUrl = primaryDownloadUrl;
            this.fallbackDownloadUrl = fallbackDownloadUrl;
        }
    }

    /** All candidate assets of one release, consumed by the download stage. */
    private static final class AssetPick {
        final List<AssetCandidate> candidates;
        final String ownerRepo;
        final String tag;

        AssetPick(List<AssetCandidate> candidates, String ownerRepo, String tag) {
            this.candidates = candidates;
            this.ownerRepo = ownerRepo;
            this.tag = tag;
        }
    }

    /** A verified mod archive together with the release asset it came from. */
    private static final class DownloadedAsset {
        private final Path file;
        private final GitHubAsset asset;

        DownloadedAsset(Path file, GitHubAsset asset) {
            this.file = file;
            this.asset = asset;
        }

        Path file() { return file; }

        GitHubAsset asset() { return asset; }
    }

    /** Result of the install stage: fresh compatibility findings plus replaced archives. */
    private static final class InstallOutcome {
        private final List<MindustryCompatibility.Issue> issues;
        private final List<Path> replacedFiles;

        InstallOutcome(List<MindustryCompatibility.Issue> issues, List<Path> replacedFiles) {
            this.issues = issues;
            this.replacedFiles = replacedFiles;
        }

        List<MindustryCompatibility.Issue> issues() { return issues; }

        List<Path> replacedFiles() { return replacedFiles; }
    }

    /** Joins replaced archive file names for the toast text. */
    private static String joinFileNames(List<Path> files) {
        StringBuilder out = new StringBuilder();
        for (Path file : files) {
            if (out.length() > 0) out.append(", ");
            out.append(file.getFileName());
            if (out.length() > 120) {
                out.append(", ...");
                break;
            }
        }
        return out.toString();
    }

    /**
     * Reuses {@link MirrorDownloader} so the mod download tab shares its
     * mirror race + per-second speed counter with the Mindustry-jar
     * installer, and reports progress through HMCL's Task system so the
     * task dialog draws a determinate bar.
     *
     * <p>Each candidate asset is downloaded to a fresh staging file and
     * must parse as a Mindustry mod archive; the first one that does wins,
     * and the others are logged and skipped.</p>
     */
    private final class ModDownloadTask extends Task<DownloadedAsset> {
        private final AssetPick pick;

        ModDownloadTask(AssetPick pick, String label) {
            this.pick = pick;
            setName(i18n("xenon.mindustry.mod.browser.task.download",
                    label, pick.candidates.get(0).asset.getName()));
        }

        @Override
        public void execute() throws Exception {
            MirrorDownloader downloader = new MirrorDownloader(MindustryImportFlow.cachesDirectory());
            IOException lastFailure = null;
            for (AssetCandidate candidate : pick.candidates) {
                Path staging = stagingPath(pick.ownerRepo, candidate.asset);
                try {
                    downloadCandidate(downloader, candidate, staging);
                    // Reject release bundles and source archives the game would
                    // ignore, so the install never drops an unusable file into
                    // mods/ instead of trying the next candidate asset.
                    if (!MindustryModParser.containsDescriptor(staging)) {
                        throw new IOException("No mod.json / mod.hjson in " + candidate.asset.getName());
                    }
                    setResult(new DownloadedAsset(staging, candidate.asset));
                    return;
                } catch (IOException ex) {
                    lastFailure = ex;
                    LOG.warning("Skipping mod asset " + candidate.asset.getName()
                            + " of " + pick.ownerRepo + " " + pick.tag
                            + ": " + ex.getMessage());
                    try { Files.deleteIfExists(staging); } catch (IOException ignored) {}
                }
            }
            throw new IOException("No loadable Mindustry mod archive in "
                    + pick.ownerRepo + " release " + pick.tag
                    + (lastFailure == null ? "" : " (" + lastFailure.getMessage() + ")"),
                    lastFailure);
        }

        /** Staging path for one candidate; the extension decides how the game classifies it later. */
        private Path stagingPath(String ownerRepo, GitHubAsset asset) {
            String assetName = asset.getName();
            String ext = assetName.toLowerCase(Locale.ROOT).endsWith(".jar") ? ".jar" : ".zip";
            String safeRepo = ownerRepo.replace('/', '_').replaceAll("[^A-Za-z0-9._-]", "_");
            return Path.of(System.getProperty("java.io.tmpdir", "."),
                    "xenon-mod-" + safeRepo + "-" + System.nanoTime() + ext);
        }

        /** High-star mods try the 121 cache first, then the mirror-race GitHub path. */
        private void downloadCandidate(MirrorDownloader downloader, AssetCandidate candidate,
                                       Path staging) throws IOException {
            try {
                downloadAndVerify(downloader, candidate.asset, staging, candidate.primaryDownloadUrl);
            } catch (IOException primaryFailure) {
                if (Objects.equals(candidate.primaryDownloadUrl, candidate.fallbackDownloadUrl)) {
                    throw primaryFailure;
                }
                LOG.warning("High-star mod cache download failed for "
                        + candidate.asset.getName() + " via " + candidate.primaryDownloadUrl
                        + ": " + primaryFailure.getMessage()
                        + " — falling back to mirror-race GitHub path",
                        primaryFailure);
                Files.deleteIfExists(staging);
                downloadAndVerify(downloader, candidate.asset, staging, candidate.fallbackDownloadUrl);
            }
        }

        private void downloadAndVerify(MirrorDownloader downloader, GitHubAsset asset, Path target,
                                       String sourceUrl) throws IOException {
            if (MindustryDownloadSource.current() == MindustryDownloadSource.OFFICIAL_ONLY) {
                client.downloadAsset(asset, target, (read, total) -> {
                    if (total > 0 && read >= 0) updateProgress(Math.min(read, total), total);
                });
                return;
            }
            downloader.download(sourceUrl, target, asset.getSize(), asset.getSha256Hex(), (read, total) -> {
                if (total > 0 && read >= 0) {
                    updateProgress(Math.min(read, total), total);
                }
            }, null);
            if (asset.getSize() > 0) {
                long actualSize = Files.size(target);
                if (actualSize != asset.getSize()) {
                    throw new IOException("Size mismatch downloading " + asset.getName()
                            + " from " + sourceUrl + ": expected "
                            + asset.getSize() + " bytes but got " + actualSize);
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Cell — HMCL-style two-line card with tags + install action
    // ------------------------------------------------------------------

    private final class ModCell extends ListCell<MindustryRemoteMod> {
        private final TwoLineListItem twoLine = new TwoLineListItem();
        private final StackPane pane = new StackPane();
        private final JFXButton installBtn = FXUtils.newRaisedButton(
                i18n("xenon.mindustry.mod.browser.install"));
        private final JFXButton historyBtn = newToggleButton4(SVG.FORMAT_LIST_BULLETED);
        private final JFXButton openRepo = newToggleButton4(SVG.GLOBE_BOOK);
        /// Tooltip text for installed / update states, shown on the row because
        /// a disabled Install button cannot receive hover events.
        private final Tooltip stateTip = new Tooltip();
        private boolean stateTipInstalled;
        // Badge shown to the right of the title for repos in PINNED_REPOS.
        // The cell is recycled by JFXListView, so toggle managed/visible
        // in updateItem rather than adding/removing the node each time.
        private final Label recommendedBadge = new Label(
                i18n("xenon.mindustry.mod.browser.recommended"));
        /// `#N` badge for the recommendation / community-heat modes.
        private final Label rankBadge = new Label();
        /// Applicable game version range badge (red alert when incompatible with selected instance).
        private final Label versionRangeBadge = new Label();
        private final Tooltip versionTip = new Tooltip();
        private boolean versionTipInstalled;

        ModCell() {
            // BorderPane keeps the action cluster glued to the right edge
            // and lets the center (title + subtitle) shrink to whatever
            // viewport width remains. The previous HBox layout summed
            // pref-widths and forced the JFXListView to grow a horizontal
            // scrollbar whenever the description was long.
            javafx.scene.layout.BorderPane root = new javafx.scene.layout.BorderPane();
            root.setMinWidth(0);
            root.setMaxWidth(Double.MAX_VALUE);

            // Title + subtitle: clamp min=0, max=∞, overrun=ELLIPSIS, and
            // give them Hgrow inside TwoLineListItem's first/second-line
            // HBoxes. Without Hgrow the HBox lays the label out at its
            // pref-width (= natural text width) regardless of how wide
            // its parent is, which is exactly why long descriptions were
            // bleeding off the right edge of the viewport.
            javafx.scene.control.Label titleLabel = twoLine.getTitleLabel();
            titleLabel.setMinWidth(0);
            titleLabel.setMaxWidth(Double.MAX_VALUE);
            titleLabel.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
            HBox.setHgrow(titleLabel, Priority.ALWAYS);

            // Force the subtitle Label into existence (TwoLineListItem
            // builds it lazily on first setSubtitle) so we can configure
            // it once at construction.
            javafx.scene.control.Label subLabel = twoLine.getSubtitleLabel();
            subLabel.setMinWidth(0);
            subLabel.setMaxWidth(Double.MAX_VALUE);
            subLabel.setTextOverrun(javafx.scene.control.OverrunStyle.ELLIPSIS);
            HBox.setHgrow(subLabel, Priority.ALWAYS);

            twoLine.setMinWidth(0);
            twoLine.setMaxWidth(Double.MAX_VALUE);

            // `#N` pill for the active ranking mode; precedes the editorial
            // "recommended utility mod" badge.
            rankBadge.getStyleClass().addAll("tag");
            rankBadge.setMinWidth(Label.USE_PREF_SIZE);
            HBox.setMargin(rankBadge, new Insets(0, 0, 0, 8));
            rankBadge.setManaged(false);
            rankBadge.setVisible(false);
            twoLine.getFirstLine().getChildren().add(rankBadge);

            // "Recommended utility mod" pill — sits in the title row, just
            // after the title Label. Hgrow stays on the title so the badge
            // hugs the title's right edge instead of getting pushed out.
            recommendedBadge.getStyleClass().addAll("tag");
            recommendedBadge.setMinWidth(Label.USE_PREF_SIZE);
            HBox.setMargin(recommendedBadge, new Insets(0, 0, 0, 8));
            recommendedBadge.setManaged(false);
            recommendedBadge.setVisible(false);
            twoLine.getFirstLine().getChildren().add(recommendedBadge);

            versionRangeBadge.getStyleClass().add("tag");
            versionRangeBadge.setMinWidth(Label.USE_PREF_SIZE);
            HBox.setMargin(versionRangeBadge, new Insets(0, 0, 0, 8));
            versionRangeBadge.setManaged(false);
            versionRangeBadge.setVisible(false);
            twoLine.getFirstLine().getChildren().add(versionRangeBadge);
            FXUtils.installFastTooltip(historyBtn, i18n("xenon.mindustry.mod.browser.history.tooltip"));
            historyBtn.setOnAction(e -> {
                MindustryRemoteMod m = getItem();
                if (m != null) installHistorical(m);
            });
            FXUtils.installFastTooltip(openRepo, i18n("xenon.mindustry.mod.browser.repo"));
            openRepo.setOnAction(e -> {
                MindustryRemoteMod m = getItem();
                if (m != null && m.getRepo() != null && !m.getRepo().isBlank()) {
                    FXUtils.openLink("https://github.com/" + m.getRepo());
                }
            });
            installBtn.setOnAction(e -> {
                MindustryRemoteMod m = getItem();
                if (m != null) install(m);
            });

            // Install / Update / Installed have different widths; pinning the
            // button to the widest one keeps the action cluster (and therefore
            // the row's title area) still while the state changes.
            StableTextWidth.reserve(installBtn, List.of(
                    i18n("xenon.mindustry.mod.browser.install"),
                    i18n("xenon.mindustry.mod.browser.state.update"),
                    i18n("xenon.mindustry.mod.browser.state.installed")));

            HBox actions = new HBox(8, openRepo, historyBtn, installBtn);
            actions.setAlignment(Pos.CENTER_RIGHT);
            // Action cluster keeps its preferred size; only the center
            // (twoLine) flexes when the row gets narrow.
            actions.setMinWidth(HBox.USE_PREF_SIZE);

            root.setCenter(twoLine);
            root.setRight(actions);
            javafx.scene.layout.BorderPane.setAlignment(actions, Pos.CENTER_RIGHT);
            javafx.scene.layout.BorderPane.setMargin(actions, new Insets(0, 0, 0, 12));

            pane.getStyleClass().add("md-list-cell");
            pane.setMinWidth(0);
            pane.setMaxWidth(Double.MAX_VALUE);
            StackPane.setMargin(root, new Insets(10, 16, 10, 16));
            pane.getChildren().setAll(new RipplerContainer(root));
        }

        @Override
        protected double computePrefWidth(double height) {
            // Cell width = whatever the listView viewport gives us, never
            // wider. Returning 0 (instead of summing the children's
            // pref-widths) prevents the row from outgrowing the viewport
            // and pushing labels past the right edge.
            return 0;
        }

        @Override
        protected void updateItem(MindustryRemoteMod mod, boolean empty) {
            super.updateItem(mod, empty);
            if (empty || mod == null) {
                setGraphic(null);
                return;
            }
            setGraphic(pane);

            // Title — display name with star count and compact download count inline.
            StringBuilder titleBuilder = new StringBuilder(mod.displayName());
            if (mod.getStars() > 0) {
                titleBuilder.append("   ★ ").append(mod.getStars());
            }
            String dlText = MindustryRemoteMod.formatDownloads(mod.getTotalDownloads());
            if (!dlText.isEmpty()) {
                titleBuilder.append("   ↓ ").append(dlText);
            }
            twoLine.setTitle(titleBuilder.toString());

            // `#N` badge follows the active mode; the editorial "recommended
            // utility mod" badge stays exclusive to the legacy "all" order so
            // it cannot be confused with the ranking itself.
            BrowseMode selectedMode = mode.getSelectionModel().getSelectedItem();
            String repo = mod.getRepo();
            @Nullable MindustryModRanking.Entry recommendation =
                    ranking.findByRepo(repo).orElse(null);
            int displayedRank = 0;
            if (recommendation != null) {
                if (selectedMode == BrowseMode.RECOMMENDED) {
                    displayedRank = recommendation.rank();
                } else if (selectedMode == BrowseMode.POPULAR) {
                    displayedRank = recommendation.popularRank();
                }
            }
            boolean showRank = displayedRank > 0;
            rankBadge.setText(showRank
                    ? i18n("xenon.mindustry.mod.browser.rank", displayedRank)
                    : "");
            rankBadge.setManaged(showRank);
            rankBadge.setVisible(showRank);

            boolean recommended = selectedMode == BrowseMode.ALL && isPinned(repo);
            recommendedBadge.setManaged(recommended);
            recommendedBadge.setVisible(recommended);

            // Applicable game version range badge + incompatible red alert
            String rangeText = mod.formatGameVersionRange();
            MindustryVersion targetInst = targetVersion.getSelectionModel().getSelectedItem();
            int targetBuild = targetInst == null ? 0 : targetInst.getBuild();
            versionRangeBadge.getStyleClass().removeAll("tag-version", "tag-incompatible");
            if (!rangeText.isEmpty()) {
                MindustryRemoteMod.BuildCompatibility compat = mod.compatibilityWithBuild(targetBuild);
                if (compat == MindustryRemoteMod.BuildCompatibility.INCOMPATIBLE) {
                    versionRangeBadge.getStyleClass().add("tag-incompatible");
                    versionRangeBadge.setText(i18n("xenon.mindustry.mod.browser.incompatible_badge", rangeText));
                    setVersionTooltip(i18n("xenon.mindustry.mod.browser.incompatible_tooltip",
                            rangeText, "v" + targetBuild));
                } else {
                    versionRangeBadge.getStyleClass().add("tag-version");
                    versionRangeBadge.setText(rangeText);
                    setVersionTooltip("");
                }
                versionRangeBadge.setManaged(true);
                versionRangeBadge.setVisible(true);
            } else {
                versionRangeBadge.setText("");
                versionRangeBadge.setManaged(false);
                versionRangeBadge.setVisible(false);
                setVersionTooltip("");
            }

            // Subtitle — single ellipsised line: repo · @author · date · description.
            // Pre-tags layout kept the description in a tag chip with a
            // ScrollPane wrapper, which is what was forcing the row to
            // grow past the viewport. Folding everything into the
            // subtitle Label lets the default truncation kick in cleanly.
            StringBuilder subtitle = new StringBuilder();
            if (mod.getRepo() != null && !mod.getRepo().isBlank()) {
                subtitle.append(mod.getRepo());
            }
            if (mod.getAuthor() != null && !mod.getAuthor().isBlank()) {
                if (subtitle.length() > 0) subtitle.append("  ·  ");
                subtitle.append("@").append(mod.getAuthor());
            }
            if (mod.getLastUpdated() != null) {
                if (subtitle.length() > 0) subtitle.append("  ·  ");
                subtitle.append(DATE.format(mod.getLastUpdated()));
            }
            String desc = oneLineDescription.get(mod);
            if (desc != null && !desc.isBlank()) {
                if (subtitle.length() > 0) subtitle.append("  ·  ");
                subtitle.append(desc);
            }
            twoLine.setSubtitle(subtitle.length() == 0 ? null : subtitle.toString());

            // Install state: Install / Update / Installed. The map is keyed by
            // the game-normalized name so a remote row matches the archive the
            // game would load. The cell is recycled; every branch must reset
            // both the button and the tooltip.
            String key = MindustryGameModNaming.keyName(mod.getName());
            MindustryVersion selected = targetVersion.getSelectionModel().getSelectedItem();
            boolean stateMatchesTarget = selected != null
                    && Objects.equals(installedStateTargetId, selected.getId());
            MindustryModInstallState state = stateMatchesTarget
                    ? installedState.getOrDefault(key, NOT_INSTALLED)
                    : NOT_INSTALLED;
            String hint = "";
            switch (state.state()) {
                case NOT_INSTALLED -> {
                    installBtn.setText(i18n("xenon.mindustry.mod.browser.install"));
                    installBtn.setDisable(false);
                }
                case UPDATE_AVAILABLE -> {
                    installBtn.setText(i18n("xenon.mindustry.mod.browser.state.update"));
                    installBtn.setDisable(false);
                    String localVersion = state.installedVersion();
                    String latestVersion = mod.getLatestTag();
                    if (localVersion != null && latestVersion != null && !latestVersion.isBlank()) {
                        hint = i18n("xenon.mindustry.mod.browser.state.update.tooltip",
                                localVersion, latestVersion);
                        String subtitleHint = i18n("xenon.mindustry.mod.browser.state.update.hint",
                                localVersion, latestVersion);
                        if (subtitle.length() > 0) subtitle.append("  ·  ");
                        subtitle.append(subtitleHint);
                    }
                }
                case INSTALLED -> {
                    twoLine.addTag(i18n("xenon.mindustry.mod.browser.state.installed"));
                    installBtn.setText(i18n("xenon.mindustry.mod.browser.state.installed"));
                    installBtn.setDisable(true);
                    hint = i18n("xenon.mindustry.mod.browser.state.installed.tooltip",
                            installedVersionOrUnknown(state));
                }
                case LOCAL_NEWER -> {
                    twoLine.addTag(i18n("xenon.mindustry.mod.browser.state.installed"));
                    installBtn.setText(i18n("xenon.mindustry.mod.browser.state.installed"));
                    installBtn.setDisable(true);
                    String localVersion = state.installedVersion();
                    String latestVersion = mod.getLatestTag();
                    if (localVersion != null && latestVersion != null && !latestVersion.isBlank()) {
                        hint = i18n("xenon.mindustry.mod.browser.state.local_newer",
                                localVersion, latestVersion);
                    } else {
                        hint = i18n("xenon.mindustry.mod.browser.state.installed.tooltip",
                                installedVersionOrUnknown(state));
                    }
                }
            }
            setStateTooltip(hint);
            twoLine.setSubtitle(subtitle.length() == 0 ? null : subtitle.toString());
            // The subtitle label is built on demand by setSubtitle; clamp
            // it the same way as the title so it ellipsises rather than
            // pushing the row width.
            javafx.scene.control.Label subLabel = twoLine.getSubtitleLabel();
            if (subLabel != null) {
                subLabel.setMinWidth(0);
                subLabel.setMaxWidth(Double.MAX_VALUE);
            }
        }

        /// Shows or clears the installed-state tooltip without leaking one
        /// tooltip instance per recycled row.
        ///
        /// @param text tooltip text, or an empty string to remove it
        private void setVersionTooltip(String text) {
            if (text == null || text.isBlank()) {
                versionTip.setText("");
                if (versionTipInstalled) {
                    Tooltip.uninstall(versionRangeBadge, versionTip);
                    versionTipInstalled = false;
                }
                return;
            }
            versionTip.setText(text);
            if (!versionTipInstalled) {
                FXUtils.installFastTooltip(versionRangeBadge, versionTip);
                versionTipInstalled = true;
            }
        }

        private void setStateTooltip(String text) {
            if (text == null || text.isBlank()) {
                stateTip.setText("");
                if (stateTipInstalled) {
                    Tooltip.uninstall(twoLine, stateTip);
                    stateTipInstalled = false;
                }
                return;
            }
            stateTip.setText(text);
            if (!stateTipInstalled) {
                FXUtils.installFastTooltip(twoLine, stateTip);
                stateTipInstalled = true;
            }
        }

        /// Formats the locally installed version for the tooltip.
        ///
        /// @param state resolved install state
        /// @return the version, or `?` when the descriptor had none
        private static String installedVersionOrUnknown(MindustryModInstallState state) {
            String version = state.installedVersion();
            return version == null || version.isBlank() ? "?" : version;
        }
    }
}
