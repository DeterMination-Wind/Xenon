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
package determination.xenon.netplay.lanlink;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/// HTTP control-plane client for LanLink (`https://ll.mdtbbs.cn`).
///
/// Talks to `/api/health`, `/api/version`, `/api/nodes/available`,
/// `/api/rooms/public`, `/api/rooms/{code}`, `/api/auth/login`, and
/// `/api/auth/refresh` using JDK's built-in HTTP/1.1 client.
@NotNullByDefault
public final class LanLinkControlPlaneClient {

    /// Official LanLink control-plane origin.
    public static final String DEFAULT_CONTROL_URL = "https://ll.mdtbbs.cn";

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);
    private static final Gson GSON = new Gson();

    private final String baseUrl;
    private final HttpClient http;

    /// Health check response from `/api/health`.
    ///
    /// @param ok          whether the server responded with HTTP 200
    /// @param nodesOnline number of online relay nodes reported
    public record HealthInfo(boolean ok, int nodesOnline) {
    }

    /// Version metadata from `/api/version`.
    ///
    /// @param latest             latest recommended mod version
    /// @param min                minimum supported mod version
    /// @param downloadUrl        download page URL
    /// @param allowedModVersions optional explicit allowlist
    public record VersionInfo(String latest, String min, String downloadUrl,
                              List<String> allowedModVersions) {
        public VersionInfo {
            allowedModVersions = List.copyOf(allowedModVersions);
        }
    }

    /// One relay node from `/api/nodes/available`.
    ///
    /// @param id            stable node id such as `node-1`
    /// @param name          display name such as `北京BGP`
    /// @param addr          relay hostname or IP
    /// @param tunnelPort    TCP/UDP relay tunnel port
    /// @param rooms         active rooms on this node
    /// @param sessions      active sessions on this node
    /// @param mbpsUsed      reported bandwidth usage in Mbps
    /// @param access        access policy token
    /// @param requiresLogin whether authentication is required to host on this node
    /// @param usable        whether the current caller may use this node
    /// @param reason        human-readable reason when unusable
    /// @param official      whether this is an official node
    /// @param owner         node owner label
    /// @param description   node description
    public record NodeInfo(String id, String name, String addr, int tunnelPort,
                           int rooms, int sessions, double mbpsUsed, String access,
                           boolean requiresLogin, boolean usable, String reason,
                           boolean official, String owner, String description) {
    }

    /// One LanLink room returned by `/api/rooms/public` or `/api/rooms/{code}`.
    ///
    /// @param code        room join code
    /// @param name        raw room name
    /// @param displayName display room name
    /// @param owner       host username
    /// @param players     current player count
    /// @param nodeId      relay node id
    /// @param nodeName    relay node name
    /// @param nodeAddr    public relay host for vanilla joins
    /// @param roomPort    public relay port for vanilla joins
    public record RoomInfo(String code, String name, String displayName, String owner,
                           int players, String nodeId, String nodeName,
                           String nodeAddr, int roomPort) {

        /// Best human-readable room title.
        public String title() {
            return !displayName.isBlank() ? displayName : (!name.isBlank() ? name : code);
        }

        /// Public `host:port` relay address joinable without the LanLink mod,
        /// or empty when not exposed.
        public String publicAddress() {
            return nodeAddr.isBlank() || roomPort <= 0 ? "" : nodeAddr + ":" + roomPort;
        }
    }

    /// Authenticated LanLink account summary.
    ///
    /// @param id            user id
    /// @param username      login handle
    /// @param displayName   display name
    /// @param role          role token
    /// @param phoneVerified whether phone verification is complete
    public record AuthUser(long id, String username, String displayName,
                           String role, boolean phoneVerified) {
    }

    /// Result of `/api/auth/login` or `/api/auth/refresh`.
    ///
    /// @param ok      whether authentication succeeded
    /// @param message server message or error detail
    /// @param token   bearer token when `ok` is `true`
    /// @param user    user summary when present
    public record AuthResult(boolean ok, String message, @Nullable String token,
                             @Nullable AuthUser user) {
    }

    /// Creates a client for the official LanLink control plane.
    public LanLinkControlPlaneClient() {
        this(DEFAULT_CONTROL_URL);
    }

    /// Creates a client targeting `controlUrl`.
    ///
    /// @param controlUrl control-plane base URL
    public LanLinkControlPlaneClient(String controlUrl) {
        this(controlUrl, HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(REQUEST_TIMEOUT)
                .proxy(ProxySelector.getDefault())
                .build());
    }

    /// Creates a client with an injected HTTP transport (tests).
    ///
    /// @param controlUrl control-plane base URL
    /// @param http       HTTP client
    LanLinkControlPlaneClient(String controlUrl, HttpClient http) {
        this.baseUrl = normalizeBaseUrl(controlUrl);
        this.http = http;
    }

    /// Normalized control-plane base URL without trailing slash.
    public String baseUrl() {
        return baseUrl;
    }

    /// WebSocket URI for the `/ws/mod` host control channel.
    public URI wsModUri() {
        URI uri = URI.create(baseUrl);
        String scheme = "http".equalsIgnoreCase(uri.getScheme()) ? "ws" : "wss";
        int port = uri.getPort();
        String authority = port > 0 ? uri.getHost() + ":" + port : uri.getHost();
        return URI.create(scheme + "://" + authority + "/ws/mod");
    }

    /// Normalizes a control-plane URL into `http(s)://host[:port]`.
    ///
    /// @param raw user or default URL
    /// @return normalized base URL without trailing slash
    public static String normalizeBaseUrl(@Nullable String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            return DEFAULT_CONTROL_URL;
        }
        if (!text.startsWith("http://") && !text.startsWith("https://")) {
            text = "https://" + text;
        }
        while (text.endsWith("/")) {
            text = text.substring(0, text.length() - 1);
        }
        return text;
    }

    /// Probes `/api/health`.
    public HealthInfo health() throws IOException {
        JsonObject root = getObject("/api/health", null);
        return new HealthInfo(true, (int) longOf(root, "nodes_online", 0));
    }

    /// Fetches `/api/version`.
    public VersionInfo version() throws IOException {
        JsonObject root = getObject("/api/version", null);
        List<String> allowed = new ArrayList<>();
        JsonArray arr = arrayOf(root, "allowed_mod_versions");
        for (JsonElement element : arr) {
            if (element != null && element.isJsonPrimitive()) {
                allowed.add(element.getAsString());
            }
        }
        return new VersionInfo(
                stringOf(root, "latest"),
                stringOf(root, "min"),
                stringOf(root, "url"),
                allowed);
    }

    /// Fetches `/api/nodes/available`.
    ///
    /// @param token optional bearer token to unlock login-gated nodes
    /// @return available relay nodes
    public List<NodeInfo> availableNodes(@Nullable String token) throws IOException {
        JsonObject root = getObject("/api/nodes/available", token);
        List<NodeInfo> nodes = new ArrayList<>();
        for (JsonElement element : arrayOf(root, "nodes")) {
            JsonObject obj = asObject(element);
            if (obj == null) continue;
            nodes.add(new NodeInfo(
                    stringOf(obj, "id"),
                    stringOf(obj, "name"),
                    stringOf(obj, "addr"),
                    (int) longOf(obj, "tunnel_port", 0),
                    (int) longOf(obj, "rooms", 0),
                    (int) longOf(obj, "sessions", 0),
                    doubleOf(obj, "mbps_used", 0.0),
                    stringOf(obj, "access"),
                    boolOf(obj, "requires_login", false),
                    boolOf(obj, "usable", true),
                    stringOf(obj, "reason"),
                    boolOf(obj, "official", false),
                    stringOf(obj, "owner"),
                    stringOf(obj, "description")));
        }
        return nodes;
    }

    /// Lists public rooms from `/api/rooms/public`.
    public List<RoomInfo> publicRooms() throws IOException {
        String body = send("GET", "/api/rooms/public", null, null);
        JsonElement parsed = parseElement(body);
        JsonArray array;
        if (parsed != null && parsed.isJsonArray()) {
            array = parsed.getAsJsonArray();
        } else if (parsed != null && parsed.isJsonObject()) {
            array = arrayOf(parsed.getAsJsonObject(), "rooms");
        } else {
            array = new JsonArray();
        }
        List<RoomInfo> rooms = new ArrayList<>();
        for (JsonElement element : array) {
            JsonObject obj = asObject(element);
            if (obj != null) {
                rooms.add(parseRoom(obj));
            }
        }
        return rooms;
    }

    /// Resolves a single room by its join code via `GET /api/rooms/{CODE}`.
    ///
    /// @param code room join code (case-insensitive)
    /// @return resolved room metadata
    public RoomInfo room(String code) throws IOException {
        String normalized = code.trim().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            throw new IOException("Room code is required");
        }
        String encoded = URLEncoder.encode(normalized, StandardCharsets.UTF_8);
        JsonObject root = getObject("/api/rooms/" + encoded, null);
        JsonObject nested = objectOf(root, "room");
        return parseRoom(nested != null ? nested : root);
    }

    /// Signs in via `POST /api/auth/login`.
    public AuthResult login(String username, String password) throws IOException {
        JsonObject payload = new JsonObject();
        payload.addProperty("username", username.trim());
        payload.addProperty("password", password);
        HttpResponse<String> response = sendRaw("POST", "/api/auth/login", null, payload);
        return parseAuthResult(response);
    }

    /// Refreshes an existing bearer token via `POST /api/auth/refresh`.
    public AuthResult refresh(String token) throws IOException {
        HttpResponse<String> response = sendRaw("POST", "/api/auth/refresh", token, new JsonObject());
        return parseAuthResult(response);
    }

    private AuthResult parseAuthResult(HttpResponse<String> response) {
        JsonObject root = parseObject(response.body());
        boolean statusOk = response.statusCode() / 100 == 2;
        boolean ok = boolOf(root, "ok", statusOk) && statusOk;
        String token = nullableString(root, "token");
        String message = firstNonBlank(stringOf(root, "message"), stringOf(root, "error"));
        if (message.isBlank() && !ok) {
            message = "HTTP " + response.statusCode();
        }
        JsonObject userObj = objectOf(root, "user");
        AuthUser user = userObj == null ? null : new AuthUser(
                longOf(userObj, "id", 0),
                stringOf(userObj, "username"),
                firstNonBlank(stringOf(userObj, "display_name"), stringOf(userObj, "username")),
                stringOf(userObj, "role"),
                boolOf(userObj, "phone_verified", false));
        return new AuthResult(ok && token != null && !token.isBlank(), message, token, user);
    }

    private JsonObject getObject(String path, @Nullable String token) throws IOException {
        return parseObject(send("GET", path, token, null));
    }

    private String send(String method, String path, @Nullable String token,
                        @Nullable JsonObject body) throws IOException {
        HttpResponse<String> response = sendRaw(method, path, token, body);
        if (response.statusCode() / 100 != 2) {
            JsonObject err = parseObject(response.body());
            String detail = firstNonBlank(stringOf(err, "message"), stringOf(err, "error"));
            throw new IOException("LanLink " + response.statusCode()
                    + (detail.isBlank() ? "" : ": " + detail));
        }
        return response.body();
    }

    private HttpResponse<String> sendRaw(String method, String path, @Nullable String token,
                                         @Nullable JsonObject body) throws IOException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .header("User-Agent", "Xenon-Launcher");
        if (token != null && !token.isBlank()) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(
                            GSON.toJson(body), StandardCharsets.UTF_8));
        }
        try {
            return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted calling LanLink " + path, e);
        }
    }

    private static RoomInfo parseRoom(JsonObject obj) {
        JsonObject node = objectOf(obj, "node");
        String owner = "";
        JsonElement ownerEl = obj.get("owner");
        if (ownerEl != null && ownerEl.isJsonPrimitive()) {
            owner = ownerEl.getAsString();
        } else if (ownerEl != null && ownerEl.isJsonObject()) {
            owner = firstNonBlank(stringOf(ownerEl.getAsJsonObject(), "display_name"),
                    stringOf(ownerEl.getAsJsonObject(), "username"));
        }
        int players = (int) longOf(obj, "players", longOf(obj, "player_count", 0));
        return new RoomInfo(
                stringOf(obj, "code"),
                stringOf(obj, "name"),
                stringOf(obj, "display_name"),
                owner,
                players,
                node == null ? stringOf(obj, "node_id") : stringOf(node, "id"),
                node == null ? stringOf(obj, "node_name") : stringOf(node, "name"),
                node == null ? stringOf(obj, "node_addr") : stringOf(node, "addr"),
                (int) (node == null
                        ? longOf(obj, "room_port", 0)
                        : longOf(node, "room_port", longOf(obj, "room_port", 0))));
    }

    private static @Nullable JsonElement parseElement(@Nullable String body) {
        if (body == null || body.isBlank()) return null;
        try {
            return GSON.fromJson(body, JsonElement.class);
        } catch (JsonParseException e) {
            return null;
        }
    }

    private static JsonObject parseObject(@Nullable String body) {
        JsonElement element = parseElement(body);
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : new JsonObject();
    }

    private static @Nullable JsonObject asObject(@Nullable JsonElement element) {
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static @Nullable JsonObject objectOf(JsonObject parent, String key) {
        return asObject(parent.get(key));
    }

    private static JsonArray arrayOf(JsonObject parent, String key) {
        JsonElement element = parent.get(key);
        return element != null && element.isJsonArray() ? element.getAsJsonArray() : new JsonArray();
    }

    private static String stringOf(JsonObject obj, String key) {
        JsonElement element = obj.get(key);
        return element == null || element.isJsonNull() || !element.isJsonPrimitive()
                ? "" : element.getAsString();
    }

    private static @Nullable String nullableString(JsonObject obj, String key) {
        String value = stringOf(obj, key);
        return value.isBlank() ? null : value;
    }

    private static long longOf(JsonObject obj, String key, long fallback) {
        JsonElement element = obj.get(key);
        if (element == null || element.isJsonNull()) return fallback;
        try {
            return element.getAsLong();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static double doubleOf(JsonObject obj, String key, double fallback) {
        JsonElement element = obj.get(key);
        if (element == null || element.isJsonNull()) return fallback;
        try {
            return element.getAsDouble();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static boolean boolOf(JsonObject obj, String key, boolean fallback) {
        JsonElement element = obj.get(key);
        if (element == null || element.isJsonNull()) return fallback;
        try {
            return element.getAsBoolean();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static String firstNonBlank(String first, String second) {
        return !first.isBlank() ? first : second;
    }
}
