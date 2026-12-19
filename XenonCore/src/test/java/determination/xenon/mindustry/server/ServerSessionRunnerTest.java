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

import determination.xenon.mindustry.server.ServerConsoleSession.Exited;
import determination.xenon.mindustry.server.ServerConsoleSession.Restarted;
import determination.xenon.mindustry.server.ServerConsoleSession.Started;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Exercise shutdown with the real process watcher and command pipe.
@NotNullByDefault
final class ServerSessionRunnerTest {
    @Test
    void stopReportsOneRealExitAfterProcessFlushes(@TempDir Path temp) throws Exception {
        ServerInstanceManager manager = new ServerInstanceManager(temp);
        ServerInstance server = new ServerInstance();
        server.setId("test-server");
        server.setJavaHome(System.getProperty("java.home"));
        server.setJvmArgs("-Xmx64m");
        server.setAutoRestart(true);
        server.setAutoRestartDelaySec(20);
        Path root = manager.save(server);
        Path jar = server.resolveJar(root);
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, DummyServer.class.getName());
        String name = DummyServer.class.getName().replace('.', '/') + ".class";
        try (var in = Objects.requireNonNull(DummyServer.class.getResourceAsStream("/" + name));
             var out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            out.putNextEntry(new JarEntry(name));
            in.transferTo(out);
            out.closeEntry();
        }
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        var status = new CopyOnWriteArrayList<Integer>();
        var flushed = new CopyOnWriteArrayList<Boolean>();
        var handle = manager.getRuntimeRegistry().get(server.getId());
        handle.subscribe(event -> {
            if (event instanceof Started) started.countDown();
            if (event instanceof Restarted) status.add(-2);
            if (event instanceof Exited exit) {
                flushed.add(Files.exists(root.resolve("config/flushed")));
                status.add(exit.code());
                exited.countDown();
            }
        });
        try {
            handle.start();
            assertTrue(started.await(10, TimeUnit.SECONDS));
            handle.stop();
            assertTrue(exited.await(10, TimeUnit.SECONDS));
            assertEquals(List.of(7), status);
            assertEquals(List.of(true), flushed);
            assertEquals(ServerInstance.LifecycleState.STOPPED, handle.getState());
            assertEquals(7, handle.getLastExitCode());
            assertFalse(handle.isRunning());
        } finally {
            manager.getRunningProcesses().values().forEach(ServerProcess::destroyForcibly);
        }
    }

    /// Simulate a nonzero shutdown after flushing the final map in cwd/config.
    @NotNullByDefault
    public static final class DummyServer {
        private DummyServer() {}

        public static void main(String[] args) throws Exception {
            Path data = Path.of("config").toRealPath();
            if (!data.equals(Path.of(System.getenv("MINDUSTRY_DATA_DIR")).toRealPath())
                    || !Files.exists(data.resolve("settings.bin"))) System.exit(1);
            if (!"exit".equals(new BufferedReader(new InputStreamReader(System.in)).readLine())) System.exit(2);
            Thread.sleep(200L);
            Files.writeString(data.resolve("flushed"), "done");
            System.exit(7);
        }
    }
}
