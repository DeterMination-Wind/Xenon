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

import determination.xenon.mindustry.DataDirectoryPolicy;
import determination.xenon.mindustry.MindustryImportFlow;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.VersionVariant;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.download.GitHubReleaseClient;
import determination.xenon.mindustry.download.MindustryDownloadPolicy;
import determination.xenon.mindustry.download.MindustryDownloadSource;
import determination.xenon.mindustry.download.MindustryDownloadTask;
import determination.xenon.mindustry.download.MindustryRemoteVersion;
import determination.xenon.mindustry.migrate.InstanceDataMigration;
import determination.xenon.mindustry.mod.GitHubDirectInstaller;
import determination.xenon.mindustry.mod.MindustryModManager;
import determination.xenon.mindustry.mod.MindustryModsIndexRepository;
import determination.xenon.mindustry.mod.MindustryRemoteMod;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.task.Schedulers;
import determination.xenon.task.Task;
import determination.xenon.ui.Controllers;
import determination.xenon.ui.construct.MessageDialogPane;
import determination.xenon.ui.wizard.WizardController;
import determination.xenon.ui.wizard.WizardProvider;
import determination.xenon.util.SettingsMap;
import determination.xenon.util.io.FileUtils;
import determination.xenon.util.platform.OperatingSystem;
import javafx.scene.Node;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/**
 * Drives the Xenon "install a new Mindustry version" flow:
 * <ol>
 *     <li>{@link VariantSelectionPage}</li>
 *     <li>{@link XenonVersionsPage}</li>
 *     <li>{@link IsolationPage}</li>
 *     <li>{@link PreloadModsPage} (terminal — calls {@link #finish})</li>
 * </ol>
 *
 * <p>The download itself runs as a {@link Task} so HMCL's existing
 * {@link determination.xenon.ui.wizard.TaskExecutorDialogWizardDisplayer}
 * can give us a progress bar + cancel button for free.</p>
 */
public final class XenonInstallWizardProvider implements WizardProvider {

    /** Pluggable community mod source for {@link PreloadModsPage}. */
    public interface ModIndexLoader {
        List<MindustryRemoteMod> load() throws IOException;
    }

    private final GitHubReleaseClient client;
    private final MindustryModsIndexRepository modIndex;
    private VersionVariant preseededVariant;

    public XenonInstallWizardProvider() {
        this.client = new GitHubReleaseClient(MindustryImportFlow.cachesDirectory());
        this.modIndex = new MindustryModsIndexRepository(MindustryImportFlow.cachesDirectory());
    }

    /**
     * Tell the wizard to skip the variant-selection page and use
     * {@code v} directly. Has to be called <em>after</em>
     * {@link determination.xenon.ui.decorator.DecoratorController#startWizard}
     * to take effect (the controller calls {@link #start} synchronously,
     * after which the first {@link #createPage} runs).
     */
    public void preseedVariant(VersionVariant v) {
        this.preseededVariant = v;
    }

    @Override
    public void start(SettingsMap settings) {
        if (preseededVariant != null) {
            settings.put(WizardKeys.VARIANT, preseededVariant);
        }
    }

    @Override
    public Node createPage(WizardController controller, int step, SettingsMap settings) {
        // When variant is pre-seeded, skip the picker page entirely:
        // step 0 → versions, step 1 → isolation, step 2 → preload mods.
        if (preseededVariant != null) {
            switch (step) {
                case 0: return new XenonVersionsPage(controller, client);
                case 1: return new IsolationPage(controller);
                case 2: return new PreloadModsPage(controller, modIndex::refresh);
                default: throw new IllegalStateException("Unexpected step " + step);
            }
        }
        switch (step) {
            case 0:
                return new VariantSelectionPage(controller);
            case 1:
                return new XenonVersionsPage(controller, client);
            case 2:
                return new IsolationPage(controller);
            case 3:
                return new PreloadModsPage(controller, modIndex::refresh);
            default:
                throw new IllegalStateException("Unexpected step " + step);
        }
    }

