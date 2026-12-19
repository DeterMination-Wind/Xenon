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
package determination.xenon.mindustry.trash;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests the local recycle bin.
@NotNullByDefault
public final class MindustryTrashServiceTest {

    /// A deleted instance moves to the trash and restores in place.
    @Test
    public void trashesAndRestores(@TempDir Path dir) throws Exception {
        Path instance = Files.createDirectories(dir.resolve("versions/inst"));
        Files.writeString(instance.resolve("version.json"), "{}");
        Files.writeString(instance.resolve(MindustryTrashService.MANIFEST), "own");
        MindustryTrashService trash = new MindustryTrashService(dir);

        var entry = trash.trash(instance, "instance");
        assertFalse(Files.exists(instance));
        assertTrue(Files.isRegularFile(entry.directory().resolve(entry.payloadRelativePath()).resolve("version.json")));
        assertTrue(trash.canRestore(entry));
        assertEquals(1, trash.list().size());

        trash.restore(entry);
        assertTrue(Files.isRegularFile(instance.resolve("version.json")));
        assertEquals("own", Files.readString(instance.resolve(MindustryTrashService.MANIFEST)));
        assertEquals(0, trash.list().size());
    }

    /// Single files (mods, maps, schematics, saves) trash and restore cleanly.
    @Test
    public void trashesAndRestoresSingleFile(@TempDir Path dir) throws Exception {
        Path modsDir = Files.createDirectories(dir.resolve("mods"));
        Path mod = modsDir.resolve("neon.jar");
        Files.writeString(mod, "mod-bytes-v1");
        MindustryTrashService trash = new MindustryTrashService(dir);

        var entry = trash.trash(mod, "mod");
        assertFalse(Files.exists(mod));
        assertTrue(trash.canRestore(entry));
        assertEquals("mod", entry.kind());

        trash.restore(entry);
        assertTrue(Files.isRegularFile(mod));
        assertEquals("mod-bytes-v1", Files.readString(mod));
        assertEquals(0, trash.list().size());
    }

    /// Externally deleting the payload marks the entry as missing and disables restore.
    @Test
    public void detectsMissingPayload(@TempDir Path dir) throws Exception {
        Path mod = Files.writeString(dir.resolve("sample.jar"), "payload");
        MindustryTrashService trash = new MindustryTrashService(dir);
        var entry = trash.trash(mod, "mod");
        assertTrue(trash.canRestore(entry));

        Files.delete(entry.directory().resolve(entry.payloadRelativePath()));
        assertFalse(trash.canRestore(entry));
        assertThrows(IOException.class, () -> trash.restore(entry));

        var batch = trash.batchRestore(List.of(entry), MindustryTrashService.RestoreConflictPolicy.SKIP);
        assertEquals(0, batch.restored());
        assertEquals(1, batch.missingPayload());
    }

    /// Batch restore supports unified SKIP and OVERWRITE conflict policies.
    @Test
    public void batchRestoreHandlesConflicts(@TempDir Path dir) throws Exception {
        Path a = Files.writeString(dir.resolve("a.msch"), "old-a");
        Path b = Files.writeString(dir.resolve("b.msch"), "old-b");
        MindustryTrashService trash = new MindustryTrashService(dir);
        var entryA = trash.trash(a, "schematic");
        var entryB = trash.trash(b, "schematic");

        Files.writeString(a, "new-a");
        assertEquals(1, trash.findRestoreConflicts(List.of(entryA, entryB)).size());

        var skipped = trash.batchRestore(List.of(entryA, entryB),
                MindustryTrashService.RestoreConflictPolicy.SKIP);
        assertEquals(1, skipped.restored());
        assertEquals(1, skipped.skippedConflict());
        assertEquals("new-a", Files.readString(a));
        assertEquals("old-b", Files.readString(b));

        var overwritten = trash.batchRestore(List.of(entryA),
                MindustryTrashService.RestoreConflictPolicy.OVERWRITE);
        assertEquals(1, overwritten.restored());
        assertEquals("old-a", Files.readString(a));
        assertEquals(0, trash.list().size());
    }

