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

import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Scans a Mindustry data directory for crash artefacts and builds
/// {@link CrashReport} objects with Mindustry-specific rule diagnoses and mod
/// attribution.
///
/// Malformed files never break the scan; they degrade to a report whose
/// {@link CrashReport#getFullText()} preserves the original text.
@NotNullByDefault
public final class MindustryCrashAnalyzer {

    private MindustryCrashAnalyzer() {}

    private static final String CALLER = MindustryCrashAnalyzer.class.getName();

    /// Filename like `crash_2024-01-01_xx.txt`. Captures the date.
    private static final Pattern CRASH_FILENAME = Pattern.compile(
            "^crash[_-](\\d{4})[-_](\\d{2})[-_](\\d{2})(?:[_-]([0-9]{2})[-_:]([0-9]{2})[-_:]([0-9]{2}))?.*\\.txt$",
            Pattern.CASE_INSENSITIVE);

    /// A standard JVM stack frame line (`at pkg.Class.method(File.java:42)`).
    private static final Pattern FRAME = Pattern.compile(
            "^\\s*at\\s+([\\w$.<>]+)\\.([\\w$<>\\-]+)\\(([^)]*)\\)\\s*$");

    /// Header line of a throwable: `pkg.Class: message`.
    private static final Pattern THROWABLE_HEAD = Pattern.compile(
            "^([\\w$.]+(?:Exception|Error|Throwable))(?::\\s*(.*))?$");

    /// `Caused by: pkg.Class: message`.
    private static final Pattern CAUSED_BY = Pattern.compile(
            "^\\s*Caused by:\\s*([\\w$.]+)(?::\\s*(.*))?$");

    /// Explicit mod attribution lines such as `Mod 'foo'` or `Failed to load mod foo`.
    private static final Pattern MOD_NAMED = Pattern.compile(
            "(?:Failed to load mod|Error loading mod|Missing mod|Missing dependencies for|Mod)\\s+['\"`]?([a-zA-Z0-9._\\-]{2,64})['\"`]?",
            Pattern.CASE_INSENSITIVE);

    /// Archive path mentioning `mods/<file>.zip` or `mods/<file>.jar`.
    private static final Pattern MOD_ARCHIVE_PATH = Pattern.compile(
            "(?:^|[\\s'\"/\\\\])mods[/\\\\]([a-zA-Z0-9._\\-\\s]{1,96}\\.(?:zip|jar))",
            Pattern.CASE_INSENSITIVE);

    /// Mindustry crash header line listing loaded mods (`Mods: a, b, c` or `Mods: [a, b]`).
    private static final Pattern MODS_HEADER = Pattern.compile(
            "^\\s*(?:Loaded\\s+)?Mods\\s*:\\s*\\[?([^\\]\\r\\n]+)\\]?\\s*$",
            Pattern.CASE_INSENSITIVE);

    /// Scans `<dataDir>/crashes/*.txt` and `<dataDir>/last_log.txt`.
    /// Returns reports sorted newest-first.
    public static List<CrashReport> scan(@Nullable Path dataDir) throws IOException {
        if (dataDir == null || !Files.isDirectory(dataDir)) {
            return List.of();
        }
        List<CrashReport> out = new ArrayList<>();

        Path crashes = dataDir.resolve("crashes");
        if (Files.isDirectory(crashes)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(crashes, "*.txt")) {
                for (Path file : stream) {
                    if (!Files.isRegularFile(file)) continue;
                    @Nullable CrashReport r = safeParse(file);
                    if (r != null) out.add(r);
                }
            }
        }

        Path lastLog = dataDir.resolve("last_log.txt");
        if (Files.isRegularFile(lastLog)) {
            @Nullable CrashReport r = safeParse(lastLog);
            if (r != null) out.add(r);
        }

