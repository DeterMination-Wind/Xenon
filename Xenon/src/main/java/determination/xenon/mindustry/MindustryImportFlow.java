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
package determination.xenon.mindustry;

import determination.xenon.Metadata;
import determination.xenon.mindustry.MindustryInstallationDiscovery.DiscoveredInstallation;
import determination.xenon.mindustry.download.DownloadScratchCleaner;
import determination.xenon.mindustry.modpack.XenonModpackInstaller;
import determination.xenon.mindustry.ui.MindustryJavaMissingPrompt;
import determination.xenon.mindustry.ui.MindustryRoutes;
import determination.xenon.setting.Profile;
import determination.xenon.setting.Profiles;
import determination.xenon.setting.Settings;
import determination.xenon.task.Schedulers;
import determination.xenon.task.Task;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.FXUtils;
import determination.xenon.ui.construct.MessageDialogPane;
import determination.xenon.util.TaskCancellationAction;
import determination.xenon.util.io.FileUtils;
import javafx.stage.FileChooser;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/**
 * UI-side helper: choose a Mindustry jar, prompt for an id, register it
 * in {@link XenonGameRepository} and launch immediately.
 *
 * <p>This stays out of the HMCL launching pipeline on purpose. Mindustry
 * has no MC-style libraries / asset index / auth, so wiring it through
 * {@code LauncherHelper} would buy nothing and risk side effects from
 * the MC code path. Instead we hand straight off to
 * {@link MindustryLaunchService} + {@link XenonLauncher}.</p>
 */
public final class MindustryImportFlow {

    private MindustryImportFlow() {
    }

    /** Cached repositories keyed by their normalized versions root. */
    private static final Map<Path, XenonGameRepository> REPOSITORIES = new LinkedHashMap<>();

    /** Returns the repository rooted at Xenon's global versions directory. */
    public static synchronized XenonGameRepository repository() {
        return repositoryAt(Metadata.getVersionsDirectory());
    }

    /** Returns the repository belonging to {@code profile}'s game directory. */
    public static synchronized XenonGameRepository repository(@Nullable Profile profile) {
        return repositoryAt(versionsRoot(profile));
    }

    /** Returns the repository that owns an already loaded Mindustry instance. */
    public static synchronized XenonGameRepository repositoryForVersion(MindustryVersion version) {
        Path ownerRoot = version == null ? null : version.getRepositoryRoot();
        if (ownerRoot != null) {
            return repositoryAt(ownerRoot);
        }
        // Detached instances (for example the one the installer just built)
        // belong to the selected Profile. Falling back to the shared Home
        // repository here used to pull profile instances back into %APPDATA%.
        return repository(Profiles.getSelectedProfile());
    }

    /** Returns the repository for the currently selected Profile, or global Home storage during bootstrap. */
    public static XenonGameRepository currentRepository() {
        return repository(Profiles.getSelectedProfile());
    }

    /** Returns the on-disk versions root selected by a Profile. */
    public static Path versionsRoot(@Nullable Profile profile) {
        if (profile == null || isGlobalProfile(profile)) {
            return Metadata.getVersionsDirectory();
        }
        return profile.getGameDir().toAbsolutePath().normalize().resolve("versions");
    }

    /** True when a Profile points at Xenon's global Home directory. */
    public static boolean isGlobalProfile(@Nullable Profile profile) {
        return profile != null && samePath(profile.getGameDir(), Metadata.XENON_GLOBAL_DIRECTORY);
    }

    private static XenonGameRepository repositoryAt(Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        XenonGameRepository repo = REPOSITORIES.get(normalizedRoot);
        if (repo == null) {
            repo = new XenonGameRepository(normalizedRoot);
            try {
                Files.createDirectories(normalizedRoot);
            } catch (Exception ignored) {
                // The repository will report the failure again when it scans or saves.
            }
            repo.refresh();
            REPOSITORIES.put(normalizedRoot, repo);
            startScratchCleanup(normalizedRoot);
        }
        return repo;
    }

