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

import java.nio.file.InvalidPathException;
import java.nio.file.Path;

/// Helpers for parsing path strings written by users or stored in configuration.
@NotNullByDefault
public final class PathUtils {
    private PathUtils() {
    }

    /// Parses a configured path, trimming whitespace and stripping one pair of
    /// matching surrounding quotes.
    ///
    /// <p>Paths copied from Windows Explorer or a shell often carry surrounding
    /// double quotes. Passing those quotes to [Path#of(String, String...)] fails
    /// on Windows with an [InvalidPathException], so configuration values are
    /// normalized before conversion. Whitespace-only, quote-only, and unmatched
    /// quote values are rejected instead of silently resolving to the current
    /// directory or a literal path containing a quote character.</p>
    ///
    /// @param raw the raw configured value
    /// @return the parsed path
    /// @throws InvalidPathException when the normalized value is blank, has an
    ///                              unmatched surrounding quote, or is not a valid path
    public static Path parseConfigPath(String raw) {
        String value = raw.trim();
        if (value.isEmpty()) {
            throw new InvalidPathException(raw, "Path must not be empty");
        }

        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        boolean startsWithQuote = first == '"' || first == '\'';
        boolean endsWithQuote = last == '"' || last == '\'';
        if (startsWithQuote || endsWithQuote) {
            if (value.length() >= 2 && startsWithQuote && endsWithQuote && first == last) {
                value = value.substring(1, value.length() - 1).trim();
            } else {
                throw new InvalidPathException(raw, "Unmatched quote in path");
            }
        }
        if (value.isEmpty()) {
            throw new InvalidPathException(raw, "Path must not be empty");
        }
        return Path.of(value);
    }
}
