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
package determination.xenon.analytics;

import com.posthog.server.PostHog;
import com.posthog.server.PostHogCaptureOptions;
import com.posthog.server.PostHogConfig;
import com.posthog.server.PostHogInterface;
import determination.xenon.Metadata;
import determination.xenon.setting.ConfigHolder;
import determination.xenon.setting.GlobalConfig;
import determination.xenon.util.DataSizeUnit;
import determination.xenon.util.StringUtils;
import determination.xenon.util.io.JarUtils;
import determination.xenon.util.platform.Architecture;
import determination.xenon.util.platform.OperatingSystem;
import determination.xenon.util.platform.SystemInfo;
import determination.xenon.util.platform.hardware.CentralProcessor;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static determination.xenon.util.logging.Logger.LOG;

/// PostHog-backed analytics for Xenon launcher process usage and launcher crashes.
@NotNullByDefault
public final class XenonAnalytics {

    /// PostHog host used by DeterMination's US-region project.
    static final String HOST = "https://us.i.posthog.com";

    /// Regular launcher usage event name.
    static final String EVENT_USAGE = "xenon_event";

    /// Launcher crash event name.
    static final String EVENT_CRASH = "xenon_crash";

    /// PostHog Error Tracking exception event name.
    static final String EVENT_EXCEPTION = "$exception";

    /// Period between regular usage reports.
    static final Duration REPORT_INTERVAL = Duration.ofMinutes(10);

    /// Upper bound for a single usage report; longer deltas are clamped.
    static final double MAX_REPORTED_MINUTES = 600.0D;

    /// Deltas above this are treated as a system clock jump and dropped.
    static final double DISCARD_ABOVE_MINUTES = 1440.0D;

    /// Maximum number of safe stack frames included in an Error Tracking exception.
    static final int MAX_EXCEPTION_FRAMES = 30;

    /// Maximum number of exception chain entries included in an Error Tracking event.
    static final int MAX_EXCEPTION_CAUSES = 10;

    /// Maximum number of leading application frames used to fingerprint an exception.
    static final int MAX_FINGERPRINT_FRAMES = 5;

    /// Maximum length of the sanitized exception message.
    static final int MAX_EXCEPTION_MESSAGE_LENGTH = 500;

    /// Maximum raw message length processed by sanitizer regexes and scanners.
    static final int MAX_RAW_EXCEPTION_MESSAGE_LENGTH = 2048;

    private static final Pattern QUOTED_URL_PATTERN = Pattern.compile(
            "(?i)\"[^\"]*(?://|file:[/\\\\])[^\"]*\""
                    + "|(?<![\\p{Alnum}_])'[^']*(?://|file:[/\\\\])[^']*'(?![\\p{Alnum}_])");
    private static final Pattern QUOTED_PATH_PATTERN = Pattern.compile(
            "\"[^\"]*[\\\\/][^\"]*\""
                    + "|(?<![\\p{Alnum}_])'(?:[A-Za-z]:[\\\\/][^']*|~/[^']*|\\\\\\\\[^']*|/[^']*"
                    + "|[^']*[\\\\/][^']*\\.[\\p{Alnum}_][^']*)'(?![\\p{Alnum}_])");
    private static final Pattern CONTROL_OR_WHITESPACE_PATTERN = Pattern.compile("[\\p{Cntrl}\\s]+");

    private static final Object LOCK = new Object();

    private static Clock clock = Clock.systemUTC();
    private static AnalyticsClientFactory clientFactory = SdkAnalyticsClient::new;

    private static @Nullable AnalyticsClient client;
    private static @Nullable SessionTimer sessionTimer;
    private static @Nullable ScheduledExecutorService scheduler;
    private static @Nullable ScheduledFuture<?> periodicTask;
    private static @Nullable Thread shutdownHook;
    private static boolean enabledLogWritten;

    private XenonAnalytics() {
    }

