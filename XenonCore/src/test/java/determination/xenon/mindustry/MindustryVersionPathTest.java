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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Verifies config-derived instance paths tolerate quoted values.
public final class MindustryVersionPathTest {
    @Test
    public void resolvesQuotedJarAndCustomDataDir(@TempDir Path tempDir) {
        MindustryVersion version = new MindustryVersion();
        version.setId("instance");
        version.setJarPath("  \"custom.jar\"  ");
        assertEquals(tempDir.resolve("custom.jar"), version.resolveJar(tempDir));

        Path custom = tempDir.resolve("custom data");
        version.setDataDirPolicy(DataDirectoryPolicy.CUSTOM);
        version.setCustomDataDir("\"" + custom + "\"");
        assertEquals(custom.toAbsolutePath().normalize(), version.resolveDataDir(tempDir));
    }

    @Test
    public void whitespaceCustomDataDirFallsBackToIsolatedData(@TempDir Path tempDir) {
        MindustryVersion version = new MindustryVersion();
        version.setDataDirPolicy(DataDirectoryPolicy.CUSTOM);
        version.setCustomDataDir("   ");
        assertEquals(tempDir.resolve(".data"), version.resolveDataDir(tempDir));
    }

    @Test
    public void malformedConfiguredPathsFallBack(@TempDir Path tempDir) {
        MindustryVersion version = new MindustryVersion();
        version.setId("instance");
        version.setJarPath("\"unclosed");
        assertEquals(tempDir.resolve("instance.jar"), version.resolveJar(tempDir));

        version.setWorkingDirectory("\"unclosed");
        assertEquals(tempDir.toAbsolutePath().normalize(), version.resolveWorkingDirectory(tempDir));

        version.setJavaHome("\"unclosed");
        assertEquals(null, version.resolveJavaHome(tempDir));

        version.setDataDirPolicy(DataDirectoryPolicy.CUSTOM);
        version.setCustomDataDir("\"\"");
        assertEquals(tempDir.resolve(".data"), version.resolveDataDir(tempDir));
    }
}
