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

import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import determination.xenon.mindustry.VersionVariant;
import determination.xenon.mindustry.download.GitHubReleaseClient;
import determination.xenon.mindustry.download.MindustryRemoteVersion;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Verify both editor directions, startup arguments and stale lifecycle notifications.
@NotNullByDefault
final class ServerPortTest {
    @TempDir
    Path temp;

    private static ServerInstance server() {
        ServerInstance instance = new ServerInstance();
        instance.setId("testserver");
        instance.setPort(16666);
        return instance;
    }

    /// Registration must persist the chosen name and port without a second save by the UI.
    @Test
    void installerPersistsChosenPortOnRegistration() throws IOException {
        HttpServer origin = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin.createContext("/server.jar", exchange -> {
            byte[] body = { 1, 2, 3 };
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        origin.start();
        try {
            ServerInstanceManager manager = new ServerInstanceManager(temp.resolve("servers"));
            var installer = new ServerJarInstaller(new GitHubReleaseClient(temp.resolve("cache")), manager);
            String url = "http://127.0.0.1:" + origin.getAddress().getPort() + "/server.jar";
            var version = new MindustryRemoteVersion(146, "stable", VersionVariant.VANILLA, url, Instant.EPOCH, 3);
            installer.installServer("server1", "Chosen name", 16669, version, null);
            manager.refresh();
            ServerInstance saved = manager.get("server1").orElseThrow();
            assertEquals("Chosen name", saved.getName());
            assertEquals(16669, saved.getPort());
            Path json = new ServerConfigManager(saved, manager).getConfigFile();
            assertEquals(16669, JsonParser.parseString(Files.readString(json)).getAsJsonObject().get("port").getAsInt());
        } finally {
            origin.stop(0);
        }
    }

    /// Orphaned server files must survive creation attempts even before a registry refresh.
    @Test
    void createRefusesUnregisteredRoot() throws IOException {
        var manager = new ServerInstanceManager(temp);
        ServerInstance instance = server();
        Path root = Files.createDirectories(manager.getServerRoot(instance.getId()));
        Path existing = Files.writeString(instance.resolveJar(root), "original");
        Path source = Files.writeString(temp.resolve("new.jar"), "replacement");
        assertThrows(IOException.class, () -> manager.createNew(instance, source));
        assertThrows(IOException.class, () -> manager.createNew(instance, null));
        assertEquals("original", Files.readString(existing));
        assertFalse(Files.exists(root.resolve("server.json")));
        assertTrue(manager.all().isEmpty());
    }

    /// Interrupted downloads can retry immediately, without incomplete instances.
    @Test
    void failedDownloadCanRetryWithLocalJar() throws IOException {
        var manager = new ServerInstanceManager(temp);
        ServerInstance instance = server();
        assertThrows(IOException.class, () -> manager.stageNew(instance, target -> {
            Files.writeString(target, "partial");
            throw new IOException("interrupted");
        }));
        assertFalse(Files.exists(manager.getServerRoot(instance.getId())));
        assertTrue(manager.all().isEmpty());
        Path jar = Files.writeString(temp.resolve("source.jar"), "local");
        Path root = manager.createNew(instance, jar);
        assertEquals("local", Files.readString(instance.resolveJar(root)));
        manager.refresh();
        assertEquals(16666, manager.get(instance.getId()).orElseThrow().getPort());
    }

    /// A competing importer can claim the id while a remote JAR is downloading.
    @Test
    void secondRegistrationCannotReplaceFirst() throws IOException {
        var manager = new ServerInstanceManager(temp);
        assertThrows(IOException.class, () -> manager.stageNew(server(), target -> {
            Files.writeString(target, "download");
            var first = server();
            first.setPort(16667);
            manager.createNew(first, null);
        }));
        manager.refresh();
        ServerInstance current = manager.get(server().getId()).orElseThrow();
        assertEquals(16667, current.getPort());
        assertFalse(Files.exists(current.resolveJar(manager.getServerRoot(current.getId()))));
    }

    /// New installations, both editors and subsequent launches must agree on the port.
    @Test
    void saveAndRefreshKeepPortsConsistent() throws IOException {
        ServerInstance instance = server();
        ServerInstanceManager manager = new ServerInstanceManager(temp);
        Path root = manager.save(instance);
        ServerConfigManager editor = new ServerConfigManager(instance, manager);
        Path json = editor.getConfigFile();
        assertEquals(16666, JsonParser.parseString(Files.readString(json)).getAsJsonObject().get("port").getAsInt());
        Files.writeString(json, "{\"port\":6567,\"custom\":{\"keep\":true}}");
        assertEquals(16666, editor.load().get("port"));
        ServerConfig cfg = editor.load();
        cfg.set("port", 16667);
        editor.save(cfg);
        manager.refresh();
        ServerInstance current = manager.get(instance.getId()).orElseThrow();
        assertEquals(16667, current.getPort());
        current.setPort(16668);
        manager.save(current);
        manager.saveLifecycle(current.getId(), ServerInstance.LifecycleState.STOPPED, 0, "Stopped");
        manager.refresh();
        ServerInstance saved = manager.get(instance.getId()).orElseThrow();
        assertEquals(16668, saved.getPort());
        var config = JsonParser.parseString(Files.readString(json)).getAsJsonObject();
        assertEquals(16668, config.get("port").getAsInt());
        assertTrue(config.getAsJsonObject("custom").get("keep").getAsBoolean());
        saved.setJvmArgs("-Dlabel=\"A B\" -Xmx1G");
        List<String> cmd = ServerInstanceManager.command(saved, saved.resolveJar(root), saved.resolveDataDir(root));
        assertTrue(cmd.contains("-Dlabel=A B"));
        assertEquals("config port 16668", cmd.get(cmd.size() - 1));
        assertEquals("-jar", cmd.get(cmd.size() - 3));
    }

    /// Invalid ports cannot replace either saved file or reach the server.
    @Test
    void invalidPortRejected() throws IOException {
        ServerInstanceManager manager = new ServerInstanceManager(temp);
        for (int port : new int[] { -1, 0, 65536 }) {
            ServerInstance instance = server();
            instance.setPort(port);
            assertThrows(IOException.class, () -> manager.save(instance));
            assertThrows(IOException.class, () -> ServerInstanceManager.command(instance, temp, temp));
        }
        assertTrue(manager.all().isEmpty());
    }

    /// Metadata write failures restore the original config and in-memory port.
    @Test
    void failedMetadataCommitRollsBackConfig() throws IOException {
        ServerInstanceManager manager = new ServerInstanceManager(temp);
        ServerInstance instance = server();
        Path root = manager.getServerRoot(instance.getId());
        Files.writeString(Files.createDirectories(root.resolve("server.json")).resolve("block"), "occupied");
        ServerConfigManager editor = new ServerConfigManager(instance, manager);
        Files.createDirectories(editor.getConfigFile().getParent());
        String original = "{\"port\":16666,\"name\":\"original\"}";
        Files.writeString(editor.getConfigFile(), original);
        ServerConfig updates = editor.load();
        updates.set("port", 16669);
        assertThrows(IOException.class, () -> editor.save(updates));
        assertEquals(16666, instance.getPort());
        assertEquals(original, Files.readString(editor.getConfigFile()));
    }

    /// Invalid JSON is evidence of a problem and must survive a failed update.
    @Test
    void malformedConfigIsNeverOverwritten() throws IOException {
        ServerInstanceManager manager = new ServerInstanceManager(temp);
        ServerInstance instance = server();
        ServerConfigManager editor = new ServerConfigManager(instance, manager);
        Files.createDirectories(editor.getConfigFile().getParent());
        Files.writeString(editor.getConfigFile(), "{broken");
        assertThrows(IOException.class, () -> manager.save(instance));
        assertEquals("{broken", Files.readString(editor.getConfigFile()));
    }
}