    /// Batch permanent delete and multi-kind filtering + sorting work deterministically.
    @Test
    public void batchDeleteAndFilterSort(@TempDir Path dir) throws Exception {
        Path mod = Files.writeString(dir.resolve("z-mod.jar"), "1");
        Path map = Files.writeString(dir.resolve("a-map.msav"), "2");
        Path schem = Files.writeString(dir.resolve("m-schem.msch"), "3");
        MindustryTrashService trash = new MindustryTrashService(dir);
        var e1 = trash.trash(mod, "mod");
        var e2 = trash.trash(map, "map");
        var e3 = trash.trash(schem, "schematic");

        List<MindustryTrashService.Entry> listed = trash.list();
        List<MindustryTrashService.Entry> filtered = trash.filterAndSort(
                listed, Set.of("mod", "map"), MindustryTrashService.SortOrder.NAME_ASC);
        assertEquals(2, filtered.size());
        assertEquals("a-map.msav", filtered.get(0).displayName());
        assertEquals("z-mod.jar", filtered.get(1).displayName());

        var del = trash.batchDeletePermanently(List.of(e1, e3));
        assertEquals(2, del.deleted());
        assertTrue(del.errors().isEmpty());
        assertEquals(1, trash.list().size());
        assertEquals(e2.directory(), trash.list().get(0).directory());
    }

    /// Restoring over an existing path is refused.
    @Test
    public void refusesRestoreConflict(@TempDir Path dir) throws Exception {
        Path instance = Files.createDirectories(dir.resolve("versions/inst"));
        Files.writeString(instance.resolve("version.json"), "{}");
        Files.writeString(instance.resolve(MindustryTrashService.MANIFEST), "own");
        MindustryTrashService trash = new MindustryTrashService(dir);
        var entry = trash.trash(instance, "instance");
        Files.createDirectories(instance);
        assertThrows(IOException.class, () -> trash.restore(entry));
    }

    /// Permanent deletion removes the entry directory.
    @Test
    public void permanentlyDeletes(@TempDir Path dir) throws Exception {
        Path instance = Files.createDirectories(dir.resolve("versions/inst"));
        MindustryTrashService trash = new MindustryTrashService(dir);
        var entry = trash.trash(instance, "instance");
        trash.deletePermanently(entry);
        assertFalse(Files.exists(entry.directory()));
    }

    /// Path-traversal `kind` values are sanitized so trash directories stay inside `.trash/`.
    @Test
    public void sanitizesTraversalKindAndKeepsEntryInsideTrashRoot(@TempDir Path dir) throws Exception {
        Path mod = Files.writeString(dir.resolve("safe.jar"), "payload");
        MindustryTrashService trash = new MindustryTrashService(dir);

        var entry = trash.trash(mod, "../../escape");
        Path trashRoot = trash.getTrashRoot().toAbsolutePath().normalize();
        assertTrue(entry.directory().toAbsolutePath().normalize().startsWith(trashRoot));
        assertFalse(entry.kind().contains(".."));
        assertFalse(entry.kind().contains("/"));
        assertFalse(entry.kind().contains("\\"));
        assertTrue(trash.canRestore(entry));
    }

    /// Rejects tampered manifests whose payload points to `manifest.json` or escapes via symlink.
    @Test
    public void rejectsManifestPayloadAndSymlinkEscape(@TempDir Path dir) throws Exception {
        Path outside = Files.writeString(dir.resolve("secret.txt"), "do-not-touch");
        Path mod = Files.writeString(dir.resolve("legit.jar"), "ok");
        MindustryTrashService trash = new MindustryTrashService(dir);
        var entry = trash.trash(mod, "mod");

        Path outsideDir = Files.createDirectories(dir.resolve("outside-dir"));
        Files.writeString(outsideDir.resolve("legit.jar"), "escaped");
        Path payloadPath = entry.directory().resolve(entry.payloadRelativePath());
        Path payloadDir = payloadPath.getParent();
        Files.delete(payloadPath);
        Files.delete(payloadDir);
        Files.createSymbolicLink(payloadDir, outsideDir);
        assertFalse(trash.canRestore(entry));
        assertThrows(IOException.class, () -> trash.restore(entry));
        assertTrue(Files.exists(outside));
        assertTrue(Files.exists(outsideDir.resolve("legit.jar")));

        var tampered = new MindustryTrashService.Entry(
                entry.directory(), entry.original(), entry.deletedAt(),
                entry.kind(), MindustryTrashService.MANIFEST, false);
        assertFalse(trash.canRestore(tampered));
        assertThrows(IOException.class, () -> trash.restore(tampered));
    }

    /// Detects intra-batch duplicate original paths even when the target path does not yet exist on disk.
    @Test
    public void findRestoreConflictsDetectsIntraBatchDuplicates(@TempDir Path dir) throws Exception {
        Path mod = dir.resolve("dup.jar");
        MindustryTrashService trash = new MindustryTrashService(dir);

        Files.writeString(mod, "v1");
        var e1 = trash.trash(mod, "mod");
        Files.writeString(mod, "v2");
        var e2 = trash.trash(mod, "mod");
        assertFalse(Files.exists(mod));

        List<MindustryTrashService.Entry> conflicts = trash.findRestoreConflicts(List.of(e1, e2));
        assertEquals(1, conflicts.size());
        assertEquals(e2.directory(), conflicts.get(0).directory());
    }
}