    /// Starts periodic Xenon usage reporting after configuration is loaded.
    public static void start() {
        synchronized (LOCK) {
            if (sessionTimer != null) {
                return;
            }
            if (!initializeClientLocked()) {
                return;
            }

            sessionTimer = new SessionTimer(clock.instant());
            ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "xenon-posthog-analytics");
                thread.setDaemon(true);
                return thread;
            });
            scheduler = executor;
            periodicTask = executor.scheduleAtFixedRate(
                    () -> captureUsageSafely(false),
                    REPORT_INTERVAL.toMillis(),
                    REPORT_INTERVAL.toMillis(),
                    TimeUnit.MILLISECONDS);
            installShutdownHookLocked();
            LOG.info("[Xenon/PostHog] analytics started; intervalMinutes=" + REPORT_INTERVAL.toMinutes());
        }
    }

    /// Captures one launcher crash event and flushes it immediately.
    public static void captureCrash(Thread thread, Throwable throwable) {
        synchronized (LOCK) {
            if (!isAnalyticsEnabledLocked()) {
                return;
            }
            if (!initializeClientLocked()) {
                return;
            }
            AnalyticsClient local = client;
            if (local == null) {
                return;
            }
            try {
                String installId = resolveInstallId();
                captureCrashWithClient(local, throwable, installId, SystemSnapshot.current());
            } catch (Throwable ex) {
                LOG.warning("[Xenon/PostHog] crash capture failed", ex);
            }
        }
    }

    /// Flushes pending usage, closes the SDK client, and stops the analytics executor.
    public static void shutdown() {
        synchronized (LOCK) {
            try {
                captureUsageLocked(true);
            } catch (Throwable ex) {
                LOG.warning("[Xenon/PostHog] final usage capture failed", ex);
            }

            ScheduledFuture<?> task = periodicTask;
            if (task != null) {
                task.cancel(false);
                periodicTask = null;
            }

            ScheduledExecutorService executor = scheduler;
            if (executor != null) {
                executor.shutdownNow();
                scheduler = null;
            }

            AnalyticsClient local = client;
            client = null;
            sessionTimer = null;
            if (local != null) {
                try {
                    local.close();
                } catch (Throwable ex) {
                    LOG.warning("[Xenon/PostHog] close failed", ex);
                }
            }

            Thread hook = shutdownHook;
            shutdownHook = null;
            if (hook != null && Thread.currentThread() != hook) {
                try {
                    Runtime.getRuntime().removeShutdownHook(hook);
                } catch (IllegalStateException ignored) {
                    // JVM is already shutting down.
                }
            }
        }
    }

    private static void captureUsageSafely(boolean force) {
        synchronized (LOCK) {
            try {
                captureUsageLocked(force);
            } catch (Throwable ex) {
                LOG.warning("[Xenon/PostHog] usage capture failed", ex);
            }
        }
    }

    private static void captureUsageLocked(boolean force) {
        AnalyticsClient local = client;
        SessionTimer timer = sessionTimer;
        if (local == null || timer == null) {
            return;
        }

        Instant now = clock.instant();
        GlobalConfig config = ConfigHolder.globalConfig();
        if (!config.isAnalyticsEnabled()) {
            timer.markReported(now);
            return;
        }

        if (!force && !timer.isDue(now, REPORT_INTERVAL)) {
            return;
        }

        double rawMinutes = timer.elapsedMinutes(now);
        if (rawMinutes <= 0.0D) {
            timer.markReported(now);
            return;
        }
        if (rawMinutes > DISCARD_ABOVE_MINUTES) {
            // A delta this large means the wall clock jumped (for example the
            // machine woke from sleep with a corrected time), not that the
            // launcher was really used for that long; reporting it would
            // poison every usage dashboard, so drop the sample entirely.
            LOG.warning("[Xenon/PostHog] dropping implausible usage delta: " + rawMinutes
                    + " minutes; assuming a system clock jump");
            timer.markReported(now);
            return;
        }
        boolean clamped = rawMinutes > MAX_REPORTED_MINUTES;
        double usageMinutes = clamped ? MAX_REPORTED_MINUTES : rawMinutes;

        boolean firstLaunch = !config.isAnalyticsFirstLaunchSent();
        String installId = resolveInstallId();
        Map<String, Object> properties = buildUsageProperties(
                usageMinutes,
                clamped ? rawMinutes : null,
                firstLaunch,
                SystemSnapshot.current(),
                force ? "shutdown" : "interval");
        local.capture(installId, EVENT_USAGE, properties);
        local.flush();
        timer.markReported(now);
        if (firstLaunch) {
            config.setAnalyticsFirstLaunchSent(true);
        }
    }

    private static boolean initializeClientLocked() {
        GlobalConfig config;
        try {
            config = ConfigHolder.globalConfig();
        } catch (IllegalStateException ex) {
            LOG.info("[Xenon/PostHog] analytics skipped: config is not loaded");
            return false;
        }
        if (!config.isAnalyticsEnabled()) {
            if (!enabledLogWritten) {
                enabledLogWritten = true;
                LOG.info("[Xenon/PostHog] analytics disabled by configuration");
            }
            return false;
        }

        if (client != null) {
            return true;
        }

        String apiKey = resolveApiKey();
        if (apiKey == null) {
            LOG.info("[Xenon/PostHog] analytics disabled: API key is not configured");
            return false;
        }

        try {
            client = clientFactory.create(apiKey);
            return true;
        } catch (Throwable ex) {
            LOG.warning("[Xenon/PostHog] failed to initialize SDK client", ex);
            return false;
        }
    }

    private static boolean isAnalyticsEnabledLocked() {
        try {
            return ConfigHolder.globalConfig().isAnalyticsEnabled();
        } catch (IllegalStateException ex) {
            return false;
        }
    }

    /// Prefix marking a distinct id that is already a local SHA-256 digest.
    static final String HASHED_ID_PREFIX = "sha256:";

    /// Hashes a raw identifier with SHA-256 so PostHog never receives the original UUID.
    ///
    /// <p>The digest is unsalted and deterministic across every product sharing the
    /// project, so an old raw UUID and its later hashed form can be linked during
    /// migration. Idempotent: a value already carrying {@link #HASHED_ID_PREFIX}
    /// passes through unchanged.</p>
    ///
    /// @param value the raw identifier, already trimmed by the caller
    /// @return {@code sha256:<64 lowercase hex>}, or the input when it is already hashed
    static String hashAnalyticsId(String value) {
        if (value.isEmpty() || value.startsWith(HASHED_ID_PREFIX)) {
            return value;
        }
        return HASHED_ID_PREFIX + sha256Hex(value);
    }

    /// Computes a lowercase SHA-256 hex digest of the UTF-8 encoded value.
    private static String sha256Hex(String value) {
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
        StringBuilder out = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            int v = b & 0xFF;
            out.append(Character.forDigit(v >>> 4, 16));
            out.append(Character.forDigit(v & 0x0F, 16));
        }
        return out.toString();
    }

    /// Hardcoded PostHog API key used when no external source provides one.
    /// CI workflow does not set XENON_POSTHOG_API_KEY / POSTHOG_API_KEY,
    /// so without this fallback analytics would be dead on all builds.
    private static final String FALLBACK_API_KEY = "phc_ry3vePCjmUFcy9oQ765tTDA2FagUXVrMcw3DWPsVCkn9";

    private static @Nullable String resolveApiKey() {
        String key = normalizeSecret(System.getProperty("xenon.posthog.api_key"));
        if (key != null) {
            return key;
        }
        key = normalizeSecret(System.getenv("XENON_POSTHOG_API_KEY"));
        if (key != null) {
            return key;
        }
        key = normalizeSecret(System.getenv("POSTHOG_API_KEY"));
        if (key != null) {
            return key;
        }
        key = normalizeSecret(JarUtils.getAttribute("xenon.posthog.api_key", null));
        if (key != null) {
            return key;
        }
        return normalizeSecret(FALLBACK_API_KEY);
    }

    private static @Nullable String normalizeSecret(@Nullable String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static void installShutdownHookLocked() {
        if (shutdownHook != null) {
            return;
        }
        Thread hook = new Thread(XenonAnalytics::shutdown, "xenon-posthog-shutdown");
        shutdownHook = hook;
        try {
            Runtime.getRuntime().addShutdownHook(hook);
        } catch (IllegalStateException ignored) {
            // JVM is already shutting down.
        } catch (Throwable ex) {
            LOG.warning("[Xenon/PostHog] failed to install shutdown hook", ex);
        }
    }

    /// Builds the regular usage event payload.
    ///
    /// @param usageMinutes the reported usage delta in minutes, already clamped
    ///                     to {@link #MAX_REPORTED_MINUTES}
    /// @param rawMinutes the pre-clamp delta when it was clamped, otherwise
    ///                   {@code null}; only present in the payload when clamped
    /// @param firstLaunch whether this is the first usage event for the install
    /// @param system the system context snapshot
    /// @return the ordered PostHog property map
    static Map<String, Object> buildUsageProperties(
            double usageMinutes,
            @Nullable Double rawMinutes,
            boolean firstLaunch,
            SystemSnapshot system) {
        return buildUsageProperties(usageMinutes, rawMinutes, firstLaunch, system, "interval");
    }

    /// Builds the regular usage event payload with an explicit report trigger.
    ///
    /// @param reportKind whether the report came from a periodic `interval` or the final `shutdown`
    static Map<String, Object> buildUsageProperties(
            double usageMinutes,
            @Nullable Double rawMinutes,
            boolean firstLaunch,
            SystemSnapshot system,
            String reportKind) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("usage_minutes", usageMinutes);
        if (rawMinutes != null) {
            properties.put("usage_clamped", true);
            properties.put("usage_raw_minutes", rawMinutes);
        }
        properties.put("report_kind", reportKind);
        properties.put("mod_version", Metadata.VERSION);
        properties.put("os_name", system.osName());
        properties.put("memory_mb", system.memoryMb());
        properties.put("java_version", system.javaVersion());
        properties.put("cpu_arch", system.cpuArch());
        properties.put("cpu_cores", system.cpuCores());
        properties.put("locale", system.locale());
        properties.put("is_first_launch", firstLaunch);
        properties.put("build_channel", Metadata.BUILD_CHANNEL);
        return properties;
    }

    static Map<String, Object> buildCrashProperties(
            Throwable throwable,
            SystemSnapshot system) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("error_type", throwable.getClass().getSimpleName());
        properties.put("error_fingerprint", computeErrorFingerprint(throwable));
        properties.put("mod_version", Metadata.VERSION);
        properties.put("java_version", system.javaVersion());
        properties.put("os_name", system.osName());
        properties.put("cpu_arch", system.cpuArch());
        properties.put("build_channel", Metadata.BUILD_CHANNEL);
        return properties;
    }

    /// Builds a privacy-safe PostHog Error Tracking `$exception` payload.
    ///
    /// <p>Raw exception messages and stack traces are never sent. The exception
    /// type, message, frame file names, and fingerprint are all derived from
    /// normalized values so user directories and line-number shifts do not leak
    /// or fragment issues.</p>
    static Map<String, Object> buildExceptionProperties(
            Throwable throwable,
            SystemSnapshot system) {
        Map<String, Object> properties = new LinkedHashMap<>(buildCrashProperties(throwable, system));
        properties.put("$exception_list", buildExceptionList(throwable));
        properties.put("$exception_fingerprint", properties.get("error_fingerprint"));
        properties.put("$exception_level", "fatal");
        return properties;
    }

    /// Builds `$exception_list` entries for the throwable and its cause chain.
    ///
    /// <p>Index `0` is the outermost caught exception and causes follow in
    /// unwrap order, matching PostHog's canonical ordering. The walk is bounded
    /// to {@link #MAX_EXCEPTION_CAUSES} entries and stops on cycles.</p>
    static List<Map<String, Object>> buildExceptionList(Throwable throwable) {
        List<Throwable> chain = collectCauseChain(throwable);
        boolean chained = chain.size() > 1;
        List<Map<String, Object>> list = new ArrayList<>(chain.size());
        for (int index = 0; index < chain.size(); index++) {
            Throwable current = chain.get(index);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("type", current.getClass().getName());
            entry.put("value", sanitizeErrorMessage(current.getMessage()));

            Map<String, Object> mechanism = new LinkedHashMap<>();
            if (index == 0) {
                mechanism.put("type", "generic");
                mechanism.put("handled", false);
                mechanism.put("synthetic", false);
            } else {
                mechanism.put("type", "chained");
                mechanism.put("source", "cause");
                mechanism.put("parent_id", index - 1);
                mechanism.put("synthetic", false);
            }
            if (chained) {
                mechanism.put("exception_id", index);
            }
            entry.put("mechanism", mechanism);

            List<Map<String, Object>> frames = buildSafeStackFrames(current);
            if (!frames.isEmpty()) {
                Map<String, Object> stacktrace = new LinkedHashMap<>();
                stacktrace.put("type", "raw");
                stacktrace.put("frames", frames);
                entry.put("stacktrace", stacktrace);
            }
            list.add(entry);
        }
        return list;
    }

    /// Walks `getCause()` from outermost to root, stopping on cycles and bounds.
    private static List<Throwable> collectCauseChain(Throwable throwable) {
        List<Throwable> chain = new ArrayList<>(4);
        Throwable current = throwable;
        while (current != null && chain.size() < MAX_EXCEPTION_CAUSES) {
            boolean seen = false;
            for (Throwable existing : chain) {
                if (existing == current) {
                    seen = true;
                    break;
                }
            }
            if (seen) {
                break;
            }
            chain.add(current);
            Throwable cause;
            try {
                cause = current.getCause();
            } catch (Throwable ignored) {
                cause = null;
            }
            current = cause == current ? null : cause;
        }
        return chain;
    }

    /// Converts stack frames into safe Error Tracking frames without paths or line numbers.
    static List<Map<String, Object>> buildSafeStackFrames(Throwable throwable) {
        StackTraceElement[] trace = throwable.getStackTrace();
        List<Map<String, Object>> frames = new ArrayList<>(Math.min(trace.length, MAX_EXCEPTION_FRAMES));
        for (StackTraceElement element : trace) {
            if (frames.size() >= MAX_EXCEPTION_FRAMES) {
                break;
            }
            if (element == null) {
                continue;
            }
            String className = element.getClassName();
            if (className == null || className.isBlank()) {
                continue;
            }
            String methodName = element.getMethodName();
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("module", className);
            frame.put("function", methodName == null ? "<unknown>" : methodName);
            String fileName = sanitizeFileName(element.getFileName());
            if (!fileName.isEmpty()) {
                frame.put("filename", fileName);
            }
            frame.put("platform", "java");
            frame.put("in_app", isInAppFrame(className));
            frames.add(frame);
        }
        return frames;
    }

    /// Computes a stable fingerprint from the exception chain and frame signatures.
    ///
    /// <p>Only fully-qualified class and method names are included for app frames;
    /// line numbers and file paths are excluded so the same error maps to the same
    /// fingerprint across builds and machines. When no Xenon app frame exists,
    /// the cause chain's safe frame signatures (and sanitized messages as a final
    /// fallback) keep wrapped exceptions from collapsing together.</p>
    static String computeErrorFingerprint(Throwable throwable) {
        List<Throwable> chain = collectCauseChain(throwable);
        boolean hasBusinessFrames = false;
        for (Throwable item : chain) {
            if (hasInAppFrames(item)) {
                hasBusinessFrames = true;
                break;
            }
        }

        StringBuilder canonical = new StringBuilder();
        int includedFrames = 0;
        for (int index = 0; index < chain.size(); index++) {
            Throwable item = chain.get(index);
            if (index > 0) {
                canonical.append("\n-> ");
            }
            canonical.append(item.getClass().getName());
            if (includedFrames >= MAX_FINGERPRINT_FRAMES) {
                continue;
            }
            for (StackTraceElement frame : item.getStackTrace()) {
                if (includedFrames >= MAX_FINGERPRINT_FRAMES) {
                    break;
                }
                if (frame == null) {
                    continue;
                }
                String className = frame.getClassName();
                if (className == null || className.isBlank()) {
                    continue;
                }
                if (hasBusinessFrames && !isInAppFrame(className)) {
                    continue;
                }
                canonical.append('\n')
                        .append(className)
                        .append('#')
                        .append(frame.getMethodName());
                includedFrames++;
            }
        }
        if (!hasBusinessFrames) {
            for (Throwable item : chain) {
                String message = sanitizeErrorMessage(item.getMessage());
                canonical.append('\n').append(message.isEmpty() ? "<no-message>" : message);
            }
        }
        return HASHED_ID_PREFIX + sha256Hex(canonical.toString());
    }

    /// Returns whether a throwable's stack contains any Xenon app frame.
    private static boolean hasInAppFrames(Throwable throwable) {
        for (StackTraceElement frame : throwable.getStackTrace()) {
            if (frame != null && isInAppFrame(frame.getClassName())) {
                return true;
            }
        }
        return false;
    }

    /// Returns whether a class belongs to Xenon's own business code.
    private static boolean isInAppFrame(@Nullable String className) {
        return className != null
                && (className.equals("determination.xenon")
                || className.startsWith("determination.xenon."));
    }

    /// Normalizes and redacts message spans while preserving diagnostic context.
    ///
    /// <p>Reporting-first tradeoff: path/URL redaction is span-based rather than
    /// whole-message truncation. Quoted paths, URLs, and `file:/` / `file://`
    /// URIs have clear delimiters; unquoted path scanning is linear and stops at
    /// the path's final non-space component so trailing prose, line numbers, and
    /// identifiers stay useful in crash reports. Directory segments may still
    /// contain spaces when the following token looks like a path continuation.
    /// For non-URI paths, one final space-separated token at end-of-message is
    /// consumed when the path looks like a directory prefix (for example
    /// `C:\Users\John Doe`), while space-containing components followed by more
    /// prose (for example `D:\dir\my file.txt now`) remain best-effort and can
    /// leave the suffix visible.</p>
    ///
    /// <p>Raw input is bounded before regex processing to keep adversarial
    /// many-segment paths from exhausting the regex engine stack; the scanner
    /// itself is linear and never recurses.</p>
    static String sanitizeErrorMessage(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String bounded = truncateAtCodePointBoundary(raw, MAX_RAW_EXCEPTION_MESSAGE_LENGTH);
        String value = CONTROL_OR_WHITESPACE_PATTERN.matcher(bounded).replaceAll(" ").trim();
        value = QUOTED_URL_PATTERN.matcher(value).replaceAll("<url>");
        value = QUOTED_PATH_PATTERN.matcher(value).replaceAll("<path>");
        value = redactPathsAndUrls(value);
        String userHome = System.getProperty("user.home", "");
        if (userHome.length() > 1) {
            value = value.replace(userHome, "<home>");
        }
        if (value.length() > MAX_EXCEPTION_MESSAGE_LENGTH) {
            value = truncateAtCodePointBoundary(value, MAX_EXCEPTION_MESSAGE_LENGTH) + "...";
        }
        return value;
    }

    /// Linearly scans and redacts URLs and path spans without regex recursion.
    private static String redactPathsAndUrls(String value) {
        int length = value.length();
        StringBuilder out = new StringBuilder(length);
        int index = 0;
        while (index < length) {
            int uriEnd = matchUriEnd(value, index);
            if (uriEnd > index) {
                out.append("<url>");
                index = uriEnd;
                continue;
            }
            int pathEnd = matchPathEnd(value, index);
            if (pathEnd > index) {
                out.append("<path>");
                index = pathEnd;
                continue;
            }
            out.append(value.charAt(index));
            index++;
        }
        return out.toString();
    }

    /// Returns the end of a `scheme://` URI or `file:/` URI starting at `start`, or `-1`.
    private static int matchUriEnd(String value, int start) {
        int length = value.length();
        if (!isAsciiLetter(value.charAt(start))) {
            return -1;
        }
        int cursor = start + 1;
        while (cursor < length && isSchemeChar(value.charAt(cursor))) {
            cursor++;
        }
        if (cursor >= length || value.charAt(cursor) != ':') {
            return -1;
        }
        if (isFileScheme(value, start, cursor)) {
            if (cursor + 1 >= length) {
                return -1;
            }
            char afterColon = value.charAt(cursor + 1);
            if (afterColon != '/' && afterColon != '\\') {
                return -1;
            }
            return trimUriEnd(value, start, scanPathToken(value, start, false));
        }
        if (cursor + 2 >= length
                || value.charAt(cursor + 1) != '/'
                || value.charAt(cursor + 2) != '/') {
            return -1;
        }
        int authorityStart = cursor + 3;
        int end = authorityStart;
        while (end < length && !isUriTerminator(value.charAt(end))) {
            end++;
        }
        return trimUriEnd(value, authorityStart, end);
    }

    private static boolean isFileScheme(String value, int start, int colonIndex) {
        return colonIndex - start == 4
                && value.regionMatches(true, start, "file", 0, 4);
    }

    private static boolean isSchemeChar(char ch) {
        return isAsciiLetter(ch) || (ch >= '0' && ch <= '9') || ch == '+' || ch == '-' || ch == '.';
    }

    private static boolean isUriTerminator(char ch) {
        return Character.isWhitespace(ch)
                || ch == '"' || ch == '\''
                || ch == '<' || ch == '>'
                || ch == ')' || ch == ']' || ch == '}'
                || ch == ',' || ch == ';';
    }

    /// Trims sentence punctuation from a URI span while preserving it in output.
    private static int trimUriEnd(String value, int minEnd, int end) {
        while (end > minEnd && isUriTrailingPunctuation(value.charAt(end - 1))) {
            end--;
        }
        return end > minEnd ? end : -1;
    }

    private static boolean isUriTrailingPunctuation(char ch) {
        return ch == '.' || ch == ',' || ch == ';' || ch == ':' || ch == '!'
                || ch == '?' || ch == ')' || ch == ']' || ch == '}';
    }

    /// Returns the end of a Windows drive, UNC, Unix absolute, or file URI path span.
    private static int matchPathEnd(String value, int start) {
        int length = value.length();
        char ch = value.charAt(start);

        if (isWindowsDrivePathStart(value, start)) {
            return scanPathToken(value, start, true);
        }

        if (ch == '\\' && start + 2 < length
                && value.charAt(start + 1) == '\\'
                && value.charAt(start + 2) != '\\'
                && !isPathTokenTerminator(value.charAt(start + 2))) {
            return scanPathToken(value, start, true);
        }

        if (ch == '/') {
            if (start + 1 >= length) {
                return -1;
            }
            char next = value.charAt(start + 1);
            if (isPathTokenTerminator(next) || next == '/') {
                return -1;
            }
            if (start > 0 && isBlockedUnixPathPredecessor(value.charAt(start - 1))) {
                return -1;
            }
            return scanPathToken(value, start, true);
        }

        return -1;
    }

    private static boolean isWindowsDrivePathStart(String value, int start) {
        if (start + 2 >= value.length()) {
            return false;
        }
        if (!isAsciiLetter(value.charAt(start))
                || value.charAt(start + 1) != ':'
                || (value.charAt(start + 2) != '\\' && value.charAt(start + 2) != '/')) {
            return false;
        }
        return start == 0 || !isWordChar(value.charAt(start - 1));
    }

    private static boolean isBlockedUnixPathPredecessor(char previous) {
        return isWordChar(previous) || previous == ':' || previous == '/' || previous == '<';
    }

    private static boolean isWordChar(char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_';
    }

    private static boolean isAsciiLetter(char ch) {
        return (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z');
    }

    /// Scans one path-like token plus continuation tokens that contain a separator.
    ///
    /// <p>When `extendFinalComponent` is enabled and a single trailing token
    /// reaches end-of-message after a directory-looking path, it is treated as a
    /// space-containing final component (for example `C:\\Users\\John Doe`).
    /// Trailing prose with multiple words (for example `D:\\a\\b while saving`)
    /// remains outside the redacted span.</p>
    private static int scanPathToken(String value, int start, boolean extendFinalComponent) {
        int length = value.length();
        int end = start;
        while (end < length && !isPathTokenTerminator(value.charAt(end))) {
            end++;
        }
        while (end < length && value.charAt(end) == ' ') {
            int nextStart = end + 1;
            if (nextStart >= length || isPathTokenTerminator(value.charAt(nextStart))) {
                break;
            }
            int nextEnd = nextStart;
            while (nextEnd < length && !isPathTokenTerminator(value.charAt(nextEnd))) {
                nextEnd++;
            }
            String nextToken = value.substring(nextStart, nextEnd);
            if (nextToken.indexOf('/') >= 0 || nextToken.indexOf('\\') >= 0) {
                end = nextEnd;
                continue;
            }
            if (extendFinalComponent
                    && nextEnd == length
                    && canBeSpaceContainingFinalComponent(value, start, end)) {
                end = nextEnd;
            }
            break;
        }
        return end;
    }

    /// Conservative check that the path so far looks like a directory prefix
    /// whose last segment could continue across one trailing space-separated token.
    private static boolean canBeSpaceContainingFinalComponent(String value, int pathStart, int tokenEnd) {
        String token = value.substring(pathStart, tokenEnd);
        int lastSeparator = Math.max(token.lastIndexOf('/'), token.lastIndexOf('\\'));
        if (lastSeparator <= 0) {
            return false;
        }
        String lastSegment = token.substring(lastSeparator + 1);
        return !lastSegment.isEmpty() && lastSegment.indexOf('.') < 0;
    }

    private static boolean isPathTokenTerminator(char ch) {
        return Character.isWhitespace(ch)
                || ch == '"' || ch == '\''
                || ch == '<' || ch == '>'
                || ch == '|' || ch == ';' || ch == ','
                || ch == ')' || ch == ']' || ch == '}';
    }

    /// Truncates a string without splitting a UTF-16 surrogate pair.
    private static String truncateAtCodePointBoundary(String value, int maxLength) {
        if (value.length() <= maxLength) {
            return value;
        }
        int end = maxLength;
        if (end > 0 && Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end);
    }

    /// Keeps only the basename of a stack frame source file.
    static String sanitizeFileName(@Nullable String fileName) {
        if (fileName == null) {
            return "";
        }
        int slash = Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf('\\'));
        String base = slash >= 0 ? fileName.substring(slash + 1) : fileName;
        if (base.length() > 255) {
            base = truncateAtCodePointBoundary(base, 255);
        }
        return base;
    }

    /// Captures crash telemetry with reporting-first delivery guarantees.
    ///
    /// <p>The rich Error Tracking `$exception` event is emitted first and the
    /// legacy `xenon_crash` event follows for dashboard compatibility. Payload
    /// construction and capture for each event are isolated so a failure in one
    /// never prevents the other, and {@link AnalyticsClient#flush()} always runs
    /// in a `finally` block so queued crash data is sent before process exit.</p>
    static void captureCrashWithClient(
            AnalyticsClient local,
            Throwable throwable,
            String installId,
            SystemSnapshot system) {
        try {
            try {
                local.capture(installId, EVENT_EXCEPTION, buildExceptionProperties(throwable, system));
            } catch (Throwable ex) {
                LOG.warning("[Xenon/PostHog] exception event capture failed", ex);
            }
            try {
                local.capture(installId, EVENT_CRASH, buildCrashProperties(throwable, system));
            } catch (Throwable ex) {
                LOG.warning("[Xenon/PostHog] crash event capture failed", ex);
            }
        } finally {
            local.flush();
        }
    }

    private static String resolveInstallId() {
        try {
            GlobalConfig config = ConfigHolder.globalConfig();
            String existing = config.getAnalyticsInstallId();
            if (!StringUtils.isBlank(existing)) {
                String hashed = hashAnalyticsId(existing.trim());
                // Older builds stored the raw UUID; rewrite it so the config stops holding one.
                if (!hashed.equals(existing)) {
                    config.setAnalyticsInstallId(hashed);
                }
                return hashed;
            }
            String hashed = hashAnalyticsId(UUID.randomUUID().toString());
            config.setAnalyticsInstallId(hashed);
            return hashed;
        } catch (IllegalStateException ex) {
            return "anonymous";
        }
    }

    static String normalizeCpuArch(@Nullable String raw) {
        if (raw == null) {
            return "unknown";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64", "x64", "x8664", "intel64" -> "x64";
            case "x86", "i386", "i486", "i586", "i686", "ia32", "x32" -> "x86";
            case "aarch64", "arm64" -> "arm64";
            case "arm", "arm32" -> "arm32";
            default -> {
                Architecture arch = Architecture.parseArchName(raw);
                yield switch (arch) {
                        case X86_64 -> "x64";
                        case X86, IA32 -> "x86";
                        case ARM64 -> "arm64";
                        case ARM32 -> "arm32";
                        case UNKNOWN -> raw.trim().isEmpty() ? "unknown" : raw.trim();
                        default -> arch.getCheckedName();
                    };
            }
        };
    }

    static void setClientFactoryForTesting(AnalyticsClientFactory factory) {
        synchronized (LOCK) {
            clientFactory = factory;
        }
    }

    static void setClockForTesting(Clock value) {
        synchronized (LOCK) {
            clock = value;
        }
    }

    static void resetForTesting() {
        synchronized (LOCK) {
            shutdown();
            clock = Clock.systemUTC();
            clientFactory = SdkAnalyticsClient::new;
            enabledLogWritten = false;
        }
    }

    /// Minimal client surface used by the launcher analytics facade.
    interface AnalyticsClient {
        /// Captures one event with properties.
        void capture(String distinctId, String event, Map<String, Object> properties);

        /// Flushes queued events.
        void flush();

        /// Flushes and closes the client.
        void close();
    }

    /// Factory for analytics clients; overridable in tests.
    interface AnalyticsClientFactory {
        /// Creates a client for the given API key.
        AnalyticsClient create(String apiKey);
    }

    private static final class SdkAnalyticsClient implements AnalyticsClient {
        private final PostHogInterface delegate;

        private SdkAnalyticsClient(String apiKey) {
            PostHogConfig config = PostHogConfig.builder(apiKey)
                    .host(HOST)
                    .sendFeatureFlagEvent(false)
                    .preloadFeatureFlags(false)
                    .build();
            delegate = PostHog.with(config);
        }

        @Override
        public void capture(String distinctId, String event, Map<String, Object> properties) {
            delegate.capture(distinctId, event, PostHogCaptureOptions.builder()
                    .properties(properties)
                    .build());
        }

        @Override
        public void flush() {
            delegate.flush();
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    /// Monotonic session reporter that tracks the last successfully queued usage event.
    static final class SessionTimer {
        private Instant lastReportedAt;

        /// Creates a timer starting at the current launcher start time.
        SessionTimer(Instant startedAt) {
            this.lastReportedAt = startedAt;
        }

        /// Returns true when the regular report interval has elapsed.
        boolean isDue(Instant now, Duration interval) {
            return !Duration.between(lastReportedAt, now).minus(interval).isNegative();
        }

        /// Returns elapsed minutes since the last successful usage event.
        double elapsedMinutes(Instant now) {
            return Duration.between(lastReportedAt, now).toMillis() / 1000.0D / 60.0D;
        }

        /// Advances the last-report marker.
        void markReported(Instant now) {
            lastReportedAt = now;
        }
    }

    /// System context attached to every analytics event.
    record SystemSnapshot(
            String osName,
            int memoryMb,
            String javaVersion,
            String cpuArch,
            int cpuCores,
            String locale) {

        /// Reads the current system context through Xenon's platform helpers.
        static SystemSnapshot current() {
            long totalMemory = SystemInfo.getTotalMemorySize();
            int memoryMb = totalMemory <= 0
                    ? 0
                    : (int) Math.min(Integer.MAX_VALUE, Math.round(DataSizeUnit.MEGABYTES.convertFromBytes(totalMemory)));
            CentralProcessor processor = SystemInfo.getCentralProcessor();
            CentralProcessor.Cores cores = processor == null ? null : processor.getCores();
            int logicalCores = cores != null && cores.logical > 0
                    ? cores.logical
                    : Runtime.getRuntime().availableProcessors();
            String osName = OperatingSystem.OS_RELEASE_PRETTY_NAME == null
                    ? OperatingSystem.SYSTEM_NAME
                    : OperatingSystem.OS_RELEASE_PRETTY_NAME;
            return new SystemSnapshot(
                    osName,
                    memoryMb,
                    System.getProperty("java.version", "unknown"),
                    normalizeCpuArch(System.getProperty("os.arch")),
                    logicalCores,
                    Locale.getDefault().toString());
        }
    }
}
