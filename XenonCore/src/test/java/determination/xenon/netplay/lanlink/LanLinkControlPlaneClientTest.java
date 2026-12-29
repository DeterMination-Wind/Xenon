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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.AuthResult;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.HealthInfo;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.NodeInfo;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.RoomInfo;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.VersionInfo;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests [LanLinkControlPlaneClient] against a local HTTP fixture.
@NotNullByDefault
public final class LanLinkControlPlaneClientTest {

    @Test
    public void parsesHealthVersionNodesRoomsAndAuth() throws Exception {
        try (MockControlServer server = MockControlServer.start()) {
            LanLinkControlPlaneClient client = server.client();

            HealthInfo health = client.health();
            assertTrue(health.ok());
            assertEquals(2, health.nodesOnline());

            VersionInfo version = client.version();
            assertEquals("0.22.0", version.latest());
            assertEquals("0.18.0", version.min());

            List<NodeInfo> nodes = client.availableNodes("tok-1");
            assertEquals(1, nodes.size());
            assertEquals("node-1", nodes.get(0).id());
            assertEquals("北京BGP", nodes.get(0).name());
            assertEquals(20000, nodes.get(0).tunnelPort());
            assertTrue(nodes.get(0).requiresLogin());

            List<RoomInfo> rooms = client.publicRooms();
            assertEquals(1, rooms.size());
            assertEquals("ABCD12", rooms.get(0).code());
            assertEquals("ll-bj.mdtbbs.xyc.ink:31001", rooms.get(0).publicAddress());

            RoomInfo room = client.room("abcd12");
            assertEquals("ABCD12", room.code());
            assertEquals("Survival Coop", room.title());
            assertEquals("ll-bj.mdtbbs.xyc.ink:31001", room.publicAddress());

            AuthResult auth = client.login("alice", "secret");
            assertTrue(auth.ok());
            assertEquals("jwt-xyz", auth.token());
            assertNotNull(auth.user());
            assertEquals("Alice", auth.user().displayName());
        }
    }

    @Test
    public void normalizesBaseUrlAndBuildsWsModUri() {
        LanLinkControlPlaneClient client = new LanLinkControlPlaneClient("ll.mdtbbs.cn/");
        assertEquals("https://ll.mdtbbs.cn", client.baseUrl());
        assertEquals("wss://ll.mdtbbs.cn/ws/mod", client.wsModUri().toString());
    }

    private static final class MockControlServer implements AutoCloseable {
        private final HttpServer server;

        static MockControlServer start() throws IOException {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            MockControlServer fixture = new MockControlServer(server);
            server.createContext("/api", fixture::handle);
            server.start();
            return fixture;
        }

        private MockControlServer(HttpServer server) {
            this.server = server;
        }

        LanLinkControlPlaneClient client() {
            return new LanLinkControlPlaneClient(
                    "http://127.0.0.1:" + server.getAddress().getPort(),
                    HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build());
        }

        private void handle(HttpExchange exchange) throws IOException {
            String path = exchange.getRequestURI().getPath();
            String body;
            int status = 200;
            if (path.equals("/api/health")) {
                body = "{\"ok\":true,\"nodes_online\":2}";
            } else if (path.equals("/api/version")) {
                body = "{\"latest\":\"0.22.0\",\"min\":\"0.18.0\",\"url\":\"https://file.mdtbbs.cn/category/LanLink\"}";
            } else if (path.equals("/api/nodes/available")) {
                body = """
                        {"nodes":[{"id":"node-1","name":"北京BGP","addr":"ll-bj.mdtbbs.xyc.ink",
                        "tunnel_port":20000,"rooms":3,"sessions":5,"mbps_used":1.5,
                        "access":"login","requires_login":true,"usable":true,"official":true}]}
                        """;
            } else if (path.equals("/api/rooms/public")) {
                body = """
                        {"rooms":[{"code":"ABCD12","name":"coop","display_name":"Survival Coop",
                        "owner":"Alice","players":3,"node":{"id":"node-1","name":"北京BGP",
                        "addr":"ll-bj.mdtbbs.xyc.ink","room_port":31001}}]}
                        """;
            } else if (path.equals("/api/rooms/ABCD12")) {
                body = """
                        {"code":"ABCD12","name":"coop","display_name":"Survival Coop",
                        "owner":{"username":"Alice"},"player_count":3,
                        "node":{"id":"node-1","name":"北京BGP","addr":"ll-bj.mdtbbs.xyc.ink","room_port":31001}}
                        """;
            } else if (path.equals("/api/auth/login")) {
                body = """
                        {"ok":true,"token":"jwt-xyz","user":{"id":7,"username":"alice",
                        "display_name":"Alice","role":"user","phone_verified":true}}
                        """;
            } else {
                status = 404;
                body = "{\"error\":\"not_found\"}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            } finally {
                exchange.close();
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