    /// Reclaims download leftovers in the background, once per versions root.
    ///
    /// <p>A killed launcher never gets to delete its `.part` sidecars or the
    /// `_xenon_mindustry_archive` staging directory. Running the pass when a
    /// root is first opened keeps that garbage from accumulating without
    /// delaying repository creation: the scan happens on its own daemon
    /// thread and only touches files older than
    /// {@link DownloadScratchCleaner#DEFAULT_MIN_AGE}.</p>
    ///
    /// @param versionsRoot versions root that was just registered
    private static void startScratchCleanup(Path versionsRoot) {
        Thread thread = new Thread(() -> {
            try {
                DownloadScratchCleaner.Report report = DownloadScratchCleaner.clean(versionsRoot);
                if (report.changed()) {
                    LOG.info("Reclaimed download leftovers under " + versionsRoot
                            + ": " + report.deletedFiles() + " file(s), "
                            + report.freedBytes() + " byte(s), "
                            + report.removedDirs() + " staging folder(s)");
                }
            } catch (RuntimeException ex) {
                LOG.warning("Download-leftover cleanup failed for " + versionsRoot, ex);
            }
        }, "xenon-download-scratch-cleaner");
        thread.setDaemon(true);
        thread.start();
    }

    /** Resolve the cache root used by Mindustry release/mod downloads. */
    public static Path cachesDirectory() {
        try {
            String commonDirectory = Settings.instance().getCommonDirectory();
            if (commonDirectory != null && !commonDirectory.isBlank()) {
                return Path.of(commonDirectory, "cache");
            }
        } catch (Throwable ignored) {
            // Metadata is always available, while Settings can be early during bootstrap.
        }
        return Metadata.getCachesDirectory();
    }

    /**
     * If a profile's game directory points at an external Mindustry install
     * such as Steam, register it as one normal Xenon Mindustry instance.
     */
    public static Optional<MindustryVersion> syncProfileGameDirectory(Profile profile) {
        if (profile == null) {
            return Optional.empty();
        }
        return syncExternalInstallation(profile, profile.getGameDir());
    }

    /**
     * Mindustry instances that should be visible for {@code profile}'s current
     * game directory.
     *
     * <p>Normal Profiles read their own {@code <gameDir>/versions} root. The
     * Home Profile reads Xenon's global root, and an existing global external
     * registration is included for compatibility without moving its files.</p>
     */
    public static List<MindustryVersion> visibleVersions(Profile profile) {
        if (profile == null) {
            return List.of();
        }
        XenonGameRepository repo = repository(profile);
        // The download pages call this on every tab switch; throttle the
        // directory scan while still picking up freshly installed instances
        // within a second.
        repo.refreshThrottled(Duration.ofSeconds(1));
        if (isGlobalProfile(profile)) {
            return new ArrayList<>(repo.all());
        }

        List<MindustryVersion> visible = new ArrayList<>();
        for (MindustryVersion version : repo.all()) {
            visible.add(version);
        }

        // Existing Steam/external registrations may still live in the global
        // repository. Keep exposing those records without moving their files.
        syncProfileGameDirectory(profile).ifPresent(external -> {
            String id = external.getId();
            if (id != null && visible.stream().noneMatch(version -> id.equals(version.getId()))) {
                visible.add(external);
            }
        });
        return visible;
    }

    /** Finds an instance visible from a Profile without resolving another Profile's duplicate id. */
    public static Optional<MindustryVersion> findVersion(@Nullable Profile profile, @Nullable String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        if (profile == null) {
            XenonGameRepository global = repository();
            global.refresh();
            return global.get(id);
        }
        return visibleVersions(profile).stream()
                .filter(version -> id.equals(version.getId()))
                .findFirst();
    }

    /** Resolves the actual {@code versions/<id>} directory for an instance. */
    public static Path versionRoot(MindustryVersion version) {
        XenonGameRepository repo = repositoryForVersion(version);
        return repo.getVersionRoot(version);
    }

    /** Selects an imported instance and refreshes the version list. */
    public static void selectVersion(Profile profile, MindustryVersion version) {
        if (profile == null || version == null || version.getId() == null) {
            return;
        }
        profile.setSelectedVersion(version.getId());
        Profiles.notifyVersionsChanged(profile);
    }

    /**
     * Register an external Mindustry installation without copying its game jar.
     * Repeated calls are idempotent for the same jar/data/working directory.
     */
    public static Optional<MindustryVersion> syncExternalInstallation(Path directory) {
        return syncExternalInstallation(null, directory);
    }

