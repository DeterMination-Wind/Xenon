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

import determination.xenon.mindustry.trash.MindustryTrashService;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Unit tests for [SaveBackupService#planRestore(Path, Path)] and automatic
/// pre-restore protection snapshots via [MindustryTrashService].
@NotNullByDefault
public final class SaveBackupRestorePlanTest {

    /// Single-file planRestore reports OVERWRITE and exact time delta when target exists.
    @Test
    public void planRestoreReportsOverwriteAndTimeDelta(@TempDir Path tempDir) throws IOException {
        Path saves = Files.createDirectories(tempDir.resolve("saves"));
        Path backups = Files.createDirectories(saves.resolve(SaveBackupService.BACKUPS_SUBDIR));
        Path backup = backups.resolve("campaign-20261201-100000.msav");
        Path target = saves.resolve("campaign.msav");

        Files.writeString(backup, "old-backup-state", StandardCharsets.UTF_8);
        Files.writeString(target, "newer-live-progress", StandardCharsets.UTF_8);

        Instant backupTime = Instant.parse("2026-12-01T10:00:00Z");
        Instant currentTime = Instant.parse("2026-12-01T12:30:00Z");
        Files.setLastModifiedTime(backup, FileTime.from(backupTime));
        Files.setLastModifiedTime(target, FileTime.from(currentTime));

        SaveBackupService service = new SaveBackupService(saves);
        SaveBackupService.RestorePlan plan = service.planRestore(backup, target);

        assertEquals(0, plan.addedCount());
        assertEquals(1, plan.overwrittenCount());
        assertEquals(0, plan.deletedCount());
        assertTrue(plan.hasOverwrites());
        assertEquals(1, plan.entries().size());

        SaveBackupService.RestoreEntry entry = plan.entries().get(0);
        assertEquals("campaign.msav", entry.relativePath());
        assertEquals(SaveBackupService.RestoreAction.OVERWRITE, entry.action());
        assertEquals(backupTime, entry.backupModifiedAt());
        assertEquals(currentTime, entry.currentModifiedAt());
        assertEquals(Duration.ofMinutes(150), entry.modifiedTimeDelta());
    }

    /// Single-file planRestore reports ADD when target does not exist yet.
    @Test
    public void planRestoreReportsAddWhenTargetMissing(@TempDir Path tempDir) throws IOException {
        Path saves = Files.createDirectories(tempDir.resolve("saves"));
        Path backups = Files.createDirectories(saves.resolve(SaveBackupService.BACKUPS_SUBDIR));
        Path backup = backups.resolve("slot-20261201-100000.msav");
        Path target = saves.resolve("slot.msav");

        Files.writeString(backup, "backup-bytes", StandardCharsets.UTF_8);
        Instant backupTime = Instant.parse("2026-12-01T10:00:00Z");
        Files.setLastModifiedTime(backup, FileTime.from(backupTime));

        SaveBackupService service = new SaveBackupService(saves);
        SaveBackupService.RestorePlan plan = service.planRestore(backup, target);

        assertEquals(1, plan.addedCount());
        assertEquals(0, plan.overwrittenCount());
        assertEquals(0, plan.deletedCount());
        assertFalse(plan.hasOverwrites());
        assertTrue(plan.overwrittenEntries().isEmpty());

        SaveBackupService.RestoreEntry entry = plan.entries().get(0);
        assertEquals("slot.msav", entry.relativePath());
        assertEquals(SaveBackupService.RestoreAction.ADD, entry.action());
        assertEquals(backupTime, entry.backupModifiedAt());
        assertNull(entry.currentModifiedAt());
        assertNull(entry.modifiedTimeDelta());
    }

    /// Missing backup throws IOException during planRestore.
    @Test
    public void planRestoreThrowsWhenBackupMissing(@TempDir Path tempDir) {
        SaveBackupService service = new SaveBackupService(tempDir.resolve("saves"));
        assertThrows(IOException.class, () -> service.planRestore(
                tempDir.resolve("missing.msav"),
                tempDir.resolve("saves/slot.msav")));
    }

    /// Directory planRestore classifies ADD, OVERWRITE, and DELETE while ignoring saves/backups/.
    @Test
    public void planRestoreHandlesDirectoryAddOverwriteDelete(@TempDir Path tempDir) throws IOException {
        Path saves = Files.createDirectories(tempDir.resolve("saves"));
        Path backupsSubdir = Files.createDirectories(saves.resolve(SaveBackupService.BACKUPS_SUBDIR));
        Files.writeString(backupsSubdir.resolve("ignored.msav"), "keep-backups", StandardCharsets.UTF_8);

        Path backupDir = Files.createDirectories(tempDir.resolve("backup-tree"));
        Files.writeString(backupDir.resolve("a-added.msav"), "new", StandardCharsets.UTF_8);
        Files.writeString(backupDir.resolve("b-shared.msav"), "old-b", StandardCharsets.UTF_8);

        Files.writeString(saves.resolve("b-shared.msav"), "live-b", StandardCharsets.UTF_8);
        Files.writeString(saves.resolve("c-extra.msav"), "extra", StandardCharsets.UTF_8);

        Instant oldTime = Instant.parse("2026-12-01T08:00:00Z");
        Instant newTime = Instant.parse("2026-12-01T09:00:00Z");
        Files.setLastModifiedTime(backupDir.resolve("b-shared.msav"), FileTime.from(oldTime));
        Files.setLastModifiedTime(saves.resolve("b-shared.msav"), FileTime.from(newTime));

        SaveBackupService service = new SaveBackupService(saves);
        SaveBackupService.RestorePlan plan = service.planRestore(backupDir, saves);

        assertEquals(1, plan.addedCount());
        assertEquals(1, plan.overwrittenCount());
        assertEquals(1, plan.deletedCount());
        assertTrue(plan.hasOverwrites());
        assertEquals(3, plan.entries().size());

        assertEquals(SaveBackupService.RestoreAction.ADD, plan.entries().get(0).action());
        assertEquals("a-added.msav", plan.entries().get(0).relativePath());

        assertEquals(SaveBackupService.RestoreAction.OVERWRITE, plan.entries().get(1).action());
        assertEquals("b-shared.msav", plan.entries().get(1).relativePath());
        assertEquals(Duration.ofHours(1), plan.entries().get(1).modifiedTimeDelta());

        assertEquals(SaveBackupService.RestoreAction.DELETE, plan.entries().get(2).action());
        assertEquals("c-extra.msav", plan.entries().get(2).relativePath());
        assertNull(plan.entries().get(2).backupModifiedAt());
        assertNotNull(plan.entries().get(2).currentModifiedAt());
    }

    /// Restoring over an existing save snapshots the pre-restore file into MindustryTrashService first.
    @Test
    public void restoreCreatesProtectionSnapshotInTrashBeforeOverwrite(@TempDir Path tempDir) throws IOException {
        Path saves = Files.createDirectories(tempDir.resolve("saves"));
        Path backups = Files.createDirectories(saves.resolve(SaveBackupService.BACKUPS_SUBDIR));
        Path backup = backups.resolve("world-20261201-100000.msav");
        Path target = saves.resolve("world.msav");

        Files.writeString(backup, "older-backup-content", StandardCharsets.UTF_8);
        Files.writeString(target, "recent-live-progress", StandardCharsets.UTF_8);

        SaveBackupService service = new SaveBackupService(saves);
        MindustryTrashService trash = new MindustryTrashService(tempDir);

        MindustryTrashService.Entry snapshot = service.restore(backup, target, trash);

        assertNotNull(snapshot);
        assertEquals(SaveBackupService.RESTORE_SNAPSHOT_KIND, snapshot.kind());
        assertEquals("older-backup-content", Files.readString(target, StandardCharsets.UTF_8));

        // The pre-restore progress is safely preserved inside the trash entry.
        Path trashedSave = snapshot.directory().resolve(snapshot.payloadRelativePath()).resolve("world.msav");
        assertTrue(Files.isRegularFile(trashedSave));
        assertEquals("recent-live-progress", Files.readString(trashedSave, StandardCharsets.UTF_8));

        // Trash service lists the snapshot and no staging folder remains in saves/.
        List<MindustryTrashService.Entry> entries = trash.list();
        assertEquals(1, entries.size());
        assertEquals(SaveBackupService.RESTORE_SNAPSHOT_KIND, entries.get(0).kind());
        assertFalse(Files.exists(snapshot.original()));
    }

    /// Restoring when target does not exist does not create an empty trash snapshot.
    @Test
    public void restoreSkipsProtectionSnapshotWhenNoOverwrite(@TempDir Path tempDir) throws IOException {
        Path saves = Files.createDirectories(tempDir.resolve("saves"));
        Path backups = Files.createDirectories(saves.resolve(SaveBackupService.BACKUPS_SUBDIR));
        Path backup = backups.resolve("fresh-20261201-100000.msav");
        Path target = saves.resolve("fresh.msav");

        Files.writeString(backup, "backup-data", StandardCharsets.UTF_8);

        SaveBackupService service = new SaveBackupService(saves);
        MindustryTrashService trash = new MindustryTrashService(tempDir);

        MindustryTrashService.Entry snapshot = service.restore(backup, target, trash);

        assertNull(snapshot);
        assertEquals("backup-data", Files.readString(target, StandardCharsets.UTF_8));
        assertTrue(trash.list().isEmpty());
    }

    /// On a case-insensitive filesystem an uppercase source and lowercase
    /// target refer to one destination. Avoid deleting the freshly restored file.
    @Test
    public void caseOnlyRenameKeepsRestoredSave(@TempDir Path tempDir) throws IOException {
        Path saves = Files.createDirectories(tempDir.resolve("saves"));
        Path backup = Files.createDirectories(tempDir.resolve("copy"));
        Files.writeString(saves.resolve("world.msav"), "live");
        Files.writeString(backup.resolve("World.msav"), "restored");
        SaveBackupService service = new SaveBackupService(saves);
        if (saves.resolve("World.msav").equals(saves.resolve("world.msav"))) {
            assertEquals(1, service.planRestore(backup, saves).overwrittenCount());
        }
        service.restore(backup, saves);
        assertEquals("restored", Files.readString(saves.resolve("World.msav")));
    }

    /// Ignore local history on both sides when restoring the saves directory.
    @Test
    public void protectsMixedCaseHistoryAndRefusesEmptyBackup(@TempDir Path tempDir) throws IOException {
        Path saves = Files.createDirectories(tempDir.resolve("saves"));
        Path backup = Files.createDirectories(tempDir.resolve("copy"));
        Path old = Files.createDirectories(saves.resolve("Backups")).resolve("protected.msav");
        Files.writeString(old, "original");
        Files.writeString(saves.resolve("world.msav"), "live");
        Files.writeString(Files.createDirectories(backup.resolve("Backups")).resolve("protected.msav"), "foreign");
        SaveBackupService service = new SaveBackupService(saves);
        assertThrows(IOException.class, () -> service.restore(backup, saves));
        assertEquals("live", Files.readString(saves.resolve("world.msav")));
        Files.writeString(backup.resolve("world.msav"), "restored");
        service.restore(backup, saves);
        assertEquals("original", Files.readString(old));
        assertEquals("restored", Files.readString(saves.resolve("world.msav")));
    }

    /// A failed copy must not trigger unrelated deletions.
    @Test
    public void defersRemovalUntilRestoreCopiesSucceed(@TempDir Path tempDir) throws IOException {
        Path saves = Files.createDirectories(tempDir.resolve("saves"));
        Path backup = Files.createDirectories(tempDir.resolve("copy"));
        Files.writeString(saves.resolve("a.msav"), "live");
        Files.writeString(saves.resolve("z"), "file blocks creation of the restored directory");
        Files.writeString(Files.createDirectories(backup.resolve("z")).resolve("file.msav"), "restored");
        SaveBackupService service = new SaveBackupService(saves);
        assertThrows(IOException.class, () -> service.restore(backup, saves));
        assertEquals("live", Files.readString(saves.resolve("a.msav")));
    }

    /// Directory restore snapshots overwritten and deleted files before replacing target tree.
    @Test
    public void directoryRestoreSnapshotsOverwrittenAndDeletedFiles(@TempDir Path tempDir) throws IOException {
        Path saves = Files.createDirectories(tempDir.resolve("saves"));
        Path backupDir = Files.createDirectories(tempDir.resolve("backup-tree"));
        Files.writeString(backupDir.resolve("added.msav"), "from-backup-added", StandardCharsets.UTF_8);
        Files.writeString(backupDir.resolve("shared.msav"), "from-backup-shared", StandardCharsets.UTF_8);

        Files.writeString(saves.resolve("shared.msav"), "live-shared", StandardCharsets.UTF_8);
        Files.writeString(saves.resolve("removed.msav"), "live-removed", StandardCharsets.UTF_8);

        SaveBackupService service = new SaveBackupService(saves);
        MindustryTrashService trash = new MindustryTrashService(tempDir);

        MindustryTrashService.Entry snapshot = service.restore(backupDir, saves, trash);

        assertNotNull(snapshot);
        assertEquals("from-backup-added", Files.readString(saves.resolve("added.msav"), StandardCharsets.UTF_8));
        assertEquals("from-backup-shared", Files.readString(saves.resolve("shared.msav"), StandardCharsets.UTF_8));
        assertFalse(Files.exists(saves.resolve("removed.msav")));

        assertEquals("live-shared", Files.readString(snapshot.directory().resolve(snapshot.payloadRelativePath()).resolve("shared.msav"), StandardCharsets.UTF_8));
        assertEquals("live-removed", Files.readString(snapshot.directory().resolve(snapshot.payloadRelativePath()).resolve("removed.msav"), StandardCharsets.UTF_8));
        assertFalse(Files.exists(snapshot.directory().resolve(snapshot.payloadRelativePath()).resolve("added.msav")));
    }
}
