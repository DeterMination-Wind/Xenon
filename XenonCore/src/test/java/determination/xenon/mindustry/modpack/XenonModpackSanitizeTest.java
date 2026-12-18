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
package determination.xenon.mindustry.modpack;

import determination.xenon.mindustry.DataDirectoryPolicy;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests that `.xenon` exports strip the exporter's identity and private server
/// lists by default.
@NotNullByDefault
public final class XenonModpackSanitizeTest {

    @Test
    public void cancelledOverwriteRetainsOldArchive(@TempDir Path dir) throws IOException {
        Fixture f = fixture(dir);
        Path target = Files.writeString(dir.resolve("keep.xenon"), "previous release");
        var cancelled = new XenonModpackPacker.ExportMonitor() {
            @Override
            public boolean isCancelled() {
                return true;
            }
        };
        assertThrows(CancellationException.class,
                () -> XenonModpackPacker.pack(f.repo(), f.version(), target, cancelled));
        assertEquals("previous release", Files.readString(target));
    }

    @Test
    public void publicArchiveOmitsServerKeysAndNestedPrivatePacks(@TempDir Path dir) throws IOException {
        Fixture f = fixture(dir);
        Path maps = Files.createDirectories(f.dataDir().resolve("maps"));
        Files.writeString(maps.resolve("private.XENON"), "private");
        Path target = maps.resolve("shared.xenon");
        XenonModpackPacker.pack(f.repo(), f.version(), target);
        XenonModpackPacker.pack(f.repo(), f.version(), target);
        try (ZipFile zip = new ZipFile(target.toFile())) {
            String json = new String(zip.getInputStream(zip.getEntry(XenonModpackPacker.MANIFEST)).readAllBytes(),
                    StandardCharsets.UTF_8);
            assertFalse(json.contains("1.2.3.4"));
            assertTrue(json.contains("usid-*"));
            assertNull(zip.getEntry("maps/private.XENON"));
            assertNull(zip.getEntry("maps/shared.xenon"));
        }
    }

    @Test
    public void refusesToOverwriteGameData(@TempDir Path dir) throws IOException {
        Fixture f = fixture(dir);
        Path save = Files.createDirectories(f.dataDir().resolve("saves")).resolve("world.msav");
        Files.writeString(save, "my progress");
        assertThrows(IOException.class, () -> XenonModpackPacker.pack(f.repo(), f.version(), save));
        assertEquals("my progress", Files.readString(save));
    }

    @Test
    public void existingDirectorySurvivesInstallAndFreshPackRoundTrips(@TempDir Path dir) throws IOException {
        Fixture f = fixture(dir);
        Path pack = dir.resolve("demo.xenon");
        XenonModpackPacker.pack(f.repo(), f.version(), pack);
        Path old = Files.createDirectories(f.repo().getVersionRoot("existing")).resolve("existing.jar");
        Files.writeString(old, "keep");
        assertThrows(IOException.class, () -> XenonModpackInstaller.install(f.repo(), pack, "existing"));
        assertEquals("keep", Files.readString(old));
        assertFalse(f.repo().has("existing"));
        assertEquals("fresh", XenonModpackInstaller.install(f.repo(), pack, "fresh").getId());
        assertTrue(f.repo().has("fresh"));
    }

