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
package determination.xenon.mindustry.migrate;

import determination.xenon.mindustry.DataLease;
import determination.xenon.mindustry.trash.MindustryTrashService;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests [CrossInstanceResourceCopyService] across Fill, Update, and Overwrite modes.
@NotNullByDefault
public final class CrossInstanceResourceCopyServiceTest {

    /// FILL mode copies missing items and skips collisions without trashing anything.
    @Test
    public void fillModeSkipsCollisions(@TempDir Path dir) throws Exception {
        Path src = Files.createDirectories(dir.resolve("src/mods"));
        Path dst = Files.createDirectories(dir.resolve("dst/mods"));
        Path trashRoot = dir.resolve("dst-root");

        Path a = Files.writeString(src.resolve("a.jar"), "src-a");
        Path b = Files.writeString(src.resolve("b.jar"), "src-b");
        Files.writeString(dst.resolve("a.jar"), "dst-a-keep");

        var plan = CrossInstanceResourceCopyService.plan(
                src, dst, CrossInstanceResourceCopyService.ResourceKind.MODS,
                List.of(a, b), CrossInstanceResourceCopyService.CopyMode.FILL);
        assertEquals(1, plan.toCopy().size());
        assertEquals(1, plan.toSkip().size());
        assertEquals(0, plan.toReplace().size());
        assertEquals(0, plan.toEvict().size());

        var result = CrossInstanceResourceCopyService.execute(plan, trashRoot);
        assertTrue(result.isSuccess());
        assertEquals(1, result.copiedCount());
        assertEquals(1, result.skippedCount());
        assertEquals(0, result.trashedEntries().size());
        assertEquals("dst-a-keep", Files.readString(dst.resolve("a.jar")));
        assertEquals("src-b", Files.readString(dst.resolve("b.jar")));
    }

    /// UPDATE mode moves colliding target files into recycle bin before atomic replacement.
    @Test
    public void updateModeTrashesReplacedFiles(@TempDir Path dir) throws Exception {
        Path src = Files.createDirectories(dir.resolve("src/maps"));
        Path dst = Files.createDirectories(dir.resolve("dst/maps"));
        Path trashRoot = dir.resolve("dst-root");

        Path m1 = Files.writeString(src.resolve("arena.msav"), "arena-v2");
        Path m2 = Files.writeString(src.resolve("island.msav"), "island-v1");
        Files.writeString(dst.resolve("arena.msav"), "arena-v1");
        Files.writeString(dst.resolve("untouched.msav"), "stay");

        var plan = CrossInstanceResourceCopyService.plan(
                src, dst, CrossInstanceResourceCopyService.ResourceKind.MAPS,
                List.of(m1, m2), CrossInstanceResourceCopyService.CopyMode.UPDATE);
        assertEquals(1, plan.toCopy().size());
        assertEquals(1, plan.toReplace().size());

        var result = CrossInstanceResourceCopyService.execute(plan, trashRoot);
        assertTrue(result.isSuccess());
        assertEquals(1, result.copiedCount());
        assertEquals(1, result.replacedCount());
        assertEquals(1, result.trashedEntries().size());
        assertEquals("arena-v2", Files.readString(dst.resolve("arena.msav")));
        assertEquals("island-v1", Files.readString(dst.resolve("island.msav")));
        assertEquals("stay", Files.readString(dst.resolve("untouched.msav")));

        MindustryTrashService trash = new MindustryTrashService(trashRoot);
        List<MindustryTrashService.Entry> trashed = trash.list();
        assertEquals(1, trashed.size());
        assertEquals("map", trashed.get(0).kind());
        trash.restore(trashed.get(0), MindustryTrashService.RestoreConflictPolicy.OVERWRITE);
        assertEquals("arena-v1", Files.readString(dst.resolve("arena.msav")));
    }

