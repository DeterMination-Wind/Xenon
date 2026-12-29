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

import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.AuthResult;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.AuthUser;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.NodeInfo;
import determination.xenon.netplay.lanlink.LanLinkControlPlaneClient.RoomInfo;
import determination.xenon.netplay.lanlink.LanLinkGuestProxy;
import determination.xenon.netplay.lanlink.LanLinkHostTunnel;
import determination.xenon.netplay.lanlink.LanLinkHostTunnel.RoomCreated;
import determination.xenon.setting.ConfigHolder;
import determination.xenon.task.Schedulers;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/// Orchestrates Xenon's built-in LanLink (`ll.mdtbbs.cn`) host tunnel and
/// zero-mod guest proxy.
///
/// Hosts start a [LanLinkHostTunnel] with `vanilla_join: true` that bridges
/// the relay node directly to `127.0.0.1:6567`; guests resolve a room code via
/// `/api/rooms/{code}` and start a [LanLinkGuestProxy] (with optional LAN
/// discovery advertisement) while also exposing the direct public relay address.
@NotNullByDefault
public final class LanLinkManager {

    /// Default Mindustry host port.
    public static final int MINDUSTRY_PORT = 6567;

    /// High-level lifecycle phase for the UI.
    public enum Phase {
        /// No active room or pending operation.
        IDLE,
        /// Connecting to control plane or resolving room.
        WORKING,
        /// Hosting a LanLink room with active TCP/UDP relay bridges.
        HOSTING,
        /// Guest proxy is active and ready for Mindustry to connect.
        GUEST_READY,
        /// Last operation failed; [#statusDetail()] carries the reason.
        ERROR
    }

    /// Factory for [LanLinkHostTunnel] (injectable for tests).
    @FunctionalInterface
    public interface HostTunnelFactory {
        /// Creates and starts a host tunnel.
        LanLinkHostTunnel create(LanLinkHostTunnel.Config config,
                                 Consumer<RoomCreated> onRoomCreated,
                                 Consumer<String> onStatus,
                                 Consumer<String> onFailure);
    }

    /// Factory for [LanLinkGuestProxy] (injectable for tests).
    @FunctionalInterface
    public interface GuestProxyFactory {
        /// Creates and starts a guest proxy.
        LanLinkGuestProxy create(String remoteHost, int remotePort, int preferredLocalPort,
                                 String roomName, int players, boolean advertiseLan) throws IOException;
    }

    private final LanLinkControlPlaneClient client;
    private final BooleanSupplier lanDiscovery;
    private final HostTunnelFactory hostTunnelFactory;
    private final GuestProxyFactory guestProxyFactory;
    private final Object stateLock = new Object();
    private final AtomicLong generation = new AtomicLong();

    private volatile @Nullable Runnable stateListener;
    private volatile Phase phase = Phase.IDLE;
    private volatile @Nullable String statusDetail;
    private volatile String roomCode = "";
    private volatile String roomName = "";
    private volatile String nodeName = "";
    private volatile String publicAddress = "";
    private volatile String localAddress = "";
    private volatile @Nullable String authToken;
    private volatile @Nullable AuthUser authUser;
    private volatile @Nullable LanLinkHostTunnel hostTunnel;
    private volatile @Nullable LanLinkGuestProxy guestProxy;

    /// Creates a manager connected to the official `https://ll.mdtbbs.cn` control plane.
    public LanLinkManager() {
        this(new LanLinkControlPlaneClient(),
                () -> ConfigHolder.globalConfig().isMindustryLanDiscovery(),
                LanLinkHostTunnel::new,
                LanLinkGuestProxy::new);
    }

    /// Creates a manager with injected dependencies (tests).
    LanLinkManager(LanLinkControlPlaneClient client,
                   BooleanSupplier lanDiscovery,
                   HostTunnelFactory hostTunnelFactory,
                   GuestProxyFactory guestProxyFactory) {
        this.client = client;
        this.lanDiscovery = lanDiscovery;
        this.hostTunnelFactory = hostTunnelFactory;
        this.guestProxyFactory = guestProxyFactory;
    }

    /// Shared HTTP control-plane client.
    public LanLinkControlPlaneClient client() {
        return client;
    }

