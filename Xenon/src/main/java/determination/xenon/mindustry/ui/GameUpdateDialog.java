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
import determination.xenon.mindustry.MindustryImportFlow;
import determination.xenon.mindustry.MindustryJavaPicker;
import determination.xenon.mindustry.InstanceUpdateLockRegistry;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.VersionVariant;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.download.DownloadControl;
import determination.xenon.mindustry.download.GameJar;
import determination.xenon.mindustry.download.GameUpdateService;
import determination.xenon.mindustry.download.GitHubReleaseClient;
import determination.xenon.mindustry.download.MindustryDownloadPolicy;
import determination.xenon.mindustry.download.MindustryDownloadSource;
import determination.xenon.mindustry.download.MindustryRemoteVersion;
import determination.xenon.mindustry.install.VersionListFactory;
import determination.xenon.mindustry.mod.MindustryModManager;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.task.Schedulers;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.construct.DialogCloseEvent;
import determination.xenon.util.platform.OperatingSystem;
import javafx.application.Platform;
import javafx.scene.control.CheckBox;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.ProgressBar;
import javafx.scene.control.TextArea;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.util.StringConverter;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.function.Function;

import static determination.xenon.util.i18n.I18n.i18n;

/// Select a release, inspect its actual JAR, then confirm the game and data transition.
@NotNullByDefault
final class GameUpdateDialog {
    private final MindustryDownloadSource source = MindustryDownloadSource.current();
    private final JFXDialogLayout pane = new JFXDialogLayout();
    private final ComboBox<VersionVariant> branch = new ComboBox<>();
    private final ComboBox<MindustryRemoteVersion> releases = new ComboBox<>();
    private final TextArea notes = new TextArea();
    private final CheckBox fresh = new CheckBox(text("new"));
    private final TextField name = new TextField();
    private final Label status = new Label();
    private final ProgressBar progress = new ProgressBar();
    private final JFXButton check = new JFXButton(text("check"));
    private final JFXButton rollback = new JFXButton(text("rollback"));
    private final JFXButton close = new JFXButton(i18n("button.close"));
    private final XenonGameRepository repo;
    private final MindustryVersion version;
    private final Path root;
    private final Path cache = MindustryImportFlow.cachesDirectory();
    private final DownloadControl control = new DownloadControl();
    private int generation;
    private @Nullable InstanceUpdateLockRegistry.LockHandle instanceLock;

    static void show(XenonGameRepository repo, MindustryVersion version) {
        var dialog = new GameUpdateDialog(repo, version);
        Controllers.dialog(dialog.pane);
        dialog.branch.setValue(dialog.branch.getItems().contains(version.getVariant())
                ? version.getVariant() : VersionVariant.VANILLA);
    }

    private static String text(String key, Object... values) {
        return i18n("xenon.game_update." + key, values);
    }

    private static <T> StringConverter<T> label(Function<T, String> display) {
        return new StringConverter<>() {
            @Override public String toString(T value) { return value == null ? "" : display.apply(value); }

            @Override public T fromString(String value) { throw new UnsupportedOperationException(); }
        };
    }

