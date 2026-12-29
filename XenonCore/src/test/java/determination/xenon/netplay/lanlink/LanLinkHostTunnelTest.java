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

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/// End-to-end test of [LanLinkHostTunnel] covering `/ws/mod` handshake,
/// `LLK1` TCP relay bridging, and `LLKU` UDP relay bridging to loopback game sockets.
@NotNullByDefault
public final class LanLinkHostTunnelTest {

    private static final String ROOM_TOKEN_HEX = "00112233445566778899aabbccddeeff";

    @Test
    public void bridgesControlWsTcpAndUdpEndToEnd() throws Exception {
        // Bind matching local game TCP+UDP port
        ServerSocket gameTcp = null;
        DatagramSocket gameUdp = null;
        for (int i = 0; i < 10; i++) {
            ServerSocket t = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
            try {
                DatagramSocket u = new DatagramSocket(
                        new InetSocketAddress(InetAddress.getLoopbackAddress(), t.getLocalPort()));
                gameTcp = t;
                gameUdp = u;
                break;
            } catch (IOException e) {
                t.close();
            }
        }
        assertNotNull(gameTcp);
        assertNotNull(gameUdp);
        int gamePort = gameTcp.getLocalPort();

        // Bind matching fake relay TCP+UDP port
        ServerSocket relayTcp = null;
        DatagramSocket relayUdp = null;
        for (int i = 0; i < 10; i++) {
            ServerSocket t = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
            try {
                DatagramSocket u = new DatagramSocket(
                        new InetSocketAddress(InetAddress.getLoopbackAddress(), t.getLocalPort()));
                relayTcp = t;
                relayUdp = u;
                break;
            } catch (IOException e) {
                t.close();
            }
        }
        assertNotNull(relayTcp);
        assertNotNull(relayUdp);
        int relayPort = relayTcp.getLocalPort();

        ServerSocket wsServer = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        int wsPort = wsServer.getLocalPort();

        // Echo local game TCP server
        ServerSocket finalGameTcp = gameTcp;
        Thread gameTcpThread = new Thread(() -> {
            try (Socket s = finalGameTcp.accept()) {
                byte[] buf = new byte[64];
                int n = s.getInputStream().read(buf);
                if (n > 0) {
                    s.getOutputStream().write(buf, 0, n);
                    s.getOutputStream().flush();
                }
            } catch (IOException ignored) {
                // Test teardown.
            }
        }, "test-game-tcp");
        gameTcpThread.setDaemon(true);
        gameTcpThread.start();

        // Echo local game UDP server
        DatagramSocket finalGameUdp = gameUdp;
        Thread gameUdpThread = new Thread(() -> {
            try {
                byte[] buf = new byte[256];
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                finalGameUdp.receive(pkt);
                finalGameUdp.send(new DatagramPacket(pkt.getData(), pkt.getLength(),
                        pkt.getAddress(), pkt.getPort()));
            } catch (IOException ignored) {
                // Test teardown.
            }
        }, "test-game-udp");
        gameUdpThread.setDaemon(true);
        gameUdpThread.start();

        // Minimal RFC 6455 WS server for /ws/mod
        Thread wsThread = new Thread(() -> runFakeWsMod(wsServer, relayPort), "test-ws-mod");
        wsThread.setDaemon(true);
        wsThread.start();

        CompletableFuture<String> tcpEchoed = new CompletableFuture<>();
        CompletableFuture<String> udpEchoed = new CompletableFuture<>();
        ServerSocket finalRelayTcp = relayTcp;
        Thread relayTcpThread = new Thread(() -> {
            try (Socket ctrl = finalRelayTcp.accept()) {
                byte[] hs = readExact(ctrl.getInputStream(), LanLinkFrames.TCP_HANDSHAKE_SIZE);
                LanLinkFrames.TcpHandshake decoded = LanLinkFrames.decodeTcpHandshake(hs);
                assertEquals(LanLinkFrames.LINK_CONTROL, decoded.linkType());
                assertEquals(0, decoded.connId());

                // Trigger a new guest connection id=7
                ctrl.getOutputStream().write("{\"op\":\"new_conn\",\"id\":7,\"addr\":\"1.2.3.4\"}\n"
                        .getBytes(StandardCharsets.UTF_8));
                ctrl.getOutputStream().flush();

                BufferedReader br = new BufferedReader(
                        new InputStreamReader(ctrl.getInputStream(), StandardCharsets.UTF_8));
                String acceptLine = br.readLine();
                JsonObject accept = JsonParser.parseString(acceptLine).getAsJsonObject();
                assertEquals("accept_conn", accept.get("op").getAsString());
                assertEquals(7, accept.get("id").getAsInt());

                try (Socket data = finalRelayTcp.accept()) {
                    byte[] dataHs = readExact(data.getInputStream(), LanLinkFrames.TCP_HANDSHAKE_SIZE);
                    LanLinkFrames.TcpHandshake d = LanLinkFrames.decodeTcpHandshake(dataHs);
                    assertEquals(LanLinkFrames.LINK_DATA, d.linkType());
                    assertEquals(7, d.connId());

                    data.getOutputStream().write("hello-tcp".getBytes(StandardCharsets.UTF_8));
                    data.getOutputStream().flush();
                    byte[] reply = readExact(data.getInputStream(), 9);
                    tcpEchoed.complete(new String(reply, StandardCharsets.UTF_8));
                }
                // Keep the TCP control link alive until UDP check finishes
                udpEchoed.get(8, TimeUnit.SECONDS);
            } catch (Throwable t) {
                tcpEchoed.completeExceptionally(t);
            }
        }, "test-relay-tcp");
        relayTcpThread.setDaemon(true);
        relayTcpThread.start();

        DatagramSocket finalRelayUdp = relayUdp;
        Thread relayUdpThread = new Thread(() -> {
            try {
                byte[] buf = new byte[512];
                DatagramPacket regPkt = new DatagramPacket(buf, buf.length);
                finalRelayUdp.receive(regPkt);
                LanLinkFrames.UdpFrame reg = LanLinkFrames.decodeUdp(regPkt.getData(), regPkt.getLength());
                assertNotNull(reg);
                assertEquals(LanLinkFrames.UDP_TYPE_REGISTER, reg.type());

                byte[] payload = "hello-udp".getBytes(StandardCharsets.UTF_8);
                byte[] dataOut = LanLinkFrames.encodeUdpData(9, payload, 0, payload.length);
                finalRelayUdp.send(new DatagramPacket(dataOut, dataOut.length,
                        regPkt.getAddress(), regPkt.getPort()));

                DatagramPacket respPkt = new DatagramPacket(buf, buf.length);
                finalRelayUdp.receive(respPkt);
                LanLinkFrames.UdpFrame resp = LanLinkFrames.decodeUdp(respPkt.getData(), respPkt.getLength());
                assertNotNull(resp);
                assertEquals(LanLinkFrames.UDP_TYPE_DATA, resp.type());
                assertEquals(9, resp.sessionId());
                udpEchoed.complete(new String(resp.payload(), StandardCharsets.UTF_8));
            } catch (Throwable t) {
                udpEchoed.completeExceptionally(t);
            }
        }, "test-relay-udp");
        relayUdpThread.setDaemon(true);
        relayUdpThread.start();

        CompletableFuture<LanLinkHostTunnel.RoomCreated> createdFuture = new CompletableFuture<>();
        LanLinkHostTunnel.Config config = new LanLinkHostTunnel.Config(
                "http://127.0.0.1:" + wsPort,
                "Test Room",
                true,
                gamePort,
                "token-abc",
                "node-1");

        try (LanLinkHostTunnel tunnel = new LanLinkHostTunnel(
                config,
                createdFuture::complete,
                status -> { },
                err -> createdFuture.completeExceptionally(new AssertionError(err)))) {

            LanLinkHostTunnel.RoomCreated created = createdFuture.get(8, TimeUnit.SECONDS);
            assertEquals("ROOM99", created.code());
            assertEquals("127.0.0.1:31099", created.publicAddress());
            assertEquals("hello-tcp", tcpEchoed.get(8, TimeUnit.SECONDS));
            assertEquals("hello-udp", udpEchoed.get(8, TimeUnit.SECONDS));
        } finally {
            wsServer.close();
            relayTcp.close();
            relayUdp.close();
            gameTcp.close();
            gameUdp.close();
        }
    }

