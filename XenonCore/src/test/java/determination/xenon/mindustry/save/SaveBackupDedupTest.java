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
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests duplicate suppression, listing and notes of `saves/backups/`.
@NotNullByDefault
public final class SaveBackupDedupTest {

    /// A second backup of an unchanged save reuses the first file.
    @Test
    public void skipsUnchangedSecondBackup(@TempDir Path tempDir) throws IOException {
        Path saves = tempDir.resolve("saves");
        Files.createDirectories(saves);
        Path slot = saves.resolve("My World.msav");
        Files.writeString(slot, "save-bytes", StandardCharsets.UTF_8);

        SaveBackupService service = new SaveBackupService(saves);
        SaveBackupService.BackupResult first = service.backupWithResult(summary(slot));
        SaveBackupService.BackupResult second = service.backupWithResult(summary(slot));

        assertFalse(first.skipped());
        assertTrue(second.skipped());
        assertEquals(first.file(), second.file());
        assertEquals(1, countBackups(service));
        assertFalse(second.file().getFileName().toString().contains(".xenon-tmp"),
                "temp file leaked");
    }

    /// Changed content still produces a new backup file.
    @Test
    public void writesNewBackupAfterChange(@TempDir Path tempDir) throws IOException {
        Path saves = tempDir.resolve("saves");
        Files.createDirectories(saves);
        Path slot = saves.resolve("My World.msav");
        Files.writeString(slot, "v1", StandardCharsets.UTF_8);

        SaveBackupService service = new SaveBackupService(saves);
        service.backup(summary(slot));
        Files.writeString(slot, "v2-different-and-longer", StandardCharsets.UTF_8);
        SaveBackupService.BackupResult second = service.backupWithResult(summary(slot));

        assertFalse(second.skipped());
        assertEquals(2, countBackups(service));
    }

    /// Listing reports slot names, stamps, sizes and notes, newest first.
    @Test
    public void listsBackupsWithNotes(@TempDir Path tempDir) throws IOException {
        Path saves = tempDir.resolve("saves");
        Files.createDirectories(saves);
        Path slot = saves.resolve("My World.msav");
        Files.writeString(slot, "v1", StandardCharsets.UTF_8);
        SaveBackupService service = new SaveBackupService(saves);
        Path first = service.backup(summary(slot));

        new SaveBackupNotes(service.getBackupsDir()).put(first.getFileName().toString(), "before boss");

        Files.writeString(slot, "v2-with-more-state", StandardCharsets.UTF_8);
        service.backup(summary(slot));

        List<BackupSummary> backups = service.listBackups();
        assertEquals(2, backups.size());
        assertEquals("My World", backups.get(0).slotName());
        assertTrue(backups.get(0).size() > 0);
        BackupSummary noted = backups.stream()
                .filter(b -> b.fileName().equals(first.getFileName().toString()))
                .findFirst()
                .orElseThrow();
        assertEquals("before boss", noted.note());
        assertTrue(noted.takenAt() != null);
    }

    /// Notes survive a reload and blank values clear the entry.
    @Test
    public void notesRoundTrip(@TempDir Path tempDir) throws IOException {
        Path backups = tempDir.resolve("backups");
        SaveBackupNotes notes = new SaveBackupNotes(backups);
        notes.put("a-20260101-010203.msav", "  keep this  ");
        assertEquals("keep this", new SaveBackupNotes(backups).get("a-20260101-010203.msav"));

        notes.put("a-20260101-010203.msav", "   ");
        assertNull(new SaveBackupNotes(backups).get("a-20260101-010203.msav"));
        assertEquals(Map.of(), new SaveBackupNotes(backups).load());
    }

    /// The note document is truncated to the documented limit.
    @Test
    public void noteLengthIsCapped(@TempDir Path tempDir) throws IOException {
        SaveBackupNotes notes = new SaveBackupNotes(tempDir);
        notes.put("x.msav", "y".repeat(SaveBackupNotes.MAX_NOTE_LENGTH + 50));
        assertEquals(SaveBackupNotes.MAX_NOTE_LENGTH,
                notes.get("x.msav").length());
    }