    /// Replaces the state-change listener.
    public void setStateListener(@Nullable Runnable listener) {
        this.stateListener = listener;
    }

    /// Current lifecycle phase.
    public Phase phase() {
        return phase;
    }

    /// Last status or error detail, or `null`.
    public @Nullable String statusDetail() {
        return statusDetail;
    }

    /// Active room code, or empty.
    public String roomCode() {
        return roomCode;
    }

    /// Active room display name, or empty.
    public String roomName() {
        return roomName;
    }

    /// Assigned relay node name, or empty.
    public String nodeName() {
        return nodeName;
    }

    /// Public relay `host:port` joinable by vanilla clients, or empty.
    public String publicAddress() {
        return publicAddress;
    }

    /// Local loopback `127.0.0.1:<port>` address for guests, or empty.
    public String localAddress() {
        return localAddress;
    }

    /// Signed-in LanLink user, or `null`.
    public @Nullable AuthUser authUser() {
        return authUser;
    }

    /// Whether a LanLink bearer token is active.
    public boolean isAuthenticated() {
        String token = authToken;
        return token != null && !token.isBlank();
    }

    /// Fetches available relay nodes using the current bearer token if present.
    public List<NodeInfo> fetchNodes() throws IOException {
        return client.availableNodes(authToken);
    }

    /// Fetches public LanLink rooms.
    public List<RoomInfo> fetchPublicRooms() throws IOException {
        return client.publicRooms();
    }

    /// Authenticates against `/api/auth/login` and stores the token in memory.
    public AuthResult login(String username, String password) throws IOException {
        AuthResult result = client.login(username, password);
        if (result.ok() && result.token() != null) {
            authToken = result.token();
            authUser = result.user();
            notifyStateChange();
        }
        return result;
    }

    /// Clears the stored LanLink session token.
    public void logout() {
        authToken = null;
        authUser = null;
        notifyStateChange();
    }

