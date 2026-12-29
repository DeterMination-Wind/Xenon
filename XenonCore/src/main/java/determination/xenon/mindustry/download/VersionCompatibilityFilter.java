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

import determination.xenon.mindustry.MindustryEra;
import determination.xenon.mindustry.VersionVariant;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.util.List;
import java.util.Locale;

/// Centralized compatibility filter for derivative Mindustry clients and
/// release assets across all supported {@link VersionVariant} families.
@NotNullByDefault
public final class VersionCompatibilityFilter {

    private VersionCompatibilityFilter() {}

    /// Filters remote versions for `variant` and `source`, dropping non-servable
    /// rows and non-desktop/auxiliary artifacts.
    public static @Unmodifiable List<MindustryRemoteVersion> filterForVariant(
            VersionVariant variant,
            MindustryDownloadSource source,
            List<MindustryRemoteVersion> candidates) {
        return candidates.stream()
                .filter(v -> v.getVariant() == variant)
                .filter(v -> v.isServableUnder(source))
                .filter(v -> isDesktopClientAsset(v.getFileName()))
                .toList();
    }

    /// Returns whether `assetName` looks like a desktop client game JAR/archive
    /// rather than a dedicated server JAR, Android APK, or checksum file.
    public static boolean isDesktopClientAsset(@Nullable String assetName) {
        if (assetName == null || assetName.isBlank()) {
            return true;
        }
        String lower = assetName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".apk") || lower.endsWith(".aab")
                || lower.endsWith(".sha256") || lower.endsWith(".sha512") || lower.endsWith(".asc")) {
            return false;
        }
        return !lower.contains("server-release") && !lower.startsWith("server-") && !lower.contains("-server.");
    }

    /// Returns whether an asset is an extra release attachment (server JAR, checksum, etc.)
    /// suitable for optional download from the version detail view.
    public static boolean isExtraReleaseAttachment(@Nullable String assetName) {
        if (assetName == null || assetName.isBlank()) {
            return false;
        }
        String lower = assetName.toLowerCase(Locale.ROOT);
        return lower.contains("server")
                || lower.endsWith(".sha256")
                || lower.endsWith(".sha512")
                || lower.endsWith(".md5")
                || lower.endsWith(".sig")
                || lower.endsWith(".asc");
    }

    /// Returns whether a mod's declared `minGameVersion` is compatible with the
    /// target instance build number (0 or blank means unconstrained).
    public static boolean isModCompatibleWithBuild(@Nullable String minGameVersion, int instanceBuild) {
        if (minGameVersion == null || minGameVersion.isBlank() || instanceBuild <= 0) {
            return true;
        }
        int required = parseMajorBuild(minGameVersion);
        return required <= 0 || instanceBuild >= required;
    }

    /// Returns whether `variant` and `build` support `MINDUSTRY_DATA_DIR` isolation.
    ///
    /// Legacy pre-v6 builds (build < 105 on Vanilla) do not honor `MINDUSTRY_DATA_DIR`.
    public static boolean supportsDataDirIsolation(VersionVariant variant, int build) {
        if (variant == VersionVariant.VANILLA && build > 0 && build < 105) {
            return false;
        }
        return MindustryEra.of(variant, build) != MindustryEra.V5;
    }

    /// Returns whether `variant` is a high-risk bleeding-edge/preview branch that
    /// should enforce or default to strict data-directory isolation.
    public static boolean isHighRiskBranch(VersionVariant variant) {
        return variant == VersionVariant.BE || variant == VersionVariant.MINDUSTRY_X;
    }

    private static int parseMajorBuild(String raw) {
        String trimmed = raw.trim();
        if (trimmed.startsWith("v") || trimmed.startsWith("V")) {
            trimmed = trimmed.substring(1);
        }
        int end = 0;
        while (end < trimmed.length() && Character.isDigit(trimmed.charAt(end))) {
            end++;
        }
        if (end == 0) {
            return 0;
        }
        try {
            return Integer.parseInt(trimmed.substring(0, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
