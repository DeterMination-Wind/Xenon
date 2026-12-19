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

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import determination.xenon.mindustry.download.GameJar;
import determination.xenon.mindustry.download.GameUpdateService;
import determination.xenon.util.logging.Logger;
import determination.xenon.util.platform.NativeUtils;
import determination.xenon.util.platform.OperatingSystem;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/// Follow the desktop restart protocol used by X and BE. The caller keeps its
/// directory lease until the final process exits and the installed JAR is inspected.
@NotNullByDefault
public final class GameHandover {
    /// ProcessHandle does not expose the exit code of an unrelated process.
    /// Never carry a previous JVM's zero exit code into cloud-upload decisions.
    public static final int UNKNOWN_EXIT = -1;

    private final Path jar;
    private final Path builds;
    private final @Nullable String previousHash;

    /// Snapshot the installed binary before starting the first JVM.
    public GameHandover(LaunchOptions options) throws IOException {
        jar = options.getJar().toAbsolutePath().normalize();
        builds = options.getDataDir().toAbsolutePath().normalize().resolve("be_builds");
        previousHash = Files.isRegularFile(jar) ? GameUpdateService.digest(jar) : null;
    }

    /// Both paths must identify this launch. Flags supplied after -jar are game
    /// arguments, so they cannot qualify a process as a replacement JVM.
    boolean matches(List<String> args) {
        int entry = args.indexOf("-jar");
        if (entry < 2 || entry + 1 >= args.size()) return false;
        List<String> flags = args.subList(0, entry);
        if (!flags.contains("-Dberestart")) return false;
        try {
            Path downloaded = Path.of(args.get(entry + 1));
            String target = null;
            for (String flag : flags) {
                if (flag.startsWith("-Dbecopy=")) target = flag.substring("-Dbecopy=".length());
            }
            return target != null && downloaded.isAbsolute() && downloaded.getFileName() != null
                    && downloaded.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".jar")
                    && same(builds, downloaded.normalize().getParent()) && same(jar, Path.of(target));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean same(Path expected, @Nullable Path candidate) {
        if (candidate == null || !candidate.isAbsolute()) return false;
        if (expected.equals(candidate.normalize())) return true;
        try {
            return Files.isSameFile(expected, candidate);
        } catch (IOException ignored) {
            return false;
        }
    }

    /// Reparenting can happen immediately after exec on Unix. Search by the
    /// exact restart signature and launch time even when no parent PID remains.
    private @Nullable ProcessHandle successor(ProcessHandle parent, Instant started) throws IOException {
        if (Files.notExists(builds)) return null;
        long pid = parent.pid();
        if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS) {
            if (windowsChildren(parent).isEmpty()) return null;
            return windowsSuccessor(pid);
        }
        try (var processes = ProcessHandle.allProcesses()) {
            for (var process : processes.toList()) {
                if (process.pid() == pid || !process.isAlive()) continue;
                var info = process.info();
                if (info.startInstant().orElse(started).isBefore(started.minusSeconds(1))) continue;
                var args = info.arguments();
                if (args.isPresent() && matches(List.of(args.get()))) return process;
            }
        }
        return null;
    }

    /// Windows retains the creator PID in its process snapshot after exit.
    /// Keep the original handle rather than trying to reopen a retired PID.
    private static List<ProcessHandle> windowsChildren(ProcessHandle parent) {
        try (var children = parent.children()) {
            return children.filter(ProcessHandle::isAlive).filter(child -> child.info().command()
                    .map(path -> Path.of(path).getFileName().toString())
                    .map(name -> name.equalsIgnoreCase("java.exe") || name.equalsIgnoreCase("javaw.exe"))
                    .orElse(true)).toList();
        }
    }

    /// If process arguments are inaccessible, hold the lease conservatively.
    /// Never adopt or terminate an unverified child or allow automatic upload.
    private static void awaitUnverifiedChildren(ProcessHandle parent) {
        var pending = new java.util.ArrayDeque<ProcessHandle>();
        pending.add(parent);
        while (!pending.isEmpty()) {
            for (var child : windowsChildren(pending.remove())) {
                waitFor(child);
                pending.add(child);
            }
        }
    }

