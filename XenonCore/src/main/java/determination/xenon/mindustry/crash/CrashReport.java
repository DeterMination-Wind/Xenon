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
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/// One parsed Mindustry crash report.
///
/// Built by {@link MindustryCrashAnalyzer#scan(Path)} from a crash dump file
/// under `<dataDir>/crashes/` or from `<dataDir>/last_log.txt`. The original
/// text is preserved in {@link #getFullText()} so the UI can render it verbatim
/// in a monospace pane alongside matched Mindustry crash diagnoses and suspected
/// mod attribution.
@NotNullByDefault
public final class CrashReport {

    /// Coarse cause classification, mirrored from the dominant frame mix or matched rule.
    public enum Category {
        JVM, MOD, NATIVE, UNKNOWN
    }

    private final @Nullable Path file;
    private final @Nullable Instant when;
    private final String summary;
    private final @Nullable String rootClass;
    private final @Unmodifiable List<StackFrame> frames;
    private final Category category;
    private final String fullText;
    private final @Unmodifiable List<CrashDiagnosis> diagnoses;
    private final @Unmodifiable List<String> suspectedMods;

    /// Creates a crash report without extra rule diagnoses (backwards-compatible overload).
    public CrashReport(@Nullable Path file,
                       @Nullable Instant when,
                       @Nullable String summary,
                       @Nullable String rootClass,
                       @Nullable List<StackFrame> frames,
                       @Nullable Category category,
                       @Nullable String fullText) {
        this(file, when, summary, rootClass, frames, category, fullText, List.of(), List.of());
    }

    /// Creates a crash report with Mindustry-specific rule diagnoses and mod attribution.
    public CrashReport(@Nullable Path file,
                       @Nullable Instant when,
                       @Nullable String summary,
                       @Nullable String rootClass,
                       @Nullable List<StackFrame> frames,
                       @Nullable Category category,
                       @Nullable String fullText,
                       @Nullable List<CrashDiagnosis> diagnoses,
                       @Nullable List<String> suspectedMods) {
        this.file = file;
        this.when = when;
        this.summary = summary == null ? "" : summary;
        this.rootClass = rootClass;
        this.frames = frames == null
                ? List.of()
                : Collections.unmodifiableList(List.copyOf(frames));
        this.category = category == null ? Category.UNKNOWN : category;
        this.fullText = fullText == null ? "" : fullText;
        this.diagnoses = diagnoses == null
                ? List.of()
                : Collections.unmodifiableList(List.copyOf(diagnoses));
        this.suspectedMods = suspectedMods == null
                ? List.of()
                : Collections.unmodifiableList(List.copyOf(suspectedMods));
    }

    public @Nullable Path getFile() {
        return file;
    }

    public @Nullable Instant getWhen() {
        return when;
    }

    public String getSummary() {
        return summary;
    }

    /// Class name from the deepest `Caused by:` entry, or the outermost
    /// throwable if no chain was present.
    public @Nullable String getRootClass() {
        return rootClass;
    }

    public @Unmodifiable List<StackFrame> getFrames() {
        return frames;
    }

    public Category getCategory() {
        return category;
    }

    /// Full original text of the crash file (UI shows this verbatim).
    public String getFullText() {
        return fullText;
    }

    /// Matched Mindustry-specific crash diagnoses, ordered by rule priority.
    public @Unmodifiable List<CrashDiagnosis> getDiagnoses() {
        return diagnoses;
    }

    /// Mod identifiers, filenames, or packages suspected to be involved in the crash.
    public @Unmodifiable List<String> getSuspectedMods() {
        return suspectedMods;
    }

    @Override
    public String toString() {
        return "CrashReport{" + file + " @ " + when + " " + category
                + " root=" + rootClass + " frames=" + frames.size()
                + " diagnoses=" + diagnoses.size() + "}";
    }

    @Override
    public boolean equals(@Nullable Object o) {
        if (this == o) return true;
        if (!(o instanceof CrashReport that)) return false;
        return Objects.equals(file, that.file)
                && Objects.equals(when, that.when);
    }

    @Override
    public int hashCode() {
        return Objects.hash(file, when);
    }
}
