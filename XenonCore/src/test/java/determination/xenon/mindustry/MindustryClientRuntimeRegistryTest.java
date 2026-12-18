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

        public static void main(String[] args) throws InterruptedException {
            Thread.sleep(30_000L);
        }
    }
}
