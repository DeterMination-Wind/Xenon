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

import determination.xenon.setting.ConfigHolder;
import determination.xenon.setting.GlobalConfig;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/// Tests for Xenon's PostHog event construction and reporting timing.
public final class XenonAnalyticsTest {

    /// CPU architecture labels are normalized for dashboard readability.
    @Test
    public void normalizeCpuArch() {
        assertEquals("x64", XenonAnalytics.normalizeCpuArch("amd64"));
        assertEquals("x64", XenonAnalytics.normalizeCpuArch("x86_64"));
        assertEquals("arm64", XenonAnalytics.normalizeCpuArch("aarch64"));
        assertEquals("arm32", XenonAnalytics.normalizeCpuArch("arm"));
        assertEquals("x86", XenonAnalytics.normalizeCpuArch("i386"));
    }

    /// Raw player/install identifiers are replaced by a stable local SHA-256 digest.
    @Test
    public void hashesAnalyticsIdentifiers() {
        String expected = "sha256:b28f21b0bdbd3fab882a57f606ca6cc3a3d066f66cecc31af2c65c96748e7bad";
        assertEquals(expected, XenonAnalytics.hashAnalyticsId("fz1DETuNXJI="));
        assertEquals(expected, XenonAnalytics.hashAnalyticsId(expected),
                "an already hashed id must not be hashed twice");
        assertEquals("", XenonAnalytics.hashAnalyticsId(""));
        assertTrue(XenonAnalytics.hashAnalyticsId("A").startsWith(XenonAnalytics.HASHED_ID_PREFIX));
        assertFalse(XenonAnalytics.hashAnalyticsId("A").contains("A"));
    }

    /// The session timer becomes due on the ten-minute boundary and reports only deltas.
    @Test
    public void sessionTimerReportsTenMinuteDeltas() {
        Instant start = Instant.parse("2026-07-06T00:00:00Z");
        XenonAnalytics.SessionTimer timer = new XenonAnalytics.SessionTimer(start);

        assertFalse(timer.isDue(start.plus(Duration.ofMinutes(9)).plusSeconds(59), XenonAnalytics.REPORT_INTERVAL));
        assertTrue(timer.isDue(start.plus(Duration.ofMinutes(10)), XenonAnalytics.REPORT_INTERVAL));
        assertEquals(10.0D, timer.elapsedMinutes(start.plus(Duration.ofMinutes(10))), 0.0001D);

        timer.markReported(start.plus(Duration.ofMinutes(10)));
        assertEquals(2.0D, timer.elapsedMinutes(start.plus(Duration.ofMinutes(12))), 0.0001D);
    }

    /// Fresh installations must not report telemetry without opting in.
    @Test
    public void analyticsDefaultsToOff() {
        assertFalse(new GlobalConfig().isAnalyticsEnabled());
    }

    /// Usage events have no game identity fields.
    @Test
    public void usagePropertiesOmitPlayerFields() {
        XenonAnalytics.SystemSnapshot system = new XenonAnalytics.SystemSnapshot(
                "Windows 11", 32768, "21.0.3", "x64", 16, "zh_CN");

        Map<String, Object> properties = XenonAnalytics.buildUsageProperties(10.5D, null, true, system);

        assertEquals("xenon_event", XenonAnalytics.EVENT_USAGE);
        assertFalse(properties.containsKey("player_id"));
        assertFalse(properties.containsKey("player_name"));
        assertFalse(properties.containsKey("player_nickname"));
        assertEquals(10.5D, properties.get("usage_minutes"));
        assertEquals("interval", properties.get("report_kind"));
        assertEquals(true, properties.get("is_first_launch"));
        assertFalse(properties.containsKey("usage_clamped"));
        assertFalse(properties.containsKey("usage_raw_minutes"));
    }

