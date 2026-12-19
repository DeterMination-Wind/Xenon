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
package determination.xenon.mindustry.uuid;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/// Selective preference copy between two Mindustry instances' `settings.bin`
/// files using a blacklist filter.
///
/// Copying preferences saves players from re-tuning audio, graphics, locale,
/// and keybinds when creating a fresh isolated instance, without leaking
/// player identity, per-instance mod toggles, or campaign progress:
///
/// - personal identity and server history keys from [SanitizedSettings];
/// - per-instance mod state flags (`mod-*-enabled`, `mod-*-failed`);
/// - campaign, planet, sector, and tech-tree progress keys (`sector-*`,
///   `unlock-*`, `content-*`, `req-*`, `campaign-*`, `serpulo-*`, `erekir-*`,
///   `planet-*`, `research-*`, `last-planet`, `last-sector`).
///
/// Writes delegate to [MindustrySettingsBin#putValuesOrThrow(Path, Map)] so
/// every copy inherits atomic staging, read-back verification, and recovery
/// backup synchronization.
@NotNullByDefault
public final class MindustrySettingsCopyService {

    /// Key prefixes that track campaign, planet, sector, or tech-tree progress.
    private static final @Unmodifiable List<String> CAMPAIGN_PREFIXES = List.of(
            "sector-",
            "unlock-",
            "content-",
            "req-",
            "campaign-",
            "serpulo-",
            "erekir-",
            "planet-",
            "research-"
    );

    /// Prefix shared by Mindustry mod runtime state keys.
    private static final String MOD_KEY_PREFIX = "mod-";

    /// Suffix for mod enable toggles (`mod-<name>-enabled`).
    private static final String MOD_ENABLED_SUFFIX = "-enabled";

    /// Suffix for mod load-failure flags (`mod-<name>-failed`).
    private static final String MOD_FAILED_SUFFIX = "-failed";

    private MindustrySettingsCopyService() {
    }

    /// Strategy for handling keys that already exist in the target instance.
    public enum CopyMode {
        /// Copy only eligible keys that are absent from the target instance.
        FILL_MISSING,
        /// Copy absent keys and overwrite existing keys whose value differs.
        OVERWRITE_EXISTING
    }

    /// Preview and execution summary of one selective settings copy.
    ///
    /// @param mode            selected conflict strategy
    /// @param addedKeys       eligible keys absent from the target that will be added
    /// @param overwrittenKeys eligible keys present in the target with a different value
    ///                        that will be overwritten (always empty for [CopyMode#FILL_MISSING])
    /// @param skippedKeys     eligible keys already present in the target that remain unchanged
    /// @param excludedKeys    source keys dropped by the blacklist filter
    /// @param entriesToWrite  exact entries to merge into the target `settings.bin`
    public record CopyPreview(
            CopyMode mode,
            @Unmodifiable List<String> addedKeys,
            @Unmodifiable List<String> overwrittenKeys,
            @Unmodifiable List<String> skippedKeys,
            @Unmodifiable List<String> excludedKeys,
            @Unmodifiable Map<String, Object> entriesToWrite) {

        /// Creates defensive unmodifiable copies of every collection.
        public CopyPreview {
            Objects.requireNonNull(mode, "mode");
            addedKeys = List.copyOf(addedKeys);
            overwrittenKeys = List.copyOf(overwrittenKeys);
            skippedKeys = List.copyOf(skippedKeys);
            excludedKeys = List.copyOf(excludedKeys);
            entriesToWrite = Collections.unmodifiableMap(new LinkedHashMap<>(entriesToWrite));
        }

        /// Number of keys that will be newly added.
        ///
        /// @return count of added keys
        public int addedCount() {
            return addedKeys.size();
        }

        /// Number of existing keys that will be overwritten.
        ///
        /// @return count of overwritten keys
        public int overwrittenCount() {
            return overwrittenKeys.size();
        }

        /// Number of eligible keys skipped because they already exist or match.
        ///
        /// @return count of skipped keys
        public int skippedCount() {
            return skippedKeys.size();
        }

        /// Number of source keys excluded by the blacklist.
        ///
        /// @return count of excluded keys
        public int excludedCount() {
            return excludedKeys.size();
        }

        /// Total number of keys that will be written (`added + overwritten`).
        ///
        /// @return count of keys to write
        public int totalChanges() {
            return entriesToWrite.size();
        }

        /// Whether applying this preview will modify the target `settings.bin`.
        ///
        /// @return `true` when at least one key will be added or overwritten
        public boolean hasChanges() {
            return !entriesToWrite.isEmpty();
        }
    }

    /// Whether a settings key is excluded by the cross-instance copy blacklist.
    ///
    /// @param key raw key from `settings.bin`
    /// @return `true` when the key must not be copied to another instance
    public static boolean isExcluded(String key) {
        Objects.requireNonNull(key, "key");
        return SanitizedSettings.isPersonal(key)
                || isModStateKey(key)
                || isCampaignProgressKey(key);
    }

