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
package determination.xenon.mindustry.cloud;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/// Property-based security tests for [MindustryCloudArchiveInstaller#validateEntryName].
///
/// Placed in `determination.xenon.mindustry.cloud` to exercise the package-private
/// entry validator directly across path traversal, illegal characters, Windows
/// reserved device names, bare top-level directories, and double-slash empty segments.
@NotNullByDefault
public final class CloudArchiveInvariantsPropertyTest {

    private static final long SEED_TRAVERSAL = 0x4152_4348_0001L;
    private static final long SEED_CHARS = 0x4152_4348_0002L;
    private static final long SEED_WIN_DEV = 0x4152_4348_0003L;
    private static final long SEED_SLASHES = 0x4152_4348_0004L;
    private static final long SEED_NON_WHITELIST = 0x4152_4348_0005L;
    private static final long SEED_VALID = 0x4152_4348_0006L;

    private static final List<String> ALLOWED_DIRS = List.of("saves", "maps", "schematics", "mods");

    private static final List<String> WINDOWS_DEVICES = List.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");

    private static final String SAFE_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-";

    /// Any entry containing a `..` path segment or leading `/` must be rejected.
    @Test
    public void rejectsPathTraversalAndAbsolutePaths() {
        Random rng = new Random(SEED_TRAVERSAL);
        List<String> explicitCases = List.of(
                "..", "../saves/a.msav", "saves/..", "saves/../evil.msav",
                "saves/a/../../etc/passwd", "/saves/world.msav", "/settings.bin",
                "/manifest.json", "maps/sub/../out.msav", "mods/a/b/.."
        );
        for (String bad : explicitCases) {
            assertRejected(bad, "explicit traversal/absolute");
        }

        for (int trial = 0; trial < 200; trial++) {
            String top = ALLOWED_DIRS.get(rng.nextInt(ALLOWED_DIRS.size()));
            int depth = 1 + rng.nextInt(4);
            int dotDotPos = rng.nextInt(depth + 1);
            StringBuilder path = new StringBuilder();
            if (rng.nextInt(4) == 0) {
                path.append('/');
            }
            path.append(top);
            for (int d = 0; d < depth; d++) {
                path.append('/');
                if (d == dotDotPos) {
                    path.append("..");
                } else {
                    path.append(randomSafeSegment(rng, 1, 8));
                }
            }
            if (dotDotPos == depth) {
                path.append("/..");
            }
            assertRejected(path.toString(), "seed=" + SEED_TRAVERSAL + ", trial=" + trial);
        }
    }

    /// Any entry containing `\`, `:`, NUL (`\0`), or blank/empty text must be rejected.
    @Test
    public void rejectsBackslashColonNulAndBlankEntries() {
        Random rng = new Random(SEED_CHARS);
        List<String> explicitCases = List.of(
                "", " ", "\t", "\n",
                "\\saves\\world.msav", "saves\\world.msav",
                "C:saves/world.msav", "saves/world:stream.msav",
                "saves/world\0.msav", "settings.bin\0", "manifest.json\0"
        );
        for (String bad : explicitCases) {
            assertRejected(bad, "explicit illegal char/blank");
        }

        char[] forbidden = {'\\', ':', '\0'};
        for (int trial = 0; trial < 200; trial++) {
            String top = ALLOWED_DIRS.get(rng.nextInt(ALLOWED_DIRS.size()));
            String base = top + "/" + randomSafeSegment(rng, 2, 8) + "/" + randomSafeSegment(rng, 2, 8) + ".msav";
            char badChar = forbidden[rng.nextInt(forbidden.length)];
            int pos = rng.nextInt(base.length() + 1);
            String mutated = base.substring(0, pos) + badChar + base.substring(pos);
            assertRejected(mutated, "seed=" + SEED_CHARS + ", trial=" + trial + ", char=" + (int) badChar);
        }
    }

    /// Any segment matching a Windows reserved device name (case-insensitive, with or
    /// without extension) or ending in `.` or space must be rejected.
    @Test
    public void rejectsWindowsDeviceNamesAndTrailingDotsOrSpaces() {
        Random rng = new Random(SEED_WIN_DEV);

        for (String device : WINDOWS_DEVICES) {
            assertRejected("saves/" + device, "explicit device");
            assertRejected("saves/" + device.toLowerCase(Locale.ROOT) + ".msav", "explicit lowercase device+ext");
            assertRejected("mods/" + device + "/file.zip", "explicit device dir");
        }

        for (int trial = 0; trial < 200; trial++) {
            String top = ALLOWED_DIRS.get(rng.nextInt(ALLOWED_DIRS.size()));
            String device = WINDOWS_DEVICES.get(rng.nextInt(WINDOWS_DEVICES.size()));
            String mixedCase = randomCase(rng, device);
            String ext = rng.nextBoolean() ? "" : "." + randomSafeSegment(rng, 1, 4);
            String path = rng.nextBoolean()
                    ? top + "/" + mixedCase + ext
                    : top + "/" + randomSafeSegment(rng, 2, 6) + "/" + mixedCase + ext + "/leaf.bin";
            assertRejected(path, "seed=" + SEED_WIN_DEV + ", trial=" + trial + ", device=" + device);

            // Trailing dot or space in any segment
            char badTrail = rng.nextBoolean() ? '.' : ' ';
            String trailingPath = top + "/" + randomSafeSegment(rng, 2, 6) + badTrail + "/leaf.msav";
            assertRejected(trailingPath, "seed=" + SEED_WIN_DEV + ", trailing='" + badTrail + "', trial=" + trial);
        }
    }

