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
package determination.xenon.mindustry.server;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import determination.xenon.util.io.FileUtils;
import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import java.util.LinkedHashMap;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

/**
 * Reads / writes the Mindustry dedicated-server {@code config.json} for
 * one {@link ServerInstance}.
 *
 * <p>The launcher stores the editable values in {@code <serverRoot>/config/config.json}
 * and merges only those keys into Arc settings before starting the server.
 * Unrelated server state is retained.</p>
 *
 * <p>{@link #save(ServerConfig)} also nudges the running
 * {@link ServerProcess} (if any) with Mindustry's real
 * {@code config key value} console command so the new values take effect
 * without a restart. If the server isn't running, or the command fails to
 * write to its stdin, the save itself still succeeds.</p>
 */
public final class ServerConfigManager {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private final ServerInstance instance;
    private final ServerInstanceManager manager;
    private final Path configFile;

    public ServerConfigManager(ServerInstance inst, ServerInstanceManager mgr) {
        this.instance = Objects.requireNonNull(inst, "inst");
        this.manager = Objects.requireNonNull(mgr, "mgr");
        Path dataDir = inst.resolveDataDir(mgr.getServerRoot(inst.getId()));
        this.configFile = dataDir.resolve("config.json");
    }

    /** Absolute path to the {@code config/config.json} this manager binds to. */
    public Path getConfigFile() {
        return configFile;
    }

    /// Use the authoritative launcher port, including for instances created by
    /// older builds before the editor's config.json was written.
    public ServerConfig load() throws IOException {
        ServerConfig cfg = new ServerConfig();
        if (Files.isRegularFile(configFile)) {
            String text = Files.readString(configFile, StandardCharsets.UTF_8);
            cfg = ServerConfig.fromJsonObject(parse(text));
        }
        cfg.set("port", instance.getPort());
        return cfg;
    }

    /// Refuse to overwrite malformed user settings with defaults.
    /// Apply only explicitly persisted values before the server reads startup-only settings.
    /// Match Administration.Config keys (some differ from their console command names).
    void prepareLaunch() throws IOException {
        Map<String, Object> values = new LinkedHashMap<>();
        load().toCommandValues().forEach((key, value) -> values.put(switch (key) {
            case "name" -> "servername";
            case "socketInput" -> "socket";
            case "allowCustomClients" -> "allow-custom";
            default -> key;
        }, value));
        Path data = configFile.getParent();
        Map<String, Object> current = MindustrySettingsBin.readForUpdate(data);
        values.entrySet().removeIf(entry -> Objects.equals(current.get(entry.getKey()), entry.getValue()));
        if (!values.isEmpty()) MindustrySettingsBin.putValuesOrThrow(data, values);
    }

    private JsonObject parse(String text) throws IOException {
        if (text.isBlank()) return new JsonObject();
        try {
            JsonElement root = JsonParser.parseString(text);
            if (root.isJsonObject()) {
                return root.getAsJsonObject();
            }
        } catch (JsonSyntaxException ex) {
            throw new IOException("Malformed server configuration: " + configFile, ex);
        }
        throw new IOException("Expected a server configuration object: " + configFile);
    }

    /// Merge just the edited keys while the instance manager is locked. Restore
    /// config.json if writing server.json fails after a successful config write.
    void persist(Path metadata, String serialized, @Nullable ServerConfig updates) throws IOException {
        boolean existed = !Files.notExists(configFile);
        String prior = existed ? Files.readString(configFile, StandardCharsets.UTF_8) : "";
        JsonObject json = parse(prior);
        if (updates != null) {
            updates.toJsonObject().entrySet().forEach(entry -> json.add(entry.getKey(), entry.getValue()));
        }
        json.addProperty("port", instance.getPort());
        String next = GSON.toJson(json);
        if (!next.equals(prior)) {
            Files.createDirectories(configFile.getParent());
            FileUtils.saveSafely(configFile, next);
        }
        try {
            FileUtils.saveSafely(metadata, serialized);
        } catch (IOException | RuntimeException failure) {
            if (!next.equals(prior)) {
                try {
                    if (existed) {
                        FileUtils.saveSafely(configFile, prior);
                    } else {
                        Files.deleteIfExists(configFile);
                    }
                } catch (IOException | RuntimeException rollback) {
                    failure.addSuppressed(rollback);
                }
            }
            throw failure;
        }
    }

    /// Persist config before sending any live console commands.
    public void save(ServerConfig cfg) throws IOException {
        manager.save(instance, Objects.requireNonNull(cfg, "cfg"));

        Map<String, ServerProcess> running = manager.getRunningProcesses();
        ServerProcess proc = running.get(instance.getId());
        if (proc != null && proc.isAlive()) {
            try {
                for (Map.Entry<String, Object> entry : cfg.toCommandValues().entrySet()) {
                    String value = commandValue(entry.getValue());
                    if (value.isEmpty()) {
                        continue;
                    }
                    proc.sendCommand("config " + entry.getKey() + " " + value);
                }
            } catch (IOException ex) {
                Logger.LOG.warning("Failed to push config command to server "
                        + instance.getId() + ": " + ex.getMessage());
            }
        }
    }

    private static String commandValue(Object value) {
        if (value instanceof String s) {
            return s.replace('\r', ' ').replace('\n', ' ').trim();
        }
        return String.valueOf(value);
    }
}