    /// Shutdown usage reports are tagged separately from periodic interval reports.
    @Test
    public void usagePropertiesMarkShutdownReports() {
        XenonAnalytics.SystemSnapshot system = new XenonAnalytics.SystemSnapshot(
                "Windows 11", 32768, "21.0.3", "x64", 16, "zh_CN");
        Map<String, Object> properties = XenonAnalytics.buildUsageProperties(
                12.0D, null, false, system, "shutdown");
        assertEquals("shutdown", properties.get("report_kind"));
    }

    /// Error events must not forward arbitrary exception messages, paths or player data.
    @Test
    public void crashPropertiesOmitSensitiveData() {
        XenonAnalytics.SystemSnapshot system = new XenonAnalytics.SystemSnapshot(
                "Linux", 8192, "17.0.12", "arm64", 8, "en_US");
        RuntimeException throwable = new RuntimeException("boom");

        Map<String, Object> properties = XenonAnalytics.buildCrashProperties(
                throwable, system);

        assertFalse(properties.containsKey("error_message"));
        assertEquals("RuntimeException", properties.get("error_type"));
        assertTrue(((String) properties.get("error_fingerprint")).startsWith(XenonAnalytics.HASHED_ID_PREFIX));
        assertFalse(properties.containsKey("stack_trace"));
        assertFalse(properties.containsKey("player_id"));
        assertFalse(properties.containsKey("player_name"));
        assertFalse(properties.containsKey("thread_name"));
    }