    @Test
    public void failedVerificationLeavesNoPartialInstall(@TempDir Path dir) throws IOException {
        Fixture f = fixture(dir);
        Path pack = dir.resolve("bad.xenon");
        try (var zip = new ZipOutputStream(Files.newOutputStream(pack))) {
            zip.putNextEntry(new ZipEntry(XenonModpackPacker.GAME_JAR));
            zip.write(new byte[]{1, 2, 3});
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry(XenonModpackPacker.MANIFEST));
            zip.write("""
                    {"files":[{"path":"game.jar","size":3,"sha1":"wrong","source":"bundled"}]}
                    """.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        assertThrows(IOException.class, () -> XenonModpackInstaller.install(f.repo(), pack, "incomplete"));
        assertFalse(f.repo().has("incomplete"));
        assertFalse(Files.exists(f.repo().getVersionRoot("incomplete")));
        try (var list = Files.list(f.repo().getVersionsRoot())) {
            assertEquals(1L, list.count());
        }
    }

    /// The default export drops uuid / usid / ip / servers / nickname but keeps
    /// gameplay settings.
    @Test
    public void stripsPersonalSettingsByDefault(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);

        XenonModpackPacker.XenonModpackManifest manifest =
                XenonModpackPacker.pack(fixture.repo(), fixture.version(),
                        tempDir.resolve("out.xenon"));

        assertTrue(manifest.sanitized);
        assertEquals(5, manifest.removedSettingsKeys.size());

        Map<String, Object> exported = readExportedSettings(tempDir.resolve("out.xenon"));
        assertFalse(exported.containsKey("uuid"));
        assertFalse(exported.containsKey("usid-1.2.3.4"));
        assertFalse(exported.containsKey("ip"));
        assertFalse(exported.containsKey("servers"));
        assertFalse(exported.containsKey("name"));
        assertEquals(70, exported.get("volume-music"));
        assertEquals("en", exported.get("locale"));
    }

    /// The live settings.bin keeps its identity entries after an export.
    @Test
    public void leavesLiveSettingsUntouched(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);

        XenonModpackPacker.pack(fixture.repo(), fixture.version(), tempDir.resolve("out.xenon"));

