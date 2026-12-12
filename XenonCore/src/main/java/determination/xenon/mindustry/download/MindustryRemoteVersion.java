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
package determination.xenon.mindustry.download;

import determination.xenon.mindustry.MindustryVersionDisplay;
import determination.xenon.mindustry.VersionVariant;
import determination.xenon.util.platform.OperatingSystem;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * One installable Mindustry build resolved from an upstream release feed.
 *
 * <p>Immutable value type; {@link MindustryVersionList} produces these
 * and the installer/download UI consumes them.</p>
 */
public final class MindustryRemoteVersion {
    private final int build;
    private final String buildType;
    private final VersionVariant variant;
    private final String downloadUrl;
    private final Instant publishedAt;
    private final long size;
    private final String tagName;
    private final String fileName;
    private final Map<String, Artifact> artifacts;

    /// Release-notes body (Markdown) attached by the download feeds; `null`
    /// when the feed had none. Serialized with the version cache so release
    /// notes stay available offline.
    private @Nullable String releaseNotes;

    /// Optional lowercase-hex SHA-256 digest from GitHub Releases `digest`.
    private @Nullable String sha256;

    /** One platform-specific downloadable artifact. */
    public static final class Artifact {
        private final String platform;
        private final String downloadUrl;
        private final long size;
        private final String fileName;
        private final boolean archive;
        private final @Nullable String fallbackUrl;
        private final @Nullable String hash;

        public Artifact(String platform, String downloadUrl, long size,
                        String fileName, boolean archive) {
            this(platform, downloadUrl, size, fileName, archive, null, null);
        }

        public Artifact(String platform, String downloadUrl, long size,
                        String fileName, boolean archive, @Nullable String fallbackUrl) {
            this(platform, downloadUrl, size, fileName, archive, fallbackUrl, null);
        }

        /// Creates an artifact.
        ///
        /// @param platform    platform key, or `null` for a universal jar
        /// @param downloadUrl primary download URL
        /// @param size        expected size in bytes, or `0` when the feed omitted it
        /// @param fileName    asset file name
        /// @param archive     whether the URL is a zip that must be unpacked
        /// @param fallbackUrl alternate URL on the other source family, or `null`
        /// @param hash        expected lowercase-hex SHA-256, or `null` when the feed omits it
        public Artifact(String platform, String downloadUrl, long size,
                        String fileName, boolean archive, @Nullable String fallbackUrl,
                        @Nullable String hash) {
            this.platform = platform == null ? "universal" : platform;
            this.downloadUrl = Objects.requireNonNull(downloadUrl, "downloadUrl");
            this.size = Math.max(0, size);
            this.fileName = fileName == null ? "" : fileName;
            this.archive = archive;
            this.fallbackUrl = fallbackUrl == null || fallbackUrl.isBlank() ? null : fallbackUrl;
            this.hash = hash == null || hash.isBlank() ? null : hash.toLowerCase(java.util.Locale.ROOT);
        }

        public String getPlatform() { return platform; }

        public String getDownloadUrl() { return downloadUrl; }

        public long getSize() { return size; }

        public String getFileName() { return fileName; }

        public boolean isArchive() { return archive; }

        /** Alternate URL tried after the primary download fails. May be {@code null}. */
        public @Nullable String getFallbackUrl() { return fallbackUrl; }

        /// Expected content hash of the artifact.
        ///
        /// The 像素工厂文件站 manifest publishes a SHA-256 for every asset; the
        /// GitHub release API does not, so an official artifact carries `null`
        /// and is only size-checked.
        ///
        /// @return lowercase-hex SHA-256, or `null` when the feed omitted it
        public @Nullable String getHash() { return hash; }
    }

    /**
     * Full constructor — preferred for new code.
     *
     * @param build       Mindustry build number (e.g. 146), or 0 if unknown
     * @param buildType   {@code stable} or {@code be} (or variant-specific tag)
     * @param variant     which upstream this version belongs to
     * @param downloadUrl direct asset URL (call {@link MirrorSelector#wrap} when fetching)
     * @param publishedAt release publish time; {@code null} if upstream omitted it
     * @param size        asset size in bytes, or 0 if unknown
     * @param tagName     upstream release tag verbatim (e.g. {@code v157.4} or {@code v2026.05.X34}); never {@code null}
     * @param fileName    asset file name (e.g. {@code Mindustry.jar}); never {@code null}
     */
    public MindustryRemoteVersion(int build,
                                  String buildType,
                                  VersionVariant variant,
                                  String downloadUrl,
                                  Instant publishedAt,
                                  long size,
                                  String tagName,
                                  String fileName) {
        this(build, buildType, variant, downloadUrl, publishedAt, size, tagName, fileName,
                Collections.emptyMap());
    }