    /// Error Tracking events expose a sanitized exception shape without leaking paths.
    @Test
    @SuppressWarnings("unchecked")
    public void exceptionPropertiesIncludeSanitizedShape() {
        XenonAnalytics.SystemSnapshot system = new XenonAnalytics.SystemSnapshot(
                "Windows 11", 16384, "21.0.3", "x64", 16, "zh_CN");
        IllegalStateException throwable = new IllegalStateException(
                "failed to read \"D:\\Users\\Alice\\secret\\world.msav\" at C:\\Users\\Alice\\data");
        throwable.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("determination.xenon.mindustry.SaveService", "load",
                        "C:\\Users\\Alice\\src\\SaveService.java", 42),
                new StackTraceElement("java.nio.file.Files", "readAllBytes",
                        "/home/alice/jdk/Files.java", 7)
        });

        Map<String, Object> properties = XenonAnalytics.buildExceptionProperties(throwable, system);

        assertEquals("$exception", XenonAnalytics.EVENT_EXCEPTION);
        List<Map<String, Object>> exceptionList =
                (List<Map<String, Object>>) properties.get("$exception_list");
        assertEquals(1, exceptionList.size());
        Map<String, Object> exception = exceptionList.get(0);
        assertEquals("java.lang.IllegalStateException", exception.get("type"));
        String value = (String) exception.get("value");
        assertFalse(value.contains("C:\\"));
        assertFalse(value.contains("/home/"));
        assertFalse(value.contains("Alice"));
        assertTrue(value.contains("<path>"));

        List<Map<String, Object>> frames =
                (List<Map<String, Object>>) ((Map<String, Object>) exception.get("stacktrace")).get("frames");
        assertEquals(2, frames.size());
        assertEquals("determination.xenon.mindustry.SaveService", frames.get(0).get("module"));
        assertEquals("load", frames.get(0).get("function"));
        assertEquals("SaveService.java", frames.get(0).get("filename"));
        assertEquals(true, frames.get(0).get("in_app"));
        assertEquals("java.nio.file.Files", frames.get(1).get("module"));
        assertEquals("readAllBytes", frames.get(1).get("function"));
        assertEquals("Files.java", frames.get(1).get("filename"));
        assertEquals(false, frames.get(1).get("in_app"));

        String fingerprint = (String) properties.get("error_fingerprint");
        assertEquals(fingerprint, properties.get("$exception_fingerprint"));
        assertFalse(properties.containsKey("error_message"));
        assertFalse(properties.containsKey("stack_trace"));
        assertFalse(properties.containsKey("thread_name"));
    }

    /// Message sanitizer must redact paths with spaces, URLs, and file URIs
    /// while preserving trailing diagnostic prose and numbers.
    @Test
    public void sanitizeErrorMessageRedactsPathsWithSpacesAndUrls() {
        String windowsWithSpaces = XenonAnalytics.sanitizeErrorMessage(
                "failed to read D:\\My Folder\\Alice\\world.msav while saving config");
        assertEquals("failed to read <path> while saving config", windowsWithSpaces);

        String windowsBrief = XenonAnalytics.sanitizeErrorMessage(
                "failed to read D:\\a\\b while saving config");
        assertEquals("failed to read <path> while saving config", windowsBrief);

        String programFiles = XenonAnalytics.sanitizeErrorMessage(
                "missing C:\\Program Files\\App\\secret.txt failed at line 42");
        assertEquals("missing <path> failed at line 42", programFiles);

        String unixWithSpaces = XenonAnalytics.sanitizeErrorMessage(
                "denied /home/alice/My Documents/secret failed at line 42");
        assertEquals("denied <path> failed at line 42", unixWithSpaces);

        String uncWithSpaces = XenonAnalytics.sanitizeErrorMessage(
                "copy \\\\server\\share\\My Folder\\secret.txt failed at line 7");
        assertEquals("copy <path> failed at line 7", uncWithSpaces);

        String https = XenonAnalytics.sanitizeErrorMessage(
                "GET https://host/user/secret failed");
        assertEquals("GET <url> failed", https);

        String fileUri = XenonAnalytics.sanitizeErrorMessage(
                "cannot open file:///home/alice/My Documents/foo.txt while syncing");
        assertEquals("cannot open <url> while syncing", fileUri);

        String normal = XenonAnalytics.sanitizeErrorMessage(
                "unexpected end of input at line 12");
        assertEquals("unexpected end of input at line 12", normal);
    }

    /// Edge cases keep punctuation, handle single-segment Unix paths, quoted URLs,
    /// and file URIs without swallowing unrelated prose.
    @Test
    public void sanitizeErrorMessageHandlesEdgeCases() {
        assertEquals("inspect <path> now",
                XenonAnalytics.sanitizeErrorMessage("inspect /tmp now"));
        assertEquals("see (<url>) ok",
                XenonAnalytics.sanitizeErrorMessage("see (https://x.test/a/b) ok"));
        assertEquals("cannot open <url> while reading a/b now",
                XenonAnalytics.sanitizeErrorMessage("cannot open file:///home/alice/foo while reading a/b now"));
        assertEquals("<url>",
                XenonAnalytics.sanitizeErrorMessage("\"https://x.test/a/b\""));
        assertEquals("cannot open <url> now",
                XenonAnalytics.sanitizeErrorMessage("cannot open file:/home/alice/secret.txt now"));
        assertEquals("<url>",
                XenonAnalytics.sanitizeErrorMessage("file:/C:/Users/Alice/x"));
        assertEquals("<url>",
                XenonAnalytics.sanitizeErrorMessage("\"file:/home/alice/secret.txt\""));
        assertEquals("see <url>. done",
                XenonAnalytics.sanitizeErrorMessage("see https://x.test/a/b. done"));

        assertEquals("it's a/b and it's fine",
                XenonAnalytics.sanitizeErrorMessage("it's a/b and it's fine"));
        assertEquals("<path>",
                XenonAnalytics.sanitizeErrorMessage("'D:\\My Folder\\a.msav'"));
        assertEquals("<path>",
                XenonAnalytics.sanitizeErrorMessage("'a/b.txt'"));

        assertEquals("failed at <path>",
                XenonAnalytics.sanitizeErrorMessage("failed at C:\\Users\\John Doe"));
        assertEquals("cannot read <path>",
                XenonAnalytics.sanitizeErrorMessage("cannot read /home/alice/John Doe"));
        assertEquals("failed to read <path> while saving",
                XenonAnalytics.sanitizeErrorMessage("failed to read D:\\a\\b while saving"));
        assertEquals("failed to read <path>",
                XenonAnalytics.sanitizeErrorMessage("failed to read D:\\dir\\my file.txt"));
        assertEquals("failed to read <path> file.txt now",
                XenonAnalytics.sanitizeErrorMessage("failed to read D:\\dir\\my file.txt now"));
    }

    /// Adversarial long many-segment paths and raw-cap surrogates never overflow.
    @Test
    public void sanitizeErrorMessageIsLinearAndSurrogateSafeForLongInputs() {
        assertTimeout(Duration.ofSeconds(2), () -> {
            assertEquals("<path>", XenonAnalytics.sanitizeErrorMessage(
                    "C:\\" + "a\\".repeat(2000) + "x"));
            assertEquals("<path>", XenonAnalytics.sanitizeErrorMessage(
                    "/" + "a/".repeat(5000) + "x"));
            assertEquals("<url>", XenonAnalytics.sanitizeErrorMessage(
                    "file:///" + "a/".repeat(2000) + "x"));
        });

        String raw = "a".repeat(XenonAnalytics.MAX_RAW_EXCEPTION_MESSAGE_LENGTH - 1)
                + "\uD83D\uDE00"
                + " tail";
        String sanitized = XenonAnalytics.sanitizeErrorMessage(raw);
        assertFalse(hasLoneSurrogate(sanitized));
        assertTrue(sanitized.length() <= XenonAnalytics.MAX_EXCEPTION_MESSAGE_LENGTH + 3);
    }

    private static boolean hasLoneSurrogate(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    return true;
                }
                i++;
            } else if (Character.isLowSurrogate(ch)) {
                return true;
            }
        }
        return false;
    }

    /// Chained exceptions are emitted outermost-first with chained mechanism metadata.
    @Test
    @SuppressWarnings("unchecked")
    public void exceptionListIncludesCauseChain() {
        IllegalStateException outer = new IllegalStateException("outer failed",
                new IllegalArgumentException("inner failed"));
        outer.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("determination.xenon.Launcher", "run", "Launcher.java", 10)
        });
        outer.getCause().setStackTrace(new StackTraceElement[]{
                new StackTraceElement("determination.xenon.SaveService", "load", "SaveService.java", 20)
        });

        List<Map<String, Object>> list = XenonAnalytics.buildExceptionList(outer);

        assertEquals(2, list.size());
        assertEquals("java.lang.IllegalStateException", list.get(0).get("type"));
        assertEquals("java.lang.IllegalArgumentException", list.get(1).get("type"));
        Map<String, Object> outerMechanism = (Map<String, Object>) list.get(0).get("mechanism");
        assertEquals("generic", outerMechanism.get("type"));
        assertEquals(0, outerMechanism.get("exception_id"));
        Map<String, Object> causeMechanism = (Map<String, Object>) list.get(1).get("mechanism");
        assertEquals("chained", causeMechanism.get("type"));
        assertEquals("cause", causeMechanism.get("source"));
        assertEquals(0, causeMechanism.get("parent_id"));
        assertEquals(1, causeMechanism.get("exception_id"));
    }

    /// Cause-chain traversal is bounded even for deeply nested wrappers.
    @Test
    public void exceptionListIsBoundedForDeepCauseChains() {
        Throwable throwable = new IllegalStateException("root");
        for (int i = 0; i < 15; i++) {
            throwable = new RuntimeException("wrap-" + i, throwable);
        }
        List<Map<String, Object>> list = XenonAnalytics.buildExceptionList(throwable);
        assertEquals(XenonAnalytics.MAX_EXCEPTION_CAUSES, list.size());
    }

    /// Null-message wrappers without app frames stay distinguishable and path-stable.
    @Test
    public void wrapperFingerprintsDoNotCollapseWithoutAppFrames() {
        RuntimeException first = wrapWithNonAppStack(
                new IllegalArgumentException("cause-a"), 10, "C:\\Users\\Alice\\Outer.java", 20);
        RuntimeException sameShifted = wrapWithNonAppStack(
                new IllegalArgumentException("cause-a"), 99, "/tmp/user/Outer.java", 200);
        RuntimeException differentCause = wrapWithNonAppStack(
                new NullPointerException("cause-b"), 10, "C:\\Users\\Alice\\Outer.java", 20);

        String fingerprint = XenonAnalytics.computeErrorFingerprint(first);
        assertEquals(fingerprint, XenonAnalytics.computeErrorFingerprint(sameShifted));
        assertNotEquals(fingerprint, XenonAnalytics.computeErrorFingerprint(differentCause));
    }

    private static RuntimeException wrapWithNonAppStack(Throwable cause, int line, String file, int causeLine) {
        RuntimeException outer = new RuntimeException(null, cause);
        outer.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("com.example.Worker", "run", file, line)
        });
        cause.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("com.example.Inner", "work", file, causeLine)
        });
        return outer;
    }

    /// Long messages are truncated without splitting a surrogate pair.
    @Test
    public void sanitizeErrorMessageTruncatesOnCodePointBoundary() {
        String raw = "a".repeat(XenonAnalytics.MAX_EXCEPTION_MESSAGE_LENGTH - 1)
                + "\uD83D\uDE00"
                + "tail";
        String sanitized = XenonAnalytics.sanitizeErrorMessage(raw);
        assertTrue(sanitized.endsWith("..."));
        for (int i = 0; i < sanitized.length(); i++) {
            char ch = sanitized.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                assertTrue(i + 1 < sanitized.length() && Character.isLowSurrogate(sanitized.charAt(i + 1)));
                i++;
            } else {
                assertFalse(Character.isLowSurrogate(ch));
            }
        }
    }

    /// Fingerprints are stable across line-number changes and local path variations.
    @Test
    public void errorFingerprintIsStableAcrossLineAndPathShifts() {
        IllegalStateException first = new IllegalStateException("first message");
        first.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("determination.xenon.mindustry.SaveService", "load",
                        "C:\\Users\\Alice\\SaveService.java", 42),
                new StackTraceElement("determination.xenon.Launcher", "run",
                        "C:\\Users\\Alice\\Launcher.java", 100),
                new StackTraceElement("java.lang.Thread", "run", "Thread.java", 10)
        });
        IllegalStateException second = new IllegalStateException("different message");
        second.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("determination.xenon.mindustry.SaveService", "load",
                        "/opt/user/project/SaveService.java", 77),
                new StackTraceElement("determination.xenon.Launcher", "run",
                        "/opt/user/project/Launcher.java", 250),
                new StackTraceElement("java.lang.Thread", "run", "Thread.java", 99)
        });

        String firstFingerprint = XenonAnalytics.computeErrorFingerprint(first);
        assertEquals(firstFingerprint, XenonAnalytics.computeErrorFingerprint(second));
        assertTrue(firstFingerprint.startsWith(XenonAnalytics.HASHED_ID_PREFIX));
    }

    /// Crash capture emits the primary `$exception` first, then `xenon_crash`, and flushes once.
    @Test
    @SuppressWarnings("unchecked")
    public void crashCaptureFlushesImmediately() {
        FakeClient client = new FakeClient();
        XenonAnalytics.SystemSnapshot system = new XenonAnalytics.SystemSnapshot(
                "macOS 14", 16384, "21.0.3", "arm64", 10, "zh_CN");
        IllegalStateException throwable = new IllegalStateException("failed");

        XenonAnalytics.captureCrashWithClient(client, throwable, "install-1", system);

        assertEquals(2, client.captureCalls);
        assertEquals(1, client.flushCalls);
        assertEquals("install-1", client.distinctId);
        assertEquals(List.of(XenonAnalytics.EVENT_EXCEPTION, XenonAnalytics.EVENT_CRASH), client.events);
        Map<String, Object> crashProperties = client.propertiesByEvent.get(XenonAnalytics.EVENT_CRASH);
        assertFalse(crashProperties.containsKey("error_message"));
        assertFalse(crashProperties.containsKey("stack_trace"));
        Map<String, Object> exceptionProperties = client.propertiesByEvent.get(XenonAnalytics.EVENT_EXCEPTION);
        assertEquals(1, ((List<Map<String, Object>>) exceptionProperties.get("$exception_list")).size());
        assertEquals(exceptionProperties.get("error_fingerprint"),
                exceptionProperties.get("$exception_fingerprint"));
    }

    /// A capture failure on the primary event still attempts `xenon_crash` and flushes.
    @Test
    public void crashCaptureContinuesAfterPrimaryCaptureFailure() {
        FakeClient client = new FakeClient();
        client.failOnEvent = XenonAnalytics.EVENT_EXCEPTION;
        XenonAnalytics.SystemSnapshot system = new XenonAnalytics.SystemSnapshot(
                "Windows 11", 16384, "21.0.3", "x64", 16, "zh_CN");
        IllegalStateException throwable = new IllegalStateException("failed");

        XenonAnalytics.captureCrashWithClient(client, throwable, "install-1", system);

        assertEquals(List.of(XenonAnalytics.EVENT_EXCEPTION, XenonAnalytics.EVENT_CRASH),
                client.attemptedEvents);
        assertEquals(List.of(XenonAnalytics.EVENT_CRASH), client.events);
        assertEquals(1, client.captureCalls);
        assertEquals(1, client.flushCalls);
    }

    /// A payload-build failure in `$exception` still reports `xenon_crash` and flushes.
    @Test
    public void crashCaptureContinuesAfterExceptionPayloadFailure() {
        FakeClient client = new FakeClient();
        XenonAnalytics.SystemSnapshot system = new XenonAnalytics.SystemSnapshot(
                "Windows 11", 16384, "21.0.3", "x64", 16, "zh_CN");
        MessageFailingThrowable throwable = new MessageFailingThrowable();
        throwable.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("determination.xenon.Launcher", "run", "Launcher.java", 10)
        });

        XenonAnalytics.captureCrashWithClient(client, throwable, "install-1", system);

        assertEquals(List.of(XenonAnalytics.EVENT_CRASH), client.attemptedEvents);
        assertEquals(List.of(XenonAnalytics.EVENT_CRASH), client.events);
        assertEquals(1, client.flushCalls);
    }

    /// Disabling analytics while the launcher is running prevents final usage capture on shutdown.
    @Test
    public void disabledAnalyticsSkipsFinalUsageCapture() throws Exception {
        Field globalConfigField = ConfigHolder.class.getDeclaredField("globalConfigInstance");
        globalConfigField.setAccessible(true);
        Object previousGlobalConfig = globalConfigField.get(null);
        String previousApiKey = System.getProperty("xenon.posthog.api_key");

        MutableClock clock = new MutableClock(Instant.parse("2026-07-06T00:00:00Z"));
        FakeClient client = new FakeClient();
        GlobalConfig config = new GlobalConfig();
        config.setAnalyticsEnabled(true);
        config.setAnalyticsInstallId("install-1");

        try {
            globalConfigField.set(null, config);
            System.setProperty("xenon.posthog.api_key", "test-key");
            XenonAnalytics.setClockForTesting(clock);
            XenonAnalytics.setClientFactoryForTesting(apiKey -> client);

            XenonAnalytics.start();
            clock.advance(Duration.ofMinutes(15));
            config.setAnalyticsEnabled(false);
            XenonAnalytics.shutdown();

            assertEquals(0, client.captureCalls);
            assertEquals(0, client.flushCalls);
            assertEquals(1, client.closeCalls);
        } finally {
            XenonAnalytics.resetForTesting();
            globalConfigField.set(null, previousGlobalConfig);
            if (previousApiKey == null) {
                System.clearProperty("xenon.posthog.api_key");
            } else {
                System.setProperty("xenon.posthog.api_key", previousApiKey);
            }
        }
    }

    /// Usage deltas beyond ten hours are clamped and tagged with the raw value.
    @Test
    public void clampsLongUsageReports() throws Exception {
        withFreshGlobalConfig(() -> {
            FakeClient client = new FakeClient();
            MutableClock mutableClock = new MutableClock(Instant.parse("2026-07-06T00:00:00Z"));
            XenonAnalytics.setClockForTesting(mutableClock);
            XenonAnalytics.setClientFactoryForTesting(apiKey -> client);

            XenonAnalytics.start();
            mutableClock.advance(Duration.ofHours(12));
            XenonAnalytics.shutdown();

            assertEquals(1, client.captureCalls);
            assertEquals(XenonAnalytics.MAX_REPORTED_MINUTES,
                    ((Number) client.properties.get("usage_minutes")).doubleValue(), 0.0001D);
            assertEquals(true, client.properties.get("usage_clamped"));
            assertEquals("shutdown", client.properties.get("report_kind"));
            assertEquals(720.0D, ((Number) client.properties.get("usage_raw_minutes")).doubleValue(), 0.0001D);
        });
    }

    /// Absurd usage deltas (system clock jumps) are dropped without an event.
    @Test
    public void discardsAbsurdUsageReports() throws Exception {
        withFreshGlobalConfig(() -> {
            FakeClient client = new FakeClient();
            MutableClock mutableClock = new MutableClock(Instant.parse("2026-07-06T00:00:00Z"));
            XenonAnalytics.setClockForTesting(mutableClock);
            XenonAnalytics.setClientFactoryForTesting(apiKey -> client);

            XenonAnalytics.start();
            mutableClock.advance(Duration.ofDays(365L * 17L));
            XenonAnalytics.shutdown();

            assertEquals(0, client.captureCalls);
            assertEquals(0, client.flushCalls);
        });
    }

    /// Runs {@code body} with an isolated enabled global config and restores the previous state.
    private static void withFreshGlobalConfig(Runnable body) throws Exception {
        Field globalConfigField = ConfigHolder.class.getDeclaredField("globalConfigInstance");
        globalConfigField.setAccessible(true);
        Object previousGlobalConfig = globalConfigField.get(null);
        String previousApiKey = System.getProperty("xenon.posthog.api_key");

        GlobalConfig config = new GlobalConfig();
        config.setAnalyticsEnabled(true);
        config.setAnalyticsInstallId("install-1");

        try {
            globalConfigField.set(null, config);
            System.setProperty("xenon.posthog.api_key", "test-key");
            body.run();
        } finally {
            XenonAnalytics.resetForTesting();
            globalConfigField.set(null, previousGlobalConfig);
            if (previousApiKey == null) {
                System.clearProperty("xenon.posthog.api_key");
            } else {
                System.setProperty("xenon.posthog.api_key", previousApiKey);
            }
        }
    }

    private static final class MessageFailingThrowable extends RuntimeException {
        private MessageFailingThrowable() {
            super("ignored");
        }

        @Override
        public String getMessage() {
            throw new IllegalStateException("simulated message failure");
        }
    }

    private static final class FakeClient implements XenonAnalytics.AnalyticsClient {
        private int captureCalls;
        private int flushCalls;
        private int closeCalls;
        private String distinctId;
        private String event;
        private Map<String, Object> properties = Map.of();
        private String failOnEvent;
        private final List<String> events = new ArrayList<>();
        private final List<String> attemptedEvents = new ArrayList<>();
        private final Map<String, Map<String, Object>> propertiesByEvent = new LinkedHashMap<>();

        @Override
        public void capture(String distinctId, String event, Map<String, Object> properties) {
            attemptedEvents.add(event);
            if (event.equals(failOnEvent)) {
                throw new IllegalStateException("simulated capture failure for " + event);
            }
            captureCalls++;
            this.distinctId = distinctId;
            this.event = event;
            this.properties = properties;
            this.events.add(event);
            this.propertiesByEvent.put(event, properties);
        }

        @Override
        public void flush() {
            flushCalls++;
        }

        @Override
        public void close() {
            closeCalls++;
        }
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }
    }
}
