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
package determination.xenon.mindustry.download;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests the verified local-copy stage used before starting a download task.
@NotNullByDefault
public final class MindustryDownloadTaskTest {
    @Test
    public void copiesReusableJarBeforeNetwork(@TempDir Path tempDir) throws Exception {
        byte[] content = "local".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        Path source = tempDir.resolve("source.jar");
        Path target = tempDir.resolve("target.jar");
        Files.write(source, content);

        String hash = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(content));
        MindustryRemoteVersion.Artifact artifact = new MindustryRemoteVersion.Artifact(
                "universal", "https://example.invalid/game.jar", content.length, "game.jar", false, null, hash);
        assertTrue(MindustryDownloadPolicy.tryReuseJar(source, target, artifact));
        Files.writeString(source, "other");
        assertFalse(MindustryDownloadPolicy.tryReuseJar(source, target, artifact));
        assertFalse(MindustryDownloadPolicy.tryReuseJar(source, target, new MindustryRemoteVersion.Artifact(
                "universal", artifact.getDownloadUrl(), content.length, "game.jar", false)));
        assertFalse(MindustryDownloadPolicy.tryReuseJar(source, target, new MindustryRemoteVersion.Artifact(
                "universal", artifact.getDownloadUrl(), content.length, "game.zip", true, null, hash)));
        assertArrayEquals(content, Files.readAllBytes(target));
    }
}