        Map<String, Object> live = MindustrySettingsBin.read(fixture.dataDir()).values();
        assertTrue(live.containsKey("uuid"));
        assertEquals("127.0.0.1", live.get("ip"));
    }

    /// `--keep-personal` exports the entries verbatim.
    @Test
    public void keepsPersonalSettingsWhenAsked(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);

        XenonModpackPacker.XenonModpackManifest manifest =
                XenonModpackPacker.pack(fixture.repo(), fixture.version(),
                        tempDir.resolve("raw.xenon"), XenonModpackPacker.ExportMonitor.NONE, false);

        assertFalse(manifest.sanitized);
        assertTrue(manifest.removedSettingsKeys.isEmpty());

        Map<String, Object> exported = readExportedSettings(tempDir.resolve("raw.xenon"));
        assertTrue(exported.containsKey("uuid"));
        assertTrue(exported.containsKey("usid-1.2.3.4"));
        assertEquals("player-nick", exported.get("name"));
    }

    /// The default sanitized export excludes standalone `server_list.json` files
    /// at the data directory root and inside subdirectories while keeping normal
    /// content and leaving the live files untouched.
    @Test
    public void excludesServerListJsonWhenSanitized(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);
        Path rootServerList = fixture.dataDir().resolve("server_list.json");
        Path nestedSavesList = fixture.dataDir().resolve("saves").resolve("server_list.json");
        Path nestedUpperList = fixture.dataDir().resolve("mods").resolve("sub")
                .resolve("SERVER_LIST.JSON");
        Path normalMod = fixture.dataDir().resolve("mods").resolve("sample.zip");
        Files.createDirectories(nestedSavesList.getParent());
        Files.createDirectories(nestedUpperList.getParent());
        String privatePayload = "[{\"name\":\"Private\",\"address\":\"10.0.0.8:6567\"}]";
        Files.writeString(rootServerList, privatePayload, StandardCharsets.UTF_8);
        Files.writeString(nestedSavesList, privatePayload, StandardCharsets.UTF_8);
        Files.writeString(nestedUpperList, privatePayload, StandardCharsets.UTF_8);
        Files.write(normalMod, new byte[]{9, 8, 7});

        Path out = tempDir.resolve("sanitized.xenon");
        XenonModpackPacker.XenonModpackManifest manifest =
                XenonModpackPacker.pack(fixture.repo(), fixture.version(), out);

        assertTrue(manifest.sanitized);
        assertTrue(manifest.removedFiles.contains("server_list.json"));
        assertTrue(manifest.removedFiles.contains("saves/server_list.json"));
        assertTrue(manifest.removedFiles.contains("mods/sub/SERVER_LIST.JSON"));
        assertEquals(3, manifest.removedFiles.size());

        try (ZipFile zip = new ZipFile(out.toFile())) {
            assertNull(zip.getEntry("server_list.json"));
            assertNull(zip.getEntry("saves/server_list.json"));
            assertNull(zip.getEntry("mods/sub/SERVER_LIST.JSON"));
            assertNotNull(zip.getEntry("mods/sample.zip"));
        }

        // Live files on disk remain untouched.
        assertEquals(privatePayload, Files.readString(rootServerList, StandardCharsets.UTF_8));
        assertEquals(privatePayload, Files.readString(nestedSavesList, StandardCharsets.UTF_8));
    }

    /// `--keep-personal` includes standalone `server_list.json` files verbatim.
    @Test
    public void keepsServerListJsonWhenUnsanitized(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);
        Path rootServerList = fixture.dataDir().resolve("server_list.json");
        Path nestedSavesList = fixture.dataDir().resolve("saves").resolve("server_list.json");
        Files.createDirectories(nestedSavesList.getParent());
        String privatePayload = "[{\"name\":\"Private\",\"address\":\"10.0.0.8:6567\"}]";
        Files.writeString(rootServerList, privatePayload, StandardCharsets.UTF_8);
        Files.writeString(nestedSavesList, privatePayload, StandardCharsets.UTF_8);

        Path out = tempDir.resolve("unsanitized.xenon");
        XenonModpackPacker.XenonModpackManifest manifest =
                XenonModpackPacker.pack(fixture.repo(), fixture.version(), out,
                        XenonModpackPacker.ExportMonitor.NONE, false);

        assertFalse(manifest.sanitized);
        assertTrue(manifest.removedFiles.isEmpty());

        try (ZipFile zip = new ZipFile(out.toFile())) {
            ZipEntry rootEntry = zip.getEntry("server_list.json");
            ZipEntry nestedEntry = zip.getEntry("saves/server_list.json");
            assertNotNull(rootEntry);
            assertNotNull(nestedEntry);
            try (InputStream in = zip.getInputStream(rootEntry)) {
                assertEquals(privatePayload, new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
    }

    /// Sharing never discloses backup filenames, notes or history; private transfers keep them.
    @Test
    public void sharesActiveSavesWithoutHistory(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);
        Path saves = fixture.dataDir().resolve("saves");
        Path history = Files.createDirectories(saves.resolve("backups"));
        Files.writeString(saves.resolve("live.msav"), "live");
        Files.writeString(history.resolve("private.msav"), "backup");
        Files.writeString(history.resolve("backup-notes.json"), "private note");
        Path shared = tempDir.resolve("shared.xenon");
        Path privateCopy = tempDir.resolve("migration.xenon");
        XenonModpackPacker.pack(fixture.repo(), fixture.version(), shared);
        XenonModpackPacker.pack(fixture.repo(), fixture.version(), privateCopy,
                XenonModpackPacker.ExportMonitor.NONE, false);
        try (ZipFile zip = new ZipFile(shared.toFile()); ZipFile raw = new ZipFile(privateCopy.toFile())) {
            assertNotNull(zip.getEntry("saves/live.msav"));
            assertNull(zip.getEntry("saves/backups/private.msav"));
            assertNull(zip.getEntry("saves/backups/backup-notes.json"));
            assertNotNull(raw.getEntry("saves/backups/private.msav"));
            assertNotNull(raw.getEntry("saves/backups/backup-notes.json"));
        }
    }

    /// Export prepares an unplayed selection and later exports the runtime's latest progress.
    @Test
    public void exportsSelectedArchiveInsteadOfBase(@TempDir Path tempDir) throws IOException {
        Fixture fixture = fixture(tempDir);
        Path root = fixture.repo().getVersionRoot(fixture.version());
        Path zip = Files.createDirectories(MindustryLaunchSaveService.archivesDir(root)).resolve("world.zip");
        try (ZipOutputStream output = new ZipOutputStream(Files.newOutputStream(zip))) {
            output.putNextEntry(new ZipEntry("saves/world.msav"));
            output.write("seed".getBytes(StandardCharsets.UTF_8));
            output.closeEntry();
        }
        fixture.version().setLaunchSaveFile("world.zip");
        Path output = tempDir.resolve("export.xenon");
        XenonModpackPacker.pack(fixture.repo(), fixture.version(), output);
        Path runtime = MindustryLaunchSaveService.resolveLaunchDataDir(root, fixture.version());
        assertEquals("seed", Files.readString(runtime.resolve("saves/world.msav")));
        Files.writeString(runtime.resolve("saves/world.msav"), "latest");
        XenonModpackPacker.pack(fixture.repo(), fixture.version(), output);
        try (ZipFile pack = new ZipFile(output.toFile());
             InputStream in = pack.getInputStream(pack.getEntry("saves/world.msav"))) {
            assertEquals("latest", new String(in.readAllBytes(), StandardCharsets.UTF_8));
            assertNull(pack.getEntry("settings.bin"));
        }
    }

    /// Builds an instance whose settings.bin mixes identity and gameplay keys.
    ///
    /// @param tempDir temporary folder
    /// @return repository, version and data directory
    private static Fixture fixture(Path tempDir) throws IOException {
        Path versionsRoot = tempDir.resolve("versions");
        XenonGameRepository repo = new XenonGameRepository(versionsRoot);
        MindustryVersion version = new MindustryVersion();
        version.setId("demo");
        version.setName("Demo");
        version.setJarPath("demo.jar");
        version.setDataDirPolicy(DataDirectoryPolicy.ISOLATED);
        repo.save(version);

        Path root = versionsRoot.resolve("demo");
        Files.write(root.resolve("demo.jar"), new byte[]{1, 2, 3});
        Path dataDir = root.resolve(".data");
        Files.createDirectories(dataDir);
        Map<String, Object> settings = new LinkedHashMap<>();
        settings.put("uuid", "1234-uuid");
        settings.put("usid-1.2.3.4", "server-identity");
        settings.put("ip", "127.0.0.1");
        settings.put("servers", "[{\"ip\":\"127.0.0.1\"}]");
        settings.put("name", "player-nick");
        settings.put("volume-music", 70);
        settings.put("locale", "en");
        MindustrySettingsBin.writeFile(dataDir.resolve("settings.bin"), settings);
        repo.refresh();
        return new Fixture(repo, version, dataDir);
    }

    /// Reads the `settings.bin` entry out of a `.xenon` archive.
    ///
    /// @param archive archive to inspect
    /// @return parsed settings entries
    private static Map<String, Object> readExportedSettings(Path archive) throws IOException {
        Path temp = Files.createTempDirectory("xenon-unzip");
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            ZipEntry entry = zip.getEntry("settings.bin");
            assertNotNull(entry);
            Path out = temp.resolve("settings.bin");
            try (InputStream in = zip.getInputStream(entry)) {
                Files.copy(in, out);
            }
            Path dataDir = temp.resolve("data");
            Files.createDirectories(dataDir);
            Files.move(out, dataDir.resolve("settings.bin"));
            return MindustrySettingsBin.read(dataDir).values();
        }
    }

    /// Repository, version and data directory of one fixture instance.
    ///
    /// @param repo    repository that owns the instance
    /// @param version instance under test
    /// @param dataDir instance data directory
    private record Fixture(XenonGameRepository repo, MindustryVersion version, Path dataDir) {
    }
}
