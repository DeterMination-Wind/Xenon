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
package determination.xenon.util.io;

import org.jetbrains.annotations.NotNullByDefault;

import java.util.Locale;

/// Unified formatter for download/import transfer progress, speed, and ETA.
@NotNullByDefault
public final class TransferProgressFormatter {

    private static final double KIB = 1024.0;
    private static final double MIB = KIB * 1024.0;
    private static final double GIB = MIB * 1024.0;

    private TransferProgressFormatter() {
    }

    /// Formats a byte count into a human-readable IEC unit string (B, KB, MB, GB).
    public static String formatBytes(long bytes) {
        long clamped = Math.max(0L, bytes);
        if (clamped < 1024L) {
            return clamped + " B";
        }
        if (clamped < (long) MIB) {
            return String.format(Locale.ROOT, "%.1f KB", clamped / KIB);
        }
        if (clamped < (long) GIB) {
            return String.format(Locale.ROOT, "%.2f MB", clamped / MIB);
        }
        return String.format(Locale.ROOT, "%.2f GB", clamped / GIB);
    }

    /// Formats a transfer rate in bytes per second.
    public static String formatSpeed(long bytesPerSecond) {
        return formatBytes(Math.max(0L, bytesPerSecond)) + "/s";
    }

    /// Formats remaining duration in seconds into a compact string (`8s`, `2m 15s`, `1h 04m`).
    public static String formatEta(long remainingSeconds) {
        if (remainingSeconds <= 0L) {
            return "0s";
        }
        long hours = remainingSeconds / 3600L;
        long minutes = (remainingSeconds % 3600L) / 60L;
        long seconds = remainingSeconds % 60L;
        if (hours > 0L) {
            return String.format(Locale.ROOT, "%dh %02dm", hours, minutes);
        }
        if (minutes > 0L) {
            return String.format(Locale.ROOT, "%dm %02ds", minutes, seconds);
        }
        return seconds + "s";
    }

    /// Formats a unified transfer status line combining transferred bytes, total size (if known),
    /// percentage, speed, and estimated remaining time.
    ///
    /// @param transferred    bytes transferred so far (clamped to `>= 0`)
    /// @param total          total expected bytes, or `<= 0` if unknown
    /// @param bytesPerSecond current throughput in bytes/sec, or `<= 0` if unavailable
    /// @return formatted progress summary
    public static String formatProgress(long transferred, long total, long bytesPerSecond) {
        long safeTransferred = Math.max(0L, transferred);
        StringBuilder sb = new StringBuilder();
        if (total > 0L) {
            double percent = Math.min(100.0, (safeTransferred * 100.0) / total);
            sb.append(formatBytes(safeTransferred))
                    .append(" / ")
                    .append(formatBytes(total))
                    .append(String.format(Locale.ROOT, " (%.1f%%)", percent));
        } else {
            sb.append(formatBytes(safeTransferred));
        }

        if (bytesPerSecond > 0L) {
            sb.append(" · ").append(formatSpeed(bytesPerSecond));
            if (total > safeTransferred) {
                long remaining = (total - safeTransferred) / bytesPerSecond;
                sb.append(" · ").append(formatEta(remaining));
            }
        }
        return sb.toString();
    }

    /// Builds a concise single-line diagnostic summary from a failure throwable,
    /// including the root cause when wrapped.
    public static String summarizeThrowable(Throwable throwable) {
        Throwable root = throwable;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String topName = throwable.getClass().getSimpleName();
        String topMsg = throwable.getMessage();
        StringBuilder sb = new StringBuilder(topName);
        if (topMsg != null && !topMsg.isBlank()) {
            sb.append(": ").append(topMsg.trim());
        }
        if (root != throwable) {
            sb.append(" <- ").append(root.getClass().getSimpleName());
            if (root.getMessage() != null && !root.getMessage().isBlank()) {
                sb.append(": ").append(root.getMessage().trim());
            }
        }
        return sb.toString();
    }
}
