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
package determination.xenon.mindustry;

import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/// Shared runtime registry for launched Mindustry client processes.
///
/// The registry keeps one live handle per instance root, removes handles
/// when the process exits, and cleans Windows "java process still alive
/// but the game window is gone" leftovers before allowing a new launch.
@NotNullByDefault
public final class MindustryClientRuntimeRegistry {

    /// Singleton registry used by the launcher UI.
    private static final MindustryClientRuntimeRegistry SHARED = new MindustryClientRuntimeRegistry();

    /// Poll interval for process/window health checks.
    private static final Duration MONITOR_INTERVAL = Duration.ofSeconds(1);

    /// Time before a never-visible JVM may be replaced by a new launch request.
    private static final Duration STARTUP_WINDOW_TIMEOUT = Duration.ofSeconds(45);

    /// Grace period after a previously visible window disappears.
    private static final Duration VANISHED_WINDOW_GRACE = Duration.ofSeconds(3);

    /// Number of recent stdout/stderr lines retained for diagnostics.
    private static final int RECENT_LINE_LIMIT = 120;

    /// Daemon scheduler shared by all client process handles.
    private static final ScheduledExecutorService MONITOR = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "xenon-mindustry-client-monitor");
        thread.setDaemon(true);
        return thread;
    });

    private final Map<Path, RuntimeHandle> handles = new LinkedHashMap<>();

    /// Returns the shared launcher-wide client runtime registry.
    public static MindustryClientRuntimeRegistry shared() {
        return SHARED;
    }

    /// Legacy caller without a repository. The effective data directory
    /// provides a stable identity when there is no explicit instance root.
    public LaunchResult launch(String id, LaunchOptions options,
                               Consumer<ClientEvent> listener,
                               @Nullable Consumer<String> stdout,
                               @Nullable Consumer<String> stderr) throws IOException {
        return launch(options.getDataDir(), id, options, listener, stdout, stderr);
    }

    /// Start a client unless one is already alive for this instance root.
    ///
    /// If an older handle is still alive but has no visible Windows game
    /// window, it is treated as a stale leftover, destroyed, and replaced
    /// by the new launch. Listener callbacks are delivered on internal
    /// monitor threads; UI callers should marshal to their UI scheduler.
    public synchronized LaunchResult launch(Path versionRoot, String id,
                                            LaunchOptions options,
                                            Consumer<ClientEvent> listener,
                                            @Nullable Consumer<String> stdout,
                                            @Nullable Consumer<String> stderr) throws IOException {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(options, "options");
        Objects.requireNonNull(listener, "listener");

        Path root = versionRoot.toAbsolutePath().normalize();
        RuntimeHandle existing = handles.get(root);
        if (existing != null) {
            if (existing.isStaleWindowlessProcess()) {
                existing.terminateStaleProcess();
                handles.remove(root);
                emit(listener, new WindowlessProcessTerminated(id, existing.pid(), existing.recentLines(), true));
            } else {
                emit(listener, new AlreadyRunning(id, existing.pid()));
                return new LaunchResult(LaunchDisposition.ALREADY_RUNNING, existing);
            }
        }

        // Two differently named instances can share a global or custom directory.
        RuntimeHandle owner = dataOwner(options.getDataDir());
        if (owner != null) {
            emit(listener, new AlreadyRunning(id, owner.pid()));
            return new LaunchResult(LaunchDisposition.ALREADY_RUNNING, owner);
        }
        RuntimeHandle handle = new RuntimeHandle(root, id, options, listener, stdout, stderr);
        try {
            handle.start();
        } catch (IOException ex) {
            emit(listener, new LaunchFailed(id, ex, false));
            throw ex;
        } catch (RuntimeException ex) {
            // Emitted before propagating so a relaunch after a windowless
            // process termination can close its still-open playtime session.
            emit(listener, new LaunchFailed(id, ex, false));
            throw ex;
        }
        handles.put(root, handle);
        emit(listener, new Started(id, handle.pid()));
        handle.monitorWindow(this);
        handle.monitorExit(this);
        return new LaunchResult(LaunchDisposition.STARTED, handle);
    }

    /// Legacy id-only view. Use [#handleFor(Path)] for actions targeting a
    /// particular instance as ids need not be unique across profiles.
    public synchronized @Unmodifiable Map<String, RuntimeHandle> snapshot() {
        Map<String, RuntimeHandle> byId = new LinkedHashMap<>();
        handles.values().forEach(handle -> byId.put(handle.id(), handle));
        return Collections.unmodifiableMap(byId);
    }

    /// Finds only the process owned by this exact repository instance.
    public synchronized @Nullable RuntimeHandle handleFor(Path versionRoot) {
        return handles.get(versionRoot.toAbsolutePath().normalize());
    }

    /// Guards file edits even when a different instance shares the same data.
    public synchronized boolean isDataDirRunning(Path dataDir) {
        return dataOwner(dataDir) != null;
    }

    /// Called under the registry lock.
    private @Nullable RuntimeHandle dataOwner(Path dataDir) {
        Path normalized = dataDir.toAbsolutePath().normalize();
        for (RuntimeHandle handle : handles.values()) {
            if (normalized.equals(handle.options.getDataDir().toAbsolutePath().normalize())) {
                return handle;
            }
        }
        return null;
    }

    /// Dispatch an exit before another launch can take over the same root.
    private synchronized void processExited(RuntimeHandle handle, int exitCode,
                                            @Unmodifiable List<String> lines) {
        if (handle.staleTerminated || handles.get(handle.root) != handle
                || (!handle.terminationRequested && relaunchIfReloadExit(handle, exitCode, lines))) {
            return;
        }
        handles.remove(handle.root);
        emit(handle.listener, new Exited(handle.id, handle.pid(), exitCode, lines,
                handle.options.getDataDir(), handle.options.getLaunchLogFile(), false,
                handle.terminationRequested));
    }

    private synchronized boolean relaunchIfReloadExit(RuntimeHandle handle,
                                                      int exitCode,
                                                      @Unmodifiable List<String> recentLines) {
        if (!MindustryReloadExitDetector.isReloadExit(exitCode, recentLines)) {
            return false;
        }
        if (handles.get(handle.root) != handle) {
            return false;
        }

        handles.remove(handle.root, handle);
        emit(handle.listener, new Exited(handle.id, handle.pid(), exitCode, recentLines,
                handle.options.getDataDir(), handle.options.getLaunchLogFile(), true, false));

        RuntimeHandle replacement = new RuntimeHandle(handle.root, handle.id, handle.options,
                handle.listener, handle.stdout, handle.stderr);
        try {
            replacement.start();
        } catch (IOException | RuntimeException ex) {
            // Unchecked launcher errors must reach the listener too, so a
            // still-open playtime session can be closed instead of leaking.
            emit(handle.listener, new LaunchFailed(handle.id, ex, true));
            return true;
        }
        handles.put(handle.root, replacement);
        emit(handle.listener, new Started(handle.id, replacement.pid()));
        replacement.monitorWindow(this);
        replacement.monitorExit(this);
        return true;
    }

    private static void emit(Consumer<ClientEvent> listener, ClientEvent event) {
        try {
            listener.accept(event);
        } catch (RuntimeException ex) {
            Logger.LOG.warning("Mindustry client listener failed for " + event + ": " + ex);
        }
    }

    /// Result of a launch request.
    public record LaunchResult(LaunchDisposition disposition, RuntimeHandle handle) {
    }

    /// Whether a launch request started a new process or reused an existing one.
    public enum LaunchDisposition {
        /// A new Mindustry JVM was started.
        STARTED,
        /// A live process already existed for the requested version id.
        ALREADY_RUNNING
    }

    /// Events emitted by client runtime handles.
    public sealed interface ClientEvent
            permits Started, AlreadyRunning, Exited, LaunchFailed, WindowlessProcessTerminated,
            NoVisibleWindow {
    }

    /// Emitted after a new process has been spawned.
    public record Started(String id, long pid) implements ClientEvent {
    }

    /// Emitted when a launch request is ignored because a visible process already exists.
    public record AlreadyRunning(String id, long pid) implements ClientEvent {
    }

    /// Emitted once a process exits normally or with an error code.
    ///
    /// The data directory and the launcher-captured log path are captured from
    /// the launch options so callers can still open the correct log when an
    /// archive-backed runtime directory was used for this launch, or when the
    /// game died before writing its own `last_log.txt`.
    ///
    /// `reloadExit` is true when Mindustry exited intentionally to reload its
    /// mods; a replacement [Started] event follows immediately, so callers
    /// should treat the instance as still running. For every other exit the
    /// flag is false and the process is gone for good. Explicitly killed
    /// processes cannot qualify for automatic uploads even on exit code zero.
    public record Exited(String id,
                         long pid,
                         int exitCode,
                         @Unmodifiable List<String> recentLines,
                         Path dataDir,
                         @Nullable Path launchLogFile,
                         boolean reloadExit, boolean terminationRequested)
            implements ClientEvent {

        /// Retains source compatibility for normal exits created by callers.
        public Exited(String id, long pid, int exitCode, @Unmodifiable List<String> recentLines,
                      Path dataDir, @Nullable Path launchLogFile, boolean reloadExit) {
            this(id, pid, exitCode, recentLines, dataDir, launchLogFile, reloadExit, false);
        }

        /// Only an unforced, final successful exit may trigger an upload.
        public boolean allowsCloudUpload() {
            return exitCode == 0 && !terminationRequested && !reloadExit;
        }
    }

    /// Emitted when process creation itself failed.
    ///
    /// @param id          instance id
    /// @param error       failure raised by the launcher
    /// @param replacement whether this launch was the automatic replacement of
    ///                    a mod-reload exit; such a failure leaves the game
    ///                    gone without any caller left to report it
    public record LaunchFailed(String id, Throwable error, boolean replacement) implements ClientEvent {
    }

    /// Emitted once when a started process is still running but never showed
    /// a game window within [STARTUP_WINDOW_TIMEOUT].
    ///
    /// <p>The process is not killed: a slow first start on a cold cache can
    /// take longer than the timeout, and the user may still want to wait. The
    /// event exists so the UI can say something instead of looking like the
    /// launch did nothing at all.</p>
    public record NoVisibleWindow(String id, long pid,
                                  @Unmodifiable List<String> recentLines,
                                  Path dataDir,
                                  @Nullable Path launchLogFile) implements ClientEvent {
    }

    /// Emitted when a process is killed because no game window remains visible.
    public record WindowlessProcessTerminated(String id,
                                              long pid,
                                              @Unmodifiable List<String> recentLines,
                                              boolean relaunching)
            implements ClientEvent {
    }

    /// Live handle for one launched Mindustry JVM.
    public static final class RuntimeHandle {

        private final Path root;
        private final String id;
        private final LaunchOptions options;
        private final Consumer<ClientEvent> listener;
        private final @Nullable Consumer<String> stdout;
        private final @Nullable Consumer<String> stderr;
        private final Deque<String> recentLines = new ArrayDeque<>();
        private final Instant startedAt = Instant.now();

        private volatile @Nullable XenonLauncher.MindustryProcess process;
        private volatile boolean visibleWindowSeen;
        private volatile boolean staleTerminated;
        private volatile boolean terminationRequested;
        private volatile boolean noWindowReported;
        private volatile @Nullable Instant firstMissingVisibleWindowAt;
        private volatile @Nullable ScheduledFuture<?> windowMonitor;

        private RuntimeHandle(Path root, String id,
                              LaunchOptions options,
                              Consumer<ClientEvent> listener,
                              @Nullable Consumer<String> stdout,
                              @Nullable Consumer<String> stderr) {
            this.root = root;
            this.id = id;
            this.options = options;
            this.listener = listener;
            this.stdout = stdout;
            this.stderr = stderr;
        }

        /// Version id this handle belongs to.
        public String id() {
            return id;
        }

        /// Process id, or `-1` before process creation completes.
        public long pid() {
            XenonLauncher.MindustryProcess local = process;
            return local == null ? -1L : local.getProcess().pid();
        }

        /// Requests process termination for a controlled restart.
        public void destroy() {
            XenonLauncher.MindustryProcess local = process;
            if (local != null) {
                terminationRequested = true;
                local.destroy();
            }
        }

        /// Kills the process without the graceful shutdown path.
        ///
        /// Used when the UI offers to end a process that never produced a
        /// window: there is no game state to save, and a graceful destroy can
        /// hang on a JVM that never reached its main loop.
        public void forceDestroy() {
            XenonLauncher.MindustryProcess local = process;
            if (local != null) {
                terminationRequested = true;
                local.destroyForcibly();
            }
        }

        /// Whether the underlying JVM process is still alive.
        public boolean isAlive() {
            XenonLauncher.MindustryProcess local = process;
            return local != null && local.isAlive();
        }

        /// Immutable snapshot of recent stdout/stderr lines.
        public @Unmodifiable List<String> recentLines() {
            synchronized (recentLines) {
                return Collections.unmodifiableList(new ArrayList<>(recentLines));
            }
        }

        private void start() throws IOException {
            process = XenonLauncher.launch(options,
                    line -> {
                        remember(line);
                        Consumer<String> sink = stdout;
                        if (sink != null) {
                            sink.accept(line);
                        }
                    },
                    line -> {
                        remember("[stderr] " + line);
                        Consumer<String> sink = stderr;
                        if (sink != null) {
                            sink.accept(line);
                        }
                    });
        }

        private void monitorExit(MindustryClientRuntimeRegistry registry) {
            XenonLauncher.MindustryProcess local = process;
            if (local == null) {
                return;
            }
            local.onExit().whenComplete((exitCode, error) -> {
                ScheduledFuture<?> monitor = windowMonitor;
                if (monitor != null) {
                    monitor.cancel(false);
                }
                int code = exitCode == null ? -1 : exitCode;
                if (error != null) {
                    Logger.LOG.warning("Mindustry client exit observation failed for " + id, error);
                }
                registry.processExited(this, code, recentLines());
            });
        }

        private void monitorWindow(MindustryClientRuntimeRegistry registry) {
            if (!MindustryClientWindowProbe.isSupported()) {
                return;
            }
            windowMonitor = MONITOR.scheduleWithFixedDelay(() -> checkWindow(registry),
                    MONITOR_INTERVAL.toMillis(),
                    MONITOR_INTERVAL.toMillis(),
                    TimeUnit.MILLISECONDS);
        }

        private void checkWindow(MindustryClientRuntimeRegistry registry) {
            if (!isAlive()) {
                return;
            }
            long pid = pid();
            boolean hasWindow = MindustryClientWindowProbe.hasVisibleWindow(pid);
            if (hasWindow) {
                visibleWindowSeen = true;
                firstMissingVisibleWindowAt = null;
                return;
            }

            if (!visibleWindowSeen) {
                if (!noWindowReported
                        && Duration.between(startedAt, Instant.now())
                        .compareTo(STARTUP_WINDOW_TIMEOUT) >= 0) {
                    noWindowReported = true;
                    emit(listener, new NoVisibleWindow(id, pid, recentLines(),
                            options.getDataDir(), options.getLaunchLogFile()));
                }
                return;
            }

            Instant now = Instant.now();
            if (firstMissingVisibleWindowAt == null) {
                firstMissingVisibleWindowAt = now;
                return;
            }
            if (Duration.between(firstMissingVisibleWindowAt, now)
                    .compareTo(VANISHED_WINDOW_GRACE) < 0) {
                return;
            }

            synchronized (registry) {
                if (registry.handles.get(root) != this || !isAlive() || terminationRequested) {
                    return;
                }
                terminateStaleProcess();
                registry.handles.remove(root, this);
                emit(listener, new WindowlessProcessTerminated(id, pid, recentLines(), false));
            }
        }

        private boolean isStaleWindowlessProcess() {
            if (!isAlive() || !MindustryClientWindowProbe.isSupported()) {
                return false;
            }
            boolean hasWindow = MindustryClientWindowProbe.hasVisibleWindow(pid());
            if (hasWindow) {
                visibleWindowSeen = true;
                firstMissingVisibleWindowAt = null;
                return false;
            }
            if (visibleWindowSeen) {
                Instant firstMissing = firstMissingVisibleWindowAt;
                if (firstMissing == null) {
                    firstMissing = Instant.now();
                    firstMissingVisibleWindowAt = firstMissing;
                }
                return Duration.between(firstMissing, Instant.now()).compareTo(VANISHED_WINDOW_GRACE) >= 0;
            }
            return Duration.between(startedAt, Instant.now()).compareTo(STARTUP_WINDOW_TIMEOUT) >= 0;
        }

        private void terminateStaleProcess() {
            XenonLauncher.MindustryProcess local = process;
            if (local == null || !local.isAlive()) {
                return;
            }
            Logger.LOG.warning("Terminating windowless Mindustry process " + id + " pid=" + pid());
            staleTerminated = true;
            ScheduledFuture<?> monitor = windowMonitor;
            if (monitor != null) {
                monitor.cancel(false);
            }
            local.destroyForcibly();
        }

        private void remember(String line) {
            synchronized (recentLines) {
                recentLines.addLast(line);
                while (recentLines.size() > RECENT_LINE_LIMIT) {
                    recentLines.removeFirst();
                }
            }
        }
    }

    private MindustryClientRuntimeRegistry() {
    }
}
