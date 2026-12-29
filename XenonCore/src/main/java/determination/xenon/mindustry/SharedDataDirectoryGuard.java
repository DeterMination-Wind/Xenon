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

import determination.xenon.mindustry.download.VersionCompatibilityFilter;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Properties;

/// Guards shared Mindustry data directories against accidental cross-version
/// upgrades/downgrades and enforces isolation warnings for high-risk branches
/// such as Bleeding Edge (`BE`).
///
/// Explicitly distinguishes between:
/// - {@link SharingReason#ACTIVE_SHARED_DIR}: the instance intentionally uses
///   `GLOBAL` or a shared `CUSTOM` data directory; and
/// - {@link SharingReason#LEGACY_NO_DATA_DIR_OVERRIDE}: an older build that
///   ignores `MINDUSTRY_DATA_DIR` and therefore cannot be isolated.
@NotNullByDefault
public final class SharedDataDirectoryGuard {

    /// Marker filename stored inside a data directory to track the last launched build.
    public static final String MARKER_FILE = ".xenon-last-build.properties";

    /// Classification of the launch safety check.
    public enum Status {
        SAFE,
        BE_ISOLATION_REQUIRED,
        SHARED_UPGRADE_RISK,
        SHARED_DOWNGRADE_RISK
    }

    /// Explains why the instance is sharing a data directory.
    public enum SharingReason {
        NONE,
        ACTIVE_SHARED_DIR,
        LEGACY_NO_DATA_DIR_OVERRIDE
    }

    /// Recorded snapshot of the last version that wrote to a data directory.
    public record LastLaunchRecord(
            String versionId,
            VersionVariant variant,
            int build
    ) {}

    /// Result of assessing whether launching `target` against `dataDir` risks save corruption.
    public record GuardAssessment(
            Status status,
            SharingReason sharingReason,
            @Nullable LastLaunchRecord previous,
            MindustryVersion target
    ) {
        /// Returns `true` when the launcher should intercept with a confirmation dialog.
        public boolean requiresPrompt() {
            return status != Status.SAFE;
        }
    }

    private SharedDataDirectoryGuard() {}

    /// Evaluates whether launching `version` with `dataDir` requires a protection prompt.
    public static GuardAssessment assess(MindustryVersion version, Path dataDir) {
        boolean supportsIsolation = VersionCompatibilityFilter.supportsDataDirIsolation(
                version.getVariant(), version.getBuild());
        boolean isShared = version.getDataDirPolicy() != DataDirectoryPolicy.ISOLATED || !supportsIsolation;
        SharingReason reason = !isShared
                ? SharingReason.NONE
                : (supportsIsolation ? SharingReason.ACTIVE_SHARED_DIR : SharingReason.LEGACY_NO_DATA_DIR_OVERRIDE);

        @Nullable LastLaunchRecord previous = readLastLaunch(dataDir);

        if (version.getVariant() == VersionVariant.BE && version.getDataDirPolicy() == DataDirectoryPolicy.GLOBAL) {
            return new GuardAssessment(Status.BE_ISOLATION_REQUIRED, reason, previous, version);
        }

        if (!isShared || previous == null) {
            return new GuardAssessment(Status.SAFE, reason, previous, version);
        }

        int prevBuild = previous.build();
        int nextBuild = version.getBuild();
        boolean branchChanged = previous.variant() != version.getVariant();

        if (prevBuild > 0 && nextBuild > 0) {
            if (nextBuild < prevBuild || (previous.variant() == VersionVariant.BE && version.getVariant() != VersionVariant.BE)) {
                return new GuardAssessment(Status.SHARED_DOWNGRADE_RISK, reason, previous, version);
            }
            if (nextBuild > prevBuild || branchChanged) {
                return new GuardAssessment(Status.SHARED_UPGRADE_RISK, reason, previous, version);
            }
        } else if (branchChanged) {
            return new GuardAssessment(Status.SHARED_UPGRADE_RISK, reason, previous, version);
        }

        return new GuardAssessment(Status.SAFE, reason, previous, version);
    }

    /// Records the version that is about to launch against `dataDir`.
    public static void recordLaunch(MindustryVersion version, Path dataDir) {
        try {
            Files.createDirectories(dataDir);
            Properties props = new Properties();
            props.setProperty("versionId", version.getId() == null ? "" : version.getId());
            props.setProperty("variant", version.getVariant().name());
            props.setProperty("build", Integer.toString(version.getBuild()));
            Path marker = dataDir.resolve(MARKER_FILE);
            try (OutputStream out = Files.newOutputStream(marker,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                props.store(out, "Xenon shared data directory guard");
            }
        } catch (IOException e) {
            Logger.LOG.debug("Could not write shared data guard marker in " + dataDir + ": " + e.getMessage());
        }
    }

    /// Reads the last launch marker from `dataDir`, or `null` if none exists or it is unreadable.
    public static @Nullable LastLaunchRecord readLastLaunch(Path dataDir) {
        Path marker = dataDir.resolve(MARKER_FILE);
        if (!Files.isRegularFile(marker)) {
            return null;
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(marker)) {
            props.load(in);
            String versionId = props.getProperty("versionId", "");
            VersionVariant variant = VersionVariant.valueOf(
                    props.getProperty("variant", VersionVariant.CUSTOM.name()));
            int build = Integer.parseInt(props.getProperty("build", "0"));
            return new LastLaunchRecord(versionId, variant, build);
        } catch (IOException | IllegalArgumentException e) {
            return null;
        }
    }
}
