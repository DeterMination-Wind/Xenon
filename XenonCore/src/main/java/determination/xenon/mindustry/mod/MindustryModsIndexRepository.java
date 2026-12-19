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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import determination.xenon.mindustry.download.MirrorSelector;
import determination.xenon.mindustry.download.MindustryDownloadSource;
import determination.xenon.util.io.NetworkUtils;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/// Parser for the community-maintained `Anuken/mindustry-mods` index.
///
/// The index is a single JSON array served from `raw.githubusercontent.com`.
/// Every field is parsed defensively so schema drift or missing per-tag
/// metadata falls back to defaults rather than aborting the whole listing.
///
/// Successful refreshes are persisted to `<cacheRoot>/mods/community-index.json`;
/// if the next refresh fails, the on-disk copy is replayed.
@NotNullByDefault
public final class MindustryModsIndexRepository {

    /// Upstream URL of the self-maintained Xenon mod index (`DeterMination-Wind/mindustry-mod-index`).
    public static final String INDEX_URL =
            "https://raw.githubusercontent.com/DeterMination-Wind/mindustry-mod-index/main/data/index-full.json";

    /// Pre-cached copy of the index on the project mirror.
    public static final String MIRROR_INDEX_URL =
            "http://play.mindustry.men/github/raw/DeterMination-Wind/mindustry-mod-index/main/data/index-full.json";

    /// Legacy fallback index (`Anuken/MindustryMods`) used if the primary index is unreachable.
    public static final String FALLBACK_INDEX_URL =
            "https://raw.githubusercontent.com/Anuken/MindustryMods/master/mods.json";

    /// Pre-cached copy of the legacy index on the project mirror.
    public static final String LEGACY_MIRROR_INDEX_URL =
            "http://play.mindustry.men/github/repos/Anuken/mindustry-mods/mods.json";

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(30);

    private final HttpClient http;
    private final MirrorSelector mirror;
    private final @Nullable Path cacheFile;
    private final @Nullable Path cacheRoot;
    private final boolean official = officialOnly();

    private static boolean officialOnly() {
        return MindustryDownloadSource.current() == MindustryDownloadSource.OFFICIAL_ONLY;
    }


    /// Snapshot of the most recent successful refresh; never `null`.
    private volatile List<MindustryRemoteMod> snapshot = Collections.emptyList();

    /// Lower-cased `name` -> entry, kept in sync with [#snapshot].
    private volatile Map<String, MindustryRemoteMod> byName = Collections.emptyMap();

    /// Creates a repository backed by the default [MirrorSelector].
    ///
    /// @param cacheRoot launcher caches root; may be `null` to disable on-disk caching
    public MindustryModsIndexRepository(@Nullable Path cacheRoot) {
        this(cacheRoot, MirrorSelector.getInstance());
    }

    /// Creates a repository with an explicit [MirrorSelector] (for tests/mocks).
    ///
    /// @param cacheRoot launcher caches root; may be `null` to disable on-disk caching
    /// @param mirror    mirror selector for upstream index fetches
    public MindustryModsIndexRepository(@Nullable Path cacheRoot, MirrorSelector mirror) {
        this.mirror = Objects.requireNonNull(mirror, "mirror");
        this.cacheRoot = cacheRoot;
        this.cacheFile = cacheRoot == null
                ? null
                : cacheRoot.resolve("mods").resolve(official ? "official-index.json" : "community-index.json");
        this.http = HttpClient.newBuilder()
                .followRedirects(official ? HttpClient.Redirect.NEVER : HttpClient.Redirect.NORMAL)
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
    }

