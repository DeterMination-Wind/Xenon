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
package determination.xenon.mindustry.community;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests atomic session persistence and corruption tolerance.
@NotNullByDefault
public final class MdtbbsSessionStoreTest {
    @Test
    public void roundTripsSession(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("community").resolve("session.json");
        MdtbbsSessionStore store = new MdtbbsSessionStore(file);
        MdtbbsOauthSession session = new MdtbbsOauthSession("access", "refresh",
                Instant.ofEpochMilli(123456789L), "openid profile", "client-1");

        store.save(session);
        MdtbbsOauthSession loaded = store.load().orElseThrow();

        assertEquals(session.accessToken(), loaded.accessToken());
        assertEquals(session.refreshToken(), loaded.refreshToken());
        assertEquals(session.expiresAt(), loaded.expiresAt());
        assertEquals(session.scope(), loaded.scope());
        assertEquals(session.clientId(), loaded.clientId());

        store.clear();
        assertTrue(store.load().isEmpty());
    }

    @Test
    public void malformedFileIsTreatedAsAbsent(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("session.json");
        Files.writeString(file, "not json", StandardCharsets.UTF_8);
        MdtbbsSessionStore store = new MdtbbsSessionStore(file);

        Optional<MdtbbsOauthSession> loaded = store.load();

        assertTrue(loaded.isEmpty());
    }

    /// A legacy JSON file is readable and replaced only after successful protection.
    @Test
    public void legacyStoreMigratesOnWindows(@TempDir Path temp) throws Exception {
        Path path = temp.resolve("legacy.json");
        Files.writeString(path, "{\"accessToken\":\"example-token\",\"refreshToken\":\"example-refresh\"}");
        MdtbbsSessionStore store = new MdtbbsSessionStore(path);
        assertEquals("example-token", store.load().orElseThrow().accessToken());
        if (determination.xenon.util.platform.OperatingSystem.CURRENT_OS
                == determination.xenon.util.platform.OperatingSystem.WINDOWS) {
            String protectedFile = Files.readString(path);
            assertTrue(protectedFile.startsWith("dpapi-v1:"));
            assertTrue(!protectedFile.contains("example-token") && !protectedFile.contains("example-refresh"));
            assertEquals("example-refresh", store.load().orElseThrow().refreshToken());
            Files.writeString(path, "dpapi-v1:broken");
            assertTrue(store.load().isEmpty());
        }
    }
}
