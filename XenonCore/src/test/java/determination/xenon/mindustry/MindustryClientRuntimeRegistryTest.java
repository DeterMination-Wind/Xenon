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

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Exercise process ownership using a short lived local Java child.
@NotNullByDefault
public final class MindustryClientRuntimeRegistryTest {

    /// Two profiles can own the same display id. A second launch against
    /// either one's data, even under a different name, must be rejected.
    @Test
    void sameIdInDifferentRepositoriesDoesNotShareHandles(@TempDir Path dir) throws Exception {
        var registry = MindustryClientRuntimeRegistry.shared();
        Path first = dir.resolve("a/test");
        Path second = dir.resolve("b/test");
        Path jar = childJar(dir);
        List<MindustryClientRuntimeRegistry.RuntimeHandle> children = new ArrayList<>();
        List<CompletableFuture<MindustryClientRuntimeRegistry.Exited>> exits = new ArrayList<>();
        try {
            for (Path root : List.of(first, second)) {
                var exit = new CompletableFuture<MindustryClientRuntimeRegistry.Exited>();
                var result = registry.launch(root, "test", options(root, jar), event -> {
                    if (event instanceof MindustryClientRuntimeRegistry.Exited ended) {
                        exit.complete(ended);
                    }
                }, null, null);
                assertEquals(MindustryClientRuntimeRegistry.LaunchDisposition.STARTED, result.disposition());
                children.add(result.handle());
                exits.add(exit);
                assertSame(result.handle(), registry.handleFor(root));
                assertTrue(registry.isDataDirRunning(root.resolve("data")));
            }
            var duplicate = registry.launch(dir.resolve("alias"), "alias", options(second, jar),
                    event -> { }, null, null);
            assertEquals(MindustryClientRuntimeRegistry.LaunchDisposition.ALREADY_RUNNING,
                    duplicate.disposition());
            assertSame(children.get(1), duplicate.handle());
            assertSame(children.get(0), registry.handleFor(first.resolve(".")));
        } finally {
            for (var child : children) {
                child.forceDestroy();
            }
            for (var exit : exits) {
                var ended = exit.get(15, TimeUnit.SECONDS);
                assertTrue(ended.terminationRequested());
                assertFalse(ended.allowsCloudUpload());
                assertFalse(registry.isDataDirRunning(ended.dataDir()));
            }
        }
    }

    /// Require an exact restart signature for this JAR and data directory.
    @Test
    void handoverDoesNotCaptureForeignJavaProcess(@TempDir Path dir) throws Exception {
        Path jar = childJar(dir);
        String target = "-Dbecopy=" + jar;
        String update = dir.resolve("data/be_builds/update.jar").toString();
        GameHandover handover = new GameHandover(options(dir, jar));
        assertTrue(handover.matches(List.of("-DlastBuild=1", "-Dberestart", target, "-jar", update)));
        assertFalse(handover.matches(List.of("-Dberestart", target + ".other", "-jar", update)));
        assertFalse(handover.matches(List.of("-Dberestart", target, "-jar", jar.toString())));
        assertFalse(handover.matches(List.of(target, "-jar", update, "-Dberestart")));
        assertFalse(handover.matches(List.of("-jar", update, "-Dberestart", target)));
    }

    /// The first JVM exits immediately after spawning the second, as BE does.
    /// Only the final child exit can end the session or permit another writer.
    @Test
    void updateJvmRetainsDirectoryUntilItsOwnExit(@TempDir Path dir) throws Exception {
        Path root = Files.createDirectory(dir.resolve("with spaces"));
        Path data = Files.createDirectories(root.resolve("data"));
        Path jar = childJar(root);
        Path update = Files.createDirectories(data.resolve("be_builds")).resolve("new game.jar");
        Files.copy(jar, update);
        var registry = MindustryClientRuntimeRegistry.shared();
        var exit = new CompletableFuture<MindustryClientRuntimeRegistry.Exited>();
        var handle = registry.launch(root, "update", options(root, jar), event -> {
            if (event instanceof MindustryClientRuntimeRegistry.Exited ended) exit.complete(ended);
        }, null, null).handle();
        long initial = handle.pid();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (handle.pid() == initial && !exit.isDone() && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertFalse(exit.isDone(), () -> handle.recentLines().toString());
            assertTrue(handle.pid() != initial);
            assertTrue(handle.isAlive());
            assertTrue(registry.isDataDirRunning(data));
            assertSame(handle, registry.launch(root, "update", options(root, jar), event -> {}, null, null).handle());
        } finally {
            Files.createFile(data.resolve("stop"));
        }
        var ended = exit.get(15, TimeUnit.SECONDS);
        assertFalse(ended.allowsCloudUpload());
        assertTrue(ended.exitCode() == 7 || ended.exitCode() == GameHandover.UNKNOWN_EXIT);
        assertFalse(registry.isDataDirRunning(data));
    }

