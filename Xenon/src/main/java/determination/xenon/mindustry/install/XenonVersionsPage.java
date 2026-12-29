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

import com.jfoenix.controls.JFXButton;
import com.jfoenix.controls.JFXListView;
import determination.xenon.mindustry.MindustryEra;
import determination.xenon.mindustry.MindustryImportFlow;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.MindustryVersionDisplay;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.download.GitHubAsset;
import determination.xenon.mindustry.download.GitHubRelease;
import determination.xenon.mindustry.download.VersionCompatibilityFilter;
import determination.xenon.mindustry.VersionVariant;
import determination.xenon.mindustry.download.GitHubReleaseClient;
import determination.xenon.mindustry.download.MindustryDownloadSource;
import determination.xenon.mindustry.download.MindustryRemoteVersion;
import determination.xenon.mindustry.download.MindustryVersionList;
import determination.xenon.mindustry.download.VersionCache;
import determination.xenon.mindustry.ui.GitHubRateLimitPrompt;
import determination.xenon.task.Schedulers;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.FXUtils;
import determination.xenon.ui.MarkdownDialog;
import determination.xenon.ui.SVG;
import determination.xenon.ui.construct.RipplerContainer;
import determination.xenon.ui.construct.TwoLineListItem;
import determination.xenon.ui.wizard.Refreshable;
import determination.xenon.ui.wizard.WizardController;
import determination.xenon.ui.wizard.WizardPage;
import determination.xenon.util.DataSizeUnit;
import determination.xenon.util.SettingsMap;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

