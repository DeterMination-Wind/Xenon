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

import determination.xenon.util.platform.OperatingSystem;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/// Inputs to [XenonLauncher]: everything Xenon needs to know in order to spawn
/// a Mindustry client process.
///
/// Deliberately small — there are no Minecraft libraries, asset indexes or auth
/// payloads here, because Mindustry has none.
@NotNullByDefault
public final class LaunchOptions {

    private final Path javaExecutable;
    private final Path jar;
    private final @Nullable Path workingDirectory;
    private final Path dataDir;
    private final @Nullable Path launchLogFile;
    private final @Nullable String directConnectAddress;
    private final List<String> jvmArgs;
    private final List<String> gameArgs;
    private final long maxHeapMb;
    private final long minHeapMb;

    private LaunchOptions(Builder b) {
        this.javaExecutable = Objects.requireNonNull(b.javaExecutable, "javaExecutable");
        this.jar = Objects.requireNonNull(b.jar, "jar");
        this.workingDirectory = b.workingDirectory != null ? b.workingDirectory : jar.getParent();
        this.dataDir = Objects.requireNonNull(b.dataDir, "dataDir");
        this.launchLogFile = b.launchLogFile;
        this.directConnectAddress = b.directConnectAddress;
        this.jvmArgs = Collections.unmodifiableList(new ArrayList<>(b.jvmArgs));
        this.gameArgs = Collections.unmodifiableList(new ArrayList<>(b.gameArgs));
        this.maxHeapMb = b.maxHeapMb;
        this.minHeapMb = b.minHeapMb;
    }

    public Path getJavaExecutable() {
        return javaExecutable;
    }

    public Path getJar() {
        return jar;
    }

    public @Nullable Path getWorkingDirectory() {
        return workingDirectory;
    }

    public Path getDataDir() {
        return dataDir;
    }

    /// File the launcher captures the process output into, or `null` when the
    /// launch should not be recorded by the launcher.
    public @Nullable Path getLaunchLogFile() {
        return launchLogFile;
    }

    /// Optional server `host:port` to direct-connect to on launch, or `null`.
    ///
    /// Passed as `-Dmindustry.connect=<address>` for forks and mods that
    /// support direct-connect properties without disturbing vanilla clients.
    public @Nullable String getDirectConnectAddress() {
        return directConnectAddress;
    }

    public List<String> getJvmArgs() {
        return jvmArgs;
    }

    public List<String> getGameArgs() {
        return gameArgs;
    }

    public long getMaxHeapMb() {
        return maxHeapMb;
    }

    public long getMinHeapMb() {
        return minHeapMb;
    }

    /// Builds the final command line that [XenonLauncher] will spawn.
    public List<String> buildCommandLine() {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaExecutable.toString());

        if (minHeapMb > 0) cmd.add("-Xms" + minHeapMb + "m");
        if (maxHeapMb > 0) cmd.add("-Xmx" + maxHeapMb + "m");

        cmd.add("-Dfile.encoding=UTF-8");
        cmd.add("-Dmindustry.data.dir=" + dataDir.toAbsolutePath());
        if (directConnectAddress != null) {
            cmd.add("-Dmindustry.connect=" + directConnectAddress);
        }

        // macOS demands the AWT/JavaFX/LWJGL main thread be the first thread.
        if (OperatingSystem.CURRENT_OS == OperatingSystem.MACOS
                && jvmArgs.stream().noneMatch(a -> a.startsWith("-XstartOnFirstThread"))) {
            cmd.add("-XstartOnFirstThread");
        }

        // A stale property imported with the JVM flags must not point the
        // game elsewhere while backups and the runtime lock use dataDir.
        for (String arg : jvmArgs) {
            if (!arg.equals("-Dmindustry.data.dir") && !arg.startsWith("-Dmindustry.data.dir=")) {
                cmd.add(arg);
            }
        }
        cmd.add("-jar");
        cmd.add(jar.toAbsolutePath().toString());
        cmd.addAll(gameArgs);
        return cmd;
    }

    public static Builder builder() {
        return new Builder();
    }

    /// Splits user-supplied arguments without invoking a shell. Backslashes
    /// in Windows paths are literal except when escaping a double quote.
    public static List<String> tokenize(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        StringBuilder token = new StringBuilder();
        boolean started = false;
        char quote = 0;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (quote == 0 && Character.isWhitespace(ch)) {
                if (started) out.add(token.toString());
                token.setLength(0);
                started = false;
                continue;
            }
            started = true;
            if (ch == '\\' && quote != '\'') {
                int end = i + 1;
                while (end < raw.length() && raw.charAt(end) == '\\') end++;
                if (end < raw.length() && raw.charAt(end) == '"') {
                    token.append("\\".repeat((end - i) / 2));
                    if ((end - i) % 2 != 0) {
                        token.append('"');
                        i = end;
                        continue;
                    }
                } else {
                    token.append(raw, i, end);
                }
                i = end - 1;
            } else if (quote != 0 && ch == quote) {
                quote = 0;
            } else if (quote == 0 && (ch == '"' || (ch == '\''
                    && (token.isEmpty() || token.charAt(token.length() - 1) == '=')))) {
                quote = ch;
            } else {
                token.append(ch);
            }
        }
        if (quote != 0) throw new IllegalArgumentException("Unclosed quote in launch arguments");
        if (started) out.add(token.toString());
        return out;
    }

    /// Fluent builder for [LaunchOptions].
    public static final class Builder {
        private @Nullable Path javaExecutable;
        private @Nullable Path jar;
        private @Nullable Path workingDirectory;
        private @Nullable Path dataDir;
        private @Nullable Path launchLogFile;
        private @Nullable String directConnectAddress;
        private final List<String> jvmArgs = new ArrayList<>();
        private final List<String> gameArgs = new ArrayList<>();
        private long maxHeapMb = 1024;
        private long minHeapMb = 0;

        public Builder javaExecutable(Path p) {
            this.javaExecutable = p;
            return this;
        }

        public Builder jar(Path p) {
            this.jar = p;
            return this;
        }

        public Builder workingDirectory(@Nullable Path p) {
            this.workingDirectory = p;
            return this;
        }

        public Builder dataDir(Path p) {
            this.dataDir = p;
            return this;
        }

        /// Sets the launcher-captured log file for this launch. Pass `null` (the
        /// default) to keep the output in memory only.
        public Builder launchLogFile(@Nullable Path p) {
            this.launchLogFile = p;
            return this;
        }

        /// Sets an optional server address (`host:port`) for direct-connect launch.
        ///
        /// Blank strings are treated as `null`.
        public Builder directConnectAddress(@Nullable String address) {
            this.directConnectAddress = (address == null || address.isBlank()) ? null : address.trim();
            return this;
        }

        public Builder jvmArgs(List<String> args) {
            this.jvmArgs.clear();
            this.jvmArgs.addAll(args);
            return this;
        }

        public Builder addJvmArgs(String... args) {
            this.jvmArgs.addAll(Arrays.asList(args));
            return this;
        }

        public Builder gameArgs(List<String> args) {
            this.gameArgs.clear();
            this.gameArgs.addAll(args);
            return this;
        }

        public Builder addGameArgs(String... args) {
            this.gameArgs.addAll(Arrays.asList(args));
            return this;
        }

        public Builder maxHeapMb(long m) {
            this.maxHeapMb = m;
            return this;
        }

        public Builder minHeapMb(long m) {
            this.minHeapMb = m;
            return this;
        }

        public LaunchOptions build() {
            return new LaunchOptions(this);
        }
    }
}