    private GameUpdateDialog(XenonGameRepository repo, MindustryVersion version) {
        this.repo = repo;
        this.version = version;
        this.root = repo.getVersionRoot(version);
        pane.setPrefWidth(630);
        pane.setHeading(new Label(text("title")));
        var current = new Label(text("current", version.getVariant().getDisplayName(),
                version.getReleaseTag(), version.getBuild()));
        branch.setConverter(label(VersionVariant::getDisplayName));
        for (var variant : VersionVariant.values())
            if (variant != VersionVariant.CUSTOM && source.allowsVariant(variant)) branch.getItems().add(variant);
        branch.valueProperty().addListener((obs, old, variant) -> refresh(variant));
        releases.setPromptText(text("versions"));
        releases.setConverter(label(v -> v.getDisplayVersion() + " · " + v.getBuildType()));
        releases.valueProperty().addListener((obs, old, item) -> {
            check.setDisable(item == null);
            if (item == null) return;
            notes.setText(item.getReleaseNotes().isBlank() ? text("no_notes") : item.getReleaseNotes());
            name.setText((version.getId() + "-" + item.getDisplayVersion()).replaceAll("[^A-Za-z0-9._-]", "-"));
            fresh.setSelected(GameUpdateService.preferNew(version, item));
        });
        notes.setWrapText(true);
        notes.setEditable(false);
        notes.setPrefRowCount(6);
        name.disableProperty().bind(fresh.selectedProperty().not());
        status.setWrapText(true);
        progress.setMaxWidth(Double.MAX_VALUE);
        progress.setVisible(false);
        pane.setBody(new VBox(10, current, new HBox(8, branch, releases), notes,
                new HBox(8, fresh, name), status, progress));
        check.setDisable(true);
        check.setOnAction(e -> begin(releases.getValue()));
        rollback.setDisable(version.getPreviousGame() == null);
        rollback.setOnAction(e -> begin(null));
        close.setOnAction(e -> pane.fireEvent(new DialogCloseEvent()));
        pane.addEventHandler(DialogCloseEvent.CLOSE, e -> {
            control.cancel();
            releaseInstanceLock();
        });
        pane.setActions(rollback, check, close);
    }

    /// Suppress results from a superseded branch request.
    private void refresh(VersionVariant variant) {
        int ticket = ++generation;
        releases.getItems().clear();
        check.setDisable(true);
        notes.clear();
        status.setText(i18n("xenon.install.versions.loading"));
        Schedulers.io().execute(() -> {
            try {
                var client = new GitHubReleaseClient(cache);
                var versions = VersionListFactory.listFor(variant, client, source).refresh().stream()
                        .filter(v -> v.getVariant() == variant && v.isServableUnder(source))
                        .filter(v -> v.getArtifactFor(OperatingSystem.CURRENT_OS) != null).toList();
                Platform.runLater(() -> {
                    if (ticket != generation) return;
                    releases.getItems().setAll(versions);
                    releases.getSelectionModel().selectFirst();
                    status.setText(versions.isEmpty() ? i18n("xenon.install.versions.empty")
                            : i18n("xenon.install.versions.count", versions.size()));
                });
            } catch (Exception error) {
                Platform.runLater(() -> {
                    if (ticket == generation) status.setText(error.getMessage());
                });
            }
        });
    }

    private void begin(@Nullable MindustryRemoteVersion release) {
        String id = release != null && fresh.isSelected() ? name.getText().trim() : null;
        if (id != null && !XenonGameRepository.isValidId(id)) {
            status.setText(text("invalid"));
            return;
        }
        if (id == null) {
            String lockId = version.getId() == null ? root.getFileName().toString() : version.getId();
            String reason = release == null ? "game-rollback" : "game-update";
            releaseInstanceLock();
            instanceLock = InstanceUpdateLockRegistry.tryLock(lockId, reason);
            if (instanceLock == null) {
                status.setText(text("locked"));
                return;
            }
        }
        ++generation;
        for (var node : java.util.List.of(branch, releases, fresh, check, rollback)) node.setDisable(true);
        name.setEditable(false);
        close.setText(text("cancel"));
        progress.setVisible(true);
        status.setText(i18n("message.doing"));
        Schedulers.io().execute(() -> prepare(release, id));
    }

