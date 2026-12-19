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
package determination.xenon.mindustry.save;

import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.mod.MindustryCrashRecovery;
import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests launcher-managed Mindustry save archive behavior.
@NotNullByDefault
public final class MindustryLaunchSaveServiceTest {

    /// Imports a complete data archive and exposes Mindustry content counts.
    @Test
    public void importsAndListsDataArchive(@TempDir Path tempDir) throws IOException {
        Path versionRoot = tempDir.resolve("version");
        Path archive = writeDataArchive(tempDir.resolve("存档.zip"));

        MindustrySaveArchive imported = MindustryLaunchSaveService.importArchive(versionRoot, archive);
        List<MindustrySaveArchive> archives = MindustryLaunchSaveService.listArchives(versionRoot);

        assertEquals("存档.zip", imported.file().getFileName().toString());
        assertEquals(1, archives.size());
        MindustrySaveArchive listed = archives.get(0);
        assertEquals(imported.file(), listed.file());
        assertTrue(listed.hasSettings());
        assertEquals(1, listed.maps());
        assertEquals(1, listed.sectors());
        assertEquals(1, listed.replays());
        assertEquals(1, listed.mods());
    }

    /// Extracts the selected archive into a managed runtime data directory.
    @Test
    public void preparesSelectedArchiveAsRuntimeDataDirectory(@TempDir Path tempDir) throws IOException {
        Path versionRoot = tempDir.resolve("version");
        Path defaultDataDir = tempDir.resolve("default-data");
        MindustrySaveArchive imported = MindustryLaunchSaveService.importArchive(
                versionRoot,
                writeDataArchive(tempDir.resolve("存档.zip")));

        Path dataDir = MindustryLaunchSaveService.prepare(
                versionRoot,
                defaultDataDir,
                imported.file().getFileName().toString());

        assertTrue(dataDir.startsWith(MindustryLaunchSaveService.runtimesDir(versionRoot)));
        assertTrue(Files.isRegularFile(dataDir.resolve("settings.bin")));
        assertTrue(Files.isRegularFile(dataDir.resolve("maps").resolve("attack.msav")));
        assertTrue(Files.isRegularFile(dataDir.resolve("saves").resolve("sector.msav")));
        assertTrue(Files.isRegularFile(dataDir.resolve("saves").resolve("battle.mrep")));
        assertTrue(Files.isRegularFile(dataDir.resolve("mods").resolve("example-mod.zip")));
    }

    /// Uses the normal data directory when no archive is selected.
    @Test
    public void returnsDefaultDataDirectoryWithoutSelectedArchive(@TempDir Path tempDir) throws IOException {
        Path versionRoot = tempDir.resolve("version");
        Path defaultDataDir = tempDir.resolve("default-data");

        Path dataDir = MindustryLaunchSaveService.prepare(versionRoot, defaultDataDir, null);

        assertSame(defaultDataDir, dataDir);
    }

    /// Removes `.msav` auto-load leftovers from the previous save implementation.
    @Test
    public void preservesUnownedLegacyNames(@TempDir Path tempDir) throws IOException {
        Path versionRoot = tempDir.resolve("version");
        Path defaultDataDir = tempDir.resolve("default-data");
        Path legacyMod = defaultDataDir.resolve("mods").resolve("xenon-launch-save-loader");
        Path legacySave = defaultDataDir.resolve("saves").resolve("xenon-selected.msav");
        Files.createDirectories(legacyMod);
        Files.createDirectories(legacySave.getParent());
        Files.writeString(legacyMod.resolve("mod.json"), "{}", StandardCharsets.UTF_8);
        Files.writeString(legacySave, "legacy", StandardCharsets.UTF_8);

        Path dataDir = MindustryLaunchSaveService.prepare(versionRoot, defaultDataDir, null);

        assertEquals(defaultDataDir, dataDir);
        assertTrue(Files.exists(legacyMod));
        assertTrue(Files.exists(legacySave));
    }