    /// Fetches and parses the latest remote index, falling back to cache on error.
    public List<MindustryRemoteMod> refresh() throws IOException {
        if (!official && officialOnly()) {
            return new MindustryModsIndexRepository(cacheRoot, mirror).refresh();
        }
        String body;
        @Nullable IOException networkError = null;
        try {
            body = fetch();
        } catch (IOException e) {
            networkError = e;
            body = readCachedBody();
            if (body == null) throw e;
            Logger.LOG.warning("Failed to fetch mindustry-mods index, serving cached copy: " + e.getMessage());
        }

        List<MindustryRemoteMod> parsed;
        try {
            parsed = parse(body);
        } catch (JsonSyntaxException e) {
            @Nullable String cached = readCachedBody();
            if (cached != null && !cached.equals(body)) {
                Logger.LOG.warning("mindustry-mods index parse failed, replaying cache: " + e.getMessage());
                parsed = parse(cached);
            } else {
                throw new IOException("Malformed mindustry-mods index: " + e.getMessage(), e);
            }
        }

        if (networkError == null) {
            writeCache(body);
        }
        publish(parsed);
        return parsed;
    }

    /// Looks up a mod by internal name or `owner/repo` (case-insensitive).
    public Optional<MindustryRemoteMod> findByName(@Nullable String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        String key = name.toLowerCase(Locale.ROOT);
        @Nullable MindustryRemoteMod direct = byName.get(key);
        if (direct != null) return Optional.of(direct);
        for (MindustryRemoteMod m : snapshot) {
            if (m.getRepo() != null && m.getRepo().equalsIgnoreCase(name)) {
                return Optional.of(m);
            }
        }
        return Optional.empty();
    }

    /// Most recent snapshot without triggering a refresh.
    public List<MindustryRemoteMod> currentSnapshot() {
        return snapshot;
    }

    /// Loads the on-disk cache synchronously without touching the network.
    public List<MindustryRemoteMod> loadCache() {
        if (!official && officialOnly()) {
            return new MindustryModsIndexRepository(cacheRoot, mirror).loadCache();
        }
        @Nullable String body = readCachedBody();
        if (body == null || body.isEmpty()) return Collections.emptyList();
        try {
            List<MindustryRemoteMod> parsed = parse(body);
            publish(parsed);
            return parsed;
        } catch (RuntimeException e) {
            Logger.LOG.warning("Failed to parse cached mod index: " + e.getMessage());
            return Collections.emptyList();
        }
    }

    // ------------------------------------------------------------------
    // Networking
    // ------------------------------------------------------------------

    private String fetch() throws IOException {
        @Nullable IOException lastError = null;
        for (URI uri : fetchCandidates()) {
            if (!official && officialOnly()) throw new IOException("Mod source policy changed");
            try {
                return fetch(uri);
            } catch (IOException e) {
                if (lastError == null) lastError = e;
                Logger.LOG.warning("mindustry-mods index source failed (" + uri.getHost()
                        + "): " + e.getMessage());
            }
        }
        throw lastError == null ? new IOException("No mod index source available") : lastError;
    }

    /// Index URLs tried in order: the project mirror's cached copy first (reachable
    /// through the IP rewrite), then whichever GitHub mirror the selector picked, then
    /// the upstream raw URL. Duplicates are dropped so `DIRECT` selection does not
    /// request the same URL twice.
    private List<URI> fetchCandidates() {
        if (official || officialOnly()) return List.of(URI.create(INDEX_URL), URI.create(FALLBACK_INDEX_URL));
        Set<URI> uris = new LinkedHashSet<>();
        uris.add(NetworkUtils.resolvePlayMirrorIp(URI.create(MIRROR_INDEX_URL)));
        uris.add(URI.create(mirror.wrap(INDEX_URL)));
        uris.add(URI.create(INDEX_URL));
        uris.add(NetworkUtils.resolvePlayMirrorIp(URI.create(LEGACY_MIRROR_INDEX_URL)));
        uris.add(URI.create(mirror.wrap(FALLBACK_INDEX_URL)));
        uris.add(URI.create(FALLBACK_INDEX_URL));
        return List.copyOf(uris);
    }

