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
package determination.xenon.mindustry.mod;

import determination.xenon.mindustry.download.GitHubAsset;
import determination.xenon.mindustry.download.GitHubRelease;
import determination.xenon.mindustry.download.GitHubReleaseClient;
import determination.xenon.mindustry.download.ProgressCallback;
import determination.xenon.util.logging.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * One-shot installer that resolves a GitHub repository's latest release,
 * picks the most likely Mindustry mod artifact from its asset list, and
 * hands the file off to a {@link MindustryModManager} for placement in
 * the user's {@code mods/} folder.
 *
 * <p>Uses the browser candidate order and delegates descriptor validation,
 * wrapper extraction and transactional publication to the local manager.</p>
 */
public final class GitHubDirectInstaller {

    private final GitHubReleaseClient client;
    private final MindustryModManager target;

    public GitHubDirectInstaller(GitHubReleaseClient client, MindustryModManager target) {
        this.client = Objects.requireNonNull(client, "client");
        this.target = Objects.requireNonNull(target, "target");
    }

    /**
     * Resolve {@code ownerRepo}'s latest release, download the matching
     * archive into the system temporary directory, and install it into
     * the configured {@link MindustryModManager}.
     *
     * @param ownerRepo {@code owner/repo}, e.g. {@code Anuken/ExampleJavaMod}
     * @param cb        optional progress callback forwarded to the
     *                  underlying download; may be {@code null}
     * @throws IOException if the release lookup, asset selection, download,
     *     or install step fails. The exception message identifies which
     *     step went wrong so the UI can surface it.
     */
    public void installLatest(String ownerRepo, ProgressCallback cb) throws IOException {
        if (ownerRepo == null || ownerRepo.isBlank()) {
            throw new IOException("Empty owner/repo");
        }
        if (!ownerRepo.contains("/")) {
            throw new IOException("Expected owner/repo, got: " + ownerRepo);
        }

        GitHubRelease release;
        try {
            release = client.getLatestRelease(ownerRepo);
        } catch (IOException e) {
            throw new IOException("Failed to query latest release for " + ownerRepo + ": " + e.getMessage(), e);
        }
        if (release == null) {
            throw new IOException("No published releases for " + ownerRepo);
        }

        IOException failure = new IOException("No installable asset in "
                + ownerRepo + " release " + release.getTagName());
        for (GitHubAsset asset : pickAssets(release.getAssets())) {
            Path tmp = Files.createTempFile("xenon-mod-", extensionOf(asset.getName()));
            try {
                client.downloadAsset(asset, tmp, cb);
                target.install(tmp, asset.getName());
                Logger.LOG.info("Installed " + asset.getName() + " from " + ownerRepo);
                return;
            } catch (IOException rejected) {
                if (Thread.currentThread().isInterrupted()) throw rejected;
                failure.addSuppressed(rejected);
                Logger.LOG.warning("Skipping " + asset.getName() + " from " + ownerRepo, rejected);
            } finally {
                safeDelete(tmp);
            }
        }
        throw failure;
    }

    /**
     * Choose the asset most likely to be a runnable Mindustry mod from
     * {@code assets}. Returns {@code null} if no candidate qualifies.
     *
     * <p>Source bundles ({@code Mod-v1-sources.zip}, {@code ModSources.zip})
     * are skipped.</p>
     *
     * <p>Visible for callers that want to inspect the selection without
     * triggering a download (e.g. confirmation UI).</p>
     */
    public static GitHubAsset pickAsset(List<GitHubAsset> assets) {
        List<GitHubAsset> ordered = pickAssets(assets);
        return ordered.isEmpty() ? null : ordered.get(0);
    }

