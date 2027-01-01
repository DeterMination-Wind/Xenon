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

import org.junit.jupiter.api.Test;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/// Verifies configuration path normalization.
public final class PathUtilsTest {
    @Test
    public void trimsWhitespaceAndMatchingQuotes() {
        assertEquals(Path.of("custom-folder"), PathUtils.parseConfigPath("  custom-folder  "));
        assertEquals(Path.of("custom-folder"), PathUtils.parseConfigPath("  \"custom-folder\"  "));
        assertEquals(Path.of("quoted folder"), PathUtils.parseConfigPath("'quoted folder'"));
    }

    @Test
    public void rejectsBlankQuoteOnlyAndUnmatchedQuotes() {
        assertThrows(InvalidPathException.class, () -> PathUtils.parseConfigPath(""));
        assertThrows(InvalidPathException.class, () -> PathUtils.parseConfigPath("   "));
        assertThrows(InvalidPathException.class, () -> PathUtils.parseConfigPath("\"\""));
        assertThrows(InvalidPathException.class, () -> PathUtils.parseConfigPath("''"));
        assertThrows(InvalidPathException.class, () -> PathUtils.parseConfigPath("  \"  "));
        assertThrows(InvalidPathException.class, () -> PathUtils.parseConfigPath("\"unclosed"));
        assertThrows(InvalidPathException.class, () -> PathUtils.parseConfigPath("unclosed\""));
    }
}
