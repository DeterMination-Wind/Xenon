/*
 * Xenon Launcher
 * Copyright (C) 2020-2026  Xenon contributors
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
package determination.xenon.upgrade;

import javafx.application.Platform;
import javafx.beans.binding.Bindings;
import javafx.beans.binding.BooleanBinding;
import javafx.beans.property.*;
import javafx.beans.value.ObservableBooleanValue;
import determination.xenon.Metadata;
import determination.xenon.util.io.NetworkUtils;
import determination.xenon.util.versioning.VersionNumber;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static determination.xenon.setting.ConfigHolder.config;
import static determination.xenon.util.Lang.*;
import static determination.xenon.util.logging.Logger.LOG;

public final class UpdateChecker {
    private UpdateChecker() {
    }

    private static final ObjectProperty<RemoteVersion> latestVersion = new SimpleObjectProperty<>();
    private static final BooleanBinding outdated = Bindings.createBooleanBinding(
            () -> {
                RemoteVersion latest = latestVersion.get();
                if (latest == null || isDevelopmentVersion(Metadata.VERSION) || isSkipped(latest)) {
                    return false;
                } else if (latest.force()
                        || Metadata.isNightly()
                        || latest.channel() == UpdateChannel.NIGHTLY
                        || latest.channel() != UpdateChannel.getChannel()) {
                    return !latest.version().equals(Metadata.VERSION);
                } else {
                    return VersionNumber.compare(Metadata.VERSION, latest.version()) < 0;
                }
            },
            latestVersion, config().skippedUpdateVersionProperty());
    private static final AtomicLong generation = new AtomicLong();
    private static final ReadOnlyObjectWrapper<Status> status = new ReadOnlyObjectWrapper<>(Status.UNCHECKED);

    /// An unsuccessful check never implies that the launcher is current.
    public enum Status { UNCHECKED, CHECKING, OFFLINE, FAILED, CHECKED }

    /// Current check result, shared by all settings views.
    public static ReadOnlyObjectProperty<Status> statusProperty() {
        return status.getReadOnlyProperty();
    }

    private static final ReadOnlyBooleanWrapper checkingUpdate = new ReadOnlyBooleanWrapper(false);

    public static void init() {
        requestCheckUpdate(UpdateChannel.getChannel(), config().isAcceptPreviewUpdate());
    }

    public static RemoteVersion getLatestVersion() {
        return latestVersion.get();
    }

    public static ReadOnlyObjectProperty<RemoteVersion> latestVersionProperty() {
        return latestVersion;
    }

    /// Returns `true` when the user opted to skip this non-critical update version.
    public static boolean isSkipped(RemoteVersion version) {
        if (version.force() || version.importance() == RemoteVersion.Importance.CRITICAL) {
            return false;
        }
        String skipped = config().getSkippedUpdateVersion();
        return skipped != null && !skipped.isBlank() && skipped.equals(version.version());
    }

    /// Marks the given version as skipped so non-critical update prompts stay quiet.
    public static void skipVersion(String version) {
        config().setSkippedUpdateVersion(version);
    }

    public static boolean isOutdated() {
        return outdated.get();
    }

    public static ObservableBooleanValue outdatedProperty() {
        return outdated;
    }

    public static boolean isCheckingUpdate() {
        return checkingUpdate.get();
    }

    public static ReadOnlyBooleanProperty checkingUpdateProperty() {
        return checkingUpdate.getReadOnlyProperty();
    }

    private static RemoteVersion checkUpdate(UpdateChannel channel, boolean preview) throws IOException {
        var query = new LinkedHashMap<String, String>();
        query.put("version", Metadata.VERSION);
        query.put("channel", preview ? channel.channelName + "-preview" : channel.channelName);

        String endpoint = Metadata.XENON_UPDATE_URL;
        if (System.getProperty("xenon.update_source.override") == null
                && endpoint.endsWith("/releases/latest") && (preview || channel != UpdateChannel.STABLE)) {
            endpoint = endpoint.substring(0, endpoint.length() - "/latest".length());
            query.put("per_page", "100");
        }
        String url = NetworkUtils.withQuery(endpoint, query);
        return RemoteVersion.fetch(channel, preview, url);
    }

    private static boolean isDevelopmentVersion(String version) {
        return version.contains("@") || // eg. @develop@
                version.contains("SNAPSHOT"); // eg. 3.5.SNAPSHOT
    }

    public static void requestCheckUpdate(UpdateChannel channel, boolean preview) {
        long request = generation.incrementAndGet();
        Platform.runLater(() -> {
            if (request != generation.get()) return;
            checkingUpdate.set(true);
            status.set(Status.CHECKING);
            latestVersion.set(null);
            thread(() -> {
                try {
                    RemoteVersion result = checkUpdate(channel, preview);
                    Platform.runLater(() -> finish(request, result, Status.CHECKED));
                } catch (IOException | RuntimeException failure) {
                    LOG.warning("Failed to check for update", failure);
                    Status state = failure instanceof java.net.ConnectException
                            || failure instanceof java.net.UnknownHostException
                            || failure instanceof java.net.http.HttpTimeoutException
                            ? Status.OFFLINE : Status.FAILED;
                    Platform.runLater(() -> finish(request, null, state));
                }
            }, "Update Checker", true);
        });
    }

    private static void finish(long request, @org.jetbrains.annotations.Nullable RemoteVersion result, Status state) {
        if (request != generation.get()) return;
        latestVersion.set(result);
        status.set(state);
        checkingUpdate.set(false);
    }
}
