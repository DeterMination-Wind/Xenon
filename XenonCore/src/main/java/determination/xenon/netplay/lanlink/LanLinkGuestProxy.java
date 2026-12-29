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

import determination.xenon.mindustry.netplay.MindustryLanAdvertiser;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/// Local TCP + UDP proxy forwarding a local Mindustry client to a LanLink
/// room's public relay address (`nodeAddr:roomPort`), optionally advertising
/// the room on Mindustry's local LAN discovery list.
///
/// Guests without the LanLink mod can either connect directly to
/// `nodeAddr:roomPort` or join via this local proxy (which surfaces the room
/// automatically in Mindustry's LAN list).
@NotNullByDefault
public final class LanLinkGuestProxy implements AutoCloseable {

    private static final int BIND_ATTEMPTS = 12;
    private static final int TCP_CONNECT_TIMEOUT_MS = 8000;
    private static final int TCP_BUFFER_SIZE = 16384;
    private static final int MAX_UDP_PEERS = 64;

    private final InetSocketAddress remoteTarget;
    private final ServerSocket tcpServer;
    private final DatagramSocket udpServer;
    private final int localPort;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<Socket> activeTcpSockets = ConcurrentHashMap.newKeySet();
    private final Map<InetSocketAddress, UdpPeer> udpPeers = new ConcurrentHashMap<>();
    private volatile @Nullable MindustryLanAdvertiser advertiser;

    /// Starts a local proxy forwarding TCP and UDP to `remoteHost:remotePort`.
    ///
    /// @param remoteHost         LanLink relay host
    /// @param remotePort         LanLink public room port
    /// @param preferredLocalPort preferred local bind port (e.g. `6567`), or `0`
    /// @param roomName           room name for LAN advertisement
    /// @param players            current player count
    /// @param advertiseLan       whether to start [MindustryLanAdvertiser]
    /// @throws IOException when the proxy sockets cannot be bound
    public LanLinkGuestProxy(String remoteHost, int remotePort, int preferredLocalPort,
                             String roomName, int players, boolean advertiseLan) throws IOException {
        this.remoteTarget = new InetSocketAddress(InetAddress.getByName(remoteHost), remotePort);
        BoundPair bound = bindMatchingPort(preferredLocalPort);
        this.tcpServer = bound.tcp();
        this.udpServer = bound.udp();
        this.localPort = bound.port();

        Thread tcpAccept = new Thread(this::acceptTcpLoop, "xenon-lanlink-guest-tcp");
        tcpAccept.setDaemon(true);
        tcpAccept.start();

        Thread udpRecv = new Thread(this::receiveUdpLoop, "xenon-lanlink-guest-udp");
        udpRecv.setDaemon(true);
        udpRecv.start();

        if (advertiseLan) {
            MindustryLanAdvertiser lan = new MindustryLanAdvertiser(
                    new MindustryLanAdvertiser.Config(
                            roomName.isBlank() ? "LanLink Room" : roomName,
                            "LanLink",
                            Math.max(1, players),
                            16,
                            localPort,
                            0,
                            "LanLink relay room"));
            if (lan.start()) {
                this.advertiser = lan;
            } else {
                lan.close();
            }
        }
    }

    /// Local port bound for both TCP and UDP.
    public int localPort() {
        return localPort;
    }

    /// Loopback `127.0.0.1:<port>` address for the local Mindustry client.
    public String localAddress() {
        return "127.0.0.1:" + localPort;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        MindustryLanAdvertiser lan = advertiser;
        advertiser = null;
        if (lan != null) {
            lan.close();
        }
        closeQuietly(tcpServer);
        closeQuietly(udpServer);
        for (Socket socket : activeTcpSockets) {
            closeQuietly(socket);
        }
        activeTcpSockets.clear();
        for (UdpPeer peer : udpPeers.values()) {
            peer.close();
        }
        udpPeers.clear();
    }

    private void acceptTcpLoop() {
        while (!closed.get() && !tcpServer.isClosed()) {
            try {
                Socket localClient = tcpServer.accept();
                Thread worker = new Thread(() -> bridgeTcp(localClient), "xenon-lanlink-guest-conn");
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                if (!closed.get()) {
                    Logger.LOG.debug("LanLink guest TCP accept ended: " + e.getMessage());
                }
                return;
            }
        }
    }

