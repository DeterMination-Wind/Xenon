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
package determination.xenon.mindustry.crash;

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.util.List;
import java.util.Objects;

/// One matched Mindustry crash diagnosis produced by {@link MindustryCrashAnalyzer}.
///
/// @param rule          matched Mindustry crash rule
/// @param evidence      first log line that triggered {@code rule}
/// @param suspectedMods mod identifiers or package names attributed to this crash
@NotNullByDefault
public record CrashDiagnosis(
        MindustryCrashRule rule,
        String evidence,
        @Unmodifiable List<String> suspectedMods
) {
    /// Normalizes the diagnosis record and freezes the suspected mod list.
    public CrashDiagnosis {
        Objects.requireNonNull(rule, "rule");
        evidence = evidence == null ? "" : evidence.strip();
        suspectedMods = suspectedMods == null ? List.of() : List.copyOf(suspectedMods);
    }
}
