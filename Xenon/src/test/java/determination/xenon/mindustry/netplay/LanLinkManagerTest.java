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
package determination.xenon.mindustry.netplay;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient;
import determination.xenon.netplay.lanlink.LanLinkGuestProxy;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests [LanLinkManager] guest join, leave, and error handling.
@NotNullByDefault
public final class LanLinkManagerTest {

    @Test
    public void joinsRoomByCodeAndStartsGuestProxy() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/rooms/ABCD12", this::handleRoom);
        server.start();
        try {
            LanLinkControlPlaneClient client = new LanLinkControlPlaneClient(
                    "http://127.0.0.1:" + server.getAddress().getPort());
            LanLinkManager manager = new LanLinkManager(
                    client,
                    () -> false,
                    (cfg, onRoom, onStatus, onFailure) -> {
                        throw new AssertionError("host tunnel should not be called");
                    },
                    (host, port, preferred, name, players, advertise) ->
                            new LanLinkGuestProxy(host, port, 0, name, players, false));

            CountDownLatch ready = new CountDownLatch(1);
            manager.setStateListener(() -> {
                if (manager.phase() == LanLinkManager.Phase.GUEST_READY
                        || manager.phase() == LanLinkManager.Phase.ERROR) {
                    ready.countDown();
                }
            });

            manager.joinRoomByCode("abcd12");
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            assertEquals(LanLinkManager.Phase.GUEST_READY, manager.phase());
            assertEquals("ABCD12", manager.roomCode());
            assertEquals("127.0.0.1:31001", manager.publicAddress());
            assertTrue(manager.localAddress().startsWith("127.0.0.1:"));

            manager.leave();
            assertEquals(LanLinkManager.Phase.IDLE, manager.phase());
            assertEquals("", manager.roomCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    public void rejectsBlankRoomCode() {
        LanLinkManager manager = new LanLinkManager(
                new LanLinkControlPlaneClient("http://127.0.0.1:1"),
                () -> false,
                (cfg, onRoom, onStatus, onFailure) -> {
                    throw new AssertionError("unused");
                },
                (host, port, preferred, name, players, advertise) -> {
                    throw new AssertionError("unused");
                });
        manager.joinRoomByCode("   ");
        assertEquals(LanLinkManager.Phase.ERROR, manager.phase());
    }

    private void handleRoom(HttpExchange exchange) throws IOException {
        byte[] bytes = """
                {"code":"ABCD12","display_name":"Test Room","players":2,
                 "node":{"id":"node-1","name":"Local","addr":"127.0.0.1","room_port":31001}}
                """.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        } finally {
            exchange.close();
        }
    }
}
