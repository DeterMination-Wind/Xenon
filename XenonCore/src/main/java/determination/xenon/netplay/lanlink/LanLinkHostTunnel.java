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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/// Built-in LanLink host relay tunnel (protocol v3 + `LLK1` TCP + `LLKU` UDP).
///
/// Allows Xenon to host a LanLink room directly without requiring the LanLink
/// mod inside Mindustry. Connects to `<controlUrl>/ws/mod`, creates a room with
/// `vanilla_join: true`, opens the `LLK1` TCP control/data relay links, and runs
/// the `LLKU` UDP relay bridge forwarding traffic to `127.0.0.1:<gamePort>`.
@NotNullByDefault
public final class LanLinkHostTunnel implements AutoCloseable {

    /// Protocol version spoken by LanLink v0.22.0.
    public static final int PROTOCOL_VERSION = 3;

    /// Reported client mod version.
    public static final String DEFAULT_MOD_VERSION = "0.22.0";

    private static final Duration WS_CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final int TCP_CONNECT_TIMEOUT_MS = 8000;
    private static final long GAME_CONNECT_WINDOW_MS = 6000L;
    private static final int GAME_CONNECT_ATTEMPT_MS = 1200;
    private static final int TCP_BUFFER_SIZE = 16384;
    private static final long UDP_REGISTER_INTERVAL_SEC = 15L;
    private static final long UDP_IDLE_TIMEOUT_MS = 150_000L;
    private static final int MAX_UDP_SESSIONS = 64;
    private static final int MAX_WS_TEXT_BYTES = 1024 * 1024;
    private static final HttpClient SHARED_HTTP = HttpClient.newBuilder()
            .connectTimeout(WS_CONNECT_TIMEOUT)
            .build();

    /// Configuration for one hosted LanLink room.
    ///
    /// @param controlUrl      LanLink control-plane origin
    /// @param roomName        human-readable room name
    /// @param publicRoom      whether to list the room on `/api/rooms/public`
    /// @param gamePort        local Mindustry host port (default `6567`)
    /// @param build           Mindustry build number reported in `hello`
    /// @param modVersion      mod version reported in `hello`
    /// @param token           optional LanLink bearer token
    /// @param nodeId          optional preferred relay node id
    /// @param relayAddr       optional explicit relay host override
    /// @param relayTunnelPort optional explicit relay tunnel port override
    public record Config(String controlUrl, String roomName, boolean publicRoom, int gamePort,
                         int build, String modVersion, @Nullable String token,
                         @Nullable String nodeId, @Nullable String relayAddr,
                         int relayTunnelPort) {

        /// Convenience constructor with default build and mod version.
        public Config(String controlUrl, String roomName, boolean publicRoom, int gamePort,
                      @Nullable String token, @Nullable String nodeId) {
            this(controlUrl, roomName, publicRoom, gamePort, 146, DEFAULT_MOD_VERSION,
                    token, nodeId, null, 0);
        }
    }

    /// Room metadata returned by the `room_ok` control-plane frame.
    ///
    /// @param code        room join code
    /// @param displayName room display name
    /// @param nodeId      assigned relay node id
    /// @param nodeName    assigned relay node name
    /// @param nodeAddr    relay node host
    /// @param tunnelPort  relay tunnel port (`LLK1`/`LLKU`)
    /// @param roomPort    public relay port joinable by vanilla clients
    public record RoomCreated(String code, String displayName, String nodeId, String nodeName,
                              String nodeAddr, int tunnelPort, int roomPort) {

        /// Public `host:port` relay address joinable without the LanLink mod.
        public String publicAddress() {
            return nodeAddr.isBlank() || roomPort <= 0 ? "" : nodeAddr + ":" + roomPort;
        }
    }

