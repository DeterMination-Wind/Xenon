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
package determination.xenon.mindustry.scriptagent;

import determination.xenon.mindustry.download.GitHubAsset;
import determination.xenon.mindustry.download.GitHubRelease;
import determination.xenon.mindustry.download.GitHubReleaseClient;
import determination.xenon.mindustry.server.ServerInstance;
import determination.xenon.mindustry.server.ServerInstanceManager;
import determination.xenon.util.logging.Logger;
import determination.xenon.util.io.FileUtils;
import determination.xenon.util.io.InstallTransaction;
import determination.xenon.mindustry.mod.MindustryModParser;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Pull the latest ScriptAgent4Mindustry release off GitHub and lay it down
 * on top of an existing {@link ServerInstance}.
 *
 * <p>Two assets are expected on the upstream release:
 * <ul>
 *   <li>a {@code scriptagent*.jar} mod, dropped at
 *       {@code <dataDir>/mods/scriptagent.jar};</li>
 *   <li>a {@code scriptagent*.zip} bundle, expanded under
 *       {@code <dataDir>/scripts/}.</li>
 * </ul>
 * After a successful install the instance's
 * {@link ServerInstance#setScriptAgent(boolean)} flag is flipped on and
 * persisted via {@link ServerInstanceManager#save(ServerInstance)}.</p>
 *
 * <p>Asset naming on the upstream side is not perfectly stable, so the
 * matcher is a case-insensitive prefix-and-extension test
 * ({@code (?i)scriptagent.*\.jar}/{@code .zip}). If the conventions ever
 * shift further, this matcher is the place to extend.</p>
 */
public final class ScriptAgentInstaller {

    /** Upstream repo as of 2026/05. Keep the constant centralised. */
    public static final String REPO = "way-zer/ScriptAgent4Mindustry";

    private static final Pattern JAR_PATTERN = Pattern.compile("(?i)scriptagent.*\\.jar");
    private static final Pattern ZIP_PATTERN = Pattern.compile("(?i)scriptagent.*\\.zip");

    private final GitHubReleaseClient client;
    private final ServerInstanceManager manager;

    public ScriptAgentInstaller(GitHubReleaseClient client, ServerInstanceManager mgr) {
        this.client = Objects.requireNonNull(client, "client");
        this.manager = Objects.requireNonNull(mgr, "mgr");
    }

    /**
     * Install (or overwrite) ScriptAgent for the given server.
     *
     * @param serverId id of a previously-saved {@link ServerInstance}
     * @throws IOException if the release lookup, download, or extraction fails,
     *                     or the server id is unknown
     */
    public void installLatest(String serverId) throws IOException {
        Objects.requireNonNull(serverId, "serverId");
        ServerInstance inst = manager.get(serverId).orElseThrow(
                () -> new IOException("server instance not found: " + serverId));

        GitHubRelease release = client.getLatestRelease(REPO);
        if (release == null) {
            throw new IOException("No ScriptAgent release found at " + REPO);
        }
        List<GitHubAsset> assets = release.getAssets();
        GitHubAsset jarAsset = pickFirst(assets, JAR_PATTERN);
        GitHubAsset zipAsset = pickFirst(assets, ZIP_PATTERN);
        if (jarAsset == null) {
            throw new IOException("ScriptAgent release " + release.getTagName()
                    + " has no jar asset matching " + JAR_PATTERN.pattern());
        }
        if (zipAsset == null) {
            throw new IOException("ScriptAgent release " + release.getTagName()
                    + " has no zip asset matching " + ZIP_PATTERN.pattern());
        }

        install(inst, (jar, zip) -> {
            client.downloadAsset(jarAsset, jar, null);
            client.downloadAsset(zipAsset, zip, null);
        });
        Logger.LOG.info("ScriptAgent " + release.getTagName() + " installed for server " + serverId);
    }

    @FunctionalInterface
    interface Assets {
        void download(Path jar, Path zip) throws IOException;
    }

    /// The download can fail after either asset. Publish only a fully verified pair.
    void install(ServerInstance inst, Assets assets) throws IOException {
        String serverId = inst.getId();
        Path serverRoot = manager.getServerRoot(serverId);
        Path dataDir = inst.resolveDataDir(serverRoot);
        Path modsDir = dataDir.resolve("mods");
        Path scriptsDir = dataDir.resolve("scripts");
        try (InstallTransaction install = new InstallTransaction(serverRoot)) {
            Path jar = install.directory().resolve("scriptagent.jar");
            Path zip = install.directory().resolve("scripts.zip");
            Path scripts = install.directory().resolve("scripts");
            assets.download(jar, zip);
            var mod = MindustryModParser.parse(jar);
            if (mod.getName() == null || mod.getName().isBlank()) throw new IOException("Missing ScriptAgent name");
            synchronized (manager) {
                if (manager.get(serverId).orElse(null) != inst || manager.getRunningProcesses().containsKey(serverId))
                    throw new IOException("Server changed or running: " + serverId);
                if (Files.exists(scriptsDir)) {
                    try (var files = Files.walk(scriptsDir)) {
                        if (files.anyMatch(Files::isSymbolicLink)) throw new IOException("Linked scripts directory");
                    }
                    FileUtils.copyDirectory(scriptsDir, scripts);
                }
                extractZip(zip, scripts);
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                Files.createDirectories(modsDir);
                install.publish(jar, modsDir.resolve("scriptagent.jar"));
                install.publish(scripts, scriptsDir);
                boolean previous = inst.isScriptAgent();
                inst.setScriptAgent(true);
                try {
                    manager.save(inst);
                    install.commit();
                } catch (IOException | RuntimeException failure) {
                    inst.setScriptAgent(previous);
                    throw failure;
                }
            }
        }
    }

    /** First asset whose {@link GitHubAsset#getName()} matches {@code pattern}. */
    private static GitHubAsset pickFirst(List<GitHubAsset> assets, Pattern pattern) {
        if (assets == null) return null;
        for (GitHubAsset a : assets) {
            if (a == null || a.getName() == null) continue;
            if (pattern.matcher(a.getName()).matches()) {
                return a;
            }
        }
        return null;
    }

    /** Extract {@code zip} into {@code targetDir}, guarding against zip-slip. */
    static void extractZip(Path zip, Path targetDir) throws IOException {
        Path normRoot = targetDir.toAbsolutePath().normalize();
        boolean populated = false;
        Set<Path> extracted = new HashSet<>();
        try (java.util.zip.ZipFile archive = new java.util.zip.ZipFile(zip.toFile());
             InputStream raw = Files.newInputStream(zip);
             ZipInputStream zis = new ZipInputStream(raw)) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (name == null || name.isEmpty()) {
                    zis.closeEntry();
                    continue;
                }
                Path resolved = normRoot.resolve(name).normalize();
                if (!resolved.startsWith(normRoot) || resolved.equals(normRoot)) {
                    throw new IOException("Refusing to extract entry escaping target dir: " + name);
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(resolved);
                } else {
                    Path parent = resolved.getParent();
                    if (parent != null) Files.createDirectories(parent);
                    if (!extracted.add(resolved) || archive.getEntry(name) == null) throw new IOException("Invalid ScriptAgent entry: " + name);
                    long bytes = Files.copy(zis, resolved, StandardCopyOption.REPLACE_EXISTING);
                    if (bytes != archive.getEntry(name).getSize()) throw new IOException("Incomplete script: " + name);
                    if (name.endsWith(".kts") && bytes > 0 && !Files.readString(resolved).isBlank()) populated = true;
                }
                zis.closeEntry();
            }
        }
        if (!populated) throw new IOException("ScriptAgent archive has no scripts");
    }
}
