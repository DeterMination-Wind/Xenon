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

import determination.xenon.mindustry.download.GitHubRelease;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Snapshot of one Mindustry mod entry as advertised by a remote mod
/// repository (typically the community `Anuken/mindustry-mods` index).
///
/// This is a UI-friendly DTO that mirrors the upstream schema rather than the
/// local [MindustryLocalMod] schema. All fields are best-effort because the
/// upstream JSON shape changes without notice and missing fields fall back to
/// defaults (`null` / `0` / empty list). The only field a caller can rely on
/// being non-null is [#getRepo()].
@NotNullByDefault
public final class MindustryRemoteMod {

    private static final Pattern MAJOR_BUILD = Pattern.compile("^(?:[vV]\\s*)?(\\d+)");

    /// One applicable Mindustry game version range declared in `gameVersionRanges`.
    ///
    /// @param from lower version bound (e.g. `"146"`, `"160.1"`), or `null` if unbounded below
    /// @param to   upper version bound (e.g. `"160"`, `"160.8"`), or `null` if unbounded above
    public record GameVersionRange(@Nullable String from, @Nullable String to) {

        /// Formats this range for display (e.g. `v146-v160`, `v154`, `v146+`, `<=v160`),
        /// or `null` when both bounds are blank.
        public @Nullable String format() {
            String f = stripLeadingV(from);
            String t = stripLeadingV(to);
            if (f.isEmpty() && t.isEmpty()) {
                return null;
            }
            if (!f.isEmpty() && !t.isEmpty()) {
                return f.equals(t) ? "v" + f : "v" + f + "-v" + t;
            }
            if (!f.isEmpty()) {
                return "v" + f + "+";
            }
            return "<=v" + t;
        }

        /// Checks whether `instanceBuild` falls inside this range.
        ///
        /// Returns `null` if either non-blank bound is unparseable (never widens a
        /// malformed bound to unbounded) or if both bounds are empty.
        ///
        /// @param instanceBuild build number of the selected instance
        /// @return `true` if compatible, `false` if incompatible, `null` if indeterminate
        public @Nullable Boolean matchesBuild(int instanceBuild) {
            if (instanceBuild <= 0) {
                return null;
            }
            boolean hasFrom = from != null && !from.isBlank();
            boolean hasTo = to != null && !to.isBlank();
            if (!hasFrom && !hasTo) {
                return null;
            }
            int minBuild = -1;
            int maxBuild = -1;
            if (hasFrom) {
                minBuild = parseMajorBuild(from);
                if (minBuild <= 0) {
                    return null;
                }
            }
            if (hasTo) {
                maxBuild = parseMajorBuild(to);
                if (maxBuild <= 0) {
                    return null;
                }
            }
            if (minBuild > 0 && instanceBuild < minBuild) {
                return Boolean.FALSE;
            }
            if (maxBuild > 0 && instanceBuild > maxBuild) {
                return Boolean.FALSE;
            }
            return Boolean.TRUE;
        }
    }

    /// Compatibility verdict of a mod against a specific Mindustry instance build.
    public enum BuildCompatibility {
        /// Mod declares bounds that include the instance build.
        COMPATIBLE,
        /// Mod declares bounds that exclude the instance build.
        INCOMPATIBLE,
        /// Instance build is unknown (`<= 0`) or mod declares no parseable bounds.
        UNKNOWN
    }

    private final @Nullable String name;
    private final @Nullable String displayName;
    private final @Nullable String author;
    private final @Nullable String description;
    private final @Nullable String repo;
    private final @Nullable String latestTag;
    private final @Nullable String downloadUrl;
    private final int stars;
    private final int issues;
    private final @Nullable String iconUrl;
    private final @Nullable Instant lastUpdated;
    private final @Unmodifiable List<String> dependencies;
    private final @Nullable String modType;
    private final @Unmodifiable List<MindustryModVersion.RemoteVersion> versions;
    private final @Nullable String minGameVersion;
    private final @Unmodifiable List<GameVersionRange> gameVersionRanges;
    private final long totalDownloads;

    /// Creates a remote mod snapshot without top-level or per-tag `modType` metadata.
    public MindustryRemoteMod(@Nullable String name,
                              @Nullable String displayName,
                              @Nullable String author,
                              @Nullable String description,
                              @Nullable String repo,
                              @Nullable String latestTag,
                              @Nullable String downloadUrl,
                              int stars,
                              int issues,
                              @Nullable String iconUrl,
                              @Nullable Instant lastUpdated,
                              @Nullable List<String> dependencies) {
        this(name, displayName, author, description, repo, latestTag, downloadUrl,
                stars, issues, iconUrl, lastUpdated, dependencies, null, List.of(),
                null, List.of(), 0L);
    }