    /// Hosts a new LanLink room with `vanilla_join: true`.
    ///
    /// @param name       room name
    /// @param publicRoom whether the room is listed publicly
    /// @param nodeId     optional preferred relay node id
    public void hostRoom(String name, boolean publicRoom, @Nullable String nodeId) {
        long token;
        String cleanName = name == null ? "" : name.trim();
        DetachedResources old;
        String bearer;
        synchronized (stateLock) {
            token = generation.incrementAndGet();
            old = detachActiveResourcesLocked();
            clearSessionFieldsLocked();
            this.roomName = cleanName;
            this.phase = Phase.WORKING;
            this.statusDetail = null;
            bearer = this.authToken;
        }
        closeAsync(old);
        notifyStateChange();

        LanLinkHostTunnel.Config config = new LanLinkHostTunnel.Config(
                client.baseUrl(),
                cleanName.isEmpty() ? "Xenon Room" : cleanName,
                publicRoom,
                MINDUSTRY_PORT,
                bearer,
                nodeId);

        Schedulers.io().execute(() -> {
            if (isStale(token)) return;
            try {
                LanLinkHostTunnel tunnel = hostTunnelFactory.create(
                        config,
                        created -> onRoomCreated(token, created),
                        status -> onStatus(token, status),
                        err -> onFailure(token, err));
                boolean stale;
                synchronized (stateLock) {
                    stale = isStale(token);
                    if (!stale) {
                        hostTunnel = tunnel;
                    }
                }
                if (stale) {
                    tunnel.close();
                }
            } catch (RuntimeException e) {
                onFailure(token, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        });
    }

    /// Resolves a room code and starts the zero-mod guest proxy.
    ///
    /// @param code room join code
    public void joinRoomByCode(String code) {
        String normalized = code == null ? "" : code.trim().toUpperCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            phase = Phase.ERROR;
            statusDetail = "Room code is required";
            notifyStateChange();
            return;
        }
        long token;
        DetachedResources old;
        synchronized (stateLock) {
            token = generation.incrementAndGet();
            old = detachActiveResourcesLocked();
            clearSessionFieldsLocked();
            phase = Phase.WORKING;
            statusDetail = null;
        }
        closeAsync(old);
        notifyStateChange();

        Schedulers.io().execute(() -> {
            if (isStale(token)) return;
            try {
                RoomInfo info = client.room(normalized);
                attachGuestProxy(token, info);
            } catch (IOException | RuntimeException e) {
                onFailure(token, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        });
    }

    /// Joins a room already loaded from the public room list.
    ///
    /// @param room public room entry
    public void joinPublicRoom(RoomInfo room) {
        long token;
        DetachedResources old;
        synchronized (stateLock) {
            token = generation.incrementAndGet();
            old = detachActiveResourcesLocked();
            clearSessionFieldsLocked();
            phase = Phase.WORKING;
            statusDetail = null;
        }
        closeAsync(old);
        notifyStateChange();

        Schedulers.io().execute(() -> {
            if (isStale(token)) return;
            try {
                RoomInfo resolved = room.publicAddress().isEmpty()
                        ? client.room(room.code())
                        : room;
                attachGuestProxy(token, resolved);
            } catch (IOException | RuntimeException e) {
                onFailure(token, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        });
    }

    /// Stops any active host tunnel or guest proxy and returns to [Phase#IDLE].
    public void leave() {
        DetachedResources old;
        synchronized (stateLock) {
            generation.incrementAndGet();
            old = detachActiveResourcesLocked();
            clearSessionFieldsLocked();
            phase = Phase.IDLE;
            statusDetail = null;
        }
        closeAsync(old);
        notifyStateChange();
    }

    private void attachGuestProxy(long token, RoomInfo info) throws IOException {
        if (isStale(token)) return;
        if (info.nodeAddr().isBlank() || info.roomPort() <= 0) {
            throw new IOException("Room does not expose a vanilla relay address");
        }
        LanLinkGuestProxy proxy = guestProxyFactory.create(
                info.nodeAddr(),
                info.roomPort(),
                MINDUSTRY_PORT,
                info.title(),
                info.players(),
                lanDiscovery.getAsBoolean());
        boolean stale;
        synchronized (stateLock) {
            stale = isStale(token);
            if (!stale) {
                guestProxy = proxy;
                roomCode = info.code();
                roomName = info.title();
                nodeName = info.nodeName();
                publicAddress = info.publicAddress();
                localAddress = proxy.localAddress();
                statusDetail = null;
                phase = Phase.GUEST_READY;
            }
        }
        if (stale) {
            proxy.close();
            return;
        }
        notifyStateChange();
    }

    private void onRoomCreated(long token, RoomCreated created) {
        synchronized (stateLock) {
            if (isStale(token)) return;
            roomCode = created.code();
            roomName = created.displayName();
            nodeName = created.nodeName();
            publicAddress = created.publicAddress();
            localAddress = "127.0.0.1:" + MINDUSTRY_PORT;
            statusDetail = null;
            phase = Phase.HOSTING;
        }
        notifyStateChange();
    }

    private void onStatus(long token, String detail) {
        synchronized (stateLock) {
            if (isStale(token)) return;
            statusDetail = detail;
        }
        notifyStateChange();
    }

    private void onFailure(long token, String detail) {
        DetachedResources old;
        synchronized (stateLock) {
            if (isStale(token)) return;
            old = detachActiveResourcesLocked();
            statusDetail = detail;
            phase = Phase.ERROR;
        }
        Logger.LOG.info("LanLink session failed: " + detail);
        closeAsync(old);
        notifyStateChange();
    }

    private boolean isStale(long token) {
        return generation.get() != token;
    }

    private record DetachedResources(@Nullable LanLinkHostTunnel host,
                                     @Nullable LanLinkGuestProxy guest) {
        void close() {
            if (host != null) host.close();
            if (guest != null) guest.close();
        }
    }

    private DetachedResources detachActiveResourcesLocked() {
        LanLinkHostTunnel host = hostTunnel;
        hostTunnel = null;
        LanLinkGuestProxy guest = guestProxy;
        guestProxy = null;
        return new DetachedResources(host, guest);
    }

    private static void closeAsync(DetachedResources resources) {
        if (resources.host() == null && resources.guest() == null) {
            return;
        }
        Schedulers.io().execute(resources::close);
    }

    private void clearSessionFieldsLocked() {
        roomCode = "";
        roomName = "";
        nodeName = "";
        publicAddress = "";
        localAddress = "";
    }

    private void notifyStateChange() {
        Runnable listener = stateListener;
        if (listener != null) {
            listener.run();
        }
    }
}