    /**
     * Every asset worth trying for a mod install, most likely first.
     *
     * <p>Jars come before zips: a release that ships both usually ships
     * the mod itself as a jar next to a release bundle zip that contains
     * the jar plus README assets. Callers should download the candidates
     * in order and keep the first archive that parses as a Mindustry mod,
     * which also covers releases that only publish a loadable zip.</p>
     *
     * @param assets release assets as returned by the GitHub API; may be {@code null}
     * @return candidate assets in try order; never {@code null}
     */
    public static List<GitHubAsset> pickAssets(List<GitHubAsset> assets) {
        if (assets == null || assets.isEmpty()) return List.of();
        List<GitHubAsset> jars = new ArrayList<>();
        List<GitHubAsset> zips = new ArrayList<>();
        for (GitHubAsset a : assets) {
            if (a == null || a.getName() == null) continue;
            String name = a.getName().toLowerCase(Locale.ROOT);
            if (isSourceBundle(name) || isNonModArtifact(name)) continue;
            if (name.endsWith(".jar")) {
                jars.add(a);
            } else if (name.endsWith(".zip")) {
                zips.add(a);
            }
        }
        jars.sort(java.util.Comparator.comparingInt(a -> jarAssetPriority(a.getName().toLowerCase(Locale.ROOT))));
        List<GitHubAsset> ordered = new ArrayList<>(jars.size() + zips.size());
        ordered.addAll(jars);
        ordered.addAll(zips);
        return List.copyOf(ordered);
    }

    /**
     * Returns whether an asset name looks like a source-only archive.
     *
     * <p>Matches the historical {@code -source} / {@code -sources} markers
     * plus bare {@code ModSource(s).zip} bundles produced by release
     * scripts, without tripping over names such as {@code ResourcePack.zip}.</p>
     *
     * @param lowerCaseName asset name already lower-cased
     * @return whether the asset should be ignored when choosing a mod archive
     */
    /// Returns whether an asset is clearly non-installable documentation or checksum metadata.
    private static boolean isNonModArtifact(String lowerCaseName) {
        String stem = stripExtension(lowerCaseName).replace('_', '-').replace(' ', '-');
        return stem.endsWith("-javadoc") || stem.endsWith("-javadocs")
                || stem.endsWith("-sha256") || stem.endsWith("-checksums");
    }

    /// Priority rank for multi-JAR releases (lower is tried first):
    /// 0 = desktop/client/main mod JAR, 1 = generic JAR, 2 = server/plugin JAR, 3 = android/dex JAR.
    private static int jarAssetPriority(String lowerCaseName) {
        String stem = stripExtension(lowerCaseName).replace('_', '-').replace(' ', '-');
        if (stem.contains("android") || stem.endsWith("-dex") || stem.contains("-mobile")) {
            return 3;
        }
        if (stem.endsWith("-server") || stem.contains("-server-") || stem.endsWith("-plugin") || stem.contains("-plugin-")) {
            return 2;
        }
        if (stem.endsWith("-desktop") || stem.contains("-desktop-") || stem.endsWith("-client") || stem.contains("-client-")) {
            return 0;
        }
        return 1;
    }

    private static String stripExtension(String lowerCaseName) {
        int dot = lowerCaseName.lastIndexOf('.');
        return dot > 0 ? lowerCaseName.substring(0, dot) : lowerCaseName;
    }

    private static boolean isSourceBundle(String lowerCaseName) {
        String stem = lowerCaseName;
        int dot = stem.lastIndexOf('.');
        if (dot > 0) stem = stem.substring(0, dot);
        stem = stem.replace('_', '-').replace(' ', '-');
        return stem.endsWith("-source") || stem.endsWith("-sources") || stem.endsWith("sources");
    }

    private static String extensionOf(String assetName) {
        if (assetName == null) return ".zip";
        String lower = assetName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".jar")) return ".jar";
        if (lower.endsWith(".zip")) return ".zip";
        return ".zip";
    }

    private static void safeDelete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            Logger.LOG.warning("Failed to delete staging file " + file + ": " + e.getMessage());
        }
    }
}