    private final Config config;
    private final Consumer<RoomCreated> onRoomCreated;
    private final Consumer<String> onStatus;
    private final Consumer<String> onFailure;

    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean failureReported = new AtomicBoolean();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "xenon-lanlink-host");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<Integer, SocketPair> tcpConnections = new ConcurrentHashMap<>();
    private final Map<Integer, UdpSession> udpSessions = new ConcurrentHashMap<>();
    private final Object tcpControlWriteLock = new Object();
    private final StringBuilder wsTextBuffer = new StringBuilder();

    private CompletableFuture<WebSocket> wsSendChain = CompletableFuture.completedFuture(null);
    private volatile @Nullable WebSocket controlWs;
    private volatile @Nullable Socket tcpControlSocket;
    private volatile @Nullable OutputStream tcpControlOut;
    private volatile @Nullable DatagramSocket udpRelaySocket;
    private volatile @Nullable RoomCreated room;

    /// Creates and starts the host tunnel.
    ///
    /// @param config        host tunnel configuration
    /// @param onRoomCreated invoked once the room is created and relay bridges are starting
    /// @param onStatus      status updates
    /// @param onFailure     terminal failure callback
    public LanLinkHostTunnel(Config config,
                             Consumer<RoomCreated> onRoomCreated,
                             Consumer<String> onStatus,
                             Consumer<String> onFailure) {
        this.config = config;
        this.onRoomCreated = onRoomCreated;
        this.onStatus = onStatus;
        this.onFailure = onFailure;
        connectControlWs();
    }

    /// The active room info, or `null` before `room_ok`.
    public @Nullable RoomCreated room() {
        return room;
    }

    /// Whether the tunnel is still open.
    public boolean isOpen() {
        return !closed.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        WebSocket ws = controlWs;
        controlWs = null;
        if (ws != null) {
            closeWebSocketGracefully(ws);
        }
        closeQuietly(tcpControlSocket);
        tcpControlSocket = null;
        tcpControlOut = null;
        for (SocketPair pair : tcpConnections.values()) {
            pair.close();
        }
        tcpConnections.clear();
        for (UdpSession session : udpSessions.values()) {
            session.close();
        }
        udpSessions.clear();
        closeQuietly(udpRelaySocket);
        udpRelaySocket = null;
        scheduler.shutdownNow();
    }

    private void connectControlWs() {
        URI wsUri = new LanLinkControlPlaneClient(config.controlUrl()).wsModUri();
        onStatus.accept("Connecting to LanLink control plane");
        SHARED_HTTP.newWebSocketBuilder()
                .connectTimeout(WS_CONNECT_TIMEOUT)
                .buildAsync(wsUri, new ControlWsListener())
                .whenComplete((ws, err) -> {
                    if (err != null) {
                        fail("LanLink WebSocket connect failed: " + unwrapMessage(err));
                        return;
                    }
                    controlWs = ws;
                    if (closed.get()) {
                        controlWs = null;
                        ws.abort();
                        return;
                    }
                    sendHello();
                });
    }

    private void sendHello() {
        JsonObject hello = new JsonObject();
        hello.addProperty("op", "hello");
        hello.addProperty("ver", PROTOCOL_VERSION);
        hello.addProperty("build", config.build());
        hello.addProperty("platform", "desktop");
        hello.addProperty("mod_version", config.modVersion());
        if (config.token() != null && !config.token().isBlank()) {
            hello.addProperty("token", config.token().trim());
        }
        sendWsJson(hello);
    }

    private void sendCreateRoom() {
        JsonObject req = new JsonObject();
        req.addProperty("op", "create_room");
        req.addProperty("name", config.roomName().isBlank() ? "Xenon Room" : config.roomName());
        req.addProperty("public", config.publicRoom());
        req.addProperty("vanilla_join", true);
        req.addProperty("game_port", config.gamePort());
        if (config.nodeId() != null && !config.nodeId().isBlank()) {
            req.addProperty("node_id", config.nodeId().trim());
        }
        if (config.relayAddr() != null && !config.relayAddr().isBlank()) {
            req.addProperty("relay_addr", config.relayAddr().trim());
        }
        if (config.relayTunnelPort() > 0) {
            req.addProperty("relay_tunnel_port", config.relayTunnelPort());
        }
        sendWsJson(req);
    }

    private void handleWsFrame(String text) {
        if (closed.get()) {
            return;
        }
        JsonObject msg;
        try {
            msg = JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException e) {
            Logger.LOG.debug("Ignoring invalid LanLink WS JSON: " + e.getMessage());
            return;
        }
        String op = stringOf(msg, "op");
        switch (op) {
            case "hello_ok" -> {
                onStatus.accept("Creating LanLink room");
                sendCreateRoom();
            }
            case "room_ok" -> handleRoomOk(msg);
            case "ping" -> {
                JsonObject pong = new JsonObject();
                pong.addProperty("op", "pong");
                sendWsJson(pong);
            }
            case "room_closed" -> {
                String reason = stringOf(msg, "reason");
                fail(reason.isBlank() ? "LanLink room closed by server" : "LanLink room closed: " + reason);
            }
            case "error" -> {
                String code = stringOf(msg, "code");
                String detail = stringOf(msg, "msg");
                if (detail.isBlank()) detail = stringOf(msg, "message");
                String combined = !code.isBlank() && !detail.isBlank()
                        ? code + ": " + detail
                        : (!detail.isBlank() ? detail : (!code.isBlank() ? code : "LanLink error"));
                fail(combined);
            }
            default -> Logger.LOG.debug("Ignoring LanLink WS op: " + op);
        }
    }

    private void handleRoomOk(JsonObject msg) {
        String code = stringOf(msg, "code");
        String roomTokenHex = stringOf(msg, "room_token");
        String displayName = stringOf(msg, "display_name");
        if (displayName.isBlank()) {
            displayName = config.roomName();
        }
        JsonObject node = objectOf(msg, "node");
        String nodeId = node == null ? "" : stringOf(node, "id");
        String nodeName = node == null ? "" : stringOf(node, "name");
        String nodeAddr = node == null ? "" : stringOf(node, "addr");
        int tunnelPort = (int) (node == null ? 0 : longOf(node, "tunnel_port", 0));
        int roomPort = (int) (node == null ? 0 : longOf(node, "room_port", 0));

        if (code.isBlank() || roomTokenHex.isBlank() || nodeAddr.isBlank() || tunnelPort <= 0) {
            fail("LanLink room_ok missing relay coordinates");
            return;
        }
        byte[] roomToken;
        try {
            roomToken = LanLinkFrames.hexToBytes(roomTokenHex);
        } catch (IllegalArgumentException e) {
            fail("Invalid LanLink room_token: " + e.getMessage());
            return;
        }

        RoomCreated created = new RoomCreated(code, displayName, nodeId, nodeName,
                nodeAddr, tunnelPort, roomPort);
        room = created;
        onStatus.accept("Starting LanLink TCP/UDP relay");
        startTcpControlLink(nodeAddr, tunnelPort, roomToken);
        startUdpRelayBridge(nodeAddr, tunnelPort, roomToken);
        onRoomCreated.accept(created);
    }

    private void startTcpControlLink(String nodeAddr, int tunnelPort, byte[] roomToken) {
        Thread thread = new Thread(() -> runTcpControlLoop(nodeAddr, tunnelPort, roomToken),
                "xenon-lanlink-tcp-ctrl");
        thread.setDaemon(true);
        thread.start();
    }

    private void runTcpControlLoop(String nodeAddr, int tunnelPort, byte[] roomToken) {
        Socket socket = null;
        try {
            socket = new Socket();
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(nodeAddr, tunnelPort), TCP_CONNECT_TIMEOUT_MS);
            tcpControlSocket = socket;
            if (closed.get()) {
                tcpControlSocket = null;
                closeQuietly(socket);
                return;
            }
            OutputStream out = socket.getOutputStream();
            tcpControlOut = out;
            out.write(LanLinkFrames.encodeTcpHandshake(LanLinkFrames.LINK_CONTROL, roomToken, 0));
            out.flush();

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while (!closed.get() && (line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                handleTcpControlMessage(line, nodeAddr, tunnelPort, roomToken);
            }
            if (!closed.get()) {
                fail("LanLink TCP relay control link closed");
            }
        } catch (IOException e) {
            if (!closed.get()) {
                fail("LanLink TCP relay failed: " + e.getMessage());
            }
        } finally {
            closeQuietly(socket);
        }
    }

    private void handleTcpControlMessage(String line, String nodeAddr, int tunnelPort, byte[] roomToken) {
        JsonObject msg;
        try {
            msg = JsonParser.parseString(line).getAsJsonObject();
        } catch (RuntimeException e) {
            Logger.LOG.debug("Ignoring malformed LanLink TCP control line");
            return;
        }
        String op = stringOf(msg, "op");
        switch (op) {
            case "new_conn" -> {
                int connId = (int) longOf(msg, "id", -1);
                if (connId < 0) return;
                JsonObject accept = new JsonObject();
                accept.addProperty("op", "accept_conn");
                accept.addProperty("id", connId);
                sendTcpControlJson(accept);
                Thread bridgeThread = new Thread(
                        () -> openTcpDataBridge(nodeAddr, tunnelPort, roomToken, connId),
                        "xenon-lanlink-tcp-" + connId);
                bridgeThread.setDaemon(true);
                bridgeThread.start();
            }
            case "conn_closed" -> {
                int connId = (int) longOf(msg, "id", -1);
                SocketPair pair = tcpConnections.remove(connId);
                if (pair != null) {
                    pair.close();
                }
            }
            case "ping" -> {
                JsonObject pong = new JsonObject();
                pong.addProperty("op", "pong");
                sendTcpControlJson(pong);
            }
            default -> Logger.LOG.debug("Ignoring LanLink TCP control op: " + op);
        }
    }

    private void sendTcpControlJson(JsonObject msg) {
        OutputStream out = tcpControlOut;
        if (out == null || closed.get()) return;
        byte[] bytes = (msg.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (tcpControlWriteLock) {
            try {
                out.write(bytes);
                out.flush();
            } catch (IOException e) {
                Logger.LOG.debug("LanLink TCP control write failed: " + e.getMessage());
            }
        }
    }

    private void openTcpDataBridge(String nodeAddr, int tunnelPort, byte[] roomToken, int connId) {
        Socket relaySocket = null;
        Socket gameSocket = null;
        try {
            relaySocket = new Socket();
            relaySocket.setTcpNoDelay(true);
            relaySocket.connect(new InetSocketAddress(nodeAddr, tunnelPort), TCP_CONNECT_TIMEOUT_MS);
            OutputStream relayOut = relaySocket.getOutputStream();
            relayOut.write(LanLinkFrames.encodeTcpHandshake(LanLinkFrames.LINK_DATA, roomToken, connId));
            relayOut.flush();

            gameSocket = connectLocalGameTcp();
            SocketPair pair = new SocketPair(relaySocket, gameSocket);
            SocketPair previous = tcpConnections.put(connId, pair);
            if (previous != null) {
                previous.close();
            }
            if (closed.get()) {
                tcpConnections.remove(connId, pair);
                pair.close();
                return;
            }

            Socket finalRelay = relaySocket;
            Socket finalGame = gameSocket;
            Thread reverse = new Thread(() -> {
                copyStream(finalGame, finalRelay);
                pair.close();
            }, "xenon-lanlink-tcp-rev-" + connId);
            reverse.setDaemon(true);
            reverse.start();

            copyStream(finalRelay, finalGame);
        } catch (IOException e) {
            Logger.LOG.debug("LanLink TCP data bridge " + connId + " ended: " + e.getMessage());
        } finally {
            SocketPair current = tcpConnections.get(connId);
            if (current != null && current.matches(relaySocket, gameSocket)) {
                tcpConnections.remove(connId, current);
                current.close();
            } else {
                closeQuietly(relaySocket);
                closeQuietly(gameSocket);
            }
        }
    }

    private Socket connectLocalGameTcp() throws IOException {
        long deadline = System.currentTimeMillis() + GAME_CONNECT_WINDOW_MS;
        IOException last = null;
        while (!closed.get()) {
            Socket socket = new Socket();
            try {
                socket.setTcpNoDelay(true);
                socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), config.gamePort()),
                        GAME_CONNECT_ATTEMPT_MS);
                return socket;
            } catch (IOException e) {
                closeQuietly(socket);
                last = e;
                if (System.currentTimeMillis() >= deadline) {
                    throw last;
                }
                try {
                    Thread.sleep(200L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted connecting to local Mindustry host", ie);
                }
            }
        }
        throw new IOException("LanLink tunnel closed");
    }

    private void copyStream(Socket from, Socket to) {
        byte[] buffer = new byte[TCP_BUFFER_SIZE];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int read;
            while (!closed.get() && (read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                out.flush();
            }
        } catch (IOException ignored) {
            // Normal close or peer disconnect.
        }
    }

    private void startUdpRelayBridge(String nodeAddr, int tunnelPort, byte[] roomToken) {
        if (closed.get()) return;
        try {
            scheduler.execute(() -> initUdpRelayBridge(nodeAddr, tunnelPort, roomToken));
        } catch (RuntimeException ignored) {
            // Tunnel is closing.
        }
    }

    private void initUdpRelayBridge(String nodeAddr, int tunnelPort, byte[] roomToken) {
        if (closed.get()) return;
        try {
            InetSocketAddress relayTarget = new InetSocketAddress(InetAddress.getByName(nodeAddr), tunnelPort);
            DatagramSocket socket = new DatagramSocket();
            socket.setSoTimeout(1000);
            udpRelaySocket = socket;
            if (closed.get()) {
                udpRelaySocket = null;
                closeQuietly(socket);
                return;
            }

            byte[] registerPacket = LanLinkFrames.encodeUdpRegister(roomToken);
            sendUdpRegister(socket, relayTarget, registerPacket);
            scheduler.scheduleAtFixedRate(() -> {
                if (closed.get()) return;
                sendUdpRegister(socket, relayTarget, registerPacket);
                sweepIdleUdpSessions();
            }, UDP_REGISTER_INTERVAL_SEC, UDP_REGISTER_INTERVAL_SEC, TimeUnit.SECONDS);

            Thread receiver = new Thread(() -> runUdpRelayReceiveLoop(socket, relayTarget),
                    "xenon-lanlink-udp-recv");
            receiver.setDaemon(true);
            receiver.start();
        } catch (IOException | RuntimeException e) {
            if (!closed.get()) {
                Logger.LOG.warning("LanLink UDP relay bridge disabled: " + e.getMessage());
            }
        }
    }

    private void sendUdpRegister(DatagramSocket socket, InetSocketAddress relayTarget, byte[] registerPacket) {
        try {
            socket.send(new DatagramPacket(registerPacket, registerPacket.length, relayTarget));
        } catch (IOException e) {
            if (!closed.get()) {
                Logger.LOG.debug("LanLink UDP register failed: " + e.getMessage());
            }
        }
    }

    private void runUdpRelayReceiveLoop(DatagramSocket relaySocket, InetSocketAddress relayTarget) {
        byte[] buffer = new byte[LanLinkFrames.UDP_MAX_PACKET];
        InetSocketAddress localGame = new InetSocketAddress(InetAddress.getLoopbackAddress(), config.gamePort());
        while (!closed.get() && !relaySocket.isClosed()) {
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            try {
                relaySocket.receive(packet);
            } catch (SocketTimeoutException ignored) {
                continue;
            } catch (IOException e) {
                if (!closed.get()) {
                    Logger.LOG.debug("LanLink UDP relay receiver stopped: " + e.getMessage());
                }
                return;
            }
            LanLinkFrames.UdpFrame frame = LanLinkFrames.decodeUdp(packet.getData(), packet.getLength());
            if (frame == null) continue;
            if (frame.type() == LanLinkFrames.UDP_TYPE_CLOSE) {
                UdpSession session = udpSessions.remove(frame.sessionId());
                if (session != null) session.close();
                continue;
            }
            if (frame.type() != LanLinkFrames.UDP_TYPE_DATA) {
                continue;
            }
            UdpSession session = getOrCreateUdpSession(frame.sessionId(), relaySocket, relayTarget);
            if (session != null) {
                session.forwardToGame(frame.payload(), localGame);
            }
        }
    }

    private @Nullable UdpSession getOrCreateUdpSession(int sessionId,
                                                       DatagramSocket relaySocket,
                                                       InetSocketAddress relayTarget) {
        UdpSession existing = udpSessions.get(sessionId);
        if (existing != null) {
            if (!existing.isClosed()) {
                return existing;
            }
            udpSessions.remove(sessionId, existing);
        }
        if (closed.get() || udpSessions.size() >= MAX_UDP_SESSIONS) {
            return null;
        }
        try {
            UdpSession created = new UdpSession(sessionId, relaySocket, relayTarget);
            UdpSession raced = udpSessions.putIfAbsent(sessionId, created);
            if (raced != null) {
                created.close();
                return raced.isClosed() ? null : raced;
            }
            if (closed.get()) {
                udpSessions.remove(sessionId, created);
                created.close();
                return null;
            }
            created.start();
            return created;
        } catch (IOException e) {
            Logger.LOG.debug("Cannot open local UDP socket for LanLink session " + sessionId);
            return null;
        }
    }

    private void sweepIdleUdpSessions() {
        long now = System.currentTimeMillis();
        for (Map.Entry<Integer, UdpSession> entry : udpSessions.entrySet()) {
            if (now - entry.getValue().lastActiveMillis > UDP_IDLE_TIMEOUT_MS) {
                if (udpSessions.remove(entry.getKey(), entry.getValue())) {
                    entry.getValue().close();
                }
            }
        }
    }

    private synchronized void sendWsJson(JsonObject frame) {
        WebSocket ws = controlWs;
        if (ws == null || ws.isOutputClosed() || closed.get()) {
            return;
        }
        String text = frame.toString();
        wsSendChain = wsSendChain.thenCompose(ignored -> {
            if (closed.get() || ws.isOutputClosed()) {
                return CompletableFuture.completedFuture(ws);
            }
            return ws.sendText(text, true);
        }).exceptionally(err -> {
            if (!closed.get()) {
                Logger.LOG.debug("LanLink WS send failed: " + unwrapMessage(err));
            }
            return ws;
        });
    }

    private synchronized void closeWebSocketGracefully(WebSocket ws) {
        JsonObject closeRoom = new JsonObject();
        closeRoom.addProperty("op", "close_room");
        String closeText = closeRoom.toString();
        wsSendChain = wsSendChain.thenCompose(ignored -> {
            if (ws.isOutputClosed()) {
                return CompletableFuture.completedFuture(ws);
            }
            return ws.sendText(closeText, true)
                    .thenCompose(sent -> sent.sendClose(WebSocket.NORMAL_CLOSURE, "closed"));
        }).orTimeout(500L, TimeUnit.MILLISECONDS).whenComplete((ignored, err) -> ws.abort());
    }

    private void fail(String message) {
        if (failureReported.compareAndSet(false, true)) {
            onFailure.accept(message);
        }
        close();
    }

    private final class ControlWsListener implements WebSocket.Listener {
        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            if (wsTextBuffer.length() + data.length() > MAX_WS_TEXT_BYTES) {
                wsTextBuffer.setLength(0);
                fail("LanLink control message exceeded size limit");
                return null;
            }
            wsTextBuffer.append(data);
            if (last) {
                String full = wsTextBuffer.toString();
                wsTextBuffer.setLength(0);
                handleWsFrame(full);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (!closed.get()) {
                fail("LanLink control channel closed (" + statusCode + ")");
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            if (!closed.get()) {
                fail("LanLink control error: " + unwrapMessage(error));
            }
        }
    }

    private final class UdpSession {
        private final int sessionId;
        private final DatagramSocket localSocket;
        private final DatagramSocket relaySocket;
        private final InetSocketAddress relayTarget;
        private volatile long lastActiveMillis = System.currentTimeMillis();
        private volatile boolean sessionClosed;

        UdpSession(int sessionId, DatagramSocket relaySocket, InetSocketAddress relayTarget) throws IOException {
            this.sessionId = sessionId;
            this.relaySocket = relaySocket;
            this.relayTarget = relayTarget;
            this.localSocket = new DatagramSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            this.localSocket.setSoTimeout(1000);
        }

        void start() {
            Thread reader = new Thread(this::pumpFromGame, "xenon-lanlink-udp-" + sessionId);
            reader.setDaemon(true);
            reader.start();
        }

        void forwardToGame(byte[] payload, InetSocketAddress gameAddr) {
            lastActiveMillis = System.currentTimeMillis();
            try {
                localSocket.send(new DatagramPacket(payload, payload.length, gameAddr));
            } catch (IOException ignored) {
                // Socket may be closing.
            }
        }

        boolean isClosed() {
            return sessionClosed || localSocket.isClosed();
        }

        void close() {
            sessionClosed = true;
            closeQuietly(localSocket);
        }

        private void pumpFromGame() {
            byte[] buf = new byte[LanLinkFrames.UDP_MAX_PACKET - LanLinkFrames.UDP_SESSION_HEADER_SIZE];
            try {
                while (!closed.get() && !sessionClosed && !localSocket.isClosed()) {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    try {
                        localSocket.receive(packet);
                    } catch (SocketTimeoutException ignored) {
                        continue;
                    } catch (IOException e) {
                        return;
                    }
                    lastActiveMillis = System.currentTimeMillis();
                    byte[] framed = LanLinkFrames.encodeUdpData(sessionId, packet.getData(), 0, packet.getLength());
                    try {
                        relaySocket.send(new DatagramPacket(framed, framed.length, relayTarget));
                    } catch (IOException e) {
                        return;
                    }
                }
            } finally {
                udpSessions.remove(sessionId, this);
                close();
            }
        }
    }

    private static final class SocketPair {
        private final Socket a;
        private final Socket b;

        SocketPair(Socket a, Socket b) {
            this.a = a;
            this.b = b;
        }

        boolean matches(@Nullable Socket first, @Nullable Socket second) {
            return a == first && b == second;
        }

        void close() {
            closeQuietly(a);
            closeQuietly(b);
        }
    }

    private static String unwrapMessage(@Nullable Throwable err) {
        if (err == null) return "unknown error";
        Throwable cur = err;
        while (cur.getCause() != null && cur.getCause() != cur) {
            cur = cur.getCause();
        }
        return cur.getMessage() == null ? cur.getClass().getSimpleName() : cur.getMessage();
    }

    private static @Nullable JsonObject objectOf(JsonObject parent, String key) {
        JsonElement el = parent.get(key);
        return el != null && el.isJsonObject() ? el.getAsJsonObject() : null;
    }

    private static String stringOf(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return el == null || el.isJsonNull() || !el.isJsonPrimitive() ? "" : el.getAsString();
    }

    private static long longOf(JsonObject obj, String key, long fallback) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull()) return fallback;
        try {
            return el.getAsLong();
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static void closeQuietly(@Nullable AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
                // Closing best-effort.
            }
        }
    }
}
