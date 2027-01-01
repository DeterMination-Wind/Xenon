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

import determination.xenon.mindustry.DataDirectoryPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

/// Verifies config-derived server paths tolerate quoted values.
final class ServerInstancePathTest {
    @Test
    void resolvesQuotedJarAndCustomDataDir(@TempDir Path tempDir) {
        ServerInstance instance = new ServerInstance();
        instance.setId("server");
        instance.setJarPath("  \"custom server.jar\"  ");
        assertEquals(tempDir.resolve("custom server.jar"), instance.resolveJar(tempDir));

        Path custom = tempDir.resolve("server data");
        instance.setDataDirPolicy(DataDirectoryPolicy.CUSTOM);
        instance.setCustomDataDir("\"" + custom + "\"");
        assertEquals(custom.toAbsolutePath().normalize(), instance.legacyDataDir(tempDir));
    }

    @Test
    void whitespaceCustomDataDirFallsBackToIsolatedData(@TempDir Path tempDir) {
        ServerInstance instance = new ServerInstance();
        instance.setDataDirPolicy(DataDirectoryPolicy.CUSTOM);
        instance.setCustomDataDir("   ");
        assertEquals(tempDir.resolve(".data"), instance.legacyDataDir(tempDir));
    }

    @Test
    void malformedConfiguredPathsFallBack(@TempDir Path tempDir) {
        ServerInstance instance = new ServerInstance();
        instance.setId("server");
        instance.setJarPath("\"unclosed");
        assertEquals(tempDir.resolve("server.jar"), instance.resolveJar(tempDir));

        instance.setDataDirPolicy(DataDirectoryPolicy.CUSTOM);
        instance.setCustomDataDir("\"\"");
        assertEquals(tempDir.resolve(".data"), instance.legacyDataDir(tempDir));
    }
}
