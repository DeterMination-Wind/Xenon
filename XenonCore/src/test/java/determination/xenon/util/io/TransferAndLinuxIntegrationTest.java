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
package determination.xenon.util.io;

import determination.xenon.util.platform.LinuxDesktopIntegration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Unit tests covering T-08 (transfer progress & throwable diagnostic formatting)
/// and T-13 (Linux XDG_DATA_HOME, StartupWMClass desktop entry, and AppImage replacement).
final class TransferAndLinuxIntegrationTest {

    @Test
    void formatsTransferProgressWithSpeedAndEta() {
        String text = TransferProgressFormatter.formatProgress(
                5L * 1024 * 1024,
                20L * 1024 * 1024,
                2L * 1024 * 1024);
        assertTrue(text.contains("5.00 MB / 20.00 MB (25.0%)"));
        assertTrue(text.contains("2.00 MB/s"));
        assertTrue(text.contains("7s"));
    }

    @Test
    void summarizesWrappedThrowableChain() {
        IOException root = new IOException("Connection reset");
        RuntimeException wrapper = new RuntimeException("Download failed", root);
        String summary = TransferProgressFormatter.summarizeThrowable(wrapper);
        assertTrue(summary.contains("RuntimeException: Download failed"));
        assertTrue(summary.contains("IOException: Connection reset"));
    }

    @Test
    void resolvesXdgDataHomeAndWritesDesktopEntryWithStartupWmClass(@TempDir Path tempDir) throws IOException {
        Path customXdg = tempDir.resolve("custom-xdg-data");
        Map<String, String> env = Map.of("XDG_DATA_HOME", customXdg.toString());

        Path entry = LinuxDesktopIntegration.writeDesktopEntry(env, tempDir, "/opt/Xenon/Xenon.AppImage", null);
        assertEquals(customXdg.resolve("applications").resolve("xenon.desktop"), entry);

        String content = Files.readString(entry, StandardCharsets.UTF_8);
        assertTrue(content.contains("StartupWMClass=Xenon"));
        assertTrue(content.contains("Exec=/opt/Xenon/Xenon.AppImage %U"));
    }

    @Test
    void replacesAppImageAtomicallyAndSetsExecutableBit(@TempDir Path tempDir) throws IOException {
        Path installed = tempDir.resolve("Xenon.AppImage");
        Path downloaded = tempDir.resolve("Xenon-new.AppImage");
        Files.writeString(installed, "old-appimage", StandardCharsets.UTF_8);
        Files.writeString(downloaded, "new-appimage-v2", StandardCharsets.UTF_8);

        LinuxDesktopIntegration.replaceAppImage(downloaded, installed);

        assertEquals("new-appimage-v2", Files.readString(installed, StandardCharsets.UTF_8));
        assertTrue(Files.isExecutable(installed));
    }

    @Test
    void detectsAppImageAndTarballLinuxPackageForms(@TempDir Path tempDir) throws IOException {
        assertEquals(LinuxDesktopIntegration.LinuxPackageKind.APPIMAGE,
                LinuxDesktopIntegration.detectPackageKind(Map.of("APPIMAGE", "/tmp/Xenon.AppImage"), tempDir));

        Files.createDirectories(tempDir.resolve("bin"));
        Files.writeString(tempDir.resolve("bin").resolve("Xenon"), "#!/bin/sh\n", StandardCharsets.UTF_8);
        assertEquals(LinuxDesktopIntegration.LinuxPackageKind.TARBALL_BUNDLE,
                LinuxDesktopIntegration.detectPackageKind(Map.of(), tempDir));
    }
}