    private void bridgeTcp(Socket localClient) {
        Socket remote = null;
        try {
            activeTcpSockets.add(localClient);
            if (closed.get()) {
                return;
            }
            localClient.setTcpNoDelay(true);
            remote = new Socket();
            activeTcpSockets.add(remote);
            if (closed.get()) {
                return;
            }
            remote.setTcpNoDelay(true);
            remote.connect(remoteTarget, TCP_CONNECT_TIMEOUT_MS);

            Socket finalRemote = remote;
            Thread back = new Thread(() -> {
                copyStream(finalRemote, localClient);
                closeQuietly(localClient);
                closeQuietly(finalRemote);
            }, "xenon-lanlink-guest-back");
            back.setDaemon(true);
            back.start();

            copyStream(localClient, finalRemote);
        } catch (IOException e) {
            Logger.LOG.debug("LanLink guest TCP bridge ended: " + e.getMessage());
        } finally {
            activeTcpSockets.remove(localClient);
            if (remote != null) activeTcpSockets.remove(remote);
            closeQuietly(localClient);
            closeQuietly(remote);
        }
    }

    private void receiveUdpLoop() {
        byte[] buf = new byte[LanLinkFrames.UDP_MAX_PACKET];
        while (!closed.get() && !udpServer.isClosed()) {
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            try {
                udpServer.receive(packet);
            } catch (SocketTimeoutException ignored) {
                continue;
            } catch (IOException e) {
                return;
            }
            InetSocketAddress clientAddr = new InetSocketAddress(packet.getAddress(), packet.getPort());
            UdpPeer peer = udpPeers.computeIfAbsent(clientAddr, this::createUdpPeer);
            if (peer != null) {
                peer.forwardToRemote(packet.getData(), packet.getLength());
            }
        }
    }

    private @Nullable UdpPeer createUdpPeer(InetSocketAddress clientAddr) {
        if (closed.get() || udpPeers.size() >= MAX_UDP_PEERS) {
            return null;
        }
        try {
            UdpPeer peer = new UdpPeer(clientAddr);
            if (closed.get()) {
                peer.close();
                return null;
            }
            peer.start();
            return peer;
        } catch (IOException e) {
            Logger.LOG.debug("Cannot open LanLink guest UDP socket: " + e.getMessage());
            return null;
        }
    }

    private final class UdpPeer {
        private final InetSocketAddress clientAddr;
        private final DatagramSocket upstream;

        UdpPeer(InetSocketAddress clientAddr) throws IOException {
            this.clientAddr = clientAddr;
            this.upstream = new DatagramSocket();
            this.upstream.setSoTimeout(1000);
        }

        void start() {
            Thread t = new Thread(this::pumpFromRemote, "xenon-lanlink-guest-udp-back");
            t.setDaemon(true);
            t.start();
        }

        void forwardToRemote(byte[] data, int length) {
            try {
                upstream.send(new DatagramPacket(data, length, remoteTarget));
            } catch (IOException ignored) {
                // Socket may be closing.
            }
        }

        void close() {
            closeQuietly(upstream);
        }

        private void pumpFromRemote() {
            byte[] buf = new byte[LanLinkFrames.UDP_MAX_PACKET];
            try {
                while (!closed.get() && !upstream.isClosed()) {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    try {
                        upstream.receive(packet);
                    } catch (SocketTimeoutException ignored) {
                        continue;
                    } catch (IOException e) {
                        return;
                    }
                    try {
                        udpServer.send(new DatagramPacket(packet.getData(), packet.getLength(), clientAddr));
                    } catch (IOException e) {
                        return;
                    }
                }
            } finally {
                udpPeers.remove(clientAddr, this);
                close();
            }
        }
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
            // Normal close.
        }
    }

    private record BoundPair(ServerSocket tcp, DatagramSocket udp, int port) {
    }

    private static BoundPair bindMatchingPort(int preferredPort) throws IOException {
        if (preferredPort > 0) {
            BoundPair pair = tryBind(preferredPort);
            if (pair != null) return pair;
        }
        for (int attempt = 0; attempt < BIND_ATTEMPTS; attempt++) {
            ServerSocket tcp = new ServerSocket(0);
            int port = tcp.getLocalPort();
            DatagramSocket udp = null;
            try {
                udp = new DatagramSocket(new InetSocketAddress(port));
                udp.setSoTimeout(1000);
                return new BoundPair(tcp, udp, port);
            } catch (IOException e) {
                closeQuietly(udp);
                closeQuietly(tcp);
            }
        }
        throw new IOException("Cannot bind matching TCP/UDP port for LanLink guest proxy");
    }

    private static @Nullable BoundPair tryBind(int port) {
        ServerSocket tcp = null;
        try {
            tcp = new ServerSocket();
            tcp.setReuseAddress(true);
            tcp.bind(new InetSocketAddress(port));
            DatagramSocket udp = new DatagramSocket(new InetSocketAddress(port));
            udp.setSoTimeout(1000);
            return new BoundPair(tcp, udp, port);
        } catch (IOException e) {
            closeQuietly(tcp);
            return null;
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