    /** Register an external installation using a Profile-scoped repository when possible. */
    public static Optional<MindustryVersion> syncExternalInstallation(
            @Nullable Profile profile, Path directory) {
        Optional<DiscoveredInstallation> discovered = MindustryInstallationDiscovery.discover(directory);
        if (discovered.isEmpty()) {
            return Optional.empty();
        }

        // The Profile owns its instances: register the external installation in
        // the Profile's own versions directory instead of reusing (or creating)
        // a shared Home registration below %APPDATA%.
        try {
            XenonGameRepository repo = repository(profile);
            repo.refresh();
            MindustryVersion existing = findExistingExternalInstall(repo, discovered.get());
            if (existing != null) {
                return Optional.of(existing);
            }

            MindustryVersion version = toVersion(repo, discovered.get());
            repo.save(version);
            LOG.info("Registered external Mindustry install " + discovered.get().getRoot()
                    + " as " + version.getId() + " in " + repo.getVersionsRoot());
            return Optional.of(version);
        } catch (Throwable ex) {
            LOG.warning("Failed to register external Mindustry install " + discovered.get().getRoot()
                    + " in the Profile repository", ex);
        }

        // The Profile's versions directory may be read-only, for example when
        // the Profile points at a Steam installation below Program Files. Keep
        // the instance usable by falling back to the shared Home repository.
        if (profile == null || isGlobalProfile(profile)) {
            return Optional.empty();
        }
        try {
            XenonGameRepository global = repository();
            global.refresh();
            MindustryVersion existing = findExistingExternalInstall(global, discovered.get());
            if (existing != null) {
                return Optional.of(existing);
            }
            MindustryVersion version = toVersion(global, discovered.get());
            global.save(version);
            LOG.info("Registered external Mindustry install " + discovered.get().getRoot()
                    + " in the shared home repository as " + version.getId());
            return Optional.of(version);
        } catch (Throwable ex) {
            LOG.warning("Failed to register external Mindustry install " + directory, ex);
            return Optional.empty();
        }
    }

    /** True iff the dropped file is a Xenon Mindustry modpack. */
    public static boolean isXenonModpackFile(Path file) {
        return file != null && "xenon".equalsIgnoreCase(FileUtils.getExtension(file));
    }

    /// Checks for an existing instance matching `file` by original file
    /// fingerprint first (then core content fingerprint) before running
    /// `proceed`. When a duplicate is found, prompts the user to either reuse
    /// the existing instance or explicitly import a separate copy.
    private static void checkDuplicateBeforeImport(@Nullable Profile profile,
                                                   XenonGameRepository repo,
                                                   Path file,
                                                   Runnable proceed) {
        Schedulers.io().execute(() -> {
            Optional<ImportFingerprint.DuplicateMatch> match = Optional.empty();
            try {
                repo.refresh();
                match = repo.findDuplicateImport(file);
            } catch (Exception ex) {
                LOG.warning("Duplicate fingerprint check skipped for " + file + ": " + ex.getMessage());
            }
            Optional<ImportFingerprint.DuplicateMatch> found = match;
            Schedulers.javafx().execute(() -> {
                if (found.isEmpty()) {
                    proceed.run();
                    return;
                }
                ImportFingerprint.DuplicateMatch dup = found.get();
                MindustryVersion existing = dup.existing();
                String key = dup.kind() == ImportFingerprint.MatchKind.ORIGINAL_FINGERPRINT
                        ? "xenon.mindustry.import.duplicate.original"
                        : "xenon.mindustry.import.duplicate.core";
                Controllers.confirm(
                        i18n(key, existing.getName(), existing.getId()),
                        i18n("xenon.mindustry.import.duplicate.title"),
                        MessageDialogPane.MessageType.WARNING,
                        proceed,
                        () -> {
                            if (profile != null) {
                                selectVersion(profile, existing);
                                Controllers.showToast(i18n("xenon.mindustry.import.duplicate.selected",
                                        existing.getName()));
                            }
                        });
            });
        });
    }

    /// Prompt for a target id, then install a `.xenon` modpack into the
    /// Mindustry repository after checking for duplicate fingerprints.
    public static void showInstallModpackDialog(Path file) {
        if (!isXenonModpackFile(file)) {
            return;
        }
        Profile profile = Profiles.getSelectedProfile();
        XenonGameRepository repo = repository(profile);
        checkDuplicateBeforeImport(profile, repo, file, () -> promptAndInstallModpack(profile, repo, file));
    }