import static determination.xenon.ui.FXUtils.newToggleButton4;
import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/// Step 2 of the Xenon install wizard: pick a concrete release.
///
/// HMCL-style rich list: every row shows the asset filename as the primary
/// line, build / size / publish date as the subtitle, and tag / channel / era
/// as inline pill tags — matches the look of HMCL's vanilla version picker so
/// the wizard feels native.
@NotNullByDefault
public final class XenonVersionsPage extends VBox implements WizardPage, Refreshable {
    private static final DateTimeFormatter DATE = DateTimeFormatter
            .ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());

    private final WizardController controller;
    private final GitHubReleaseClient client;
    private final JFXListView<MindustryRemoteVersion> list;
    private final Label status;
    private final Label beV9Banner;
    private final Label legacyHint;
    private final JFXButton next;

    /// Shows which source tier is serving this list.
    ///
    /// Refreshed together with the list so a settings change made while the
    /// wizard is open is visible before the next download starts.
    private final Label sourceHint = new Label();

    private @Nullable VersionVariant variant;
    private java.util.Set<String> installedKeys = java.util.Set.of();

    /// Creates the release selection page bound to `controller` and `client`.
    ///
    /// @param controller parent wizard controller
    /// @param client     GitHub release client used for remote list refreshes
    public XenonVersionsPage(WizardController controller, GitHubReleaseClient client) {
        this.controller = controller;
        this.client = client;
        setSpacing(10);
        setPadding(new Insets(16));
        setFillWidth(true);

        Label title = new Label(i18n("xenon.install.versions.title"));
        title.getStyleClass().add("title");

        status = new Label();
        status.setWrapText(true);

        beV9Banner = new Label(i18n(MindustryVersionDisplay.BE_V9_WARNING_KEY));
        beV9Banner.setWrapText(true);
        beV9Banner.getStyleClass().add("card");
        beV9Banner.setPadding(new Insets(8, 12, 8, 12));
        beV9Banner.setMaxWidth(Double.MAX_VALUE);
        beV9Banner.setManaged(false);
        beV9Banner.setVisible(false);

        legacyHint = new Label();
        legacyHint.setWrapText(true);
        legacyHint.setManaged(false);
        legacyHint.setVisible(false);

        sourceHint.setWrapText(true);
        sourceHint.getStyleClass().add("subtitle-label");

        list = new JFXListView<>();
        list.getStyleClass().add("no-padding");
        list.setCellFactory(lv -> new VersionCell());
        VBox.setVgrow(list, Priority.ALWAYS);
        list.setPrefHeight(420);

        next = FXUtils.newRaisedButton(i18n("wizard.next"));
        next.setDefaultButton(true);
        next.setDisable(true);
        next.setOnAction(e -> commit());
        list.getSelectionModel().selectedItemProperty()
                .addListener((obs, o, n) -> {
                    next.setDisable(n == null);
                    updateLegacyHint(n);
                });
        // Double-click to commit, mirroring HMCL.
        list.setOnMouseClicked(e -> {
            if (e.getClickCount() == 2 && list.getSelectionModel().getSelectedItem() != null) {
                commit();
            }
        });

        getChildren().addAll(title, status, sourceHint, beV9Banner, list, legacyHint, next);
    }

    /// Updates the source line to describe the tier in effect.
    private void updateSourceHint() {
        MindustryDownloadSource source = MindustryDownloadSource.current();
        sourceHint.setText(i18n("xenon.install.versions.source",
                i18n("settings.launcher.mindustry_download.source."
                        + source.name().toLowerCase(Locale.ROOT))));
    }

    /// Shows or hides the persistent `v9` mainline warning banner when browsing BE.
    private void updateBeV9Banner(@Nullable VersionVariant target) {
        boolean isBe = MindustryVersionDisplay.isV9BleedingEdge(target, null);
        beV9Banner.setManaged(isBe);
        beV9Banner.setVisible(isBe);
    }

    /// Shows a compatibility warning when a pre-v7 vanilla build is selected.
    ///
    /// @param item the selected remote row, or `null` after a refresh
    private void updateLegacyHint(@Nullable MindustryRemoteVersion item) {
        boolean legacy = item != null
                && MindustryEra.of(item.getVariant(), item.getBuild()).isLegacy();
        legacyHint.setManaged(legacy);
        legacyHint.setVisible(legacy);
        if (legacy) {
            legacyHint.setText(i18n(MindustryVersionDisplay.LEGACY_WARNING_KEY, item.getBuild()));
        }
    }

    private void commit() {
        @Nullable MindustryRemoteVersion sel = list.getSelectionModel().getSelectedItem();
        if (sel == null) return;
        controller.getSettings().put(WizardKeys.REMOTE_VERSION, sel);
        controller.onNext();
    }

    @Override
    public void onNavigate(SettingsMap settings) {
        @Nullable VersionVariant chosen = settings.get(WizardKeys.VARIANT);
        if (chosen == null) {
            controller.onPrev(true);
            return;
        }
        updateBeV9Banner(chosen);
        if (variant == chosen && !list.getItems().isEmpty()) return;
        variant = chosen;
        refresh();
    }

    @Override
    public void refresh() {
        @Nullable VersionVariant target = variant;
        if (target == null) {
            return;
        }
        next.setDisable(true);
        refreshInstalledKeys();
        updateBeV9Banner(target);
        updateLegacyHint(null);
        updateSourceHint();

        // Cache-first: prime the picker with whatever we last fetched so
        // the UI never shows a blank list, then kick off the async
        // network refresh that overwrites both the list and the cache.
        // Cached rows were produced under whatever tier was in effect then,
        // so drop the ones this tier may not fetch instead of showing an entry
        // whose download is guaranteed to be refused.
        MindustryDownloadSource source = MindustryDownloadSource.current();
        List<MindustryRemoteVersion> cached = VersionCache
                .load(target, versionCacheRoot(source)).stream()
                .filter(version -> version.isServableUnder(source))
                .toList();
        if (!cached.isEmpty()) {
            list.getItems().setAll(cached);
            status.setText(i18n("xenon.install.versions.count", cached.size())
                    + "  ·  " + i18n("xenon.install.versions.refreshing"));
        } else {
            list.getItems().clear();
            status.setText(i18n("xenon.install.versions.loading"));
        }

        Schedulers.io().execute(() -> {
            try {
                MindustryVersionList vl = VersionListFactory.listFor(target, client, source);
                List<MindustryRemoteVersion> versions = vl.refresh().stream()
                        .filter(version -> version.isServableUnder(source)).toList();
                if (source != MindustryDownloadSource.current()) return;
                // Persist before publishing to UI so a subsequent UI
                // navigation always reads a self-consistent cache.
                VersionCache.save(target, versionCacheRoot(source), versions);
                Platform.runLater(() -> {
                    if (variant != target) return; // user navigated away
                    list.getItems().setAll(versions);
                    status.setText(versions.isEmpty()
                            ? i18n("xenon.install.versions.empty")
                            : i18n("xenon.install.versions.count", versions.size()));
                });
            } catch (Throwable ex) {
                LOG.warning("Failed to fetch versions for " + target, ex);
                Platform.runLater(() -> {
                    if (variant != target) return;
                    // A rate-limited refresh is a GitHub quota problem, not a
                    // broken mirror; guide the user to a token once per session.
                    GitHubRateLimitPrompt.showIfRateLimited(ex);
                    // Cache-served fallback: keep whatever we already showed,
                    // surface the error subordinately so the user knows the
                    // list is stale rather than authoritative.
                    if (!list.getItems().isEmpty()) {
                        status.setText(i18n("xenon.install.versions.count", list.getItems().size())
                                + "  ·  " + i18n("xenon.install.versions.failed")
                                + " " + ex.getMessage());
                    } else {
                        // First offline start: fall back to the snapshot
                        // bundled with the launcher instead of an empty list.
                        List<MindustryRemoteVersion> bundled = VersionCache.loadBundled(target).stream()
                                .filter(version -> version.isServableUnder(source))
                                .toList();
                        if (!bundled.isEmpty()) {
                            list.getItems().setAll(bundled);
                            status.setText(i18n("xenon.install.versions.offline_snapshot", bundled.size()));
                        } else {
                            status.setText(i18n("xenon.install.versions.failed") + " " + ex.getMessage());
                        }
                    }
                });
            }
        });
    }

    @Override
    public String getTitle() {
        return i18n("xenon.install.versions.title");
    }

    /// HMCL-style rich row: title (filename or tag) + subtitle + tags + arrow.
    /// Avoid loading release metadata fetched through mirrors in official-only mode.
    private static java.nio.file.Path versionCacheRoot(MindustryDownloadSource source) {
        return MindustryImportFlow.cachesDirectory().resolve(source.name());
    }

    private final class VersionCell extends ListCell<MindustryRemoteVersion> {
        private final TwoLineListItem twoLine = new TwoLineListItem();
        private final StackPane pane = new StackPane();
        private final JFXButton notesButton;
        private final JFXButton externalLinkButton;
        private final JFXButton extraAssetsButton;

        VersionCell() {
            HBox hbox = new HBox(12);
            HBox.setHgrow(twoLine, Priority.ALWAYS);
            hbox.setAlignment(Pos.CENTER_LEFT);

            HBox actions = new HBox(8);
            actions.setAlignment(Pos.CENTER_RIGHT);

            // Release-notes button: only shown for rows whose feed carried a body.
            notesButton = newToggleButton4(SVG.FEEDBACK);
            notesButton.setOnAction(e -> {
                @Nullable MindustryRemoteVersion item = getItem();
                if (item == null || item.getReleaseNotes().isBlank()) {
                    return;
                }
                Controllers.dialog(new MarkdownDialog(
                        item.getTagName().isBlank() ? item.getDisplayVersion() : item.getTagName(),
                        item.getReleaseNotes()));
            });
            notesButton.setManaged(false);
            notesButton.setVisible(false);

            JFXButton actionBtn = newToggleButton4(SVG.ARROW_FORWARD);
            actionBtn.setOnAction(e -> {
                @Nullable MindustryRemoteVersion item = getItem();
                if (item != null) {
                    list.getSelectionModel().select(item);
                    commit();
                }
            });
            externalLinkButton = newToggleButton4(SVG.OPEN_IN_NEW);
            FXUtils.installFastTooltip(externalLinkButton, i18n("xenon.install.versions.open_release"));
            externalLinkButton.setOnAction(e -> {
                @Nullable MindustryRemoteVersion item = getItem();
                if (item == null) return;
                @Nullable String url = releasePageUrl(item);
                if (url != null) {
                    FXUtils.openLink(url);
                }
            });

            extraAssetsButton = newToggleButton4(SVG.DOWNLOAD);
            FXUtils.installFastTooltip(extraAssetsButton, i18n("xenon.install.versions.extra_assets"));
            extraAssetsButton.setOnAction(e -> {
                @Nullable MindustryRemoteVersion item = getItem();
                if (item != null) {
                    openExtraAssetsDialog(item);
                }
            });

            actions.getChildren().addAll(notesButton, externalLinkButton, extraAssetsButton, actionBtn);

            hbox.getChildren().setAll(twoLine, actions);
            pane.getStyleClass().add("md-list-cell");
            StackPane.setMargin(hbox, new Insets(10, 16, 10, 16));
            pane.getChildren().setAll(new RipplerContainer(hbox));
        }

        @Override
        protected void updateItem(@Nullable MindustryRemoteVersion item, boolean empty) {
            super.updateItem(item, empty);
            if (empty || item == null) {
                setGraphic(null);
                return;
            }
            setGraphic(pane);

            // MindustryX tags carry a short user-facing version (X##/B##);
            // other variants keep the asset file as the actionable label.
            String fileName = item.getFileName();
            twoLine.setTitle(item.getVariant() == VersionVariant.MINDUSTRY_X
                    || fileName.isBlank()
                    || "MDTbbs desktop archive".equals(fileName)
                    ? item.getDisplayVersion()
                    : fileName);

            // Subtitle = "tag · size · published".
            StringBuilder sub = new StringBuilder();
            if (!item.getTagName().isEmpty()) sub.append(item.getTagName());
            if (item.getSize() > 0) {
                if (sub.length() > 0) sub.append("  ·  ");
                sub.append(formatSize(item.getSize()));
            }
            if (item.getPublishedAt() != null) {
                if (sub.length() > 0) sub.append("  ·  ");
                sub.append(DATE.format(item.getPublishedAt()));
            }
            twoLine.setSubtitle(sub.length() == 0 ? null : sub.toString());

            twoLine.getTags().clear();
            if (isInstalledLocally(item)) {
                twoLine.addTag(i18n("xenon.install.versions.installed_badge"));
            }
            @Nullable String releaseUrl = releasePageUrl(item);
            externalLinkButton.setManaged(releaseUrl != null);
            externalLinkButton.setVisible(releaseUrl != null);
            boolean hasRepo = upstreamRepoFor(item.getVariant()) != null && !item.getTagName().isBlank();
            extraAssetsButton.setManaged(hasRepo);
            extraAssetsButton.setVisible(hasRepo);
            boolean hasNotes = !item.getReleaseNotes().isBlank();
            notesButton.setManaged(hasNotes);
            notesButton.setVisible(hasNotes);
            String buildLabel = MindustryVersionDisplay.buildLabel(item.getVariant(),
                    item.getBuild(), item.getBuildType(), item.getTagName(), item.getFileName());
            if (!buildLabel.isEmpty()) {
                twoLine.addTag(buildLabel);
            }
            // Era + runtime chips make the version range scannable: vanilla rows
            // carry their release era + Java level, and BE rows explicitly carry
            // the v9 preview tag + Java 17.
            MindustryEra era = MindustryEra.of(item.getVariant(), item.getBuild());
            if (era != MindustryEra.UNKNOWN) {
                twoLine.addTag(i18n(era.i18nKey()));
                if (item.getVariant() == VersionVariant.VANILLA) {
                    twoLine.addTag(i18n(MindustryEra.requiresJava8(item.getBuild())
                            ? "xenon.mindustry.era.java8"
                            : "xenon.mindustry.era.java17"));
                } else if (era.isV9Preview()) {
                    twoLine.addTag(i18n("xenon.mindustry.era.java17"));
                }
            }
            if (!item.getBuildType().isEmpty()) {
                twoLine.addTag(localizeChannel(item.getBuildType()));
            }
        }
    }

    /// Localised label for the channel token stored in
    /// [MindustryRemoteVersion#getBuildType()]. MindustryX writes `X` / `B`
    /// (release / preview); the other variants use `stable` / `be`. Unknown
    /// tokens fall through verbatim.
    private static String localizeChannel(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return "";
        switch (raw) {
            case "X": return i18n("xenon.mindustry.channel.release");
            case "B": return i18n("xenon.mindustry.channel.preview");
            case "stable": return i18n("xenon.mindustry.channel.stable");
            case "be": return i18n("xenon.mindustry.channel.be");
            default: return raw;
        }
    }

    private static String formatSize(long bytes) {
        if (bytes >= 1024L * 1024 * 1024) {
            return DataSizeUnit.GIGABYTES.formatBytes(bytes);
        }
        if (bytes >= 1024L * 1024) {
            return DataSizeUnit.MEGABYTES.formatBytes(bytes);
        }
        if (bytes >= 1024L) {
            return DataSizeUnit.KILOBYTES.formatBytes(bytes);
        }
        return bytes + " B";
    }

    private void refreshInstalledKeys() {
        java.util.Set<String> keys = new java.util.HashSet<>();
        XenonGameRepository repo = MindustryImportFlow.currentRepository();
        for (MindustryVersion v : repo.all()) {
            keys.add(installedKey(v.getVariant(), v.getBuild(), v.getReleaseTag()));
            if (v.getBuild() > 0) {
                keys.add(v.getVariant().name() + ":build:" + v.getBuild());
            }
        }
        installedKeys = java.util.Set.copyOf(keys);
    }

    private boolean isInstalledLocally(MindustryRemoteVersion item) {
        if (installedKeys.contains(installedKey(item.getVariant(), item.getBuild(), item.getTagName()))) {
            return true;
        }
        return item.getBuild() > 0
                && installedKeys.contains(item.getVariant().name() + ":build:" + item.getBuild());
    }

    private static String installedKey(VersionVariant variant, int build, @Nullable String tag) {
        String normalizedTag = tag == null ? "" : tag.trim().toLowerCase(Locale.ROOT);
        return variant.name() + ":" + build + ":" + normalizedTag;
    }

    private static @Nullable String upstreamRepoFor(VersionVariant variant) {
        return switch (variant) {
            case VANILLA -> "Anuken/Mindustry";
            case BE -> "Anuken/MindustryBuilds";
            case MINDUSTRY_X -> "TinyLake/MindustryX";
            case CN_ARC -> "BlueWolf3434/Mindustry-CN-ARC";
            case FOO -> "mindustry-antigrief/mindustry-client";
            case CUSTOM -> null;
        };
    }

    private static @Nullable String releasePageUrl(MindustryRemoteVersion item) {
        @Nullable String repo = upstreamRepoFor(item.getVariant());
        if (repo == null) return null;
        if (!item.getTagName().isBlank()) {
            return "https://github.com/" + repo + "/releases/tag/" + item.getTagName();
        }
        return "https://github.com/" + repo + "/releases";
    }

    private void openExtraAssetsDialog(MindustryRemoteVersion item) {
        @Nullable String repo = upstreamRepoFor(item.getVariant());
        if (repo == null) return;
        Controllers.showToast(i18n("xenon.install.versions.extra_assets.loading"));
        Schedulers.io().execute(() -> {
            try {
                List<GitHubRelease> releases = client.listReleases(repo, 30);
                @Nullable GitHubRelease match = null;
                for (GitHubRelease rel : releases) {
                    if (item.getTagName().equalsIgnoreCase(rel.getTagName())) {
                        match = rel;
                        break;
                    }
                }
                List<GitHubAsset> extras = match == null ? List.of() : match.getAssets().stream()
                        .filter(a -> VersionCompatibilityFilter.isExtraReleaseAttachment(a.getName()))
                        .toList();
                Platform.runLater(() -> showExtraAssetsPicker(item, extras));
            } catch (Exception ex) {
                LOG.warning("Failed to load extra release assets for " + item.getTagName(), ex);
                Platform.runLater(() -> Controllers.showToast(
                        i18n("xenon.install.versions.extra_assets.failed") + " " + ex.getMessage()));
            }
        });
    }

    private void showExtraAssetsPicker(MindustryRemoteVersion item, List<GitHubAsset> extras) {
        if (extras.isEmpty()) {
            Controllers.showToast(i18n("xenon.install.versions.extra_assets.empty"));
            return;
        }
        javafx.stage.DirectoryChooser chooser = new javafx.stage.DirectoryChooser();
        chooser.setTitle(i18n("xenon.install.versions.extra_assets.pick_dir"));
        @Nullable java.io.File dir = chooser.showDialog(Controllers.getStage());
        if (dir == null) return;
        java.nio.file.Path targetDir = dir.toPath();
        Controllers.showToast(i18n("xenon.install.versions.extra_assets.downloading", extras.size()));
        Schedulers.io().execute(() -> {
            int ok = 0;
            for (GitHubAsset asset : extras) {
                try {
                    client.downloadAsset(asset, targetDir.resolve(asset.getName()), null);
                    ok++;
                } catch (Exception ex) {
                    LOG.warning("Failed to download extra asset " + asset.getName(), ex);
                }
            }
            int downloaded = ok;
            Platform.runLater(() -> Controllers.showToast(
                    i18n("xenon.install.versions.extra_assets.done", downloaded, extras.size())));
        });
    }
}
