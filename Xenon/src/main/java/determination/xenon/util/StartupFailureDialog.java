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

import determination.xenon.EntryPoint;
import determination.xenon.Metadata;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.awt.GraphicsEnvironment;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static determination.xenon.util.i18n.I18n.i18n;
import static determination.xenon.util.logging.Logger.LOG;

/// Native/AWT-Swing fallback dialog shown when JavaFX fails to start or its
/// graphics pipeline crashes before the primary stage is displayed.
///
/// Prevents silent crashes on desktop environments when GPU drivers, Prism,
/// or Glass initialization fail. In headless environments it safely degrades
/// to printing the formatted diagnostic to `System.err`.
@NotNullByDefault
public final class StartupFailureDialog {

    private static final int MAX_SUMMARY_LENGTH = 320;
    private static final int MAX_CAUSE_DEPTH = 16;

    /// Ensures the startup failure dialog is shown at most once per process.
    private static final AtomicBoolean SHOWN = new AtomicBoolean(false);

    private StartupFailureDialog() {
    }

    /// Formats a concise, single-line error summary from `throwable`, including
    /// the deepest root cause when it differs from the outer exception.
    ///
    /// @param throwable startup exception, possibly `null`
    /// @return human-readable error summary
    public static String formatErrorSummary(@Nullable Throwable throwable) {
        if (throwable == null) {
            return "Unknown error";
        }
        String top = formatSingleThrowable(throwable);
        Throwable root = findRootCause(throwable);
        if (root == throwable) {
            return truncate(top);
        }
        String rootText = formatSingleThrowable(root);
        if (rootText.equals(top)) {
            return truncate(top);
        }
        return truncate(top + " (caused by " + rootText + ")");
    }

    /// Formats the absolute, normalized path to the active log file (or log
    /// directory when the file handle is not yet created).
    ///
    /// @param logFile         active log file path from the logger, possibly `null`
    /// @param fallbackLogsDir default logs directory, possibly `null`
    /// @return absolute normalized path string, or a fallback label
    public static String formatLogPath(@Nullable Path logFile, @Nullable Path fallbackLogsDir) {
        if (logFile != null) {
            return logFile.toAbsolutePath().normalize().toString();
        }
        if (fallbackLogsDir != null) {
            return fallbackLogsDir.toAbsolutePath().normalize().toString();
        }
        return "(in-memory log)";
    }

    /// Builds the full user-facing diagnostic message containing the error
    /// summary, graphics/software-rendering troubleshooting tips (`-Dprism.order=sw`),
    /// and the absolute log path.
    ///
    /// @param throwable       startup exception, possibly `null`
    /// @param logFile         active log file path, possibly `null`
    /// @param fallbackLogsDir default logs directory, possibly `null`
    /// @return formatted multi-line message ready for display or stderr
    public static String buildFailureMessage(@Nullable Throwable throwable,
                                             @Nullable Path logFile,
                                             @Nullable Path fallbackLogsDir) {
        String summary = formatErrorSummary(throwable);
        String logPath = formatLogPath(logFile, fallbackLogsDir);
        try {
            return i18n("fatal.javafx.startup_failed", summary, logPath);
        } catch (Throwable ignored) {
            return "Xenon Launcher failed to initialize the JavaFX graphical interface.\n\n"
                    + "Error: " + summary + "\n\n"
                    + "Troubleshooting:\n"
                    + "- Update or reinstall your graphics driver.\n"
                    + "- Try forcing software rendering with: -Dprism.order=sw\n"
                    + "- Verify your Java 17+ runtime includes OpenJFX.\n\n"
                    + "Log file: " + logPath;
        }
    }

    /// Resolves the localized dialog title with a safe English fallback.
    ///
    /// @return dialog title
    public static String dialogTitle() {
        try {
            return i18n("fatal.javafx.startup_failed.title");
        } catch (Throwable ignored) {
            return "Xenon Launcher - Startup Failed";
        }
    }

    /// Logs the startup failure, shows the native/Swing fallback dialog (or
    /// prints to `System.err` in headless mode), and exits with code 1.
    ///
    /// @param throwable startup failure cause, possibly `null`
    public static void showAndExit(@Nullable Throwable throwable) {
        @Nullable Path logFile = null;
        try {
            logFile = LOG.getLogFile();
        } catch (Throwable ignored) {
        }
        @Nullable Path fallbackLogsDir = null;
        try {
            fallbackLogsDir = Metadata.XENON_CURRENT_DIRECTORY.resolve("logs");
        } catch (Throwable ignored) {
        }
        if (show(throwable, logFile, fallbackLogsDir)) {
            EntryPoint.exit(1);
        }
    }

    /// Displays the startup failure diagnostic once per process.
    ///
    /// @param throwable       startup failure cause, possibly `null`
    /// @param logFile         active log file, possibly `null`
    /// @param fallbackLogsDir fallback logs directory, possibly `null`
    /// @return `true` if this invocation claimed display ownership and finished
    ///     showing the diagnostic, or `false` if another thread already claimed it
    public static boolean show(@Nullable Throwable throwable,
                               @Nullable Path logFile,
                               @Nullable Path fallbackLogsDir) {
        if (!SHOWN.compareAndSet(false, true)) {
            if (throwable != null) {
                try {
                    LOG.error("Secondary JavaFX startup failure suppressed while dialog is active", throwable);
                } catch (Throwable ignored) {
                }
            }
            return false;
        }
        showInternal(throwable, logFile, fallbackLogsDir, GraphicsEnvironment.isHeadless());
        return true;
    }

    /// Package-private entry point for unit testing without touching GUI windows.
    static void showInternal(@Nullable Throwable throwable,
                             @Nullable Path logFile,
                             @Nullable Path fallbackLogsDir,
                             boolean headless) {
        String title = dialogTitle();
        String message = buildFailureMessage(throwable, logFile, fallbackLogsDir);

        try {
            if (throwable != null) {
                LOG.error("JavaFX startup failed", throwable);
            } else {
                LOG.error("JavaFX startup failed: " + message);
            }
        } catch (Throwable ignored) {
        }

        System.err.println(title);
        System.err.println(message);
        if (throwable != null) {
            throwable.printStackTrace(System.err);
        }

        if (headless) {
            return;
        }
        try {
            SwingUtils.initLookAndFeel();
            SwingUtils.showErrorDialog(message, title);
        } catch (Throwable dialogError) {
            System.err.println("Failed to display fallback startup dialog: " + dialogError);
        }
    }

    private static Throwable findRootCause(Throwable throwable) {
        Map<Throwable, Boolean> visited = new IdentityHashMap<>();
        Throwable current = throwable;
        int depth = 0;
        while (current.getCause() != null
                && current.getCause() != current
                && !visited.containsKey(current.getCause())
                && depth < MAX_CAUSE_DEPTH) {
            visited.put(current, Boolean.TRUE);
            current = current.getCause();
            depth++;
        }
        return current;
    }

    private static String formatSingleThrowable(Throwable throwable) {
        String name = throwable.getClass().getSimpleName();
        if (name.isEmpty()) {
            name = throwable.getClass().getName();
        }
        @Nullable String msg = throwable.getMessage();
        if (msg == null || msg.isBlank()) {
            return name;
        }
        String collapsed = msg.replaceAll("\\s+", " ").trim();
        return name + ": " + collapsed;
    }

    private static String truncate(String text) {
        if (text.length() <= MAX_SUMMARY_LENGTH) {
            return text;
        }
        return text.substring(0, MAX_SUMMARY_LENGTH - 3) + "...";
    }
}