    /// Bare top-level directory names without a child path (`"saves"`, `"maps"`,
    /// `"schematics"`, `"mods"`) and paths containing empty segments / double slashes
    /// (`"saves//a"`, `"maps/sub//x"`) must be rejected.
    @Test
    public void rejectsBareTopLevelDirectoriesAndDoubleSlashes() {
        for (String bare : ALLOWED_DIRS) {
            assertRejected(bare, "bare top-level directory '" + bare + "'");
        }

        List<String> explicitDoubleSlashes = List.of(
                "saves//a",
                "saves//a.msav",
                "maps//sub/world.msav",
                "schematics/dir//item.msch",
                "mods/a///b.zip",
                "saves/a//",
                "saves//"
        );
        for (String bad : explicitDoubleSlashes) {
            assertRejected(bad, "explicit double-slash");
        }

        Random rng = new Random(SEED_SLASHES);
        for (int trial = 0; trial < 150; trial++) {
            String top = ALLOWED_DIRS.get(rng.nextInt(ALLOWED_DIRS.size()));
            String seg1 = randomSafeSegment(rng, 1, 8);
            String seg2 = randomSafeSegment(rng, 1, 8);
            String slashes = "/".repeat(2 + rng.nextInt(3));
            String candidate = rng.nextBoolean()
                    ? top + slashes + seg1
                    : top + "/" + seg1 + slashes + seg2;
            assertRejected(candidate, "seed=" + SEED_SLASHES + ", trial=" + trial);
        }
    }

    /// Entries outside the documented whitelist (`manifest.json`, `settings.bin`,
    /// `saves/...`, `maps/...`, `schematics/...`, `mods/...`) must be rejected.
    @Test
    public void rejectsNonWhitelistedTopLevelEntries() {
        Random rng = new Random(SEED_NON_WHITELIST);
        List<String> explicitDisallowed = List.of(
                "config.json", "logs/latest.log", "cache/tmp.bin",
                "saves_backup/world.msav", "SAVES/world.msav",
                "settings.bin.bak", "settings.bin/extra", "manifest.json/extra"
        );
        for (String bad : explicitDisallowed) {
            assertRejected(bad, "explicit non-whitelisted");
        }

        for (int trial = 0; trial < 150; trial++) {
            String top;
            do {
                top = randomSafeSegment(rng, 2, 10);
            } while (ALLOWED_DIRS.contains(top)
                    || "settings.bin".equals(top)
                    || MindustryCloudArchiveManifest.ENTRY_NAME.equals(top));
            String candidate = rng.nextBoolean()
                    ? top
                    : top + "/" + randomSafeSegment(rng, 2, 8) + ".bin";
            assertRejected(candidate, "seed=" + SEED_NON_WHITELIST + ", trial=" + trial);
        }
    }

    /// Positive property: `manifest.json`, `settings.bin`, and randomly generated
    /// clean relative paths under allowed directories are always accepted.
    @Test
    public void acceptsWellFormedWhitelistedEntries() {
        assertDoesNotThrow(() -> MindustryCloudArchiveInstaller.validateEntryName(
                MindustryCloudArchiveManifest.ENTRY_NAME));
        assertDoesNotThrow(() -> MindustryCloudArchiveInstaller.validateEntryName("settings.bin"));

        Random rng = new Random(SEED_VALID);
        for (int trial = 0; trial < 250; trial++) {
            String top = ALLOWED_DIRS.get(rng.nextInt(ALLOWED_DIRS.size()));
            int depth = 1 + rng.nextInt(4);
            StringBuilder sb = new StringBuilder(top);
            for (int d = 0; d < depth; d++) {
                sb.append('/').append(randomNonDeviceSegment(rng, 2, 10));
            }
            if (rng.nextBoolean()) {
                sb.append(".msav");
            }
            String valid = sb.toString();
            assertDoesNotThrow(() -> MindustryCloudArchiveInstaller.validateEntryName(valid),
                    "Valid entry unexpectedly rejected (seed=" + SEED_VALID + ", trial=" + trial + "): '" + valid + "'");
        }
    }

    private static void assertRejected(String candidate, String context) {
        assertThrows(IOException.class,
                () -> MindustryCloudArchiveInstaller.validateEntryName(candidate),
                "Unsafe entry was accepted (" + context + "): '" + escape(candidate) + "'");
    }

    private static String randomSafeSegment(Random rng, int minLen, int maxLen) {
        int len = minLen + rng.nextInt(maxLen - minLen + 1);
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(SAFE_CHARS.charAt(rng.nextInt(SAFE_CHARS.length())));
        }
        return sb.toString();
    }

    private static String randomNonDeviceSegment(Random rng, int minLen, int maxLen) {
        String seg;
        do {
            seg = randomSafeSegment(rng, minLen, maxLen);
        } while (WINDOWS_DEVICES.contains(seg.toUpperCase(Locale.ROOT)));
        return seg;
    }

    private static String randomCase(Random rng, String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(rng.nextBoolean() ? Character.toUpperCase(c) : Character.toLowerCase(c));
        }
        return sb.toString();
    }

    private static String escape(String s) {
        return s.replace("\0", "\\0").replace("\n", "\\n").replace("\r", "\\r");
    }
}