    /** Full constructor with platform-specific artifacts. */
    public MindustryRemoteVersion(int build,
                                  String buildType,
                                  VersionVariant variant,
                                  String downloadUrl,
                                  Instant publishedAt,
                                  long size,
                                  String tagName,
                                  String fileName,
                                  Map<String, Artifact> artifacts) {
        this.build = build;
        this.buildType = buildType == null ? "" : buildType;
        this.variant = Objects.requireNonNull(variant, "variant");
        this.downloadUrl = Objects.requireNonNull(downloadUrl, "downloadUrl");
        this.publishedAt = publishedAt;
        this.size = Math.max(0, size);
        this.tagName = tagName == null ? "" : tagName;
        this.fileName = fileName == null ? "" : fileName;
        this.artifacts = artifacts == null ? Collections.emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<>(artifacts));
    }

    /** Backward-compatible constructor — older callers without tag / file name. */
    public MindustryRemoteVersion(int build,
                                  String buildType,
                                  VersionVariant variant,
                                  String downloadUrl,
                                  Instant publishedAt,
                                  long size) {
        this(build, buildType, variant, downloadUrl, publishedAt, size, "", "");
    }

    public int getBuild() { return build; }

    /// The GitHub release-notes body for this version.
    ///
    /// @return Markdown text, or an empty string when the feed provided none
    public String getReleaseNotes() {
        return releaseNotes == null ? "" : releaseNotes;
    }

    /// Attaches the GitHub release-notes body to this row.
    ///
    /// @param notes Markdown body from the release feed, or `null`
    /// @return this row, for fluent use inside feed builders
    public MindustryRemoteVersion withReleaseNotes(@Nullable String notes) {
        this.releaseNotes = notes == null || notes.isBlank() ? null : notes;
        return this;
    }

    /// Optional lowercase-hex SHA-256 digest for the universal asset, or `null`.
    public @Nullable String getSha256() {
        return sha256;
    }

    /// Attaches a lowercase-hex SHA-256 digest to this row.
    ///
    /// @param sha256 lowercase-hex SHA-256 (or `sha256:<hex>`), or `null`
    /// @return this row, for fluent use inside feed builders
    public MindustryRemoteVersion withSha256(@Nullable String sha256) {
        if (sha256 == null || sha256.isBlank()) {
            this.sha256 = null;
        } else {
            @Nullable String parsed = GitHubAsset.parseSha256Digest(sha256);
            this.sha256 = parsed != null ? parsed : sha256.trim().toLowerCase(java.util.Locale.ROOT);
        }
        return this;
    }

    public String getBuildType() { return buildType; }

    public VersionVariant getVariant() { return variant; }

    public String getDownloadUrl() { return downloadUrl; }

    public Instant getPublishedAt() { return publishedAt; }

    public long getSize() { return size; }

    public String getTagName() { return tagName; }

    public String getFileName() { return fileName; }

    /**
     * Selects the artifact for the current operating system. Legacy GitHub
     * rows without a platform map are exposed as one universal jar artifact.
     */
    public @Nullable Artifact getArtifactFor(OperatingSystem os) {
        if (artifacts != null && !artifacts.isEmpty()) {
            String key = os == OperatingSystem.FREEBSD ? "linux"
                    : os.getCheckedName();
            Artifact selected = artifacts.get(key);
            if (selected != null) return selected;
            return artifacts.get("universal");
        }
        return new Artifact("universal", downloadUrl, size, fileName, false, null, sha256);
    }

    /// Whether this row can be downloaded under `source`.
    ///
    /// Used to drop cached rows that were produced under a different tier —
    /// switching to "official only" must not leave a 像素工厂文件站 row in the
    /// list that can no longer be fetched.
    ///
    /// @param source tier currently in effect
    /// @return `true` when at least one artifact route is allowed
    public boolean isServableUnder(MindustryDownloadSource source) {
        if (artifacts != null && !artifacts.isEmpty()) {
            for (Artifact artifact : artifacts.values()) {
                if (source.allowsArtifactUrl(artifact.getDownloadUrl())) return true;
            }
            return false;
        }
        return source.allowsArtifactUrl(downloadUrl);
    }

    /** Best-effort human-readable identifier: tag if present, else "build N". */
    public String getDisplayVersion() {
        if (variant == VersionVariant.MINDUSTRY_X) {
            String mindustryX = MindustryVersionDisplay.buildLabel(variant, build, buildType, tagName, fileName);
            if (!mindustryX.isEmpty()) return mindustryX;
        }
        if (tagName != null && !tagName.isEmpty()) return tagName;
        if (build > 0) return "build " + build;
        return fileName != null && !fileName.isEmpty() ? fileName : "(unknown)";
    }

    @Override
    public String toString() {
        return "MindustryRemoteVersion{" + variant + " " + getDisplayVersion()
                + " (" + buildType + "), " + size + " bytes}";
    }
}
