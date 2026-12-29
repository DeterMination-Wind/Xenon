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
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.mindustry.uuid.MindustryPlayerLaunchHook;
import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import determination.xenon.mindustry.uuid.UuidProfile;
import determination.xenon.util.platform.SystemInfo;
import org.jetbrains.annotations.Nullable;

import static determination.xenon.util.logging.Logger.LOG;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * High-level glue: import a local jar into the version registry, then
 * launch it through {@link XenonLauncher}. Keeps the UI side simple —
 * a single async call wires up everything.
 */
public final class MindustryLaunchService {

    /**
     * Heuristic: pull a "build-XYZ" or numeric identifier out of a
     * Mindustry-shaped jar filename. Falls back to {@code 0} when the
     * jar does not follow any familiar naming convention.
     */
    private static final Pattern BUILD_PATTERN = Pattern.compile("(?i)(?:build[-_])?(\\d{2,4})");

    private MindustryLaunchService() {
    }

    /**
     * Sniff a Mindustry jar's build number from its filename.
     * Returns 0 when nothing recognizable is found.
     */
    public static int sniffBuildNumber(Path jar) {
        if (jar == null) return 0;
        String name = jar.getFileName().toString();
        Matcher m = BUILD_PATTERN.matcher(name);
        int best = 0;
        while (m.find()) {
            try {
                int v = Integer.parseInt(m.group(1));
                if (v > best && v < 10000) best = v;
            } catch (NumberFormatException ignored) {
                // fall through
            }
        }
        return best;
    }

    /** Best-effort variant detection from a jar filename. */
    public static VersionVariant sniffVariant(Path jar) {
        if (jar == null) return VersionVariant.CUSTOM;
        String n = jar.getFileName().toString().toLowerCase(Locale.ROOT);
        if (n.contains("mindustryx") || n.contains("mindustry-x")) return VersionVariant.MINDUSTRY_X;
        if (n.contains("cn-arc") || n.contains("cn_arc")) return VersionVariant.CN_ARC;
        if (n.contains("foo")) return VersionVariant.FOO;
        if (n.contains("be-desktop") || n.contains("-be-")) return VersionVariant.BE;
        if (n.contains("mindustry")) return VersionVariant.VANILLA;
        return VersionVariant.CUSTOM;
    }

    /**
     * Copy {@code jar} into {@code <config>/versions/<id>/<id>.jar} and
     * register a {@link MindustryVersion}. Caller can pre-fill any
     * fields it has better information for; everything blank is sniffed
     * from the file.
     *
     * <p>The jar's own {@code version.properties} and manifest are read
     * before the copy: they are authoritative for the build id, build type
     * and Java requirement, which the file name cannot be trusted for once a
     * user renames the download. The file name is still used for fork
     * identity (MindustryX / CN-ARC / Foo), which those builds do not record
     * in {@code version.properties}.</p>
     *
     * @param repo     repository that owns the version root
     * @param jar      jar to import; must be a readable zip/jar
     * @param id       instance id used for the folder and the file name
     * @param template optional pre-filled version; non-blank fields win over the metadata
     * @return the registered version
     * @throws IOException when the jar cannot be read or copied
     */
    public static MindustryVersion importLocalJar(XenonGameRepository repo,
                                                  Path jar,
                                                  String id,
                                                  @Nullable MindustryVersion template) throws IOException {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("version id required");
        }
        if (jar == null || !Files.isRegularFile(jar)) {
            throw new IllegalArgumentException("jar not found: " + jar);
        }

        MindustryJarMetadata metadata;
        try {
            metadata = MindustryJarMetadata.read(jar);
        } catch (IOException e) {
            throw new IOException("Cannot read " + jar.getFileName()
                    + " as a jar file: " + e.getMessage(), e);
        }
        if (!metadata.isMindustryClient()) {
            LOG.warning("Imported jar has no Mindustry main class or version.properties: " + jar);
        }

