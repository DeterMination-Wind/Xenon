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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests reclaiming download leftovers left by a killed launcher.
public final class DownloadScratchCleanerTest {

    /// A staging folder left by a crash is reclaimed; resumable sidecars are kept.
    @Test
    public void removesStaleStagingButKeepsResumablePart(@TempDir Path tempDir) throws IOException {
        Path instance = slot(tempDir, "instance");
        Path part = write(instance.resolve("client.jar.part"), 16, Duration.ofHours(3));
        Path meta = write(instance.resolve("client.jar.part.meta"), 8, Duration.ofHours(3));
        Path staging = slot(tempDir, "other");
        Path archive = write(staging.resolve("bundle.zip"), 32, Duration.ofHours(3));

        DownloadScratchCleaner.Report report = DownloadScratchCleaner.clean(tempDir);

        assertTrue(Files.exists(part), "a resumable payload survives the age gate");
        assertTrue(Files.exists(meta));
        assertFalse(Files.exists(archive));
        assertFalse(Files.exists(staging), "empty staging folder should be removed");
        assertEquals(1, report.deletedFiles());
        assertEquals(1, report.removedDirs());
        assertEquals(32L, report.freedBytes());
    }

    /// Sidecars past the hard TTL are removed with their stale directory.
    @Test
    public void removesSidecarsPastHardTtl(@TempDir Path tempDir) throws IOException {
        Path part = write(slot(tempDir, "a").resolve("client.jar.part"), 16, Duration.ofDays(9));
        Path meta = write(slot(tempDir, "a").resolve("client.jar.part.meta"), 8, Duration.ofDays(9));

        DownloadScratchCleaner.Report report = DownloadScratchCleaner.clean(tempDir);

        assertFalse(Files.exists(part));
        assertFalse(Files.exists(meta));
        assertEquals(2, report.deletedFiles());
        assertEquals(24L, report.freedBytes());
    }

    /// A transfer that is still writing its part file is left alone.
    @Test
    public void keepsRecentScratch(@TempDir Path tempDir) throws IOException {
        Path part = write(slot(tempDir, "a").resolve("client.jar.part"), 16, Duration.ofMinutes(1));

        DownloadScratchCleaner.Report report = DownloadScratchCleaner.clean(tempDir);

        assertTrue(Files.exists(part));
        assertEquals(0, report.deletedFiles());
        assertFalse(report.changed());
    }

    /// The size budget removes the oldest eligible file first.
    @Test
    public void sizeBudgetDropsOldestFirst(@TempDir Path tempDir) throws IOException {
        Path oldest = write(slot(tempDir, "a").resolve("client.jar.part"), 1024, Duration.ofHours(5));
        Path newer = write(slot(tempDir, "b").resolve("client.jar.part"), 1024, Duration.ofHours(4));
        Path newest = write(slot(tempDir, "c").resolve("client.jar.part"), 1024, Duration.ofHours(2));

        DownloadScratchCleaner.Report report = DownloadScratchCleaner.clean(
                tempDir, Duration.ofHours(1), Duration.ofDays(7), 2048);

        assertFalse(Files.exists(oldest));
        assertTrue(Files.exists(newer));
        assertTrue(Files.exists(newest));
        assertEquals(1, report.deletedFiles());
    }

    /// Anything past the hard TTL is removed even when the budget allows it.
    @Test
    public void hardTtlRemovesRegardlessOfBudget(@TempDir Path tempDir) throws IOException {
        Path ancient = write(slot(tempDir, "a").resolve("client.jar.part"), 8, Duration.ofDays(9));

        DownloadScratchCleaner.Report report = DownloadScratchCleaner.clean(
                tempDir, Duration.ofHours(1), Duration.ofDays(7), Long.MAX_VALUE);

        assertFalse(Files.exists(ancient));
        assertEquals(1, report.deletedFiles());
    }

    /// Files that are not download scratch are never touched.
    @Test
    public void ignoresOrdinaryFiles(@TempDir Path tempDir) throws IOException {
        Path jar = write(tempDir.resolve("Mindustry.jar"), 64, Duration.ofDays(30));
        Path save = write(tempDir.resolve("world.msav"), 32, Duration.ofDays(30));

        DownloadScratchCleaner.clean(tempDir);

        assertTrue(Files.exists(jar));
        assertTrue(Files.exists(save));
    }

    /// Creates a file of {@code size} bytes with an age of {@code age}.
    @Test
    void neverTouchesPlayerFilesOrActiveSlots(@TempDir Path root) throws Exception {
        Path collision = Files.createDirectories(root.resolve(MindustryDownloadPolicy.STAGING_DIR_NAME));
        Path save = write(collision.resolve("world.msav"), 12, Duration.ofDays(30));
        Path mod = write(root.resolve("mod.part"), 16, Duration.ofDays(30));
        Path busy = slot(root, "busy");
        Path part = write(busy.resolve("client.jar.part"), 16, Duration.ofDays(30));
        try (var lease = determination.xenon.mindustry.DataLease.acquire(busy)) {
            assertFalse(DownloadScratchCleaner.clean(root).changed());
        }
        assertTrue(Files.exists(save));
        assertTrue(Files.exists(mod));
        assertTrue(Files.exists(part));
    }

    private static Path slot(Path root, String id) throws IOException {
        Path slot = DownloadScratchCleaner.workspace(root, root.resolve(id), "url");
        DownloadScratchCleaner.prepare(slot);
        return slot;
    }

    private static Path write(Path file, long size, Duration age) throws IOException {
        Files.write(file, new byte[(int) size]);
        FileTime stamp = FileTime.from(Instant.now().minus(age));
        Files.setLastModifiedTime(file, stamp);
        return file;
    }
}