    /// A self-update can replace the JAR without changing its path. Persist
    /// the actual embedded build while retaining the original fork.
    @Test
    void updatesEmbeddedBuildOnlyAfterJarChanges(@TempDir Path dir) throws Exception {
        var repository = new XenonGameRepository(dir);
        var version = new MindustryVersion();
        version.setId("test");
        version.setBuild(155);
        version.setReleaseTag("X34");
        version.setVariant(VersionVariant.MINDUSTRY_X);
        Path root = repository.save(version);
        Path jar = Files.move(childJar(root), version.resolveJar(root));
        var handover = new GameHandover(options(root, jar));
        assertFalse(handover.refresh(repository, "test"));
        assertEquals("X34", version.getReleaseTag());
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "mindustry.desktop.DesktopLauncher");
        try (var in = Objects.requireNonNull(Child.class.getResourceAsStream("/" +
                Child.class.getName().replace('.', '/') + ".class"));
             var out = new JarOutputStream(Files.newOutputStream(jar), manifest)) {
            out.putNextEntry(new JarEntry("mindustry/desktop/DesktopLauncher.class"));
            in.transferTo(out);
            out.putNextEntry(new JarEntry("version.properties"));
            out.write("build=159.2\ntype=official\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        assertTrue(handover.refresh(repository, "test"));
        repository.refresh();
        var actual = repository.get("test").orElseThrow();
        assertEquals(159, actual.getBuild());
        assertEquals(VersionVariant.MINDUSTRY_X, actual.getVariant());
        assertTrue(actual.getReleaseTag().isEmpty());
    }

    /// Restrict resource usage and keep the child fully isolated.
    private static LaunchOptions options(Path root, Path jar) {
        Path bin = Path.of(System.getProperty("java.home"), "bin");
        Path java = Files.isRegularFile(bin.resolve("java.exe")) ? bin.resolve("java.exe") : bin.resolve("java");
        return LaunchOptions.builder().javaExecutable(java).jar(jar).dataDir(root.resolve("data"))
                .maxHeapMb(64).build();
    }

    /// Copies only the dummy executable class into a temporary JAR.
    private static Path childJar(Path dir) throws IOException {
        Path file = dir.resolve("dummy.jar");
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, Child.class.getName());
        String name = Child.class.getName().replace('.', '/') + ".class";
        try (var in = Objects.requireNonNull(Child.class.getResourceAsStream("/" + name));
             JarOutputStream out = new JarOutputStream(Files.newOutputStream(file), manifest)) {
            out.putNextEntry(new JarEntry(name));
            in.transferTo(out);
            out.closeEntry();
        }
        return file;
    }

    /// Child process waits for explicit termination, with a limited lifetime.
    @NotNullByDefault
    public static final class Child {

        private Child() {
        }

        public static void main(String[] args) throws Exception {
            Path data = Path.of(System.getenv("MINDUSTRY_DATA_DIR"));
            Path update = data.resolve("be_builds/new game.jar");
            if (!Files.exists(update)) {
                Thread.sleep(30_000L);
            } else if (System.getProperty("berestart") == null) {
                Path current = Path.of(Child.class.getProtectionDomain().getCodeSource().getLocation().toURI());
                String java = ProcessHandle.current().info().command().orElseThrow();
                new ProcessBuilder(java, "-Xmx64m", "-DlastBuild=1", "-Dberestart", "-Dbecopy=" + current,
                        "-jar", update.toString()).start();
            } else {
                for (int i = 0; i < 600 && !Files.exists(data.resolve("stop")); i++) Thread.sleep(50);
                System.exit(7);
            }
        }
    }
}