    /// Resolves the effective launch data directory without extracting anything.
    @Test
    public void resolvesLaunchDataDirectoryWithoutExtracting(@TempDir Path tempDir) {
        Path versionRoot = tempDir.resolve("version");
        Path defaultDataDir = tempDir.resolve("default-data");

        assertSame(defaultDataDir,
                MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, defaultDataDir, null));
        assertSame(defaultDataDir,
                MindustryLaunchSaveService.resolveLaunchDataDir(versionRoot, defaultDataDir, "  "));

        Path runtime = MindustryLaunchSaveService.resolveLaunchDataDir(
                versionRoot, defaultDataDir, "我的存档.zip");
        assertTrue(runtime.startsWith(MindustryLaunchSaveService.runtimesDir(versionRoot)));
        assertFalse(Files.exists(runtime));

        assertSame(defaultDataDir, MindustryLaunchSaveService.resolveLaunchDataDir(
                versionRoot, defaultDataDir, "bad\0name.zip"));
    }

    /// Only the recorded owner can adopt a legacy truncated directory, including
    /// when a different archive has a complete name identical to the old prefix.
    @Test
    public void isolatesLongArchiveNamesAndMigratesOnlyTheirOwner(@TempDir Path root) throws IOException {
        String common = "a".repeat(92) + ".zip";
        String owner = common + "-first.zip";
        String sibling = common + "-second.zip";
        Path base = root.resolve(".data");
        Path archives = Files.createDirectories(MindustryLaunchSaveService.archivesDir(root));
        for (String name : List.of(owner, sibling, common)) {
            writeDataArchive(archives.resolve(name));
        }

        Path actual = MindustryLaunchSaveService.prepare(root, base, owner);
        assertTrue(actual.getFileName().toString().length() < 96);
        Files.writeString(actual.resolve("saves/sector.msav"), "wave-999");
        Files.writeString(actual.resolve("mods/owner-only.zip"), "private");
        Path legacy = Files.move(actual, actual.resolveSibling(common));

        for (String name : List.of(common, sibling)) {
            Path other = MindustryLaunchSaveService.prepare(root, base, name);
            assertFalse(other.equals(actual));
            assertEquals("sector", Files.readString(other.resolve("saves/sector.msav")));
            assertFalse(Files.exists(other.resolve("mods/owner-only.zip")));
            assertEquals("wave-999", Files.readString(legacy.resolve("saves/sector.msav")));
        }
        MindustryVersion version = new MindustryVersion();
        version.setLaunchSaveFile(owner);
        assertEquals(actual, MindustryLaunchSaveService.ensureLaunchDataDir(root, version));
        assertFalse(Files.exists(legacy));
        assertEquals(actual, MindustryLaunchSaveService.prepare(root, base, owner));
        assertEquals("wave-999", Files.readString(actual.resolve("saves/sector.msav")));
        assertEquals("private", Files.readString(actual.resolve("mods/owner-only.zip")));
    }

    /// Never infer archive ownership just because the old directory prefix matches.
    @Test
    public void leavesUnidentifiedLegacyRuntimeIntact(@TempDir Path root) throws IOException {
        String prefix = "b".repeat(96);
        String fileName = prefix + ".zip";
        Path archives = Files.createDirectories(MindustryLaunchSaveService.archivesDir(root));
        writeDataArchive(archives.resolve(fileName));
        Path legacy = Files.createDirectories(MindustryLaunchSaveService.runtimesDir(root).resolve(prefix));
        Files.writeString(legacy.resolve("world.msav"), "keep");
        Path current = MindustryLaunchSaveService.prepare(root, root.resolve(".data"), fileName);
        assertFalse(Files.exists(current.resolve("world.msav")));
        assertEquals("keep", Files.readString(legacy.resolve("world.msav")));
    }

    /// File copies and metadata-only edits cannot reset a played save.
    @Test
    public void timestampChangesKeepRuntimeProgress(@TempDir Path root) throws IOException {
        Path base = root.resolve("base");
        Path archive = MindustryLaunchSaveService.importArchive(root, writeDataArchive(root.resolve("game.zip")))
                .file();
        Path runtime = MindustryLaunchSaveService.prepare(root, base, "game.zip");
        Path live = runtime.resolve("saves/sector.msav");
        Files.writeString(live, "wave-999");
        Files.setLastModifiedTime(archive, FileTime.fromMillis(Files.getLastModifiedTime(archive).toMillis() + 60000));

        assertEquals(runtime, MindustryLaunchSaveService.prepare(root, base, "game.zip"));
        assertEquals("wave-999", Files.readString(live));
        assertFalse(Files.exists(root.resolve(MindustryLaunchSaveService.RUNTIME_BACKUPS_DIR)));
    }

    /// Real replacements retain a complete, playable copy of the old tree.
    @Test
    public void archiveChangeRetainsPreviousProgress(@TempDir Path root) throws IOException {
        Path base = root.resolve("base");
        Path archive = MindustryLaunchSaveService.importArchive(root, writeDataArchive(root.resolve("game.zip")))
                .file();
        Path runtime = MindustryLaunchSaveService.prepare(root, base, "game.zip");
        Files.writeString(runtime.resolve("saves/sector.msav"), "wave-999");
        FileTime originalTime = Files.getLastModifiedTime(archive);
        writeDataArchive(archive, true);
        Files.setLastModifiedTime(archive, originalTime);
        var version = new determination.xenon.mindustry.MindustryVersion();
        version.setLaunchSaveFile("game.zip");
        assertThrows(MindustryLaunchSaveService.ChangedArchive.class,
                () -> MindustryLaunchSaveService.ensureLaunchDataDir(root, version));
        assertFalse(MindustryLaunchSaveService.isLaunchDataDirReady(root, version, runtime));
        assertEquals("wave-999", Files.readString(runtime.resolve("saves/sector.msav")));
        MindustryLaunchSaveService.prepare(root, base, "game.zip");

        assertEquals("sector", Files.readString(runtime.resolve("saves/sector.msav")));
        try (var folders = Files.list(root.resolve(MindustryLaunchSaveService.RUNTIME_BACKUPS_DIR))) {
            Path preserved = folders.findFirst().orElseThrow().resolve("game.zip");
            assertEquals("wave-999", Files.readString(preserved.resolve("saves/sector.msav")));
            assertTrue(Files.exists(preserved.resolve("settings.bin")));
        }
        assertFalse(Files.exists(runtime.resolve(MindustryCrashRecovery.LAUNCH_MARKER_NAME)));
    }

    /// An interruption between moving the old tree and installing staging rolls back.
    @Test
    public void failedInstallStillHasPlayableRuntime(@TempDir Path root) throws IOException {
        Path runtime = Files.createDirectories(root.resolve("runtime"));
        Files.writeString(runtime.resolve("world.msav"), "live");
        assertThrows(IOException.class, () -> MindustryLaunchSaveService.installRuntime(
                root, runtime, root.resolve("missing-staging")));
        assertEquals("live", Files.readString(runtime.resolve("world.msav")));
    }

    /// Crash-recovery snapshots survive a runtime rebuild triggered by the archive.
    @Test
    public void keepsCrashRecoverySnapshotsAcrossRuntimeRebuild(@TempDir Path tempDir) throws IOException {
        Path versionRoot = tempDir.resolve("version");
        Path defaultDataDir = tempDir.resolve("default-data");
        MindustrySaveArchive imported = MindustryLaunchSaveService.importArchive(
                versionRoot, writeDataArchive(tempDir.resolve("存档.zip")));
        Path runtime = MindustryLaunchSaveService.prepare(versionRoot, defaultDataDir,
                imported.file().getFileName().toString());

        Path snapshot = MindustryCrashRecovery.takeOver(runtime);
        byte[] snapshotBytes = Files.readAllBytes(snapshot);

        // Use genuinely changed bytes to force re-extraction.
        writeDataArchive(imported.file(), true);

        Path rebuilt = MindustryLaunchSaveService.prepare(versionRoot, defaultDataDir,
                imported.file().getFileName().toString());

        Path preserved = MindustryCrashRecovery.latestSnapshot(rebuilt);
        assertNotNull(preserved);
        assertArrayEquals(snapshotBytes, Files.readAllBytes(preserved));
    }

    /// Rebuilding the runtime keeps user mod additions and disable flags.
    @Test
    public void preservesUserModStateAcrossRuntimeRebuild(@TempDir Path tempDir) throws IOException {
        Path versionRoot = tempDir.resolve("version");
        Path defaultDataDir = tempDir.resolve("default-data");
        MindustrySaveArchive imported = MindustryLaunchSaveService.importArchive(
                versionRoot, writeDataArchive(tempDir.resolve("存档.zip")));
        Path runtime = MindustryLaunchSaveService.prepare(versionRoot, defaultDataDir,
                imported.file().getFileName().toString());

        // Simulate user mod management inside the extracted runtime copy.
        Files.move(runtime.resolve("mods").resolve("example-mod.zip"),
                runtime.resolve("mods").resolve("example-mod.zip.disabled"));
        Files.writeString(runtime.resolve("mods").resolve("user-mod.zip"), "user",
                StandardCharsets.UTF_8);
        Path folderMod = runtime.resolve("mods").resolve("folder-mod");
        Files.createDirectories(folderMod.resolve("nested"));
        Files.writeString(folderMod.resolve("mod.json"), "{}", StandardCharsets.UTF_8);
        Files.writeString(folderMod.resolve("nested").resolve("asset.txt"), "asset",
                StandardCharsets.UTF_8);
        MindustrySettingsBin.putValuesOrThrow(runtime,
                Map.of("mod-user-mod-enabled", Boolean.FALSE));

        // Use genuinely changed bytes to force re-extraction.
        writeDataArchive(imported.file(), true);

        Path rebuilt = MindustryLaunchSaveService.prepare(versionRoot, defaultDataDir,
                imported.file().getFileName().toString());

        assertEquals(runtime, rebuilt);
        assertTrue(Files.isRegularFile(rebuilt.resolve("mods").resolve("example-mod.zip.disabled")));
        assertFalse(Files.exists(rebuilt.resolve("mods").resolve("example-mod.zip")));
        assertTrue(Files.isRegularFile(rebuilt.resolve("mods").resolve("user-mod.zip")));
        assertTrue(Files.isRegularFile(rebuilt.resolve("mods").resolve("folder-mod").resolve("mod.json")));
        assertTrue(Files.isRegularFile(
                rebuilt.resolve("mods").resolve("folder-mod").resolve("nested").resolve("asset.txt")));
        assertFalse(MindustrySettingsBin.getBool(rebuilt, "mod-user-mod-enabled", true));
    }

    /// A folder mod provided by the archive wins over the preserved runtime copy.
    @Test
    public void newlyExtractedFolderModWinsOverPreservedCopy(@TempDir Path tempDir) throws IOException {
        Path versionRoot = tempDir.resolve("version");
        Path defaultDataDir = tempDir.resolve("default-data");
        Path archive = writeDataArchiveWithFolderMod(
                tempDir.resolve("folder.zip"), "packed-mod", "from-archive");
        MindustrySaveArchive imported = MindustryLaunchSaveService.importArchive(versionRoot, archive);
        Path runtime = MindustryLaunchSaveService.prepare(versionRoot, defaultDataDir,
                imported.file().getFileName().toString());

        // The user edited the folder mod after it was extracted.
        Files.writeString(runtime.resolve("mods").resolve("packed-mod").resolve("mod.json"),
                "user-edit", StandardCharsets.UTF_8);

        // A timestamp-only change no longer forces a rebuild.
        writeDataArchiveWithFolderMod(imported.file(), "packed-mod", "updated-archive");

        Path rebuilt = MindustryLaunchSaveService.prepare(versionRoot, defaultDataDir,
                imported.file().getFileName().toString());

        assertEquals("updated-archive", Files.readString(
                rebuilt.resolve("mods").resolve("packed-mod").resolve("mod.json")));
    }

    /// Writes a data archive whose only mod is a directory-style mod.
    private static Path writeDataArchiveWithFolderMod(Path archive, String folderName, String modJson)
            throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            writeBinaryEntry(zip, "settings.bin", validSettingsBytes());
            writeEntry(zip, "mods/" + folderName + "/mod.json", modJson);
            writeEntry(zip, "mods/" + folderName + "/nested/asset.txt", "asset");
        }
        return archive;
    }

    /// A rebuild drops a failed-launch marker that came from the archive.
    @Test
    public void rebuildClearsArchiveShippedLaunchMarker(@TempDir Path tempDir) throws IOException {
        Path versionRoot = tempDir.resolve("version");
        Path defaultDataDir = tempDir.resolve("default-data");
        MindustrySaveArchive imported = MindustryLaunchSaveService.importArchive(
                versionRoot, writeDataArchive(tempDir.resolve("marker.zip"), true));
        Path runtime = MindustryLaunchSaveService.prepare(versionRoot, defaultDataDir,
                imported.file().getFileName().toString());
        assertFalse(Files.exists(runtime.resolve(MindustryCrashRecovery.LAUNCH_MARKER_NAME)));

        // A second prepare must not introduce a stale marker either.
        writeDataArchive(imported.file(), true);

        Path rebuilt = MindustryLaunchSaveService.prepare(versionRoot, defaultDataDir,
                imported.file().getFileName().toString());

        assertFalse(Files.exists(rebuilt.resolve(MindustryCrashRecovery.LAUNCH_MARKER_NAME)));
    }

    /// The current-runtime fast path keeps a real failed-launch marker.
    @Test
    public void currentRuntimeKeepsRealLaunchMarker(@TempDir Path tempDir) throws IOException {
        Path versionRoot = tempDir.resolve("version");
        Path defaultDataDir = tempDir.resolve("default-data");
        MindustrySaveArchive imported = MindustryLaunchSaveService.importArchive(
                versionRoot, writeDataArchive(tempDir.resolve("存档.zip")));
        Path runtime = MindustryLaunchSaveService.prepare(versionRoot, defaultDataDir,
                imported.file().getFileName().toString());

        Path marker = runtime.resolve(MindustryCrashRecovery.LAUNCH_MARKER_NAME);
        Files.writeString(marker, "crashed", StandardCharsets.UTF_8);

        Path again = MindustryLaunchSaveService.prepare(versionRoot, defaultDataDir,
                imported.file().getFileName().toString());

        assertEquals(runtime, again);
        assertEquals("crashed", Files.readString(marker));
    }

    /// Writes a representative Mindustry data archive used by launcher save selection.
    private static Path writeDataArchive(Path archive) throws IOException {
        return writeDataArchive(archive, false);
    }

    /// Writes a data archive, optionally carrying a failed-launch marker.
    private static Path writeDataArchive(Path archive, boolean withLaunchMarker) throws IOException {
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(archive))) {
            writeBinaryEntry(zip, "settings.bin", validSettingsBytes());
            writeEntry(zip, "maps/attack.msav", "map");
            writeEntry(zip, "saves/sector.msav", "sector");
            writeEntry(zip, "saves/battle.mrep", "replay");
            writeEntry(zip, "mods/example-mod.zip", "mod");
            if (withLaunchMarker) {
                writeEntry(zip, MindustryCrashRecovery.LAUNCH_MARKER_NAME, "stale");
            }
        }
        return archive;
    }

    /// Builds a minimal valid Arc settings.bin payload for archive fixtures.
    private static byte[] validSettingsBytes() throws IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(buffer)) {
            out.writeInt(1);
            out.writeUTF("name");
            out.writeByte(4);
            out.writeUTF("archive");
        }
        return buffer.toByteArray();
    }

    /// Writes one binary zip entry for test data.
    private static void writeBinaryEntry(ZipOutputStream zip, String name, byte[] content)
            throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content);
        zip.closeEntry();
    }

    /// Writes one UTF-8 zip entry for test data.
    private static void writeEntry(ZipOutputStream zip, String name, String content) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