    private static void promptAndInstallModpack(@Nullable Profile profile,
                                                XenonGameRepository repo,
                                                Path file) {
        String suggested = sanitizeId(file.getFileName().toString().replaceFirst("(?i)\\.xenon$", ""));
        Controllers.prompt(i18n("xenon.mindustry.import.id.prompt"), (id, handler) -> {
            String trimmed = id == null ? "" : id.trim();
            if (!XenonGameRepository.isValidId(trimmed)) {
                handler.reject(i18n("xenon.mindustry.import.id.invalid"));
                return;
            }

            repo.refresh();
            if (isOccupied(repo, trimmed)) {
                handler.reject(i18n("xenon.mindustry.import.id.duplicate"));
                return;
            }

            handler.resolve();
            Task<?> install = Task.supplyAsync(Schedulers.io(), () ->
                            XenonModpackInstaller.install(repo, file, trimmed))
                    .whenComplete(Schedulers.javafx(), (version, exception) -> {
                        if (exception == null && version != null) {
                            if (profile != null) {
                                selectVersion(profile, version);
                            }
                            Controllers.showToast(i18n("message.success"));
                        } else if (exception != null) {
                            LOG.warning("Failed to install Xenon modpack " + file, exception);
                            Controllers.dialog(
                                    i18n("modpack.task.install.error") + "\n\n" + exception.getMessage(),
                                    i18n("message.error"),
                                    MessageDialogPane.MessageType.ERROR);
                        }
                    }).setName(i18n("modpack.task.install"));
            Controllers.taskDialog(install, i18n("modpack.installing"), TaskCancellationAction.NORMAL);
        }, suggested);
    }