    private static void runFakeWsMod(ServerSocket server, int relayPort) {
        try (Socket client = server.accept()) {
            BufferedReader br = new BufferedReader(
                    new InputStreamReader(client.getInputStream(), StandardCharsets.ISO_8859_1));
            String key = "";
            String line;
            while ((line = br.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase(java.util.Locale.ROOT).startsWith("sec-websocket-key:")) {
                    key = line.substring("sec-websocket-key:".length()).trim();
                }
            }
            MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
            String accept = Base64.getEncoder().encodeToString(
                    sha1.digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                            .getBytes(StandardCharsets.ISO_8859_1)));
            OutputStream out = client.getOutputStream();
            String response = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(response.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();

            InputStream in = client.getInputStream();
            String hello = readWsTextFrame(in);
            JsonObject helloObj = JsonParser.parseString(hello).getAsJsonObject();
            assertEquals("hello", helloObj.get("op").getAsString());
            assertEquals(3, helloObj.get("ver").getAsInt());

            writeWsTextFrame(out, "{\"op\":\"hello_ok\",\"protocol\":3}");

            String create = readWsTextFrame(in);
            JsonObject createObj = JsonParser.parseString(create).getAsJsonObject();
            assertEquals("create_room", createObj.get("op").getAsString());
            assertEquals(true, createObj.get("vanilla_join").getAsBoolean());

            writeWsTextFrame(out, "{\"op\":\"room_ok\",\"code\":\"ROOM99\",\"room_token\":\""
                    + ROOM_TOKEN_HEX + "\",\"display_name\":\"Test Room\",\"node\":{"
                    + "\"id\":\"node-1\",\"name\":\"Local\",\"addr\":\"127.0.0.1\","
                    + "\"tunnel_port\":" + relayPort + ",\"room_port\":31099}}");

            // Keep WS open until client closes
            readWsTextFrame(in);
        } catch (Exception ignored) {
            // Test teardown.
        }
    }

    private static String readWsTextFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 == -1) throw new IOException("EOF");
        int b1 = in.read();
        boolean masked = (b1 & 0x80) != 0;
        int len = b1 & 0x7F;
        if (len == 126) {
            len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
        }
        byte[] mask = masked ? readExact(in, 4) : new byte[0];
        byte[] payload = readExact(in, len);
        if (masked) {
            for (int i = 0; i < payload.length; i++) {
                payload[i] ^= mask[i % 4];
            }
        }
        return new String(payload, StandardCharsets.UTF_8);
    }

    private static void writeWsTextFrame(OutputStream out, String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        out.write(0x81);
        if (payload.length < 126) {
            out.write(payload.length);
        } else {
            out.write(126);
            out.write((payload.length >>> 8) & 0xFF);
            out.write(payload.length & 0xFF);
        }
        out.write(payload);
        out.flush();
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] out = new byte[length];
        int offset = 0;
        while (offset < length) {
            int n = in.read(out, offset, length - offset);
            if (n < 0) throw new IOException("Unexpected EOF");
            offset += n;
        }
        return out;
    }
}