    /// OVERWRITE mode evicts all existing target resources of the same kind into trash first.
    @Test
    public void overwriteModeEvictsAllSameKindToTrash(@TempDir Path dir) throws Exception {
        Path src = Files.createDirectories(dir.resolve("src/schematics"));
        Path dst = Files.createDirectories(dir.resolve("dst/schematics"));
        Path trashRoot = dir.resolve("dst-root");

        Path s1 = Files.writeString(src.resolve("core.msch"), "core-new");
        Files.writeString(dst.resolve("old1.msch"), "old-1");
        Files.writeString(dst.resolve("old2.msch"), "old-2");
        Files.writeString(dst.resolve("readme.txt"), "keep-me");

        var plan = CrossInstanceResourceCopyService.plan(
                src, dst, CrossInstanceResourceCopyService.ResourceKind.SCHEMATICS,
                List.of(s1), CrossInstanceResourceCopyService.CopyMode.OVERWRITE);
        assertEquals(1, plan.toCopy().size());
        assertEquals(2, plan.toEvict().size());

        var result = CrossInstanceResourceCopyService.execute(plan, trashRoot);
        assertTrue(result.isSuccess());
        assertEquals(1, result.copiedCount());
        assertEquals(2, result.evictedCount());
        assertEquals(2, result.trashedEntries().size());
        assertEquals("core-new", Files.readString(dst.resolve("core.msch")));
        assertFalse(Files.exists(dst.resolve("old1.msch")));
        assertFalse(Files.exists(dst.resolve("old2.msch")));
        assertTrue(Files.exists(dst.resolve("readme.txt")));

        try (var stream = Files.list(dst)) {
            assertTrue(stream.noneMatch(p -> p.getFileName().toString().endsWith(".part")));
        }
    }

    /// Rejects copying to the same directory or selecting files outside sourceDir.
    @Test
    public void rejectsSelfCopyAndPathEscape(@TempDir Path dir) throws Exception {
        Path src = Files.createDirectories(dir.resolve("src/mods"));
        Path other = Files.createDirectories(dir.resolve("other/mods"));
        Path mod = Files.writeString(src.resolve("a.jar"), "a");
        Path outside = Files.writeString(other.resolve("evil.jar"), "evil");

        assertThrows(IllegalArgumentException.class, () ->
                CrossInstanceResourceCopyService.plan(src, src,
                        CrossInstanceResourceCopyService.ResourceKind.MODS,
                        List.of(mod), CrossInstanceResourceCopyService.CopyMode.FILL));

        assertThrows(IllegalArgumentException.class, () ->
                CrossInstanceResourceCopyService.plan(src, other,
                        CrossInstanceResourceCopyService.ResourceKind.MODS,
                        List.of(outside), CrossInstanceResourceCopyService.CopyMode.FILL));
    }

    /// Rejects symlinked self-copy and ignores symlinks inside sourceDir.
    @Test
    public void rejectsSymlinkSelfCopyAndIgnoresSourceSymlink(@TempDir Path dir) throws Exception {
        Path src = Files.createDirectories(dir.resolve("src/mods"));
        Path dst = Files.createDirectories(dir.resolve("dst/mods"));
        Path outside = Files.writeString(dir.resolve("secret.jar"), "secret");
        Path mod = Files.writeString(src.resolve("real.jar"), "real");
        Path sym = Files.createSymbolicLink(src.resolve("link.jar"), outside);
        Path aliasDst = Files.createSymbolicLink(dir.resolve("alias-mods"), src);

        assertThrows(IllegalArgumentException.class, () ->
                CrossInstanceResourceCopyService.plan(src, aliasDst,
                        CrossInstanceResourceCopyService.ResourceKind.MODS,
                        List.of(mod), CrossInstanceResourceCopyService.CopyMode.FILL));

        var plan = CrossInstanceResourceCopyService.plan(src, dst,
                CrossInstanceResourceCopyService.ResourceKind.MODS,
                List.of(mod, sym), CrossInstanceResourceCopyService.CopyMode.FILL);
        assertEquals(1, plan.toCopy().size());
        assertEquals(mod.toAbsolutePath().normalize(), plan.toCopy().get(0));
    }

    /// FILL mode never overwrites a file created concurrently between plan() and execute().
    @Test
    public void fillModeNeverOverwritesRacedTargetFile(@TempDir Path dir) throws Exception {
        Path src = Files.createDirectories(dir.resolve("src/mods"));
        Path dst = Files.createDirectories(dir.resolve("dst/mods"));
        Path trashRoot = dir.resolve("dst-root");

        Path mod = Files.writeString(src.resolve("raced.jar"), "from-src");
        var plan = CrossInstanceResourceCopyService.plan(
                src, dst, CrossInstanceResourceCopyService.ResourceKind.MODS,
                List.of(mod), CrossInstanceResourceCopyService.CopyMode.FILL);
        assertEquals(1, plan.toCopy().size());

        Files.writeString(dst.resolve("raced.jar"), "created-concurrently");

        var result = CrossInstanceResourceCopyService.execute(plan, trashRoot);
        assertTrue(result.isSuccess());
        assertEquals(0, result.copiedCount());
        assertEquals(1, result.skippedCount());
        assertEquals("created-concurrently", Files.readString(dst.resolve("raced.jar")));
    }

