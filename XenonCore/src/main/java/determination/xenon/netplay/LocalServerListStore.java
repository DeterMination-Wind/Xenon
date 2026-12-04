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
package determination.xenon.netplay;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/// Manages an instance's local `server_list.json` file of saved private servers.
///
/// Client forks such as MindustryX and recent builds store personal server
/// bookmarks in `<dataDir>/server_list.json`. Entries may use `address`
/// (`"host:port"` or `["host:port", ...]`), `ip` (+ optional `port`), or `host`
/// (+ optional `port`), and the top-level document may be either a JSON array
/// or an object carrying a `servers` array.
///
/// Every write preserves unknown JSON fields, field ordering, and top-level
/// structure, and commits via a sibling temp file moved atomically into place.
/// Corrupt files are surfaced as [Status#CORRUPT] and are never silently
/// overwritten.
@NotNullByDefault
public final class LocalServerListStore {

    /// Standard file name inside a Mindustry instance data directory.
    public static final String FILE_NAME = "server_list.json";

    /// Default Mindustry server port.
    public static final int DEFAULT_PORT = 6567;

    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    /// Read outcome of [#load()].
    public enum Status {
        /// File parsed cleanly (may contain zero entries).
        OK,
        /// File does not exist yet.
        MISSING,
        /// File exists but is empty or whitespace-only.
        EMPTY,
        /// File could not be parsed as a valid server list JSON document.
        CORRUPT
    }

    /// One saved server entry from `server_list.json`.
    ///
    /// @param name     display name (may be empty)
    /// @param host     host name or IP literal without surrounding IPv6 brackets
    /// @param port     TCP/UDP port (`1..65535`)
    /// @param rawIndex index of the backing element in the underlying JSON array
    public record ServerEntry(String name, String host, int port, int rawIndex) {

        /// Returns the formatted `host:port` (or `[ipv6]:port`) connection string.
        ///
        /// @return formatted server address
        public String formattedAddress() {
            return formatAddress(host, port);
        }

        /// Returns the display title, falling back to [#formattedAddress()] when unnamed.
        ///
        /// @return non-blank display title
        public String displayName() {
            return name.isBlank() ? formattedAddress() : name;
        }
    }

    /// Result of reading `server_list.json`.
    ///
    /// @param status       parse outcome
    /// @param entries      parsed entries in file order
    /// @param errorMessage diagnostic detail when `status == Status.CORRUPT`, otherwise `null`
    public record LoadResult(Status status,
                             @Unmodifiable List<ServerEntry> entries,
                             @Nullable String errorMessage) {

        /// Defensive immutable copy.
        public LoadResult {
            entries = List.copyOf(entries);
        }
    }

    /// Parsed host and port pair.
    ///
    /// @param host normalized host without IPv6 brackets
    /// @param port validated port (`1..65535`)
    public record HostPort(String host, int port) {
    }

    private final Path file;

    /// Creates a store targeting a specific `server_list.json` path.
    ///
    /// @param file path to `server_list.json`
    public LocalServerListStore(Path file) {
        this.file = Objects.requireNonNull(file, "file");
    }

    /// Creates a store targeting `<dataDir>/server_list.json`.
    ///
    /// @param dataDir Mindustry instance data directory
    /// @return store bound to the instance's `server_list.json`
    public static LocalServerListStore forDataDir(Path dataDir) {
        return new LocalServerListStore(Objects.requireNonNull(dataDir, "dataDir").resolve(FILE_NAME));
    }

    /// Returns the path of the managed `server_list.json` file.
    ///
    /// @return backing file path
    public Path getFile() {
        return file;
    }