        out.sort(Comparator.comparing(CrashReport::getWhen,
                Comparator.nullsLast(Comparator.naturalOrder())).reversed());
        return out;
    }

    private static @Nullable CrashReport safeParse(Path file) {
        try {
            return parse(file);
        } catch (IOException e) {
            Logger.LOG.log(System.Logger.Level.WARNING,
                    "Failed to read crash file " + file, e);
            return null;
        } catch (RuntimeException e) {
            Logger.LOG.log(System.Logger.Level.WARNING,
                    "Failed to parse crash file " + file, e);
            return null;
        }
    }

    /// Parses a single file into a {@link CrashReport}.
    public static CrashReport parse(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        Instant when = inferTimestamp(file);
        return parse(file, when, text);
    }

    /// Parses raw crash log text into a {@link CrashReport} with rule diagnoses and mod attribution.
    public static CrashReport parse(@Nullable Path file, @Nullable Instant when, String text) {
        String[] lines = text.split("\\R", -1);

        @Nullable String headLine = null;
        @Nullable String headMessage = null;
        @Nullable String rootClass = null;
        List<StackFrame> frames = new ArrayList<>();

        for (String line : lines) {
            Matcher mh = THROWABLE_HEAD.matcher(line.trim());
            if (headLine == null && mh.matches()) {
                headLine = mh.group(1);
                headMessage = mh.group(2);
                rootClass = headLine;
                continue;
            }

            Matcher mc = CAUSED_BY.matcher(line);
            if (mc.matches()) {
                rootClass = mc.group(1);
                continue;
            }

            Matcher mf = FRAME.matcher(line);
            if (mf.matches()) {
                String className = mf.group(1);
                String methodName = mf.group(2);
                String tail = mf.group(3);
                @Nullable String fileName = null;
                int lineNumber = -1;
                if ("Native Method".equals(tail)) {
                    lineNumber = -2;
                } else if (!"Unknown Source".equals(tail) && !tail.isEmpty()) {
                    int colon = tail.lastIndexOf(':');
                    if (colon >= 0) {
                        fileName = tail.substring(0, colon);
                        try {
                            lineNumber = Integer.parseInt(tail.substring(colon + 1).trim());
                        } catch (NumberFormatException ignored) {
                            lineNumber = -1;
                        }
                    } else {
                        fileName = tail;
                    }
                }
                StackFrame.Source src = StackFrame.classify(className, tail);
                frames.add(new StackFrame(className, methodName, fileName, lineNumber, src));
            }
        }

        String summary;
        if (headLine != null) {
            String tail = headMessage == null || headMessage.isBlank()
                    ? "" : ": " + headMessage.trim();
            summary = headLine + tail;
        } else if (!frames.isEmpty()) {
            StackFrame top = frames.get(0);
            summary = top.toString();
        } else {
            String first = "";
            for (String l : lines) {
                if (!l.isBlank()) {
                    first = l.strip();
                    break;
                }
            }
            summary = first.isEmpty() ? "(empty crash log)" : first;
        }

        List<String> suspectedMods = extractSuspectedMods(lines, frames);
        List<CrashDiagnosis> diagnoses = matchDiagnoses(lines, suspectedMods);
        CrashReport.Category category = classifyOverall(frames, diagnoses);

        return new CrashReport(file, when, summary, rootClass, frames, category, text, diagnoses, suspectedMods);
    }

    /// Evaluates all 13 Mindustry-specific crash rules against log lines.
    public static @Unmodifiable List<CrashDiagnosis> matchDiagnoses(String[] lines, List<String> suspectedMods) {
        List<CrashDiagnosis> matched = new ArrayList<>();
        for (MindustryCrashRule rule : MindustryCrashRule.orderedRules()) {
            @Nullable String evidence = rule.matchEvidence(lines);
            if (evidence != null) {
                List<String> modsForRule = rule.getCategory() == CrashReport.Category.MOD
                        ? suspectedMods
                        : List.of();
                matched.add(new CrashDiagnosis(rule, evidence, modsForRule));
            }
        }
        return List.copyOf(matched);
    }

    /// Extracts suspected mod identifiers from stack frames, error lines, archive paths,
    /// and loaded-mod header lists.
    public static @Unmodifiable List<String> extractSuspectedMods(String[] lines, List<StackFrame> frames) {
        Set<String> mods = new LinkedHashSet<>();

        for (String line : lines) {
            Matcher archive = MOD_ARCHIVE_PATH.matcher(line);
            while (archive.find()) {
                mods.add(archive.group(1).strip());
            }
            Matcher named = MOD_NAMED.matcher(line);
            while (named.find()) {
                String candidate = named.group(1).strip();
                if (!isNoiseModWord(candidate)) {
                    mods.add(candidate);
                }
            }
        }

        for (StackFrame frame : frames) {
            if (frame.getSource() == StackFrame.Source.MOD) {
                String pkg = rootPackageOf(frame.getClassName());
                if (!pkg.isEmpty()) {
                    mods.add(pkg);
                }
            }
        }

        // Fall back to the header's loaded mods list only when mod frames or mod errors are present
        // and no specific mod name could be extracted directly.
        if (mods.isEmpty()) {
            for (String line : lines) {
                Matcher mh = MODS_HEADER.matcher(line);
                if (mh.matches()) {
                    String raw = mh.group(1).trim();
                    if (!raw.isEmpty() && !"none".equalsIgnoreCase(raw) && !"[]".equals(raw)) {
                        for (String part : raw.split(",")) {
                            String item = part.trim();
                            if (!item.isEmpty() && !"none".equalsIgnoreCase(item)) {
                                mods.add(item);
                            }
                        }
                    }
                }
            }
        }

        return List.copyOf(mods);
    }

    private static boolean isNoiseModWord(String token) {
        String lower = token.toLowerCase(java.util.Locale.ROOT);
        return lower.equals("mod")
                || lower.equals("mods")
                || lower.equals("loaded")
                || lower.equals("failed")
                || lower.equals("error")
                || lower.equals("file")
                || lower.equals("json")
                || lower.equals("hjson")
                || lower.equals("zip")
                || lower.equals("jar")
                || lower.equals("content")
                || lower.equals("meta")
                || lower.equals("disabled")
                || lower.equals("enabled");
    }

    private static String rootPackageOf(String className) {
        int firstDot = className.indexOf('.');
        if (firstDot <= 0) return className;
        int secondDot = className.indexOf('.', firstDot + 1);
        if (secondDot > 0) {
            return className.substring(0, secondDot);
        }
        return className.substring(0, firstDot);
    }

    private static CrashReport.Category classifyOverall(List<StackFrame> frames, List<CrashDiagnosis> diagnoses) {
        if (!frames.isEmpty()) {
            Map<StackFrame.Source, Integer> counts = new EnumMap<>(StackFrame.Source.class);
            for (StackFrame f : frames) {
                counts.merge(f.getSource(), 1, Integer::sum);
            }
            if (counts.getOrDefault(StackFrame.Source.MOD, 0) > 0) {
                return CrashReport.Category.MOD;
            }
            if (counts.getOrDefault(StackFrame.Source.NATIVE, 0) > 0) {
                return CrashReport.Category.NATIVE;
            }
            if (!diagnoses.isEmpty() && diagnoses.get(0).rule().getCategory() != CrashReport.Category.UNKNOWN) {
                return diagnoses.get(0).rule().getCategory();
            }
            if (counts.getOrDefault(StackFrame.Source.JVM, 0) > 0) {
                return CrashReport.Category.JVM;
            }
        }
        for (CrashDiagnosis diagnosis : diagnoses) {
            if (diagnosis.rule().getCategory() != CrashReport.Category.UNKNOWN) {
                return diagnosis.rule().getCategory();
            }
        }
        return CrashReport.Category.UNKNOWN;
    }

    /// Pulls a timestamp from `crash_YYYY-MM-DD[_HH-MM-SS]...` or falls back to mtime.
    static Instant inferTimestamp(Path file) {
        String name = file.getFileName().toString();
        Matcher m = CRASH_FILENAME.matcher(name);
        if (m.matches()) {
            int year = Integer.parseInt(m.group(1));
            int month = Integer.parseInt(m.group(2));
            int day = Integer.parseInt(m.group(3));
            int hour = m.group(4) == null ? 0 : Integer.parseInt(m.group(4));
            int minute = m.group(5) == null ? 0 : Integer.parseInt(m.group(5));
            int second = m.group(6) == null ? 0 : Integer.parseInt(m.group(6));
            try {
                return LocalDateTime.of(year, month, day, hour, minute, second)
                        .atZone(ZoneId.systemDefault())
                        .toInstant();
            } catch (RuntimeException ignored) {
                // fall through to mtime
            }
        }
        try {
            return Files.getLastModifiedTime(file).toInstant();
        } catch (IOException e) {
            Logger.LOG.log(System.Logger.Level.DEBUG,
                    "Failed to read mtime for " + file, e);
            return Instant.EPOCH;
        }
    }

    static final DateTimeFormatter ISO = DateTimeFormatter.ISO_INSTANT;

    static String callerName() {
        return CALLER;
    }
}
