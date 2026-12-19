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

import determination.xenon.mindustry.DataLease;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.VersionVariant;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.save.FullDataBackup;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

@NotNullByDefault
final class GameUpdateServiceTest {
    private static MindustryRemoteVersion release(VersionVariant variant, int build, String tag) {
        return new MindustryRemoteVersion(build, "release", variant, "https://github.com/example/desktop.jar",
                Instant.EPOCH, 0, tag, "desktop.jar");
    }

    @Test
    void branchAndEraChangesPreferIsolation() {
        var installed = new MindustryVersion();
        installed.setVariant(VersionVariant.VANILLA);
        installed.setBuild(146);
        assertFalse(GameUpdateService.preferNew(installed, release(VersionVariant.VANILLA, 147, "v147")));
        assertTrue(GameUpdateService.preferNew(installed, release(VersionVariant.VANILLA, 159, "v159")));
        assertTrue(GameUpdateService.preferNew(installed, release(VersionVariant.MINDUSTRY_X, 34, "X34")));
    }

    @Test
    void atomicSwitchAndOfflineRollbackPreserveData(@TempDir Path dir) throws Exception {
        var repo = new XenonGameRepository(Files.createDirectory(dir.resolve("versions")));
        Path source = Files.write(dir.resolve("desktop.jar"), MindustryDownloadVerificationTest.clientJar());
        String hash = GameUpdateService.digest(source);
        GameUpdateService.installNew(repo, "game", release(VersionVariant.VANILLA, 159, "v159.7"), source, hash);
        MindustryVersion version = repo.get("game").orElseThrow();
        Path root = repo.getVersionRoot(version);
        Path old = version.resolveJar(root);
        Path data = version.resolveDataDir(root);
        Path save = Files.writeString(Files.createDirectories(data.resolve("saves")).resolve("world.msav"), "before");
        String baseline = GameUpdateService.snapshot(root);
        var next = release(VersionVariant.MINDUSTRY_X, 34, "X34");
        try (var lease = DataLease.acquire(data)) {
            assertThrows(IOException.class, () -> GameUpdateService.update(repo, version, baseline, next, source, hash));
        }
        assertThrows(IOException.class, () -> GameUpdateService.update(repo, version, baseline, next, source, "bad"));
        assertEquals(baseline, GameUpdateService.snapshot(root));
        GameUpdateService.update(repo, version, baseline, next, source, hash);
        assertEquals("X34", version.getReleaseTag());
        assertEquals(old, GameUpdateService.previous(root, version));
        assertNotEquals(old, version.resolveJar(root));
        assertTrue(Files.isDirectory(root.resolve(FullDataBackup.DIRECTORY)));
        assertThrows(IOException.class, () -> GameUpdateService.rollback(repo, version, baseline));
        Files.writeString(save, "after");
        repo.refresh();
        MindustryVersion refreshed = repo.get("game").orElseThrow();
        GameUpdateService.rollback(repo, refreshed, GameUpdateService.snapshot(root));
        assertEquals(old, refreshed.resolveJar(root));
        assertEquals("v159.7", refreshed.getReleaseTag());
        assertEquals("after", Files.readString(save));
        assertThrows(IOException.class, () -> GameUpdateService.installNew(repo, "game", next, source, hash));
    }
}