    /// A manual request promotes an identical automatic copy. An automated
    /// run cannot take ownership of a manually created or legacy file.
    @Test
    public void protectsManualLegacyAndPromotedBackups(@TempDir Path saves) throws IOException {
        SaveBackupService service = new SaveBackupService(saves);
        Path backups = Files.createDirectories(service.getBackupsDir());
        Path legacy = Files.writeString(backups.resolve("slot-20000101-010101.msav"), "old");
        Path slot = Files.writeString(saves.resolve("slot.msav"), "manual");
        Path manual = service.backup(summary(slot));
        assertTrue(service.backupAutomatic(summary(slot)).skipped());
        assertFalse(Files.exists(SaveBackupService.automaticMarker(manual)));

        Files.writeString(slot, "promote");
        Path promoted = service.backupAutomatic(summary(slot)).file();
        assertEquals(promoted, service.backup(summary(slot)));
        Files.writeString(slot, "promote bulk");
        Path bulk = service.backupAutomatic(summary(slot)).file();
        assertTrue(service.backupAll(List.of(summary(slot))).get(0).skipped());
        Files.writeString(slot, "auto 1");
        Path expired = service.backupAutomatic(summary(slot)).file();
        Files.writeString(slot, "auto 2");
        Path newest = service.backupAutomatic(summary(slot)).file();

        assertEquals(1, new SaveBackupService(saves).pruneAutomatic(1));
        assertFalse(Files.exists(expired));
        assertFalse(Files.exists(SaveBackupService.automaticMarker(expired)));
        for (Path keep : List.of(legacy, manual, promoted, bulk, newest)) {
            assertTrue(Files.exists(keep), keep.toString());
        }
    }

    /// Manual annotations are protected, including when the notes document
    /// is damaged. An unrelated replacement must not inherit a stale marker.
    @Test
    public void protectsNotesCorruptMetadataAndReplacedContent(@TempDir Path saves) throws IOException {
        SaveBackupService service = new SaveBackupService(saves);
        Path slot = Files.writeString(saves.resolve("slot.msav"), "first");
        Path annotated = service.backupAutomatic(summary(slot)).file();
        SaveBackupNotes notes = new SaveBackupNotes(service.getBackupsDir());
        notes.put(annotated.getFileName().toString(), "checkpoint");
        Files.writeString(slot, "second");
        Path replaced = service.backupAutomatic(summary(slot)).file();
        Files.writeString(replaced, "my own content");
        Files.writeString(slot, "third");
        Path third = service.backupAutomatic(summary(slot)).file();
        Files.writeString(slot, "fourth");
        service.backupAutomatic(summary(slot));

        Path document = service.getBackupsDir().resolve(SaveBackupNotes.FILE_NAME);
        String validNotes = Files.readString(document);
        Files.writeString(document, "{");
        assertThrows(IOException.class, () -> service.pruneAutomatic(1));
        assertTrue(Files.exists(third));
        Files.writeString(document, validNotes);
        assertEquals(1, service.pruneAutomatic(1));
        assertFalse(Files.exists(third));
        assertTrue(Files.exists(annotated));
        assertEquals("checkpoint", notes.get(annotated.getFileName().toString()));
        assertEquals("my own content", Files.readString(replaced));

        Files.delete(annotated);
        notes.remove(annotated.getFileName().toString());
        assertFalse(Files.exists(SaveBackupService.automaticMarker(annotated)));
        assertNull(notes.get(annotated.getFileName().toString()));
    }

    /// Numeric collision suffixes sort correctly even beyond nine. Slots
    /// have independent quotas, including when names contain dashes.
    @Test
    public void rotatesSameSecondBackupsPerSlot(@TempDir Path saves) throws IOException {
        SaveBackupService service = new SaveBackupService(saves);
        Path dir = Files.createDirectories(service.getBackupsDir());
        for (String slot : List.of("my-world", "another")) {
            Path file = Files.writeString(saves.resolve(slot + ".msav"), "content");
            Path automatic = service.backupAutomatic(summary(file)).file();
            Path stamp = SaveBackupService.automaticMarker(automatic);
            for (int suffix : List.of(2, 9, 10)) {
                Path copy = dir.resolve(slot + "-20300204-130000-" + suffix + ".msav");
                Files.copy(automatic, copy);
                Files.copy(stamp, SaveBackupService.automaticMarker(copy));
            }
            Files.delete(automatic);
            Files.delete(stamp);
        }
        assertEquals(4, service.pruneAutomatic(1));
        assertEquals(2L, countBackups(service));
        for (String slot : List.of("my-world", "another")) {
            assertTrue(Files.exists(dir.resolve(slot + "-20300204-130000-10.msav")));
        }
    }

    /// A corrupted newer automatic copy cannot displace the last intact one.
    @Test
    public void damagedNewestDoesNotDisplaceValidBackup(@TempDir Path dir) throws IOException {
        Path slot = Files.writeString(dir.resolve("world.msav"), "good");
        SaveBackupService service = new SaveBackupService(dir);
        Path good = service.backupAutomatic(summary(slot)).file();
        Files.writeString(slot, "new");
        Path newest = service.backupAutomatic(summary(slot)).file();
        Files.writeString(newest, "damaged");
        assertEquals(0, service.pruneAutomatic(1));
        assertTrue(Files.exists(good));
    }