    /// Windows ProcessHandle usually omits arguments. CIM records the creator
    /// PID even after exit. Pass only a numeric PID to the query, never user paths.
    private @Nullable ProcessHandle windowsSuccessor(long pid) throws IOException {
        String script = "$ErrorActionPreference='Stop'; Get-CimInstance Win32_Process -Filter \"ParentProcessId="
                + pid + "\" | Where-Object { if (!$_.CommandLine) { throw 'No arguments' }; "
                + "$_.CommandLine -like '*-Dberestart*' } | ForEach-Object { "
                + "[string]$_.ProcessId + ' ' + [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($_.CommandLine)) }";
        Path powershell = Path.of(System.getenv("SystemRoot"), "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
        Process query = new ProcessBuilder(powershell.toString(), "-NoLogo", "-NonInteractive", "-NoProfile",
                "-Command", script).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            if (!query.waitFor(5, TimeUnit.SECONDS) || query.exitValue() != 0) {
                throw new IOException("Windows process query failed");
            }
            try (var output = query.inputReader(StandardCharsets.US_ASCII)) {
                for (String line; (line = output.readLine()) != null;) {
                    int space = line.indexOf(' ');
                    if (space < 1) continue;
                    long child = Long.parseLong(line.substring(0, space));
                    String command = new String(Base64.getDecoder().decode(line.substring(space + 1)),
                            StandardCharsets.UTF_16LE);
                    if (matches(LaunchOptions.tokenize(command))) {
                        return ProcessHandle.of(child).filter(ProcessHandle::isAlive).orElse(null);
                    }
                }
            }
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Windows process query interrupted", interrupted);
        } finally {
            if (query.isAlive()) query.destroyForcibly();
            query.getInputStream().close();
        }
    }

    /// Observe a terminated direct child and any further in-game restarts.
    /// Called on an IO thread, outside of the runtime registry monitor.
    public int finish(ProcessHandle parent, Instant started, int exit, Consumer<ProcessHandle> adopted,
                      @Nullable XenonGameRepository repository, String id) {
        long original = parent.pid();
        try {
            ProcessHandle child;
            while ((child = successor(parent, started)) != null) {
                parent = child;
                started = child.info().startInstant().orElse(started);
                adopted.accept(child);
                Logger.LOG.info("Following Mindustry update process " + child.pid());
                exit = waitFor(child);
            }
        } catch (IOException | RuntimeException failure) {
            Logger.LOG.warning("Cannot confirm Mindustry restart for pid " + parent.pid(), failure);
            if (exit == 0) exit = UNKNOWN_EXIT;
            if (OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS) awaitUnverifiedChildren(parent);
        }
        if (repository != null) {
            try {
                if (refresh(repository, id) && parent.pid() == original && exit == 0) exit = UNKNOWN_EXIT;
            } catch (IOException | RuntimeException invalid) {
                Logger.LOG.warning("Cannot confirm the installed Mindustry build for " + id, invalid);
                exit = UNKNOWN_EXIT;
            }
        }
        return exit;
    }

    /// Update only a replaced binary still referenced by this instance. The
    /// embedded build can be shared by multiple X releases, so clear stale tags.
    boolean refresh(XenonGameRepository repository, String id) throws IOException {
        if (previousHash == null || previousHash.equals(GameUpdateService.digest(jar))) return false;
        var inspected = GameJar.inspect(jar);
        synchronized (repository) {
            MindustryVersion version = repository.get(id).orElse(null);
            if (version == null || !same(jar, version.resolveJar(repository.getVersionRoot(version)))) return false;
            int build = version.getBuild();
            int java = version.getJavaReq();
            String tag = version.getReleaseTag();
            try {
                Integer current = inspected.metadata().build();
                if (current != null) version.setBuild(current);
                version.setJavaReq(Math.max(java, inspected.javaRelease()));
                version.setReleaseTag("");
                repository.save(version);
            } catch (IOException | RuntimeException failure) {
                version.setBuild(build);
                version.setJavaReq(java);
                version.setReleaseTag(tag);
                throw failure;
            }
        }
        return true;
    }

    /// Keep a Windows query handle open across the wait. A PID by itself
    /// cannot reliably identify an exited process and may be recycled.
    private static int waitFor(ProcessHandle child) {
        try {
            Kernel32 api = OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS
                    ? NativeUtils.load("kernel32", Kernel32.class) : null;
            Pointer handle = api == null ? null : api.OpenProcess(0x1000, false, (int) child.pid());
            try {
                child.onExit().join();
                IntByReference code = new IntByReference();
                return api != null && handle != null && api.GetExitCodeProcess(handle, code)
                        ? code.getValue() : UNKNOWN_EXIT;
            } finally {
                if (api != null && handle != null) api.CloseHandle(handle);
            }
        } catch (RuntimeException | LinkageError failed) {
            Logger.LOG.warning("Cannot obtain update process exit code", failed);
            while (child.isAlive()) {
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(250));
            }
            return UNKNOWN_EXIT;
        }
    }

    /// PROCESS_QUERY_LIMITED_INFORMATION suffices for GetExitCodeProcess.
    private interface Kernel32 extends StdCallLibrary {
        @Nullable Pointer OpenProcess(int access, boolean inherit, int pid);

        boolean GetExitCodeProcess(Pointer process, IntByReference code);

        boolean CloseHandle(Pointer process);
    }
}
