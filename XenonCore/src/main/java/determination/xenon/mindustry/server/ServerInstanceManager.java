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
import determination.xenon.mindustry.DataDirectoryPolicy;
import determination.xenon.mindustry.LaunchOptions;
import determination.xenon.mindustry.VersionVariant;
import determination.xenon.util.io.FileUtils;
import determination.xenon.util.logging.Logger;
import determination.xenon.util.platform.OperatingSystem;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.UnmodifiableView;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * On-disk registry of Mindustry dedicated-server instances installed
 * under {@code <config>/servers/<sid>/}.
 *
 * <p>Each subdirectory must contain a {@code server.json} that
 * deserialises into a {@link ServerInstance}; the directory name and
 * the {@code id} field must match (the id wins on conflict).</p>
 *
 * <p>The manager also keeps a live registry of running
 * {@link ServerProcess} handles so the UI can show which servers are
 * up and route console commands to them. Auto-restart and ScriptAgent
 * integration are deliberately out of scope here — only the launch hook
 * is provided for later workers (W7.5 / W7.6) to build on.</p>
 */
public final class ServerInstanceManager {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String SERVER_JSON = "server.json";

    private final Path serversRoot;
    private final Map<String, ServerInstance> instances = new LinkedHashMap<>();
    private final Map<String, ServerProcess> running = new ConcurrentHashMap<>();
    private final Map<String, Object> startLocks = new ConcurrentHashMap<>();
    private final ServerRuntimeRegistry runtimeRegistry;

    public ServerInstanceManager(Path serversRoot) {
        this.serversRoot = Objects.requireNonNull(serversRoot, "serversRoot").toAbsolutePath().normalize();
        this.runtimeRegistry = new ServerRuntimeRegistry(this);
    }

    public Path getServersRoot() {
        return serversRoot;
    }