    /// Creates a remote mod snapshot with optional top-level and per-tag `modType` metadata.
    public MindustryRemoteMod(@Nullable String name,
                              @Nullable String displayName,
                              @Nullable String author,
                              @Nullable String description,
                              @Nullable String repo,
                              @Nullable String latestTag,
                              @Nullable String downloadUrl,
                              int stars,
                              int issues,
                              @Nullable String iconUrl,
                              @Nullable Instant lastUpdated,
                              @Nullable List<String> dependencies,
                              @Nullable String modType,
                              @Nullable List<MindustryModVersion.RemoteVersion> versions) {
        this(name, displayName, author, description, repo, latestTag, downloadUrl,
                stars, issues, iconUrl, lastUpdated, dependencies, modType, versions,
                null, List.of(), 0L);
    }

    /// Creates a remote mod snapshot with full compatibility range and download metadata.
    public MindustryRemoteMod(@Nullable String name,
                              @Nullable String displayName,
                              @Nullable String author,
                              @Nullable String description,
                              @Nullable String repo,
                              @Nullable String latestTag,
                              @Nullable String downloadUrl,
                              int stars,
                              int issues,
                              @Nullable String iconUrl,
                              @Nullable Instant lastUpdated,
                              @Nullable List<String> dependencies,
                              @Nullable String modType,
                              @Nullable List<MindustryModVersion.RemoteVersion> versions,
                              @Nullable String minGameVersion,
                              @Nullable List<GameVersionRange> gameVersionRanges,
                              long totalDownloads) {
        this.name = name;
        this.displayName = displayName;
        this.author = author;
        this.description = description;
        this.repo = repo;
        this.latestTag = latestTag;
        this.downloadUrl = downloadUrl;
        this.stars = stars;
        this.issues = issues;
        this.iconUrl = iconUrl;
        this.lastUpdated = lastUpdated;
        this.dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
        this.modType = MindustryModVersion.normalizeModType(modType);
        this.versions = versions == null ? List.of() : List.copyOf(versions);
        this.minGameVersion = minGameVersion == null || minGameVersion.isBlank() ? null : minGameVersion.trim();
        this.gameVersionRanges = gameVersionRanges == null ? List.of() : List.copyOf(gameVersionRanges);
        this.totalDownloads = Math.max(0L, totalDownloads);
    }

    /// Internal mod identifier from the index, or `null`.
    public @Nullable String getName() {
        return name;
    }

    /// Author-supplied `displayName`; may be `null` or blank.
    public @Nullable String getDisplayName() {
        return displayName;
    }

    /// Author name, or `null`.
    public @Nullable String getAuthor() {
        return author;
    }

    /// Mod description, or `null`.
    public @Nullable String getDescription() {
        return description;
    }

    /// `owner/repo` on GitHub; never `null` when produced by a parser.
    public @Nullable String getRepo() {
        return repo;
    }

    /// Latest release tag if the index advertises one; may be `null`.
    public @Nullable String getLatestTag() {
        return latestTag;
    }

    /// Direct download URL when the index pre-resolves one.
    public @Nullable String getDownloadUrl() {
        return downloadUrl;
    }

    /// GitHub star count.
    public int getStars() {
        return stars;
    }

    /// GitHub open issue count.
    public int getIssues() {
        return issues;
    }

    /// Optional icon URL.
    public @Nullable String getIconUrl() {
        return iconUrl;
    }

    /// Optional last-updated timestamp.
    public @Nullable Instant getLastUpdated() {
        return lastUpdated;
    }

    /// Immutable list of declared mod dependencies.
    public @Unmodifiable List<String> getDependencies() {
        return dependencies;
    }

    /// Optional normalized top-level `modType` (`java`, `js`, or `json`), or `null`.
    public @Nullable String getModType() {
        return modType;
    }

    /// Immutable list of per-tag remote version entries parsed from the index.
    public @Unmodifiable List<MindustryModVersion.RemoteVersion> getVersions() {
        return versions;
    }

    /// Declared `minGameVersion` string from the index, or `null`.
    public @Nullable String getMinGameVersion() {
        return minGameVersion;
    }

    /// Declared compatible game version ranges from the index (possibly empty).
    public @Unmodifiable List<GameVersionRange> getGameVersionRanges() {
        return gameVersionRanges;
    }

    /// Total release asset downloads from the index, or `0` when unavailable.
    public long getTotalDownloads() {
        return totalDownloads;
    }

    /// Formats the applicable game version range for display in the mod browser,
    /// e.g. `v146-v160`, `v154`, or `v146+`, or `null` when unavailable.
    public @Nullable String formatGameVersionRange() {
        if (!gameVersionRanges.isEmpty()) {
            List<String> parts = new ArrayList<>(gameVersionRanges.size());
            for (GameVersionRange range : gameVersionRanges) {
                @Nullable String formatted = range.format();
                if (formatted != null && !formatted.isBlank()) {
                    parts.add(formatted);
                }
            }
            if (!parts.isEmpty()) {
                return String.join(", ", parts);
            }
        }
        if (minGameVersion != null && !minGameVersion.isBlank()) {
            String clean = stripLeadingV(minGameVersion);
            if (!clean.isEmpty()) {
                return "v" + clean + "+";
            }
        }
        return null;
    }