    /// A null release denotes rollback. A null id denotes an in-place switch.
    private void prepare(@Nullable MindustryRemoteVersion release, @Nullable String id) {
        Path scratch = null;
        try {
            if (source != MindustryDownloadSource.current() && release != null) throw new IOException(text("changed"));
            if (id != null && Files.exists(repo.getVersionRoot(id))) throw new IOException(text("invalid"));
            String snapshot = GameUpdateService.snapshot(root);
            MindustryVersion proposed = new MindustryVersion();
            String warning = "";
            Path candidate;
            if (release == null) {
                candidate = GameUpdateService.previous(root, version);
                var previous = java.util.Objects.requireNonNull(version.getPreviousGame());
                proposed.setBuild(previous.build());
                proposed.setJavaReq(previous.javaReq());
                proposed.setVariant(previous.variant());
            } else {
                var artifact = java.util.Objects.requireNonNull(release.getArtifactFor(OperatingSystem.CURRENT_OS));
                Files.createDirectories(cache);
                candidate = scratch = Files.createTempFile(cache, "game-review-", ".tmp");
                long[] last = {0};
                MindustryDownloadPolicy.download(artifact.getDownloadUrl(), candidate, artifact.getSize(),
                        cache, artifact.isArchive(), artifact.getFallbackUrl(), artifact.getHash(), control, (read, total) -> {
                            long now = System.nanoTime();
                            if (now - last[0] < 150_000_000L && read != total) return;
                            last[0] = now;
                            Platform.runLater(() -> progress.setProgress(total > 0 ? read / (double) total : -1));
                        });
                GameJar.inspect(candidate).applyTo(proposed, release);
                if (artifact.getHash() == null) warning = "\n" + text("legacy");
            }
            if (id == null) {
                proposed.setJavaHome(version.getJavaHome());
                proposed.setWorkingDirectory(version.getWorkingDirectory());
                Path data = MindustryLaunchSaveService.resolveLaunchDataDir(root, version);
                var concerns = new ArrayList<String>();
                for (var mod : new MindustryModManager(data.resolve("mods"), data).scanAll()) {
                    if (mod.isEnabled() && (mod.isUnparsable() || mod.isJava()
                            || mod.getMinGameVersion() > proposed.getBuild())) concerns.add(mod.getFile().getFileName().toString());
                }
                if (!concerns.isEmpty()) warning += "\n" + text("mods", String.join(", ", concerns.stream().limit(10).toList()));
            }
            Path java = MindustryJavaPicker.resolveJavaExecutable(proposed, id == null ? root : repo.getVersionRoot(id));
            String checklist = "";
            if (id == null) {
                boolean branchChanged = version.getVariant() != proposed.getVariant();
                String saveImpact = branchChanged
                        ? text("checklist.save_branch_change", version.getVariant().getDisplayName(), proposed.getVariant().getDisplayName())
                        : text("checklist.save_same_branch");
                checklist = "\n" + text("checklist.header")
                        + "\n• " + saveImpact
                        + "\n• " + text("checklist.backup_auto")
                        + "\n• " + text("checklist.lock_active");
            }
            var review = text("review", proposed.getVariant().getDisplayName(), proposed.getBuild(),
                    proposed.getJavaReq(), java) + checklist + warning + "\n\n"
                    + (id == null ? text("replace_confirm") : text("new_confirm", id));
            String hash = GameUpdateService.digest(candidate);
            Platform.runLater(() -> {
                if (control.isCancelled()) {
                    if (release != null) cleanup(candidate);
                    return;
                }
                Controllers.confirm(review, text("title"), () -> {
                    close.setDisable(true);
                    status.setText(text("protect"));
                    Schedulers.io().execute(() -> {
                        try {
                            if (control.isCancelled()) return;
                            if (release == null) GameUpdateService.rollback(repo, version, snapshot, instanceLock);
                            else if (id == null) GameUpdateService.update(repo, version, snapshot, release, candidate, hash, instanceLock);
                            else GameUpdateService.installNew(repo, id, release, candidate, hash);
                            Platform.runLater(() -> {
                                pane.fireEvent(new DialogCloseEvent());
                                Controllers.showToast(text("ready", id == null ? version.getName() : id));
                            });
                        } catch (Exception error) {
                            failed(error);
                        } finally {
                            if (release != null) cleanup(candidate);
                        }
                    });
                }, () -> {
                    if (release != null) cleanup(candidate);
                    pane.fireEvent(new DialogCloseEvent());
                });
            });
        } catch (Exception error) {
            if (scratch != null) cleanup(scratch);
            failed(error);
        }
    }

    private void failed(Exception error) {
        Platform.runLater(() -> {
            if (control.isCancelled()) return;
            pane.fireEvent(new DialogCloseEvent());
            Controllers.dialog(error.toString(), text("title"));
        });
    }

    private static void cleanup(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            file.toFile().deleteOnExit();
        }
    }

    private void releaseInstanceLock() {
        @Nullable InstanceUpdateLockRegistry.LockHandle lock = instanceLock;
        instanceLock = null;
        if (lock != null) {
            lock.close();
        }
    }
}