    /** Re-read all {@code server.json} files. Safe to call repeatedly. */
    public synchronized void refresh() {
        instances.clear();
        if (!Files.isDirectory(serversRoot)) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(serversRoot)) {
            for (Path dir : stream) {
                if (!Files.isDirectory(dir)) continue;
                Path json = dir.resolve(SERVER_JSON);
                if (!Files.isRegularFile(json)) continue;
                String dirName = dir.getFileName().toString();
                if (!determination.xenon.mindustry.XenonGameRepository.isValidId(dirName)) {
                    Logger.LOG.warning("Skipping server directory with invalid id: " + dirName);
                    continue;
                }
                try {
                    String text = Files.readString(json, StandardCharsets.UTF_8);
                    ServerInstance v = GSON.fromJson(text, ServerInstance.class);
                    if (v == null) continue;
                    if (!dirName.equals(v.getId())) {
                        v.setId(dirName);
                    }
                    instances.put(dirName, v);
                } catch (Exception ex) {
                    Logger.LOG.warning("Failed to load Mindustry server " + dir.getFileName() + ": " + ex);
                }
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    public synchronized Optional<ServerInstance> get(String id) {
        return Optional.ofNullable(instances.get(id));
    }

    public synchronized Collection<ServerInstance> all() {
        return new ArrayList<>(instances.values());
    }

    public synchronized List<String> ids() {
        return new ArrayList<>(instances.keySet());
    }

    public Path getServerRoot(String id) {
        if (!determination.xenon.mindustry.XenonGameRepository.isValidId(id)) {
            throw new IllegalArgumentException("Invalid Mindustry server id: " + id);
        }
        Path resolved = serversRoot.resolve(id).toAbsolutePath().normalize();
        if (!serversRoot.equals(resolved.getParent())) {
            throw new IllegalArgumentException("Mindustry server id escapes servers root: " + id);
        }
        return resolved;
    }

    /// Creates a fresh, isolated server, optionally importing a local server JAR.
    /// Existing directories, including unregistered installations, are never reused.
    public Path createNew(ServerInstance inst, @Nullable Path jarSource) throws IOException {
        return stageNew(inst, jarSource == null ? null : target -> Files.copy(jarSource, target));
    }

    @FunctionalInterface
    interface JarWriter {
        void write(Path target) throws IOException;
    }

    /// Download or copy into a private location. Publish only after both the JAR
    /// and the metadata were written, without holding the registry lock over I/O.
    Path stageNew(ServerInstance inst, @Nullable JarWriter writer) throws IOException {
        String id = inst.getId();
        if (!determination.xenon.mindustry.XenonGameRepository.isValidId(id)
                || inst.getDataDirPolicy() != DataDirectoryPolicy.ISOLATED) {
            throw new IOException("Invalid new server instance: " + id);
        }
        validatePort(inst.getPort());
        Path root = getServerRoot(id);
        if (get(id).isPresent() || Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            throw new FileAlreadyExistsException(root.toString());
        }
        Files.createDirectories(serversRoot);
        Path stage = Files.createTempDirectory(serversRoot, ".xenon-server-");
        try {
            Path stagedRoot = Files.createDirectory(stage.resolve(id));
            if (writer != null) {
                Path target = inst.resolveJar(stagedRoot);
                if (!stagedRoot.equals(target.getParent())) {
                    throw new IOException("Invalid new server JAR path: " + target);
                }
                writer.write(target);
            }
            new ServerInstanceManager(stage).save(inst);
            synchronized (this) {
                if (instances.containsKey(id) || Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
                    throw new FileAlreadyExistsException(root.toString());
                }
                Files.move(stagedRoot, root);
                instances.put(id, inst);
            }
            return root;
        } finally {
            FileUtils.deleteDirectoryQuietly(stage);
        }
    }

    /**
     * Persist an instance (creating its directory if needed) and refresh
     * the in-memory cache. Returns the resolved server-root directory.
     */
    public synchronized Path save(ServerInstance inst) throws IOException {
        return save(inst, null);
    }

    /// Keep launcher and editor ports consistent, preserving settings from other tools.
    public synchronized Path save(ServerInstance inst, @Nullable ServerConfig updates) throws IOException {
        Objects.requireNonNull(inst, "inst");
        if (inst.getId() == null || inst.getId().isBlank()) {
            throw new IllegalArgumentException("Mindustry server id must be set");
        }
        int previous = inst.getPort();
        int port = updates != null && updates.get("port") instanceof Integer value ? value : previous;
        validatePort(port);
        Path root = getServerRoot(inst.getId());
        Files.createDirectories(root);
        inst.setPort(port);
        try {
            new ServerConfigManager(inst, this).persist(root.resolve(SERVER_JSON), GSON.toJson(inst), updates);
        } catch (IOException | RuntimeException ex) {
            inst.setPort(previous);
            throw ex;
        }
        instances.put(inst.getId(), inst);
        return root;
    }

    /// A long-lived console handle may refer to an object replaced by a refresh.
    /// Persist only runtime fields on the latest instance, never its old settings.
    synchronized void saveLifecycle(String id, ServerInstance.LifecycleState state,
                                    @Nullable Integer code, String message) throws IOException {
        ServerInstance current = instances.get(id);
        if (current == null) return;
        current.setLastLifecycleState(state);
        current.setLastExitCode(code);
        current.setLastStatusMessage(message);
        FileUtils.saveSafely(getServerRoot(id).resolve(SERVER_JSON), GSON.toJson(current));
    }

    /// Shared runtime/session registry for UI pages and other services.
    public ServerRuntimeRegistry getRuntimeRegistry() {
        return runtimeRegistry;
    }

    /** Remove a server entry on disk. Returns true if anything was deleted. */
    public synchronized boolean delete(String id) throws IOException {
        if (running.containsKey(id)) {
            throw new IOException("server " + id + " is still running, stop it first");
        }
        Path root = getServerRoot(id);
        boolean removed = instances.remove(id) != null;
        if (Files.isDirectory(root)) {
            FileUtils.deleteDirectory(root);
            removed = true;
        }
        return removed;
    }

    /**
     * Spawn the server process for {@code id}. The data directory is
     * created if it does not exist yet. Caller controls how stdout/stderr
     * lines are consumed via {@code stdout}/{@code stderr}; pass
     * {@code null} to silently drop them.
     *
     * <p>The returned {@link ServerProcess} is also stored in
     * {@link #getRunningProcesses()} until it exits, at which point the
     * registry entry is removed automatically.</p>
     */
    public synchronized ServerProcess start(String id,
                               Consumer<String> stdout,
                               Consumer<String> stderr) throws IOException {
        ServerInstance inst;
        synchronized (this) {
            inst = instances.get(id);
        }
        if (inst == null) {
            throw new IOException("server instance not found: " + id);
        }
        Object lock = startLocks.computeIfAbsent(id, k -> new Object());
        synchronized (lock) {
            ServerProcess existing = running.get(id);
            if (existing != null && existing.isAlive()) {
                throw new IOException("server " + id + " is already running");
            }

            Path serverRoot = getServerRoot(id);
            if (ServerDataMigration.pending(inst, serverRoot)) {
                throw new IOException("Review legacy server files before starting " + id);
            }
            Path jar = inst.resolveJar(serverRoot);
            Path dataDir = inst.resolveDataDir(serverRoot);

            Files.createDirectories(serverRoot);
            Files.createDirectories(dataDir);

            if (!Files.isRegularFile(jar)) {
                throw new IOException("server jar not found: " + jar);
            }

            List<String> cmd = command(inst, jar, dataDir);
            new ServerConfigManager(inst, this).prepareLaunch();
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(serverRoot.toFile());
            pb.environment().put("MINDUSTRY_DATA_DIR", dataDir.toAbsolutePath().toString());
            pb.redirectErrorStream(false);

            Logger.LOG.info("Xenon launching server " + id + " on port " + inst.getPort());
            Process raw = pb.start();
            ServerProcess sp = new ServerProcess(id, raw, stdout, stderr);
            running.put(id, sp);
            // Drop the entry once the process has exited so the UI sees an
            // accurate view. Auto-restart (W7.6) hooks in by chaining onto
            // this future itself.
            sp.onExit().whenComplete((code, err) -> running.remove(id, sp));
            return sp;
        }
    }

    /** Live snapshot of currently running servers, keyed by instance id. */
    public Map<String, ServerProcess> getRunningProcesses() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(running));
    }