    /// OVERWRITE mode rolls back published files and restores evicted files if staging fails.
    @Test
    public void overwriteModeRollsBackWhenPublishFails(@TempDir Path dir) throws Exception {
        Path src = Files.createDirectories(dir.resolve("src/maps"));
        Path dst = Files.createDirectories(dir.resolve("dst/maps"));
        Path trashRoot = dir.resolve("dst-root");

        Path a = Files.writeString(src.resolve("a.msav"), "new-a");
        Path b = Files.writeString(src.resolve("b.msav"), "new-b");
        Files.writeString(dst.resolve("old.msav"), "keep-old");

        var plan = CrossInstanceResourceCopyService.plan(
                src, dst, CrossInstanceResourceCopyService.ResourceKind.MAPS,
                List.of(a, b), CrossInstanceResourceCopyService.CopyMode.OVERWRITE);
        assertEquals(2, plan.toCopy().size());
        assertEquals(1, plan.toEvict().size());

        Files.delete(b);

        var result = CrossInstanceResourceCopyService.execute(plan, trashRoot);
        assertFalse(result.isSuccess());
        assertEquals("keep-old", Files.readString(dst.resolve("old.msav")));
        assertFalse(Files.exists(dst.resolve("a.msav")));
        assertEquals(0, new MindustryTrashService(trashRoot).list().size());
    }

    /// A live source can write a save while the target can still be empty.
    @Test
    public void resourceCopyNeedsBothDataLeases(@TempDir Path root) throws IOException {
        Path source = Files.createDirectories(root.resolve("source/saves"));
        Path target = root.resolve("target/saves");
        Path save = Files.writeString(source.resolve("0.msav"), "campaign");
        var plan = CrossInstanceResourceCopyService.plan(source, target,
                CrossInstanceResourceCopyService.ResourceKind.SAVES, List.of(save),
                CrossInstanceResourceCopyService.CopyMode.FILL);
        for (Path busy : List.of(source.getParent(), target.getParent())) {
            try (var lease = DataLease.acquire(busy)) {
                assertThrows(IOException.class, () -> CrossInstanceResourceCopyService.execute(plan, root));
            }
        }
        assertFalse(Files.exists(target));
    }

    /// A file missing from the confirmed preview cannot become a replacement or eviction.
    @Test
    public void replacementAndOverwriteRejectLateFiles(@TempDir Path root) throws IOException {
        Path source = Files.createDirectories(root.resolve("source/saves"));
        Path target = Files.createDirectories(root.resolve("target/saves"));
        Path save = Files.writeString(source.resolve("0.msav"), "source");
        for (var mode : List.of(CrossInstanceResourceCopyService.CopyMode.OVERWRITE,
                CrossInstanceResourceCopyService.CopyMode.UPDATE)) {
            var plan = CrossInstanceResourceCopyService.plan(source, target,
                    CrossInstanceResourceCopyService.ResourceKind.SAVES, List.of(save), mode);
            Path concurrent = Files.writeString(target.resolve("0.msav"), "other");
            assertFalse(CrossInstanceResourceCopyService.execute(plan, root).isSuccess());
            assertEquals("other", Files.readString(concurrent));
            Files.delete(concurrent);
        }
    }

    @Test
    public void emptySelectionCannotEvictAllSaves(@TempDir Path root) throws IOException {
        Path source = Files.createDirectories(root.resolve("source/saves"));
        Path target = Files.createDirectories(root.resolve("target/saves"));
        Path save = Files.writeString(target.resolve("0.msav"), "destination");
        var plan = CrossInstanceResourceCopyService.plan(source, target,
                CrossInstanceResourceCopyService.ResourceKind.SAVES, List.of(source.resolve("gone.msav")),
                CrossInstanceResourceCopyService.CopyMode.OVERWRITE);
        assertThrows(IOException.class, () -> CrossInstanceResourceCopyService.execute(plan, root));
        assertEquals("destination", Files.readString(save));
    }
}
