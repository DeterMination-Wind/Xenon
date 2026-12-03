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
import java.util.List;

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
                stars, issues, iconUrl, lastUpdated, dependencies, null, List.of());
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
    ///
    /// Most index entries leave this `null` and rely on [GitHubDirectInstaller]
    /// to resolve the latest release.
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

    /// Looks up a per-tag version entry matching `tag` (ignoring case and an
    /// optional leading `v` before digits).
    ///
    /// @param tag release tag to match, possibly `null`
    /// @return matching remote version entry, or `null` when absent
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

    /// Resolves the normalized `modType` for a specific release tag, falling
    /// back to the top-level `modType` when the tag has no explicit entry.
    ///
    /// @param tag release tag, possibly `null`
    /// @return normalized `modType` (`java`, `js`, `json`), or `null`
    public @Nullable String resolveModType(@Nullable String tag) {
        @Nullable MindustryModVersion.RemoteVersion matched = findVersion(tag);
        if (matched != null && matched.modType() != null) {
            return matched.modType();
        }
        return modType;
    }

    /// Resolves the normalized `modType` for a GitHub release using per-tag
    /// index metadata first, then asset inference (`.jar` -> `java`), and
    /// finally the mod's top-level `modType`.
    ///
    /// @param release GitHub release, possibly `null`
    /// @return normalized `modType` (`java`, `js`, `json`), or `null`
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

    /// Best-effort human-readable label: `displayName` when present, else
    /// `name`, else `repo`.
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