    /// Whether a key stores per-instance mod enablement or failure state.
    ///
    /// @param key raw key from `settings.bin`
    /// @return `true` for `mod-*-enabled` and `mod-*-failed` keys
    public static boolean isModStateKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        if (!lower.startsWith(MOD_KEY_PREFIX)) {
            return false;
        }
        return (lower.endsWith(MOD_ENABLED_SUFFIX)
                && lower.length() > MOD_KEY_PREFIX.length() + MOD_ENABLED_SUFFIX.length())
                || (lower.endsWith(MOD_FAILED_SUFFIX)
                && lower.length() > MOD_KEY_PREFIX.length() + MOD_FAILED_SUFFIX.length());
    }

    /// Whether a key stores campaign, planet, sector, or tech-tree progress.
    ///
    /// @param key raw key from `settings.bin`
    /// @return `true` when the key belongs to campaign progress state
    public static boolean isCampaignProgressKey(String key) {
        String lower = key.toLowerCase(Locale.ROOT);
        if (lower.equals("turn") || lower.equals("utimei") || lower.equals("last-sector-save")
                || lower.equals("launch-resources-seq") || lower.startsWith("lastloadout-")
                || lower.startsWith("save-") || lower.matches(".+-s-[0-9]+-info")) return true;
        if ("last-planet".equals(lower)
                || "last-sector".equals(lower)
                || "lastplanet".equals(lower)) {
            return true;
        }
        if (lower.endsWith("-unlocked") || lower.endsWith("-seen")) {
            return true;
        }
        for (String prefix : CAMPAIGN_PREFIXES) {
            if (lower.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /// Computes a dry-run diff between two in-memory settings maps.
    ///
    /// @param sourceValues entries from the source instance
    /// @param targetValues entries currently in the target instance
    /// @param mode         whether existing target keys are preserved or overwritten
    /// @return structured preview containing key lists, counts, and entries to write
    public static CopyPreview preview(Map<String, Object> sourceValues,
                                      Map<String, Object> targetValues,
                                      CopyMode mode) {
        Objects.requireNonNull(sourceValues, "sourceValues");
        Objects.requireNonNull(targetValues, "targetValues");
        Objects.requireNonNull(mode, "mode");

        List<String> added = new ArrayList<>();
        List<String> overwritten = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> excluded = new ArrayList<>();
        Map<String, Object> toWrite = new LinkedHashMap<>();

        for (Map.Entry<String, Object> entry : sourceValues.entrySet()) {
            String key = entry.getKey();
            Object sourceVal = entry.getValue();
            if (isExcluded(key)) {
                excluded.add(key);
                continue;
            }
            if (!targetValues.containsKey(key)) {
                added.add(key);
                toWrite.put(key, copyValue(sourceVal));
            } else if (mode == CopyMode.OVERWRITE_EXISTING
                    && !deepEquals(targetValues.get(key), sourceVal)) {
                overwritten.add(key);
                toWrite.put(key, copyValue(sourceVal));
            } else {
                skipped.add(key);
            }
        }
        return new CopyPreview(mode, added, overwritten, skipped, excluded, toWrite);
    }

    /// Computes a dry-run diff between two instances' data directories.
    ///
    /// Both directories are read via [MindustrySettingsBin#readForUpdate(Path)]
    /// so missing files yield empty maps while unrecoverable corruption fails
    /// loudly instead of producing a misleading preview.
    ///
    /// @param sourceDataDir data directory of the source instance
    /// @param targetDataDir data directory of the target instance
    /// @param mode          whether existing target keys are preserved or overwritten
    /// @return structured preview of the copy
    /// @throws IOException when either instance's `settings.bin` is corrupt and unrecoverable
    public static CopyPreview preview(Path sourceDataDir,
                                      Path targetDataDir,
                                      CopyMode mode) throws IOException {
        Objects.requireNonNull(sourceDataDir, "sourceDataDir");
        Objects.requireNonNull(targetDataDir, "targetDataDir");
        Objects.requireNonNull(mode, "mode");

        LinkedHashMap<String, Object> sourceValues = MindustrySettingsBin.readForUpdate(sourceDataDir);
        LinkedHashMap<String, Object> targetValues = MindustrySettingsBin.readForUpdate(targetDataDir);
        return preview(sourceValues, targetValues, mode);
    }

    /// Copies eligible preferences from `sourceDataDir` into `targetDataDir`.
    ///
    /// When the preview contains at least one change, the target's existing
    /// `settings.bin` is snapshotted via [MindustrySettingsBackups#backup(Path)]
    /// before [MindustrySettingsBin#putValuesOrThrow(Path, Map)] atomically
    /// writes, verifies, and mirrors the merged entries.
    ///
    /// @param sourceDataDir data directory of the source instance
    /// @param targetDataDir data directory of the target instance
    /// @param mode          whether existing target keys are preserved or overwritten
    /// @return preview describing the exact keys added, overwritten, skipped, and excluded
    /// @throws IOException when reading, backing up, or writing `settings.bin` fails
    public static CopyPreview copy(Path sourceDataDir,
                                   Path targetDataDir,
                                   CopyMode mode) throws IOException {
        CopyPreview result = preview(sourceDataDir, targetDataDir, mode);
        if (result.hasChanges()) {
            MindustrySettingsBackups.backup(targetDataDir);
            MindustrySettingsBin.putValuesOrThrow(targetDataDir, result.entriesToWrite());
        }
        return result;
    }

    /// Clones mutable `byte[]` values so previews stay isolated from callers.
    private static Object copyValue(Object value) {
        return value instanceof byte[] bytes ? bytes.clone() : value;
    }

    /// Array-aware equality so `byte[]` settings compare by content.
    private static boolean deepEquals(@Nullable Object first, @Nullable Object second) {
        if (first instanceof byte[] left && second instanceof byte[] right) {
            return Arrays.equals(left, right);
        }
        return Objects.equals(first, second);
    }
}