    private String fetch(URI uri) throws IOException {
        HttpRequest req = HttpRequest.newBuilder(uri)
                .GET()
                .timeout(READ_TIMEOUT)
                .header("Accept", "application/json")
                .header("User-Agent", "Xenon-Launcher")
                .build();
        HttpResponse<String> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted contacting " + uri, e);
        }
        if (resp.statusCode() / 100 != 2) {
            throw new IOException("HTTP " + resp.statusCode() + " from " + uri);
        }
        return resp.body();
    }

    private @Nullable String readCachedBody() {
        if (cacheFile == null || !Files.isRegularFile(cacheFile)) return null;
        try {
            return Files.readString(cacheFile, StandardCharsets.UTF_8);
        } catch (IOException e) {
            Logger.LOG.warning("Failed to read cached mindustry-mods index: " + e.getMessage());
            return null;
        }
    }

    private void writeCache(String body) {
        if (cacheFile == null) return;
        try {
            @Nullable Path parent = cacheFile.getParent();
            if (parent != null) Files.createDirectories(parent);
            Files.writeString(cacheFile, body, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE);
        } catch (IOException e) {
            Logger.LOG.warning("Failed to persist mindustry-mods index cache: " + e.getMessage());
        }
    }

    private void publish(List<MindustryRemoteMod> parsed) {
        Map<String, MindustryRemoteMod> map = new HashMap<>(parsed.size() * 2);
        for (MindustryRemoteMod m : parsed) {
            if (m.getName() != null && !m.getName().isBlank()) {
                map.putIfAbsent(m.getName().toLowerCase(Locale.ROOT), m);
            }
        }
        this.snapshot = List.copyOf(parsed);
        this.byName = Collections.unmodifiableMap(map);
    }

    // ------------------------------------------------------------------
    // Parsing
    // ------------------------------------------------------------------

    /// Parses a raw community mod index JSON payload. Visible for tests / fixtures.
    static List<MindustryRemoteMod> parse(String json) {
        JsonElement root = JsonParser.parseString(json);
        if (!root.isJsonArray()) {
            // Some forks wrap the array in {"mods":[...]}.
            if (root.isJsonObject() && root.getAsJsonObject().has("mods")
                    && root.getAsJsonObject().get("mods").isJsonArray()) {
                root = root.getAsJsonObject().get("mods");
            } else {
                return Collections.emptyList();
            }
        }
        JsonArray arr = root.getAsJsonArray();
        List<MindustryRemoteMod> out = new ArrayList<>(arr.size());
        for (JsonElement el : arr) {
            if (el == null || !el.isJsonObject()) continue;
            try {
                @Nullable MindustryRemoteMod mod = parseEntry(el.getAsJsonObject());
                if (mod != null) out.add(mod);
            } catch (RuntimeException e) {
                Logger.LOG.log(System.Logger.Level.DEBUG,
                        "Skipping malformed mindustry-mods entry: " + e.getMessage());
            }
        }
        return out;
    }

    private static @Nullable MindustryRemoteMod parseEntry(JsonObject obj) {
        @Nullable String repo = string(obj, "repo");
        if (repo == null || repo.isBlank()) {
            // An entry without a repo is unusable — every install path
            // resolves through GitHub.
            return null;
        }
        @Nullable String name = string(obj, "name");
        @Nullable String displayName = string(obj, "displayName");
        @Nullable String author = string(obj, "author");
        @Nullable String description = string(obj, "description");
        @Nullable JsonObject latestRelease = obj.has("latestRelease") && obj.get("latestRelease").isJsonObject()
                ? obj.getAsJsonObject("latestRelease")
                : null;
        @Nullable String latestTag = firstNonBlank(
                firstNonBlank(string(obj, "latestTag"), latestRelease == null ? null : string(latestRelease, "tag")),
                string(obj, "version"));
        @Nullable String downloadUrl = firstNonBlank(
                firstNonBlank(string(obj, "downloadUrl"), string(obj, "download")),
                latestRelease == null ? null : string(latestRelease, "downloadUrl"));
        int stars = intValue(obj, "stars", 0);
        int issues = intValue(obj, "issues", 0);
        @Nullable String iconUrl = firstNonBlank(string(obj, "icon"), string(obj, "iconUrl"));
        @Nullable Instant lastUpdated = firstNonNull(
                instant(obj, "lastUpdated"),
                firstNonNull(instant(obj, "releaseUpdatedAt"), instant(obj, "commitUpdatedAt")));
        List<String> dependencies = stringArray(obj, "dependencies");
        @Nullable String modType = parseModType(obj);
        List<MindustryModVersion.RemoteVersion> versions = parseVersions(obj);
        @Nullable String minGameVersion = string(obj, "minGameVersion");
        List<MindustryRemoteMod.GameVersionRange> gameVersionRanges = parseGameVersionRanges(obj);
        long totalDownloads = longValue(obj, "totalDownloads", 0L);
        return new MindustryRemoteMod(name, displayName, author, description,
                repo, latestTag, downloadUrl, stars, issues, iconUrl,
                lastUpdated, dependencies, modType, versions,
                minGameVersion, gameVersionRanges, totalDownloads);
    }

    private static List<MindustryRemoteMod.GameVersionRange> parseGameVersionRanges(JsonObject obj) {
        if (!obj.has("gameVersionRanges") || !obj.get("gameVersionRanges").isJsonArray()) {
            return List.of();
        }
        JsonArray arr = obj.getAsJsonArray("gameVersionRanges");
        List<MindustryRemoteMod.GameVersionRange> ranges = new ArrayList<>(arr.size());
        for (JsonElement el : arr) {
            if (el == null || !el.isJsonObject()) {
                continue;
            }
            JsonObject item = el.getAsJsonObject();
            @Nullable String from = string(item, "from");
            @Nullable String to = string(item, "to");
            if ((from != null && !from.isBlank()) || (to != null && !to.isBlank())) {
                ranges.add(new MindustryRemoteMod.GameVersionRange(from, to));
            }
        }
        return ranges;
    }

    private static long longValue(JsonObject obj, String key, long fallback) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return fallback;
        }
        try {
            return obj.get(key).getAsLong();
        } catch (RuntimeException ignored) {
            return fallback;
        }
    }

    /// Parses a normalized `modType` from an object, accepting `modType`, `type`,
    /// or the legacy `"java": true` boolean flag.
    private static @Nullable String parseModType(JsonObject obj) {
        @Nullable String explicit = MindustryModVersion.normalizeModType(string(obj, "modType"));
        if (explicit == null) {
            explicit = MindustryModVersion.normalizeModType(string(obj, "type"));
        }
        if (explicit != null) {
            return explicit;
        }
        if (Boolean.TRUE.equals(boolValue(obj, "java"))) {
            return MindustryModVersion.MOD_TYPE_JAVA;
        }
        return null;
    }

    /// Parses optional per-tag version entries from `versions`, `releases`,
    /// `tags`, or `tagModTypes`.
    private static List<MindustryModVersion.RemoteVersion> parseVersions(JsonObject obj) {
        for (String key : List.of("versions", "releases", "tags", "tagModTypes")) {
            if (!obj.has(key) || obj.get(key).isJsonNull()) {
                continue;
            }
            JsonElement el = obj.get(key);
            if (el.isJsonArray()) {
                List<MindustryModVersion.RemoteVersion> parsed = parseVersionsArray(el.getAsJsonArray());
                if (!parsed.isEmpty()) {
                    return parsed;
                }
            } else if (el.isJsonObject()) {
                List<MindustryModVersion.RemoteVersion> parsed = parseVersionsMap(el.getAsJsonObject());
                if (!parsed.isEmpty()) {
                    return parsed;
                }
            }
        }
        return Collections.emptyList();
    }

    private static List<MindustryModVersion.RemoteVersion> parseVersionsArray(JsonArray arr) {
        List<MindustryModVersion.RemoteVersion> out = new ArrayList<>(arr.size());
        for (JsonElement item : arr) {
            if (item == null || !item.isJsonObject()) {
                continue;
            }
            JsonObject versionObj = item.getAsJsonObject();
            @Nullable String tag = firstNonBlank(
                    string(versionObj, "tag"),
                    firstNonBlank(string(versionObj, "tagName"), string(versionObj, "version")));
            if (tag == null || tag.isBlank()) {
                continue;
            }
            @Nullable String downloadUrl = firstNonBlank(
                    string(versionObj, "downloadUrl"), string(versionObj, "download"));
            @Nullable Instant publishedAt = firstNonNull(
                    instant(versionObj, "publishedAt"),
                    firstNonNull(instant(versionObj, "published_at"), instant(versionObj, "date")));
            @Nullable String modType = parseModType(versionObj);
            out.add(new MindustryModVersion.RemoteVersion(tag, downloadUrl, publishedAt, modType));
        }
        return out;
    }

    private static List<MindustryModVersion.RemoteVersion> parseVersionsMap(JsonObject map) {
        List<MindustryModVersion.RemoteVersion> out = new ArrayList<>(map.size());
        for (Map.Entry<String, JsonElement> entry : map.entrySet()) {
            String tag = entry.getKey();
            JsonElement value = entry.getValue();
            if (tag == null || tag.isBlank() || value == null || value.isJsonNull()) {
                continue;
            }
            if (value.isJsonPrimitive()) {
                @Nullable String modType = MindustryModVersion.normalizeModType(safeString(value));
                out.add(new MindustryModVersion.RemoteVersion(tag, null, null, modType));
            } else if (value.isJsonObject()) {
                JsonObject versionObj = value.getAsJsonObject();
                @Nullable String downloadUrl = firstNonBlank(
                        string(versionObj, "downloadUrl"), string(versionObj, "download"));
                @Nullable Instant publishedAt = firstNonNull(
                        instant(versionObj, "publishedAt"),
                        firstNonNull(instant(versionObj, "published_at"), instant(versionObj, "date")));
                @Nullable String modType = parseModType(versionObj);
                out.add(new MindustryModVersion.RemoteVersion(tag, downloadUrl, publishedAt, modType));
            }
        }
        return out;
    }

    private static @Nullable String safeString(JsonElement el) {
        if (!el.isJsonPrimitive()) return null;
        try {
            return el.getAsString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static @Nullable String string(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        return safeString(obj.get(key));
    }

    private static @Nullable Boolean boolValue(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return null;
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive()) return null;
        try {
            if (el.getAsJsonPrimitive().isBoolean()) return el.getAsBoolean();
            String s = el.getAsString().trim();
            if ("true".equalsIgnoreCase(s)) return Boolean.TRUE;
            if ("false".equalsIgnoreCase(s)) return Boolean.FALSE;
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static @Nullable String firstNonBlank(@Nullable String a, @Nullable String b) {
        if (a != null && !a.isBlank()) return a;
        if (b != null && !b.isBlank()) return b;
        return null;
    }

    private static <T> @Nullable T firstNonNull(@Nullable T a, @Nullable T b) {
        return a != null ? a : b;
    }

    private static int intValue(JsonObject obj, String key, int def) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return def;
        JsonElement el = obj.get(key);
        if (!el.isJsonPrimitive()) return def;
        try {
            if (el.getAsJsonPrimitive().isNumber()) return el.getAsInt();
            String s = el.getAsString().trim();
            if (s.isEmpty()) return def;
            return Integer.parseInt(s);
        } catch (RuntimeException e) {
            return def;
        }
    }

    private static @Nullable Instant instant(JsonObject obj, String key) {
        @Nullable String raw = string(obj, key);
        if (raw == null || raw.isBlank()) return null;
        // Common shapes: "2026-01-02T03:04:05Z" or "2026-01-02 03:04:05".
        String candidate = raw.contains(" ") && !raw.contains("T")
                ? raw.replace(' ', 'T')
                : raw;
        if (!candidate.endsWith("Z") && candidate.length() == 19) {
            candidate = candidate + "Z";
        }
        try {
            return Instant.parse(candidate);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static List<String> stringArray(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) return Collections.emptyList();
        JsonElement el = obj.get(key);
        if (!el.isJsonArray()) return Collections.emptyList();
        JsonArray arr = el.getAsJsonArray();
        List<String> out = new ArrayList<>(arr.size());
        for (JsonElement e : arr) {
            if (e != null && e.isJsonPrimitive()) {
                try {
                    String s = e.getAsString();
                    if (s != null && !s.isBlank()) out.add(s);
                } catch (RuntimeException ignored) {
                }
            }
        }
        return out;
    }
}