        Path versionRoot = repo.getVersionRoot(id);
        Path targetJar = versionRoot.resolve(id + ".jar");

        MindustryVersion v = template != null ? template : new MindustryVersion();
        v.setId(id);
        if (v.getName() == null || v.getName().isBlank()) v.setName(id);
        @Nullable VersionVariant hinted = metadata.variantHint();
        if (v.getVariant() == VersionVariant.CUSTOM) {
            v.setVariant(hinted != null ? hinted : sniffVariant(jar));
        }
        if (v.getBuild() <= 0) {
            v.setBuild(metadata.build() != null ? metadata.build() : sniffBuildNumber(jar));
        }
        @Nullable String buildType = metadata.normalizedBuildType();
        if (buildType != null && (v.getBuildType() == null || "custom".equals(v.getBuildType()))) {
            v.setBuildType(buildType);
        }
        if (v.getJarPath() == null || v.getJarPath().isBlank()) v.setJarPath(id + ".jar");
        if (template == null || v.getJavaReq() <= 0) v.setJavaReq(v.getVariant() != VersionVariant.MINDUSTRY_X
                && v.getBuild() > 0 && v.getBuild() < 140 ? 8 : 17);

        // A non-Mindustry or damaged manifest is invisible to repo.has().
        // Reserve the directory atomically and only clean files we created.
        Files.createDirectories(versionRoot.getParent());
        Files.createDirectory(versionRoot);
        boolean createdJar = false;
        try {
            try (var out = Files.newOutputStream(targetJar, StandardOpenOption.CREATE_NEW)) {
                createdJar = true;
                Files.copy(jar, out);
            }
            ImportFingerprint fingerprint = ImportFingerprint.forJar(targetJar);
            v.setImportSourceSha256(fingerprint.sourceSha256());
            v.setImportCoreFingerprint(fingerprint.coreFingerprint());
            repo.save(v);
        } catch (IOException | RuntimeException failure) {
            try {
                if (createdJar) {
                    Files.deleteIfExists(targetJar);
                }
                Files.deleteIfExists(versionRoot);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
        LOG.info("Imported " + metadata.describe() + " as " + id);
        return v;
    }

    /** Build {@link LaunchOptions} for an installed version. */
    public static LaunchOptions buildLaunchOptions(XenonGameRepository repo,
                                                   MindustryVersion version) throws IOException, InterruptedException {
        return buildLaunchOptions(repo, version, null);
    }

    /// Builds [LaunchOptions] and injects `-Dmindustry.player.*` for the given
    /// player profile.
    ///
    /// Passing `null` for `playerProfile` omits the hook entirely so the engine
    /// keeps whatever is already in `settings.bin`.
    public static LaunchOptions buildLaunchOptions(XenonGameRepository repo,
                                                   MindustryVersion version,
                                                   @Nullable UuidProfile playerProfile)
            throws IOException, InterruptedException {
        return buildLaunchOptions(repo, version, playerProfile, null);
    }

    /// Builds [LaunchOptions] with an optional player profile and direct-connect
    /// server address (`host:port`).
    ///
    /// When `directConnectAddress` is non-blank, the address is passed via
    /// `-Dmindustry.connect=<address>` and pre-filled into `settings.bin`'s
    /// `ip` entry so Mindustry's in-game join dialog opens with that target.
    public static LaunchOptions buildLaunchOptions(XenonGameRepository repo,
                                                   MindustryVersion version,
                                                   @Nullable UuidProfile playerProfile,
                                                   @Nullable String directConnectAddress)
            throws IOException, InterruptedException {
        return options(repo, version, playerProfile, directConnectAddress, true);
    }

    /// A preview never unpacks a save, mutates settings or creates a launch log.
    public static LaunchOptions scriptOptions(XenonGameRepository repo, MindustryVersion version)
            throws IOException, InterruptedException {
        return options(repo, version, null, null, false);
    }

    /// A Steam client always writes under its working directory, ignoring the environment override.
    public static void checkSteamTarget(Path root, MindustryVersion version, Path directory) throws IOException {
        Path jar = version.resolveJar(root);
        if (!Files.isRegularFile(jar)) return;
        String modifier = MindustryJarMetadata.read(jar).modifier();
        Path steam = version.resolveWorkingDirectory(root).resolve("saves");
        if (modifier != null && modifier.contains("steam")
                && !DataLease.canonical(directory).equals(DataLease.canonical(steam))) {
            throw new IOException(determination.xenon.util.i18n.I18n.i18n("xenon.launch.steam_target", steam));
        }
    }

    /// Evaluates BE isolation and shared data directory cross-version risks before launching.
    public static SharedDataDirectoryGuard.GuardAssessment assessLaunchGuard(Path root, MindustryVersion version) {
        Path directory = MindustryLaunchSaveService.resolveLaunchDataDir(root, version);
        return SharedDataDirectoryGuard.assess(version, directory);
    }

    public static Path preflight(Path root, MindustryVersion version) throws IOException {
        if (InstanceUpdateLockRegistry.isLocked(version.getId())) {
            throw new IOException(determination.xenon.util.i18n.I18n.i18n(
                    "xenon.game_update.locked_launch", version.getName()));
        }
        Path directory = MindustryLaunchSaveService.resolveLaunchDataDir(root, version);
        checkSteamTarget(root, version, directory);
        String selected = version.getLaunchSaveFile();
        Path prepared = selected != null && !selected.toLowerCase(Locale.ROOT).endsWith(".zip")
                ? version.resolveDataDir(root) : MindustryLaunchSaveService.ensureLaunchDataDir(root, version);
        if (!prepared.equals(directory)) throw new IOException("Launch target changed");
        determination.xenon.mindustry.save.DataTransaction.check(prepared);
        MindustrySettingsBin.readForUpdate(prepared);
        SharedDataDirectoryGuard.recordLaunch(version, prepared);
        return prepared;
    }

    private static LaunchOptions options(XenonGameRepository repo, MindustryVersion version,
                                         @Nullable UuidProfile playerProfile, @Nullable String directConnectAddress,
                                         boolean launching) throws IOException, InterruptedException {
        Path versionRoot = repo.getVersionRoot(version);
        Path jar = version.resolveJar(versionRoot);
        if (!Files.isRegularFile(jar)) {
            throw new IOException("Mindustry jar missing: " + jar);
        }
        if (launching && version.getVariant() == VersionVariant.MINDUSTRY_X) {
            // Older manifests stored the X release suffix as the upstream build.
            var metadata = MindustryJarMetadata.read(jar);
            int previousBuild = version.getBuild();
            int previousJava = version.getJavaReq();
            if (metadata.build() != null && metadata.build() > 0) version.setBuild(metadata.build());
            version.setJavaReq(Math.max(previousJava, 17));
            if (previousBuild != version.getBuild() || previousJava != version.getJavaReq()) {
                try {
                    repo.save(version);
                } catch (IOException | RuntimeException failed) {
                    version.setBuild(previousBuild);
                    version.setJavaReq(previousJava);
                    throw failed;
                }
            }
        }
        Path java = MindustryJavaPicker.resolveJavaExecutable(version, versionRoot);
        String launchSaveFile = version.getLaunchSaveFile();
        if (launching && launchSaveFile != null && !launchSaveFile.toLowerCase(Locale.ROOT).endsWith(".zip")) {
            version.setLaunchSaveFile(null);
            repo.save(version);
            launchSaveFile = null;
        }
        Path dataDir = launching ? preflight(versionRoot, version)
                : MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, version);
        if (launching && !determination.xenon.mindustry.cloud.MindustryCloudArchiveInstaller.pendingMods(dataDir).isEmpty()) {
            throw new IOException("Missing required cloud save mods: " + dataDir);
        }
        @Nullable Path launchLog = launching ? MindustryLaunchLog.newLaunchLog(versionRoot) : null;

        LaunchOptions.Builder builder = LaunchOptions.builder()
                .javaExecutable(java)
                .jar(jar)
                .workingDirectory(version.resolveWorkingDirectory(versionRoot))
                .dataDir(dataDir)
                .launchLogFile(launchLog)
                .jvmArgs(buildJvmArgs(version))
                .gameArgs(LaunchOptions.tokenize(version.getGameArgs()));
        applyMemoryDefaults(builder, version, dataDir);

        Map<String, Object> settingsUpdates = new java.util.LinkedHashMap<>();
        if (playerProfile != null
                && playerProfile.uuid != null && !playerProfile.uuid.isBlank()
                && playerProfile.nickname != null && !playerProfile.nickname.isBlank()) {
            // The JVM-property hook only works if the user has the
            // companion uidManager mod installed. Vanilla / MindustryX
            // both ignore those -D args, so write the values directly
            // into settings.bin too — that's the source of truth the
            // engine reads on startup regardless of mods.
            MindustryPlayerLaunchHook.applyTo(builder, playerProfile);
            settingsUpdates.put("uuid", playerProfile.uuid);
            settingsUpdates.put("name", playerProfile.nickname);
            settingsUpdates.put("name-forced", Boolean.TRUE);
        }
        if (directConnectAddress != null && !directConnectAddress.isBlank()) {
            String normalizedAddress = directConnectAddress.trim();
            builder.directConnectAddress(normalizedAddress);
            // Pre-fill Mindustry's last-connected server address so vanilla
            // clients show it immediately in the Join Game dialog.
            settingsUpdates.put("ip", normalizedAddress);
        }
        if (!settingsUpdates.isEmpty()) {
            MindustrySettingsBin.putValuesOrThrow(dataDir, settingsUpdates);
        }
        return builder.build();
    }