    /** Show a FileChooser for a local .xenon package. */
    public static void showInstallModpackFileChooser() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(i18n("modpack.choose"));
        chooser.getExtensionFilters().add(
                new FileChooser.ExtensionFilter(i18n("modpack"), "*.xenon"));
        Path file = FileUtils.toPath(FXUtils.showOpenDialog(chooser, Controllers.getStage()));
        if (file != null) {
            showInstallModpackDialog(file);
        }
    }

    /** Show a FileChooser, check for duplicate imports, then run the import + launch chain. */
    public static void showImportAndLaunchDialog() {
        FileChooser chooser = new FileChooser();
        chooser.setTitle(i18n("xenon.mindustry.import.choose"));
        chooser.getExtensionFilters().add(
                new FileChooser.ExtensionFilter("Mindustry jar", "*.jar"));
        Path file = FileUtils.toPath(FXUtils.showOpenDialog(chooser, Controllers.getStage()));
        if (file == null) return;

        Profile profile = Profiles.getSelectedProfile();
        XenonGameRepository repo = repository(profile);
        checkDuplicateBeforeImport(profile, repo, file, () -> promptAndImportJar(profile, repo, file));
    }

    private static void promptAndImportJar(@Nullable Profile profile,
                                           XenonGameRepository repo,
                                           Path file) {
        // Default id = filename without extension, sanitised.
        String suggested = sanitizeId(file.getFileName().toString().replaceFirst("(?i)\\.jar$", ""));

        Controllers.prompt(i18n("xenon.mindustry.import.id.prompt"), (id, handler) -> {
            String trimmed = id == null ? "" : id.trim();
            if (!XenonGameRepository.isValidId(trimmed)) {
                handler.reject(i18n("xenon.mindustry.import.id.invalid"));
                return;
            }
            repo.refresh();
            if (isOccupied(repo, trimmed)) {
                handler.reject(i18n("xenon.mindustry.import.id.duplicate"));
                return;
            }
            handler.resolve();
            doImportAndLaunch(profile, repo, file, trimmed);
        }, suggested);
    }

    private static void doImportAndLaunch(@Nullable Profile profile,
                                          XenonGameRepository repo,
                                          Path jar,
                                          String id) {
        Schedulers.io().execute(() -> {
            try {
                MindustryVersion version = MindustryLaunchService.importLocalJar(repo, jar, id, null);
                Schedulers.javafx().execute(() -> {
                    if (profile != null) {
                        selectVersion(profile, version);
                    }
                    MindustryRoutes.launch(version);
                });
            } catch (Throwable ex) {
                LOG.warning("Mindustry import/launch failed", ex);
                Schedulers.javafx().execute(() -> {
                    if (MindustryJavaMissingPrompt.showIfMissing(ex)) {
                        return;
                    }
                    Controllers.dialog(
                            i18n("xenon.mindustry.launch.failed") + "\n\n" + ex.getMessage(),
                            i18n("message.error"),
                            MessageDialogPane.MessageType.ERROR);
                });
            }
        });
    }

    private static MindustryVersion toVersion(XenonGameRepository repo, DiscoveredInstallation installation) {
        String id = uniqueId(repo, installation.getSuggestedId());
        MindustryVersion version = new MindustryVersion();
        version.setId(id);
        version.setName(installation.getDisplayName());
        version.setVariant(installation.getVariant());
        version.setBuild(installation.getBuild());
        version.setBuildType(installation.getBuildType());
        version.setJarPath(installation.getJar().toString());
        version.setJavaReq(installation.getBuild() > 0 && installation.getBuild() < 140 ? 8 : 17);
        if (installation.getJavaHome() != null) {
            version.setJavaHome(installation.getJavaHome().toString());
        }
        version.setWorkingDirectory(installation.getWorkingDirectory().toString());
        if (installation.hasEmbeddedDataDir()) {
            // Steam and portable installs keep saves, mods and maps inside the
            // game folder, so reuse that directory to keep existing data visible.
            version.setDataDirPolicy(DataDirectoryPolicy.CUSTOM);
            version.setCustomDataDir(installation.getDataDir().toString());
        } else {
            // Otherwise the discovered directory is Mindustry's per-user default
            // (%APPDATA%/Mindustry on Windows). Binding an imported instance to
            // it would pull the instance back into AppData, so isolate it like
            // every other Xenon instance; users who explicitly want the shared
            // data can pick the global policy while installing.
            version.setDataDirPolicy(DataDirectoryPolicy.ISOLATED);
            version.setCustomDataDir(null);
        }
        if (!installation.getJvmArgs().isEmpty()) {
            version.setJvmArgs(String.join(" ", installation.getJvmArgs()));
        }
        return version;
    }

    /// Returns an id that no instance in {@code repo} uses yet, derived from
    /// {@code suggestedId} by appending `-2`, `-3`, ... on conflicts.
    ///
    /// @param repo the repository whose existing ids must be avoided
    /// @param suggestedId the preferred id, sanitized before the lookup
    /// @return an instance id that is not present in {@code repo}
    public static String uniqueId(XenonGameRepository repo, String suggestedId) {
        String base = sanitizeId(suggestedId);
        if (!isOccupied(repo, base)) {
            return base;
        }
        for (int i = 2; ; i++) {
            String candidate = base + "-" + i;
            if (!isOccupied(repo, candidate)) {
                return candidate;
            }
        }
    }

    /// A shared versions directory may also contain unregistered folders.
    private static boolean isOccupied(XenonGameRepository repo, String id) {
        return repo.has(id) || Files.exists(repo.getVersionRoot(id), LinkOption.NOFOLLOW_LINKS);
    }

    private static @Nullable MindustryVersion findExistingExternalInstall(
            XenonGameRepository repo,
            DiscoveredInstallation installation) {
        MindustryVersion sameInstallFallback = null;
        for (MindustryVersion version : repo.all()) {
            String id = version.getId();
            if (id == null || id.isBlank()) {
                continue;
            }
            Path versionRoot = repo.getVersionRoot(version);
            if (!samePath(version.resolveJar(versionRoot), installation.getJar())
                    || !samePath(version.resolveWorkingDirectory(versionRoot), installation.getWorkingDirectory())) {
                continue;
            }
            if (samePath(version.resolveDataDir(versionRoot), installation.getDataDir())) {
                return version;
            }
            // Older Xenon releases bound external installs to Mindustry's
            // per-user data directory. Still recognize them as the same
            // installation so importing does not create duplicate entries.
            if (sameInstallFallback == null) {
                sameInstallFallback = version;
            }
        }
        return sameInstallFallback;
    }

    private static boolean samePath(Path left, Path right) {
        return Objects.equals(normalize(left), normalize(right));
    }

    private static Path normalize(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException ignored) {
            return path.toAbsolutePath().normalize();
        }
    }

    private static String sanitizeId(String raw) {
        if (raw == null) return "mindustry";
        String s = raw.replaceAll("[^A-Za-z0-9._-]", "-");
        if (!XenonGameRepository.isValidId(s)) return "mindustry";
        return s;
    }
}
