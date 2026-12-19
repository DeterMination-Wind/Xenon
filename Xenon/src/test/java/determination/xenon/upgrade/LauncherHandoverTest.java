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
package determination.xenon.upgrade;

import com.google.gson.JsonParser;
import determination.xenon.util.DigestUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Exercise real JVM handovers using only temporary miniature launchers.
@NotNullByDefault
final class LauncherHandoverTest {
    @Test
    void singletonResponseMustMatchSelectedChannel() {
        var response = JsonParser.parseString("""
                {"tag_name":"v2","assets":[{"name":"client.jar","browser_download_url":"https://example.org/game"}]}
                """);
        assertThrows(IOException.class, () -> RemoteVersion.selectRelease(UpdateChannel.DEVELOPMENT, false, response));
        assertThrows(IOException.class, () -> RemoteVersion.selectRelease(UpdateChannel.NIGHTLY, true, response));
        assertFalse(UpdateHandler.forwardOption("-Dxenon.single_instance= Skip "));
    }

    @Test
    void keepsConfirmedJarAtInstalledName(@TempDir Path directory) throws Exception {
        Path work = Files.createTempDirectory(directory, ".xenon-update-");
        Path target = launcher(directory.resolve("installed name.jar"), "old");
        Path downloaded = launcher(directory.resolve("new.jar"), "ready");
        Path backup = Files.copy(target, work.resolve("previous.jar"));
        String digest = DigestUtils.digestToString("SHA-256", downloaded);
        UpdateHandler.installAndConfirm(downloaded, target, backup, digest, 10_000);
        waitForTestLauncher(work.resolve("ready"));
        assertEquals(-1, Files.mismatch(target, downloaded));
        assertTrue(Files.mismatch(target, backup) >= 0);
    }

    @Test
    void restoresAndStartsOldJarOnStartupFailure(@TempDir Path directory) throws Exception {
        Path work = Files.createTempDirectory(directory, ".xenon-update-");
        Path target = launcher(directory.resolve("installed name.jar"), "old");
        String prior = DigestUtils.digestToString("SHA-256", target);
        Path downloaded = launcher(directory.resolve("new.jar"), "exit");
        Path backup = Files.copy(target, work.resolve("previous.jar"));
        String digest = DigestUtils.digestToString("SHA-256", downloaded);
        assertThrows(IOException.class, () -> UpdateHandler.installAndConfirm(downloaded, target, backup, digest, 10_000));
        waitForTestLauncher(directory.resolve("rolled-back"));
        assertEquals(prior, DigestUtils.digestToString("SHA-256", target));
        assertFalse(Files.exists(work.resolve("ready")));
    }

    /// Allow Windows to release the temporary JAR before test cleanup.
    private static void waitForTestLauncher(Path signal) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while ((!Files.isRegularFile(signal) || Files.size(signal) == 0) && System.nanoTime() < deadline) {
            Thread.sleep(50);
        }
        long pid = Long.parseLong(Files.readString(signal));
        ProcessHandle process = ProcessHandle.of(pid).orElse(null);
        if (process != null) process.onExit().get(10, TimeUnit.SECONDS);
    }

    private static Path launcher(Path file, String action) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, Dummy.class.getName());
        String name = Dummy.class.getName().replace('.', '/') + ".class";
        try (var input = Objects.requireNonNull(Dummy.class.getResourceAsStream("/" + name));
             var jar = new JarOutputStream(Files.newOutputStream(file), manifest)) {
            jar.putNextEntry(new JarEntry(name));
            input.transferTo(jar);
            jar.putNextEntry(new JarEntry(action));
            jar.closeEntry();
        }
        return file;
    }

    /// A minimal child process without launcher state or JavaFX.
    @NotNullByDefault
    public static final class Dummy {
        public static void main(String[] args) throws Exception {
            if (args.length != 1 || !"--new-instance".equals(args[0])) return;
            if (Dummy.class.getResource("/exit") != null) return;
            Path jar = Path.of(Dummy.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path signal = Dummy.class.getResource("/old") == null
                    ? Path.of(System.getenv("XENON_UPDATE_READY")) : jar.resolveSibling("rolled-back");
            Files.writeString(signal, Long.toString(ProcessHandle.current().pid()));
            Thread.sleep(800);
        }
    }
}