    /** {@code <config>/versions} convenience accessor. */
    public static Path defaultVersionsRoot() {
        return Metadata.getVersionsDirectory();
    }

    /// Applies heap defaults for one instance.
    ///
    /// Priority: an explicit `-Xmx` inside the version's own JVM arguments
    /// wins, then a non-automatic per-version setting, and finally the
    /// mod-size-aware automatic suggestion. Without this the launcher would
    /// always request the 1 GiB default, which is not enough for modded
    /// instances.
    ///
    /// @param builder   launch options under construction
    /// Builds JVM arguments for launch, appending `-Dmindustry.mods.skip=true` when
    /// temporary pure / no-mod mode is enabled on the instance.
    private static List<String> buildJvmArgs(MindustryVersion version) {
        List<String> args = new java.util.ArrayList<>(LaunchOptions.tokenize(version.getJvmArgs()));
        if (version.isSafeNoModsMode() && !args.contains("-Dmindustry.mods.skip=true")) {
            args.add("-Dmindustry.mods.skip=true");
        }
        return List.copyOf(args);
    }

    /// @param version   instance about to launch
    /// @param dataDir   effective Mindustry data directory of the launch
    private static void applyMemoryDefaults(LaunchOptions.Builder builder,
                                            MindustryVersion version,
                                            Path dataDir) {
        List<String> jvmArgs = LaunchOptions.tokenize(version.getJvmArgs());
        if (MindustryMemoryPolicy.hasExplicitHeapLimit(jvmArgs)) {
            return;
        }
        long totalMb = SystemInfo.getTotalMemorySize() / (1024L * 1024L);
        long availableMb = SystemInfo.getPhysicalMemoryStatus().getAvailable() / (1024L * 1024L);
        long modsBytes = MindustryMemoryPolicy.measureEnabledModsBytes(dataDir);
        builder.maxHeapMb(MindustryMemoryPolicy.suggestHeapMb(totalMb, availableMb, modsBytes));
    }
}