    @Override
    public Object finish(SettingsMap settings) {
        VersionVariant variant = settings.get(WizardKeys.VARIANT);
        MindustryRemoteVersion remote = settings.get(WizardKeys.REMOTE_VERSION);
        String id = settings.get(WizardKeys.VERSION_ID);
        DataDirectoryPolicy policy = settings.get(WizardKeys.DATA_DIR_POLICY);
        String customDir = settings.get(WizardKeys.CUSTOM_DATA_DIR);
        List<MindustryRemoteMod> preload = settings.get(PreloadModsPage.SELECTED_MODS);

        if (variant == null || remote == null || id == null || policy == null) {
            throw new IllegalStateException("Wizard finished with missing settings: "
                    + "variant=" + variant + ", remote=" + remote + ", id=" + id + ", policy=" + policy);
        }

        determination.xenon.setting.Profile profile =
                determination.xenon.setting.Profiles.getSelectedProfile();
        XenonGameRepository repo = MindustryImportFlow.repository(profile);
        Path versionRoot = repo.getVersionRoot(id);
        Path jar = versionRoot.resolve(id + ".jar");
        MindustryRemoteVersion.Artifact artifact = remote.getArtifactFor(OperatingSystem.CURRENT_OS);
        if (artifact == null) {
            throw new IllegalStateException("No Mindustry client artifact for "
                    + OperatingSystem.CURRENT_OS.getCheckedName());
        }

        // Stage 1: prepare the version directory and look for a matching
        // already-installed client jar before touching the network.
        var ownsDirectory = new AtomicBoolean();
        var warnings = new ConcurrentLinkedQueue<String>();
        Task<Path> prepareDir = Task.supplyAsync(Schedulers.io(), () -> {
            reserveVersionRoot(versionRoot);
            ownsDirectory.set(true);
            return copyReusableJar(repo, id, variant, remote, artifact, jar);
        }).setName(i18n("xenon.install.task.prepare"));

        // Stage 2: download the jar via HMCL's Task pipeline so TaskListPane
        // shows a real progress bar + the per-second speed indicator.
        MindustryDownloadTask download = new MindustryDownloadTask(
                artifact.getDownloadUrl(), jar, artifact.getSize(),
                MindustryImportFlow.cachesDirectory(), artifact.isArchive(),
                artifact.getFallbackUrl(), artifact.getHash());
        download.setName(i18n("xenon.install.task.download", id)
                + "  ·  " + i18n("settings.launcher.mindustry_download.source."
                        + MindustryDownloadSource.current().name().toLowerCase(Locale.ROOT)));

        Task<Void> installJar = prepareDir.thenComposeAsync(Schedulers.io(), reusableJar -> {
            if (reusableJar == null) {
                return download;
            }
            return Task.runAsync(Schedulers.io(), () -> {
                LOG.info("Reused installed Mindustry client " + reusableJar
                        + " for new instance " + id);
            }).setName(i18n("xenon.install.task.prepare"));
        });

        // Stage 3: persist version.json only after installJar succeeds so a
        // cancelled or failed download never leaves a broken ghost instance.
        Task<Void> save = installJar.thenRunAsync(Schedulers.io(), () -> {
            MindustryVersion v = new MindustryVersion();
            v.setId(id);
            v.setName(id);
            v.setVariant(variant);
            v.setBuild(remote.getBuild());
            v.setBuildType(remote.getBuildType());
            v.setJarPath(id + ".jar");
            v.setJavaReq(remote.getBuild() > 0 && remote.getBuild() < 140 ? 8 : 17);
            v.setDataDirPolicy(policy);
            if (policy == DataDirectoryPolicy.CUSTOM && customDir != null) {
                v.setCustomDataDir(customDir);
            }
            repo.save(v);
            LOG.info("Xenon installed " + variant + " build=" + remote.getBuild() + " as id=" + id);
        }).setName(i18n("xenon.install.task.save"));

        // Stage 4 (optional): seed the new instance from an existing one before
        // preloading mods so both stages never race on the same mods directory.
        String copyFrom = settings.get(WizardKeys.COPY_FROM);
        Task<Void> copyStage = save.thenRunAsync(Schedulers.io(), () -> {
            if (copyFrom == null || copyFrom.isBlank()) return;
            MindustryVersion source = repo.get(copyFrom).orElse(null);
            if (source == null) {
                warnings.add(i18n("xenon.install.task.migrate") + " (" + copyFrom + ")");
                LOG.warning("Copy source instance " + copyFrom + " no longer exists; skipped");
                return;
            }
            MindustryVersion target = repo.get(id).orElseThrow();
            Path sourceRoot = repo.getVersionRoot(source);
            Path targetRoot = repo.getVersionRoot(target);
            try {
                InstanceDataMigration.Request request = new InstanceDataMigration.Request(
                        sourceRoot,
                        MindustryLaunchSaveService.ensureLaunchDataDir(sourceRoot, source),
                        targetRoot,
                        target.resolveDataDir(targetRoot),
                        EnumSet.of(InstanceDataMigration.Category.SAVES,
                                InstanceDataMigration.Category.MODS,
                                InstanceDataMigration.Category.SCHEMATICS,
                                InstanceDataMigration.Category.MAPS,
                                InstanceDataMigration.Category.PLAYTIME),
                        false);
                InstanceDataMigration.Result result = InstanceDataMigration.run(request, null);
                LOG.info("Seeded instance " + id + " from " + copyFrom + ": copied="
                        + result.totalCopied() + " skipped=" + result.totalSkipped());
            } catch (IOException e) {
                warnings.add(i18n("xenon.install.task.migrate") + " (" + copyFrom + ")");
                LOG.warning("Seeding instance " + id + " from " + copyFrom
                        + " failed: " + e.getMessage());
            }
        }).setName(i18n("xenon.install.task.migrate"));

        // Stage 5 (optional): pre-install community mods after migration finishes.
        Task<Void> preloadStage = copyStage.thenRunAsync(Schedulers.io(), () -> {
            if (preload == null || preload.isEmpty()) return;
            MindustryVersion v = repo.get(id).orElseThrow();
            Path dataDir = v.resolveDataDir(versionRoot);
            Path modsDir = dataDir.resolve("mods");
            Files.createDirectories(modsDir);
            MindustryModManager target = new MindustryModManager(modsDir);
            GitHubDirectInstaller installer = new GitHubDirectInstaller(client, target);
            for (MindustryRemoteMod mod : preload) {
                if (mod.getRepo() == null || mod.getRepo().isBlank()) {
                    warnings.add(i18n("xenon.install.task.preload") + " (" + mod.getName() + ")");
                    continue;
                }
                try {
                    installer.installLatest(mod.getRepo(), null);
                    LOG.info("Pre-installed mod " + mod.getRepo() + " into " + modsDir);
                } catch (Throwable ex) {
                    warnings.add(i18n("xenon.install.task.preload") + " (" + mod.getRepo() + ")");
                    LOG.warning("Failed to pre-install " + mod.getRepo() + ": " + ex.getMessage());
                }
            }
        }).setName(i18n("xenon.install.task.preload"));

        // Pipeline runs installJar -> save -> copyStage -> preloadStage.
        // Clean up the partial directory if installation fails or is cancelled.
        Task<Void> pipeline = preloadStage
                .whenComplete(Schedulers.io(), exception -> {
                    if (exception != null && ownsDirectory.get() && !repo.has(id) && Files.isDirectory(versionRoot)) {
                        try {
                            FileUtils.deleteDirectory(versionRoot);
                        } catch (IOException cleanupEx) {
                            LOG.warning("Failed to clean up partial install dir " + versionRoot, cleanupEx);
                        }
                    }
                })
                .whenComplete(Schedulers.javafx(), exception -> {
                    if (exception == null && !warnings.isEmpty()) {
                        Controllers.dialog(i18n("xenon.install.partial", id, String.join("\n", warnings)),
                                i18n("message.warning"), MessageDialogPane.MessageType.WARNING);
                    }
                    if (exception == null && profile != null) {
                        repo.get(id).ifPresent(version -> MindustryImportFlow.selectVersion(profile, version));
                    }
                })
                .setName(i18n("xenon.install.task.title"));
        pipeline.getProperties().put(MindustryDownloadTask.CONTROL_PROPERTY,
                download.getDownloadControl());
        return pipeline;
    }

