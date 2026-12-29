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
package determination.xenon.util.platform;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/// Linux desktop integration (`XDG_DATA_HOME`, `StartupWMClass`) and
/// AppImage / tarball self-update helpers.
@NotNullByDefault
public final class LinuxDesktopIntegration {

    /// Freedesktop desktop entry filename for Xenon.
    public static final String DESKTOP_FILE_NAME = "xenon.desktop";

    /// StartupWMClass matching JavaFX / AWT window class grouping on X11 & Wayland.
    public static final String STARTUP_WM_CLASS = "Xenon";

    /// Packaging forms recognized on Linux desktops.
    public enum LinuxPackageKind {
        APPIMAGE,
        TARBALL_BUNDLE,
        STANDALONE_JAR
    }

    private LinuxDesktopIntegration() {
    }

    /// Resolves the XDG data directory, honoring `XDG_DATA_HOME` when non-blank
    /// and falling back to `$HOME/.local/share`.
    public static Path resolveXdgDataHome(Map<String, String> env, Path userHome) {
        String xdgData = env.get("XDG_DATA_HOME");
        if (xdgData != null && !xdgData.isBlank()) {
            Path candidate = Path.of(xdgData.trim());
            if (candidate.isAbsolute()) {
                return candidate.normalize();
            }
        }
        return userHome.resolve(".local").resolve("share").toAbsolutePath().normalize();
    }

    /// Resolves the user's `.desktop` entry path under `$XDG_DATA_HOME/applications/xenon.desktop`.
    public static Path resolveDesktopEntryPath(Map<String, String> env, Path userHome) {
        return resolveXdgDataHome(env, userHome).resolve("applications").resolve(DESKTOP_FILE_NAME);
    }

    /// Builds a Freedesktop `.desktop` entry with `StartupWMClass=Xenon` so Linux
    /// docks and taskbars group the launcher window under the Xenon icon.
    public static String buildDesktopEntryContent(String execCommand, @Nullable String iconPath) {
        String icon = (iconPath == null || iconPath.isBlank()) ? "xenon" : iconPath.trim();
        return "[Desktop Entry]\n"
                + "Type=Application\n"
                + "Name=Xenon Launcher\n"
                + "Comment=Mindustry Launcher\n"
                + "Exec=" + formatExec(execCommand) + " %U\n"
                + "Icon=" + icon + "\n"
                + "Terminal=false\n"
                + "Categories=Game;Utility;\n"
                + "StartupNotify=true\n"
                + "StartupWMClass=" + STARTUP_WM_CLASS + "\n";
    }

    /// Writes the `.desktop` entry into `$XDG_DATA_HOME/applications/xenon.desktop`.
    public static Path writeDesktopEntry(Map<String, String> env, Path userHome,
                                         String execCommand, @Nullable String iconPath) throws IOException {
        Path entry = resolveDesktopEntryPath(env, userHome);
        Path parent = entry.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(entry, buildDesktopEntryContent(execCommand, iconPath), StandardCharsets.UTF_8);
        return entry;
    }

    /// Detects the active Linux distribution form from environment variables and program directory.
    public static LinuxPackageKind detectPackageKind(Map<String, String> env, Path programDir) {
        String appImage = env.get("APPIMAGE");
        if (appImage != null && !appImage.isBlank()) {
            return LinuxPackageKind.APPIMAGE;
        }
        if (Files.isRegularFile(programDir.resolve("bin").resolve("Xenon"))
                || Files.isRegularFile(programDir.resolve("Xenon"))) {
            return LinuxPackageKind.TARBALL_BUNDLE;
        }
        return LinuxPackageKind.STANDALONE_JAR;
    }

    /// Returns the running AppImage path from the `APPIMAGE` environment variable, if set.
    public static @Nullable Path detectRunningAppImage(Map<String, String> env) {
        String appImage = env.get("APPIMAGE");
        if (appImage == null || appImage.isBlank()) {
            return null;
        }
        return Path.of(appImage.trim()).toAbsolutePath().normalize();
    }

    /// Atomically replaces an installed Linux AppImage (or executable binary) with a newly
    /// downloaded file, preserving a `.bak` backup and restoring it on failure.
    ///
    /// @param downloadedFile verified downloaded AppImage file
    /// @param targetAppImage currently installed AppImage path to replace
    /// @throws IOException if copying, permission update, or replacement fails
    public static void replaceAppImage(Path downloadedFile, Path targetAppImage) throws IOException {
        if (!Files.isRegularFile(downloadedFile)) {
            throw new IOException("Downloaded AppImage does not exist: " + downloadedFile);
        }
        Path target = targetAppImage.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent == null) {
            throw new IOException("Invalid target AppImage path: " + target);
        }
        Files.createDirectories(parent);

        Path staged = parent.resolve(target.getFileName() + ".xenon-new");
        Path backup = parent.resolve(target.getFileName() + ".xenon-bak");
        boolean hadOriginal = Files.exists(target);
        boolean backupReady = false;
        try {
            Files.copy(downloadedFile, staged, StandardCopyOption.REPLACE_EXISTING);
            makeExecutableIfSupported(staged);
            if (hadOriginal) {
                Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES);
                backupReady = true;
            }
            moveAtomicOrFallback(staged, target);
            Files.deleteIfExists(backup);
        } catch (IOException e) {
            if (backupReady && Files.exists(backup)) {
                try {
                    moveAtomicOrFallback(backup, target);
                } catch (IOException rollbackEx) {
                    e.addSuppressed(rollbackEx);
                }
            }
            Files.deleteIfExists(staged);
            Files.deleteIfExists(backup);
            throw e;
        }
    }

    /// Checks whether a release asset filename is a Linux AppImage or tarball archive.
    public static boolean isLinuxSelfUpdateAsset(String filename) {
        String lower = filename.toLowerCase(Locale.ROOT);
        return lower.endsWith(".appimage") || lower.endsWith(".tar.gz") || lower.endsWith(".tgz");
    }

    private static String formatExec(String execCommand) {
        String trimmed = execCommand.trim();
        if (trimmed.contains(" ") && !(trimmed.startsWith("\"") && trimmed.endsWith("\""))) {
            return "\"" + trimmed.replace("\"", "\\\"") + "\"";
        }
        return trimmed;
    }

    private static void moveAtomicOrFallback(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ignored) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void makeExecutableIfSupported(Path path) {
        try {
            Set<PosixFilePermission> perms = EnumSet.copyOf(Files.getPosixFilePermissions(path));
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            perms.add(PosixFilePermission.GROUP_EXECUTE);
            perms.add(PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(path, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Best-effort on filesystems without POSIX permissions.
        }
    }
}