    /// Return true when another configured server already uses `port`.
    public synchronized boolean hasConfiguredPortConflict(int port, @Nullable String excludingId) {
        if (port < 1 || port > 65535) {
            return false;
        }
        for (ServerInstance instance : instances.values()) {
            if (excludingId != null && excludingId.equals(instance.getId())) {
                continue;
            }
            if (instance.getPort() == port) {
                return true;
            }
        }
        return false;
    }

    /// Snapshot of configured ports keyed by server id.
    public synchronized @UnmodifiableView Map<String, Integer> configuredPorts() {
        Map<String, Integer> out = new LinkedHashMap<>();
        for (ServerInstance instance : instances.values()) {
            out.put(instance.getId(), instance.getPort());
        }
        return Collections.unmodifiableMap(out);
    }

    /// Create a baseline instance record for a local/custom jar flow.
    public ServerInstance createInstance(String id,
                                         String name,
                                         VersionVariant variant,
                                         int build,
                                         String buildType,
                                         String upstreamTag,
                                         String jarPath,
                                         int javaReq,
                                         int port) {
        ServerInstance instance = new ServerInstance();
        instance.setId(id);
        instance.setName(name == null || name.isBlank() ? id : name.trim());
        instance.setVariant(variant);
        instance.setBuild(build);
        instance.setBuildType(buildType);
        instance.setUpstreamTag(upstreamTag);
        instance.setJarPath(jarPath);
        instance.setJavaReq(javaReq);
        instance.setPort(port);
        return instance;
    }

    /**
     * Pick the {@code java} executable to run a server with. Honours
     * {@link ServerInstance#getJavaHome()} when set, otherwise defers to
     * the {@code java} found on {@code PATH}.
     */
    private static Path resolveJavaExecutable(ServerInstance inst) {
        String home = inst.getJavaHome();
        String exeName = OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS ? "java.exe" : "java";
        if (home != null && !home.isBlank()) {
            Path candidate = Path.of(home).resolve("bin").resolve(exeName);
            if (Files.isExecutable(candidate) || Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return Path.of(exeName);
    }

    /// Validate an instance port both at edit time and when starting old metadata.
    static void validatePort(int port) throws IOException {
        if (port < 1 || port > 65535) {
            throw new IOException("Invalid server port: " + port);
        }
    }

    /// ServerControl processes command-line instructions before startCommands.
    /// Pass only the validated numeric port here, never user-provided console text.
    static List<String> command(ServerInstance inst, Path jar, Path dataDir) throws IOException {
        validatePort(inst.getPort());
        List<String> cmd = new ArrayList<>();
        cmd.add(resolveJavaExecutable(inst).toString());
        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Dmindustry.data.dir=" + dataDir.toAbsolutePath());
        cmd.addAll(LaunchOptions.tokenize(inst.getJvmArgs()));
        cmd.add("-jar");
        cmd.add(jar.toAbsolutePath().toString());
        cmd.add("config port " + inst.getPort());
        return cmd;
    }
}