    /// The shared post-exit API follows the actual data directory and skips
    /// both disabled and too-short sessions.
    @Test
    public void honorsSessionPolicyAndRuntime(@TempDir Path dir) throws IOException {
        Path dataDir = dir.resolve("runtime");
        Path saves = Files.createDirectories(dataDir.resolve("saves"));
        Path slot = saves.resolve("world.msav");
        try (var out = new DataOutputStream(new DeflaterOutputStream(Files.newOutputStream(slot)))) {
            out.writeBytes("MSAV");
            out.writeInt(7);
            out.writeInt(2);
            out.writeShort(0);
        }
        MindustryVersion v = new MindustryVersion();
        v.setId("test");
        v.setAutoBackupMinMinutes(20);
        v.setAutoBackupEnabled(false);
        assertEquals(0, SaveBackupService.backupAfterExit(v, dataDir, Duration.ofHours(1)));
        v.setAutoBackupEnabled(true);
        assertEquals(0, SaveBackupService.backupAfterExit(v, dataDir, Duration.ofMinutes(19)));
        assertEquals(1, SaveBackupService.backupAfterExit(v, dataDir, Duration.ofMinutes(20)));
        assertEquals(0, SaveBackupService.backupAfterExit(v, dataDir, Duration.ofMinutes(20)));
        assertEquals(1L, countBackups(new SaveBackupService(saves)));
        assertFalse(Files.exists(v.resolveDataDir(dir)));
    }

    /// A deleted low counter must never make the newest file sort last.
    @Test
    public void counterAdvancesAcrossGapsLeftByRotation(@TempDir Path saves) throws IOException {
        SaveBackupService service = new SaveBackupService(saves);
        Path dir = Files.createDirectories(service.getBackupsDir());
        Path slot = Files.writeString(saves.resolve("world.msav"), "one");
        Instant time = Instant.parse("2026-12-01T10:00:00Z");
        Path first = SaveBackupService.writeBackup(slot, dir, "world", null, false, time);
        Path second = SaveBackupService.writeBackup(slot, dir, "world", first, false, time);
        Files.delete(first);
        Files.writeString(slot, "three");
        Path third = SaveBackupService.writeBackup(slot, dir, "world", second, false, time);
        assertTrue(third.getFileName().toString().endsWith("-2.msav"));
        assertEquals(third, service.listBackups().get(0).file());
    }

    /// A real slot named world-cloud must not displace the backup of world.
    @Test
    public void cloudSuffixIsNotMistakenForAHeadBackup(@TempDir Path saves) throws IOException {
        SaveBackupService service = new SaveBackupService(saves);
        Path plain = Files.writeString(saves.resolve("world.msav"), "plain");
        Path similar = Files.writeString(saves.resolve("world-cloud.msav"), "different");
        Path local = service.backupAutomatic(summary(plain)).file();
        Path special = service.backupAutomatic(summary(similar)).file();
        assertEquals("world-cloud", MindustryBackupNaming.slotName(special));
        assertEquals(0, service.pruneAutomatic(1));
        assertTrue(Files.exists(local));
        assertTrue(Files.exists(special));
        assertEquals(special, service.backup(summary(similar)));
        assertEquals("world-cloud", MindustryBackupNaming.slotName(special));
        Path archived = service.backupBeforeCloudReplace(similar, plain, true);
        assertEquals("world", MindustryBackupNaming.slotName(archived));
        assertEquals("different", Files.readString(archived));
    }

    /// A restore or force upload cannot clobber a previous local or cloud copy.
    @Test
    public void cloudReplacementKeepsEachProtectedCopy(@TempDir Path saves) throws IOException {
        SaveBackupService service = new SaveBackupService(saves);
        Path file = Files.writeString(saves.resolve("a.msav"), "first");
        Path before = service.backup(summary(file));
        Path head = service.backupBeforeCloudReplace(file, file, true);
        Files.writeString(file, "second");
        Path after = service.backupBeforeCloudReplace(file, file, false);
        Path head2 = service.backupBeforeCloudReplace(file, file, true);
        assertEquals(4, countBackups(service));
        assertEquals("first", Files.readString(before));
        assertEquals("first", Files.readString(head));
        assertEquals("second", Files.readString(after));
        assertEquals("second", Files.readString(head2));
        assertEquals(0, service.pruneAutomatic(1));
    }

    /// Counts `.msav` files currently in the backups folder.
    ///
    /// @param service service under test
    /// @return number of backup files
    private static long countBackups(SaveBackupService service) throws IOException {
        try (var stream = Files.list(service.getBackupsDir())) {
            return stream.filter(p -> p.getFileName().toString().endsWith(".msav")).count();
        }
    }

    /// Builds a minimal summary pointing at one save file.
    ///
    /// @param file live save path
    /// @return summary accepted by the backup API
    private static SaveSummary summary(Path file) throws IOException {
        return new SaveSummary(file, Files.size(file), Instant.now(), 7,
                "map", null, 0L, 158, 1, null, null, 0L, Map.of());
    }
}
