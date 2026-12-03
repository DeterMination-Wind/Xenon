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
package determination.xenon.util;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests error summary and log-path formatting for [StartupFailureDialog]
/// without requiring a graphical display.
@NotNullByDefault
public final class StartupFailureDialogTest {

    /// Formats null, single, and nested cause chains concisely.
    @Test
    public void formatsErrorSummaries() {
        assertEquals("Unknown error", StartupFailureDialog.formatErrorSummary(null));

        RuntimeException single = new RuntimeException("Graphics Device initialization failed");
        assertEquals("RuntimeException: Graphics Device initialization failed",
                StartupFailureDialog.formatErrorSummary(single));

        UnsatisfiedLinkError root = new UnsatisfiedLinkError("libprism_es2.so: cannot open shared object");
        RuntimeException wrapped = new RuntimeException("Failed to start JavaFX", root);
        String summary = StartupFailureDialog.formatErrorSummary(wrapped);
        assertTrue(summary.contains("RuntimeException: Failed to start JavaFX"));
        assertTrue(summary.contains("UnsatisfiedLinkError: libprism_es2.so: cannot open shared object"));

        IllegalStateException noMessage = new IllegalStateException();
        assertEquals("IllegalStateException", StartupFailureDialog.formatErrorSummary(noMessage));
    }

    /// Resolves absolute normalized paths for the active log file or fallback logs directory.
    @Test
    public void formatsLogPaths(@TempDir Path tempDir) {
        Path logFile = tempDir.resolve("nested").resolve("..").resolve("logs").resolve("xenon.log");
        String formattedFile = StartupFailureDialog.formatLogPath(logFile, tempDir);
        assertEquals(logFile.toAbsolutePath().normalize().toString(), formattedFile);
        assertTrue(Path.of(formattedFile).isAbsolute());

        Path fallbackDir = tempDir.resolve("logs");
        String formattedDir = StartupFailureDialog.formatLogPath(null, fallbackDir);
        assertEquals(fallbackDir.toAbsolutePath().normalize().toString(), formattedDir);

        assertEquals("(in-memory log)", StartupFailureDialog.formatLogPath(null, null));
    }

    /// Builds a diagnostic message containing error summary, `-Dprism.order=sw`, and absolute log path.
    @Test
    public void buildsFailureMessageWithHintsAndLogPath(@TempDir Path tempDir) {
        Path logFile = tempDir.resolve("logs").resolve("xenon-2026.log");
        RuntimeException ex = new RuntimeException("Prism pipeline failed",
                new UnsatisfiedLinkError("d3d9.dll missing"));

        String message = StartupFailureDialog.buildFailureMessage(ex, logFile, tempDir.resolve("logs"));
        assertTrue(message.contains("Prism pipeline failed"));
        assertTrue(message.contains("d3d9.dll missing"));
        assertTrue(message.contains("-Dprism.order=sw"));
        assertTrue(message.contains(logFile.toAbsolutePath().normalize().toString()));
    }

    /// Headless fallback writes to stderr without attempting to open a GUI dialog.
    @Test
    public void headlessFallbackDoesNotThrow(@TempDir Path tempDir) {
        assertDoesNotThrow(() -> StartupFailureDialog.showInternal(
                new RuntimeException("Headless display unavailable"),
                tempDir.resolve("xenon.log"),
                tempDir,
                true));
    }
}