    /// Evaluates whether this mod is compatible with `instanceBuild`.
    public BuildCompatibility compatibilityWithBuild(int instanceBuild) {
        if (instanceBuild <= 0) {
            return BuildCompatibility.UNKNOWN;
        }
        if (!gameVersionRanges.isEmpty()) {
            boolean anyEvaluated = false;
            for (GameVersionRange range : gameVersionRanges) {
                @Nullable Boolean match = range.matchesBuild(instanceBuild);
                if (match == null) {
                    continue;
                }
                anyEvaluated = true;
                if (Boolean.TRUE.equals(match)) {
                    return BuildCompatibility.COMPATIBLE;
                }
            }
            if (anyEvaluated) {
                return BuildCompatibility.INCOMPATIBLE;
            }
        }
        if (minGameVersion != null && !minGameVersion.isBlank()) {
            int minBuild = parseMajorBuild(minGameVersion);
            if (minBuild > 0) {
                return instanceBuild >= minBuild
                        ? BuildCompatibility.COMPATIBLE
                        : BuildCompatibility.INCOMPATIBLE;
            }
        }
        return BuildCompatibility.UNKNOWN;
    }

    /// Formats a download count compactly (`412`, `4.1k`, `10k`, `1M`, `1.2M`),
    /// or returns `""` when `downloads <= 0`.
    public static String formatDownloads(long downloads) {
        if (downloads <= 0L) {
            return "";
        }
        if (downloads < 1_000L) {
            return Long.toString(downloads);
        }
        if (downloads >= 999_950L) {
            double millions = downloads / 1_000_000.0;
            String formatted = String.format(Locale.ROOT, "%.1f", millions);
            if (formatted.endsWith(".0")) {
                formatted = formatted.substring(0, formatted.length() - 2);
            }
            return formatted + "M";
        }
        double thousands = downloads / 1_000.0;
        if (thousands >= 10.0) {
            long rounded = Math.round(thousands);
            if (rounded >= 1000L) {
                return "1M";
            }
            return rounded + "k";
        }
        String formatted = String.format(Locale.ROOT, "%.1f", thousands);
        if (formatted.endsWith(".0")) {
            formatted = formatted.substring(0, formatted.length() - 2);
        }
        return formatted + "k";
    }

    /// Parses the leading major build integer from strings like `"146"`, `"v160.1"`, or `"v 146"`.
    public static int parseMajorBuild(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        Matcher m = MAJOR_BUILD.matcher(raw.trim());
        if (!m.find()) {
            return 0;
        }
        try {
            return Integer.parseInt(m.group(1));
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private static String stripLeadingV(@Nullable String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.charAt(0) == 'v' || trimmed.charAt(0) == 'V') {
            trimmed = trimmed.substring(1).trim();
        }
        return trimmed;
    }

    /// Looks up a per-tag version entry matching `tag`.
    public @Nullable MindustryModVersion.RemoteVersion findVersion(@Nullable String tag) {
        if (tag == null || tag.isBlank() || versions.isEmpty()) {
            return null;
        }
        for (MindustryModVersion.RemoteVersion version : versions) {
            if (version.tag().equalsIgnoreCase(tag.trim())) {
                return version;
            }
        }
        for (MindustryModVersion.RemoteVersion version : versions) {
            if (MindustryModVersion.tagsMatch(version.tag(), tag)) {
                return version;
            }
        }
        return null;
    }

    /// Resolves the normalized `modType` for a specific release tag.
    public @Nullable String resolveModType(@Nullable String tag) {
        @Nullable MindustryModVersion.RemoteVersion matched = findVersion(tag);
        if (matched != null && matched.modType() != null) {
            return matched.modType();
        }
        return modType;
    }

    /// Resolves the normalized `modType` for a GitHub release.
    public @Nullable String resolveModType(@Nullable GitHubRelease release) {
        if (release == null) {
            return modType;
        }
        @Nullable String tag = release.getTagName();
        if (tag == null || tag.isBlank()) {
            tag = release.getName();
        }
        @Nullable MindustryModVersion.RemoteVersion matched = findVersion(tag);
        if (matched != null && matched.modType() != null) {
            return matched.modType();
        }
        @Nullable String inferred = MindustryModVersion.inferModTypeFromRelease(release);
        if (inferred != null) {
            return inferred;
        }
        return modType;
    }

    /// Best-effort human-readable label: `displayName` when present, else `name`, else `repo`.
    public String displayName() {
        if (displayName != null && !displayName.isBlank()) return displayName;
        if (name != null && !name.isBlank()) return name;
        return repo == null ? "" : repo;
    }

    @Override
    public String toString() {
        return "MindustryRemoteMod{" + displayName()
                + ", repo=" + repo
                + ", stars=" + stars
                + (latestTag == null ? "" : ", tag=" + latestTag)
                + (modType == null ? "" : ", modType=" + modType)
                + '}';
    }
}