    /// Loads and parses `server_list.json`.
    ///
    /// Missing, blank, and corrupt files are reported via [LoadResult#status()]
    /// instead of throwing, so UI views can present clear recovery states.
    ///
    /// @return load result with status and parsed entries
    /// @throws IOException when an unexpected filesystem error prevents reading
    public LoadResult load() throws IOException {
        if (!Files.exists(file)) {
            return new LoadResult(Status.MISSING, List.of(), null);
        }
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            return new LoadResult(Status.EMPTY, List.of(), null);
        }
        try {
            ParsedDocument doc = parseDocument(raw);
            return new LoadResult(Status.OK, extractEntries(doc.servers()), null);
        } catch (IllegalArgumentException | JsonParseException e) {
            return new LoadResult(Status.CORRUPT, List.of(), e.getMessage());
        }
    }

    /// Appends a new server entry and atomically writes `server_list.json`.
    ///
    /// Creates the file (and parent directories) when missing or blank. Throws
    /// [IOException] if an existing file is corrupt so unparseable user data is
    /// never overwritten.
    ///
    /// @param name display name (may be empty)
    /// @param host server host name or IP (without port)
    /// @param port server port (`1..65535`)
    /// @return the newly appended entry
    /// @throws IOException when the existing file is corrupt or writing fails
    public ServerEntry add(String name, String host, int port) throws IOException {
        HostPort validated = normalizeAndValidate(host, port);
        String trimmedName = name.trim();

        ParsedDocument doc = loadForMutation();
        JsonObject obj = new JsonObject();
        obj.addProperty("name", trimmedName);
        obj.addProperty("address", formatAddress(validated.host(), validated.port()));

        int rawIndex = doc.servers().size();
        doc.servers().add(obj);
        writeAtomically(doc.root());
        return new ServerEntry(trimmedName, validated.host(), validated.port(), rawIndex);
    }

    /// Updates the entry at `entryIndex` in place, preserving all unknown fields
    /// and existing JSON key ordering, then atomically writes `server_list.json`.
    ///
    /// @param entryIndex zero-based index into [#load()]'s entry list
    /// @param name       new display name (may be empty)
    /// @param host       new server host name or IP
    /// @param port       new server port (`1..65535`)
    /// @return the updated entry
    /// @throws IOException               when the existing file is corrupt or writing fails
    /// @throws IndexOutOfBoundsException when `entryIndex` is out of range
    public ServerEntry update(int entryIndex, String name, String host, int port) throws IOException {
        HostPort validated = normalizeAndValidate(host, port);
        String trimmedName = name.trim();

        ParsedDocument doc = loadForMutation();
        List<ServerEntry> entries = extractEntries(doc.servers());
        if (entryIndex < 0 || entryIndex >= entries.size()) {
            throw new IndexOutOfBoundsException("Server entry index out of range: " + entryIndex);
        }
        int rawIndex = entries.get(entryIndex).rawIndex();
        JsonObject obj = doc.servers().get(rawIndex).getAsJsonObject();

        if (obj.has("name") || !trimmedName.isEmpty()) {
            obj.addProperty("name", trimmedName);
        }
        updateAddressFields(obj, validated.host(), validated.port());

        writeAtomically(doc.root());
        return new ServerEntry(trimmedName, validated.host(), validated.port(), rawIndex);
    }

    /// Removes the entry at `entryIndex`, preserving all remaining entries and
    /// top-level metadata, then atomically writes `server_list.json`.
    ///
    /// @param entryIndex zero-based index into [#load()]'s entry list
    /// @throws IOException               when the existing file is corrupt or writing fails
    /// @throws IndexOutOfBoundsException when `entryIndex` is out of range
    public void remove(int entryIndex) throws IOException {
        ParsedDocument doc = loadForMutation();
        List<ServerEntry> entries = extractEntries(doc.servers());
        if (entryIndex < 0 || entryIndex >= entries.size()) {
            throw new IndexOutOfBoundsException("Server entry index out of range: " + entryIndex);
        }
        int rawIndex = entries.get(entryIndex).rawIndex();
        doc.servers().remove(rawIndex);
        writeAtomically(doc.root());
    }

    /// Formats a host and port into a Mindustry connection string.
    ///
    /// IPv6 literals are wrapped in square brackets before appending `:port`.
    ///
    /// @param host host name or IP literal
    /// @param port port number (`1..65535`)
    /// @return formatted `host:port` or `[ipv6]:port`
    public static String formatAddress(String host, int port) {
        String cleanHost = stripIpv6Brackets(host.trim());
        if (cleanHost.contains(":")) {
            return "[" + cleanHost + "]:" + port;
        }
        return cleanHost + ":" + port;
    }

    /// Parses a raw server address such as `play.example.com:6567`,
    /// `[2001:db8::1]:6567`, or `play.example.com`.
    ///
    /// @param rawAddress  raw address string
    /// @param defaultPort port to use when no explicit port is present
    /// @return parsed host and port
    /// @throws IllegalArgumentException when the host is blank or the port is invalid
    public static HostPort parseAddress(String rawAddress, int defaultPort) {
        String trimmed = rawAddress.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Server address must not be blank");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c)) {
                throw new IllegalArgumentException("Server address contains invalid whitespace or control character: " + rawAddress);
            }
        }
        validatePort(defaultPort);

        if (trimmed.startsWith("[")) {
            int close = trimmed.indexOf(']');
            if (close <= 1) {
                throw new IllegalArgumentException("Invalid IPv6 address: " + rawAddress);
            }
            String host = trimmed.substring(1, close).trim();
            if (host.isEmpty()) {
                throw new IllegalArgumentException("Server address must not be blank");
            }
            if (close == trimmed.length() - 1) {
                return new HostPort(host, defaultPort);
            }
            if (trimmed.charAt(close + 1) != ':' || close + 2 >= trimmed.length()) {
                throw new IllegalArgumentException("Invalid IPv6 port syntax: " + rawAddress);
            }
            int port = parsePort(trimmed.substring(close + 2));
            return new HostPort(host, port);
        }

        int firstColon = trimmed.indexOf(':');
        int lastColon = trimmed.lastIndexOf(':');
        if (firstColon == 0 && firstColon == lastColon) {
            throw new IllegalArgumentException("Invalid server address: " + rawAddress);
        }
        if (firstColon > 0 && firstColon == lastColon) {
            String host = trimmed.substring(0, firstColon).trim();
            String portPart = trimmed.substring(firstColon + 1).trim();
            if (host.isEmpty() || portPart.isEmpty()) {
                throw new IllegalArgumentException("Invalid server address: " + rawAddress);
            }
            int port = parsePort(portPart);
            return new HostPort(host, port);
        }

        // Bare host name, IPv4 without port, or unbracketed IPv6 literal.
        return new HostPort(trimmed, defaultPort);
    }

    private ParsedDocument loadForMutation() throws IOException {
        if (!Files.exists(file)) {
            JsonArray array = new JsonArray();
            return new ParsedDocument(array, array);
        }
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        if (raw.isBlank()) {
            JsonArray array = new JsonArray();
            return new ParsedDocument(array, array);
        }
        try {
            return parseDocument(raw);
        } catch (IllegalArgumentException | JsonParseException e) {
            throw new IOException("Cannot modify corrupt " + FILE_NAME + ": " + e.getMessage(), e);
        }
    }

    private static ParsedDocument parseDocument(String raw) {
        JsonElement root = JsonParser.parseString(raw);
        if (root.isJsonArray()) {
            return new ParsedDocument(root, root.getAsJsonArray());
        }
        if (root.isJsonObject()) {
            JsonObject obj = root.getAsJsonObject();
            JsonElement servers = obj.get("servers");
            if (servers != null && servers.isJsonArray()) {
                return new ParsedDocument(root, servers.getAsJsonArray());
            }
        }
        throw new IllegalArgumentException("Expected a JSON array or an object with a 'servers' array");
    }

    private static List<ServerEntry> extractEntries(JsonArray servers) {
        List<ServerEntry> result = new ArrayList<>();
        for (int i = 0; i < servers.size(); i++) {
            JsonElement element = servers.get(i);
            if (!element.isJsonObject()) {
                continue;
            }
            @Nullable ServerEntry parsed = parseEntry(element.getAsJsonObject(), i);
            if (parsed != null) {
                result.add(parsed);
            }
        }
        return result;
    }

    private static @Nullable ServerEntry parseEntry(JsonObject obj, int rawIndex) {
        String name = readString(obj.get("name"));
        int fallbackPort = readPortOrDefault(obj.get("port"), DEFAULT_PORT);

        @Nullable String rawAddress = null;
        if (obj.has("ip") && obj.get("ip").isJsonPrimitive()) {
            rawAddress = obj.get("ip").getAsString();
        } else if (obj.has("address")) {
            JsonElement addrElem = obj.get("address");
            if (addrElem.isJsonPrimitive()) {
                rawAddress = addrElem.getAsString();
            } else if (addrElem.isJsonArray()) {
                for (JsonElement candidate : addrElem.getAsJsonArray()) {
                    if (candidate.isJsonPrimitive() && !candidate.getAsString().isBlank()) {
                        rawAddress = candidate.getAsString();
                        break;
                    }
                }
            }
        } else if (obj.has("host") && obj.get("host").isJsonPrimitive()) {
            rawAddress = obj.get("host").getAsString();
        }

        if (rawAddress == null || rawAddress.isBlank()) {
            return null;
        }
        try {
            HostPort hp = parseAddress(rawAddress, fallbackPort);
            return new ServerEntry(name, hp.host(), hp.port(), rawIndex);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /// Updates the address/port fields of an existing JSON object while
    /// preserving its original schema convention (`ip`/`port`, `host`/`port`,
    /// `address` array, or `address` string) and all unknown keys.
    private static void updateAddressFields(JsonObject obj, String host, int port) {
        String formatted = formatAddress(host, port);
        if (obj.has("ip") && obj.get("ip").isJsonPrimitive()) {
            boolean hasPortKey = obj.has("port");
            String existingIp = obj.get("ip").getAsString();
            if (hasPortKey) {
                obj.addProperty("ip", host);
                obj.addProperty("port", port);
            } else if (hasExplicitPort(existingIp)) {
                obj.addProperty("ip", formatted);
            } else {
                obj.addProperty("ip", host);
                if (port != DEFAULT_PORT) {
                    obj.addProperty("port", port);
                }
            }
            return;
        }
        if (obj.has("address")) {
            JsonElement addrElem = obj.get("address");
            if (addrElem.isJsonArray()) {
                JsonArray addresses = addrElem.getAsJsonArray();
                if (addresses.isEmpty()) {
                    addresses.add(formatted);
                } else {
                    addresses.set(0, new JsonPrimitive(formatted));
                }
                if (obj.has("port")) {
                    obj.addProperty("port", port);
                }
                return;
            }
            if (addrElem.isJsonPrimitive()) {
                obj.addProperty("address", formatted);
                if (obj.has("port")) {
                    obj.addProperty("port", port);
                }
                return;
            }
        }
        if (obj.has("host") && obj.get("host").isJsonPrimitive()) {
            obj.addProperty("host", host);
            obj.addProperty("port", port);
            return;
        }
        obj.addProperty("address", formatted);
        if (obj.has("port")) {
            obj.addProperty("port", port);
        }
    }

    private static boolean hasExplicitPort(String rawAddress) {
        String trimmed = rawAddress.trim();
        if (trimmed.startsWith("[")) {
            int close = trimmed.indexOf(']');
            return close > 0 && close + 1 < trimmed.length() && trimmed.charAt(close + 1) == ':';
        }
        int first = trimmed.indexOf(':');
        return first > 0 && first == trimmed.lastIndexOf(':');
    }

    private static HostPort normalizeAndValidate(String host, int port) {
        validatePort(port);
        String cleanHost = stripIpv6Brackets(host.trim());
        if (cleanHost.isEmpty()) {
            throw new IllegalArgumentException("Server host must not be blank");
        }
        return new HostPort(cleanHost, port);
    }

    private static String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1).trim();
        }
        return host;
    }

    private static int parsePort(String rawPort) {
        int port;
        try {
            port = Integer.parseInt(rawPort.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid port: " + rawPort, e);
        }
        validatePort(port);
        return port;
    }

    private static void validatePort(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Port out of range (1-65535): " + port);
        }
    }

    private static String readString(@Nullable JsonElement element) {
        if (element == null || !element.isJsonPrimitive()) {
            return "";
        }
        return element.getAsString().trim();
    }

    private static int readPortOrDefault(@Nullable JsonElement element, int defaultPort) {
        if (element == null || !element.isJsonPrimitive()) {
            return defaultPort;
        }
        try {
            int parsed = element.getAsInt();
            return (parsed >= 1 && parsed <= 65535) ? parsed : defaultPort;
        } catch (RuntimeException e) {
            return defaultPort;
        }
    }

    private void writeAtomically(JsonElement root) throws IOException {
        Path absolute = file.toAbsolutePath();
        @Nullable Path parent = absolute.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent != null ? parent : Path.of("."),
                absolute.getFileName() + ".", ".tmp");
        String payload = GSON.toJson(root) + "\n";
        try {
            Files.writeString(temp, payload, StandardCharsets.UTF_8);
            try {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // Best-effort cleanup of temp file.
            }
            throw e;
        }
    }

    private record ParsedDocument(JsonElement root, JsonArray servers) {
    }
}
