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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import determination.xenon.mindustry.download.GitHubAsset;
import determination.xenon.task.FileDownloadTask.IntegrityCheck;
import determination.xenon.util.gson.JsonUtils;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;

/// One release offered by the update endpoint.
///
/// A GitHub release ships two interchangeable launchers: the portable `.jar`
/// (needs an installed Java 17+) and the Windows single-file `.exe`. The
/// record keeps both URLs so the updater can pick the artifact the current
/// build is actually able to start. Custom update endpoints may only provide
/// the jar.
public record RemoteVersion(UpdateChannel channel, String version,
                            @Nullable String jarUrl, @Nullable String executableUrl,
                            @Nullable String body, @Nullable IntegrityCheck integrityCheck,
                            boolean preview, boolean force, @Nullable IntegrityCheck executableCheck) {

    /// Compatibility constructor for releases with a jar checksum only.
    public RemoteVersion(UpdateChannel channel, String version, @Nullable String jarUrl,
                         @Nullable String executableUrl, @Nullable String body,
                         @Nullable IntegrityCheck integrityCheck, boolean preview, boolean force) {
        this(channel, version, jarUrl, executableUrl, body, integrityCheck, preview, force, null);
    }

    /// Never use a jar checksum for the Windows executable.
    public @Nullable IntegrityCheck integrityFor(Type type) {
        return type == Type.JAR ? integrityCheck : executableCheck;
    }

    /// Legacy endpoints can still announce versions for manual download.
    public boolean canAutoInstall(Type type) {
        IntegrityCheck expected = integrityFor(type);
        return expected != null && "SHA-256".equalsIgnoreCase(expected.algorithm())
                && expected.checksum().matches("[0-9a-fA-F]{64}") && isSecure(assetUrl(type));
    }

    static boolean isSecure(@Nullable String url) {
        if (url == null) return false;
        try {
            URI uri = URI.create(url);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static @Nullable IntegrityCheck digestOf(JsonObject asset) {
        String digest = asset.has("digest") && asset.get("digest").isJsonPrimitive()
                ? GitHubAsset.parseSha256Digest(asset.get("digest").getAsString()) : null;
        return digest == null ? null : new IntegrityCheck("SHA-256", digest);
    }

    /// Downloads and parses the update endpoint response.
    ///
    /// @param channel update channel that requested the check
    /// @param preview whether preview builds were requested
    /// @param url     update endpoint URL
    /// @return the parsed release
    /// @throws IOException when the endpoint is unreachable or its payload is invalid
    public static RemoteVersion fetch(UpdateChannel channel, boolean preview, String url) throws IOException {
        if (!isSecure(url)) throw new IOException("Update metadata requires HTTPS");
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(20)).header("Accept", "application/json").GET().build();
            HttpResponse<String> response = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .followRedirects(HttpClient.Redirect.NORMAL).build()
                    .send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) throw new IOException("Update metadata HTTP " + response.statusCode());
            return selectRelease(channel, preview, JsonUtils.fromNonNullJson(response.body(), JsonElement.class));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Update check interrupted", interrupted);
        } catch (JsonParseException | IllegalArgumentException | IllegalStateException e) {
            throw new IOException("Malformed response", e);
        }
    }

    /// GitHub returns releases newest first. Match the requested channel before
    /// accepting an asset. A custom endpoint may still return a single object.
    static RemoteVersion selectRelease(UpdateChannel channel, boolean preview, JsonElement document) throws IOException {
        if (document instanceof JsonObject single) return parse(channel, preview, single);
        if (!(document instanceof JsonArray releases)) throw new IOException("Invalid release list");
        for (JsonElement element : releases) {
            if (!(element instanceof JsonObject candidate) || flag(candidate, "draft")) continue;
            boolean accept = accepts(channel, preview, candidate);
            if (accept) return parse(channel, preview, candidate);
        }
        throw new IOException("No matching releases for " + channel);
    }

    /// Use the same channel filter for a singleton response and a release list.
    private static boolean accepts(UpdateChannel channel, boolean preview, JsonObject candidate) {
        String tag = text(candidate, "tag_name");
        if (tag == null || flag(candidate, "draft")) return false;
        boolean prerelease = flag(candidate, "prerelease");
        boolean nightly = tag.toLowerCase(Locale.ROOT).contains("nightly");
        return switch (channel) {
            case STABLE -> !nightly && (preview || !prerelease);
            case DEVELOPMENT -> !nightly && prerelease;
            case NIGHTLY -> nightly;
        };
    }

    private static @Nullable String text(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : null;
    }

    private static boolean flag(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsBoolean();
    }

    /// Parses one update endpoint payload.
    ///
    /// Supports the Xenon native schema
    /// (`{"version":"...","jar":"...","jarsha1":"...","force":bool}`) and the
    /// GitHub release schema (`tag_name` + `assets[]`).
    ///
    /// @param channel update channel that requested the check
    /// @param preview whether preview builds were requested
    /// @param response parsed JSON payload
    /// @return the parsed release
    /// @throws IOException when the payload does not describe a usable release
    static RemoteVersion parse(UpdateChannel channel, boolean preview, JsonObject response) throws IOException {
        // Xenon native schema (custom server): {"version":"...","jar":"...","jarsha1":"...","force":bool}
        String customVersion = text(response, "version");
        String customJar = text(response, "jar");
        if (customVersion != null && !customVersion.isBlank() && customJar != null && !customJar.isBlank()) {
            boolean sha256 = response.has("jarsha256");
            String hash = text(response, sha256 ? "jarsha256" : "jarsha1");
            IntegrityCheck check = hash == null ? null : new IntegrityCheck(sha256 ? "SHA-256" : "SHA-1", hash);
            return new RemoteVersion(channel, customVersion, customJar, null, null,
                    check, preview, flag(response, "force"));
        }

        String tag = text(response, "tag_name");
        if (tag != null && response.get("assets") instanceof JsonArray assets) {
            String version = tag.startsWith("v") ? tag.substring(1) : tag;
            if (!accepts(channel, preview, response))
                throw new IOException("Unexpected release channel: " + tag);
            if (version.isBlank()) throw new IOException("Missing release version");
            boolean isPrerelease = flag(response, "prerelease");
            String body = text(response, "body");

            String jarUrl = null;
            String executableUrl = null;
            IntegrityCheck jarDigest = null;
            IntegrityCheck exeDigest = null;
            for (JsonElement el : assets) {
                if (!(el instanceof JsonObject asset)) continue;
                String name = text(asset, "name");
                String downloadUrl = text(asset, "browser_download_url");
                if (name == null || downloadUrl == null || downloadUrl.isBlank()) continue;
                String lowerName = name.toLowerCase(Locale.ROOT);
                if (jarUrl == null && lowerName.endsWith(".jar")) {
                    jarUrl = downloadUrl;
                    jarDigest = digestOf(asset);
                } else if (executableUrl == null && lowerName.endsWith(".exe")) {
                    executableUrl = downloadUrl;
                    exeDigest = digestOf(asset);
                }
            }

            if (jarUrl != null || executableUrl != null) {
                return new RemoteVersion(channel, version, jarUrl, executableUrl, body,
                        jarDigest, isPrerelease, false, exeDigest);
            }
            throw new IOException("No .jar or .exe asset in GitHub release " + tag);
        }

        throw new IOException("Unrecognised update endpoint payload");
    }

    /// Returns the URL of the requested artifact, or `null` when the release
    /// does not ship that artifact.
    ///
    /// @param type artifact kind
    /// @return download URL or `null`
    public @Nullable String assetUrl(Type type) {
        return switch (type) {
            case JAR -> jarUrl;
            case EXE -> executableUrl;
        };
    }

    @Override
    public @NotNull String toString() {
        return "[" + version + " from " + (jarUrl != null ? jarUrl : executableUrl) + "]";
    }

    /// Severity level of an update release used to guide notification prominence.
    public enum Importance {
        NORMAL,
        IMPORTANT,
        CRITICAL
    }

    /// Determines the update importance from the `force` flag and release notes keywords.
    public Importance importance() {
        if (force) {
            return Importance.CRITICAL;
        }
        if (body != null && !body.isBlank()) {
            String lower = body.toLowerCase(Locale.ROOT);
            if (lower.contains("[critical]") || lower.contains("[security]")
                    || lower.contains("安全修复") || lower.contains("关键修复")) {
                return Importance.CRITICAL;
            }
            if (lower.contains("[important]") || lower.contains("重要修复")
                    || lower.contains("重要更新") || lower.contains("breaking")) {
                return Importance.IMPORTANT;
            }
        }
        return Importance.NORMAL;
    }

    /// Launcher artifact kinds published by a release.
    public enum Type {
        /// Portable launcher jar, needs an installed Java 17+.
        JAR,
        /// Windows single-file executable with a bundled runtime.
        EXE
    }
}