    /// Reserve a new directory atomically. A concurrent installer or an
    /// unregistered folder must never become eligible for failure cleanup.
    static void reserveVersionRoot(Path versionRoot) throws IOException {
        Files.createDirectories(versionRoot.getParent());
        Files.createDirectory(versionRoot);
    }

    @Override
    public boolean cancel() {
        return true;
    }

    /// Stages a matching local jar and returns its source only after digest verification.
    private static Path copyReusableJar(XenonGameRepository repo, String newId, VersionVariant variant,
                                        MindustryRemoteVersion remote, MindustryRemoteVersion.Artifact artifact,
                                        Path target) {
        if (artifact.isArchive() || artifact.getHash() == null) return null;
        repo.refresh();
        for (MindustryVersion candidate : repo.all()) {
            if (Objects.equals(candidate.getId(), newId)) continue;
            if (candidate.getVariant() != variant) continue;
            if (candidate.getBuild() != remote.getBuild()) continue;
            if (!Objects.equals(candidate.getBuildType(), remote.getBuildType())) continue;

            Path root = repo.getVersionRoot(candidate);
            Path candidateJar = candidate.resolveJar(root);
            try {
                if (MindustryDownloadPolicy.tryReuseJar(candidateJar, target, artifact)) return candidateJar;
            } catch (IOException unreadable) {
                LOG.warning("Could not reuse local game file, falling back to download", unreadable);
            }
        }
        return null;
    }
}
