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
package determination.xenon.java;

import determination.xenon.util.platform.Platform;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// The installer and scanner must agree when only an old manifest survives.
@NotNullByDefault
final class HMCLJavaRepositoryTest {
    @Test
    void missingOrEmptyBinaryDoesNotDisableRepair(@TempDir Path dir) throws IOException {
        var repo = new HMCLJavaRepository(dir);
        Platform platform = Platform.CURRENT_PLATFORM;
        Path binary = JavaManager.getExecutable(repo.getJavaDir(platform, 17));
        Files.createDirectories(binary.getParent());
        Files.writeString(repo.getManifestFile(platform, 17), "{}");
        assertFalse(repo.isInstalled(platform, 17));
        assertTrue(repo.getAllJava(platform).isEmpty());
        Files.createFile(binary).toFile().setExecutable(true);
        assertFalse(repo.isInstalled(platform, 17));
        assertTrue(repo.getAllJava(platform).isEmpty());
        Files.writeString(binary, "executable");
        assertTrue(repo.isInstalled(platform, 17));
        assertTrue(repo.getAllJava(platform).contains(binary.toRealPath()));
        Files.delete(binary);
        assertFalse(repo.isInstalled(platform, 17));
        assertTrue(repo.getAllJava(platform).isEmpty());
    }

    @Test
    void rejectedRepairKeepsOldTreeAndManifest(@TempDir Path root) throws Exception {
        var repo = new HMCLJavaRepository(root);
        Platform platform = Platform.WINDOWS_X86_64;
        Path binary = repo.getJavaDir(platform, 17).resolve("bin/java.exe");
        Files.createDirectories(binary.getParent());
        Files.writeString(binary, "previous");
        Path manifest = Files.writeString(repo.getManifestFile(platform, 17), "previous manifest");
        Path zip = root.resolve("jdk.zip");
        try (var archive = new ZipOutputStream(Files.newOutputStream(zip))) {
            archive.putNextEntry(new ZipEntry("jdk/release"));
            archive.write("OS_NAME=\"Windows\"\nOS_ARCH=\"amd64\"\nJAVA_VERSION=\"17.0.1\"\n"
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            archive.closeEntry();
            archive.putNextEntry(new ZipEntry("jdk/bin/java.exe"));
            archive.closeEntry();
        }
        var task = repo.getInstallJavaTask(platform, "temurin-17", Map.of(), zip);
        assertThrows(IOException.class, task::execute);
        assertEquals("previous", Files.readString(binary));
        assertEquals("previous manifest", Files.readString(manifest));
    }
}
