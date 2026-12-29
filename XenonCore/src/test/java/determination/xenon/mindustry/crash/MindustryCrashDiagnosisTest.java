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

import determination.xenon.mindustry.VersionVariant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MindustryCrashDiagnosisTest {

    @Test
    void ruleSetHasThirteenMindustrySpecificRules() {
        assertEquals(13, MindustryCrashRule.values().length);
    }

    static Stream<Arguments> allRuleSamples() {
        return Stream.of(
                Arguments.of(
                        MindustryCrashRule.JAVA_MODULE_ACCESS,
                        "java.lang.reflect.InaccessibleObjectException: Unable to make field private accessible: module java.base does not \"opens java.lang\""),
                Arguments.of(
                        MindustryCrashRule.VRAM_ATLAS_LIMIT,
                        "arc.util.ArcRuntimeException: Error packing sprites: Image cannot fit in page (GL_OUT_OF_MEMORY)"),
                Arguments.of(
                        MindustryCrashRule.MOD_MISSING_DEPENDENCY,
                        "java.lang.RuntimeException: Missing dependencies for mod 'exogenesis': Dependency 'multi-crafter' not found"),
                Arguments.of(
                        MindustryCrashRule.MOD_CONFIG_PARSE_ERROR,
                        "arc.util.serialization.SerializationException: Failed to parse mod.hjson in mindustry.mod.ContentParser.parse"),
                Arguments.of(
                        MindustryCrashRule.MOD_ARCHIVE_CORRUPTED,
                        "java.util.zip.ZipException: zip END header not found / end of central directory in mods/broken-mod.zip"),
                Arguments.of(
                        MindustryCrashRule.GAME_JAR_TRUNCATED,
                        "Error: Invalid or corrupt jarfile /path/to/Mindustry.jar"),
                Arguments.of(
                        MindustryCrashRule.SAVE_OR_MAP_INCOMPATIBLE,
                        "mindustry.io.SaveIO$SaveException: Unsupported save version: 99"),
                Arguments.of(
                        MindustryCrashRule.AUDIO_DEVICE_INIT_FAILED,
                        "arc.audio.AudioException: Failed to initialize audio (Soloud error)"),
                Arguments.of(
                        MindustryCrashRule.STEAM_API_UNAVAILABLE,
                        "com.codedisaster.steamworks.SteamException: Failed to initialize Steam: Steam is not running"),
                Arguments.of(
                        MindustryCrashRule.NATIVE_JVM_OR_DRIVER_CRASH,
                        "# A fatal error has been detected by the Java Runtime Environment:\n# EXCEPTION_ACCESS_VIOLATION (0xc0000005) at nvoglv64.dll+0x1234"),
                Arguments.of(
                        MindustryCrashRule.SYSTEM_OOM_KILL,
                        "java.lang.OutOfMemoryError: Java heap space"),
                Arguments.of(
                        MindustryCrashRule.MOD_VERSION_INCOMPATIBLE,
                        "java.lang.UnsupportedClassVersionError: mod/Main has been compiled by a more recent version of the Java Runtime"),
                Arguments.of(
                        MindustryCrashRule.OPENGL_CONTEXT_FAILED,
                        "arc.util.ArcRuntimeException: Couldn't create window: GLFW_VERSION_UNAVAILABLE")
        );
    }

    @ParameterizedTest
    @MethodSource("allRuleSamples")
    void matchesEachMindustryCrashRule(MindustryCrashRule expectedRule, String logText) {
        CrashReport report = MindustryCrashAnalyzer.parse(
                Path.of("crash_2026-12-28_12-00-00.txt"),
                Instant.parse("2026-12-28T12:00:00Z"),
                logText);
        List<MindustryCrashRule> matched = report.getDiagnoses().stream()
                .map(CrashDiagnosis::rule)
                .toList();
        assertTrue(matched.contains(expectedRule),
                "Expected rule " + expectedRule + " to match, got " + matched);
        assertFalse(report.getDiagnoses().get(0).evidence().isEmpty());
    }

    @Test
    void attributesSuspectedModsFromPathsNamesAndStackFrames() {
        String log = """
                arc.util.ArcRuntimeException: Failed to load mod 'exogenesis'
                Caused by: java.util.zip.ZipException: error in opening zip file mods/beta-tech.zip
                    at com.exogenesis.MainMod.loadContent(MainMod.java:42)
                    at mindustry.mod.Mods.load(Mods.java:100)
                """;
        CrashReport report = MindustryCrashAnalyzer.parse(
                Path.of("crash.txt"), Instant.EPOCH, log);

        assertEquals(CrashReport.Category.MOD, report.getCategory());
        assertTrue(report.getSuspectedMods().contains("exogenesis"));
        assertTrue(report.getSuspectedMods().contains("beta-tech.zip"));
        assertTrue(report.getSuspectedMods().contains("com.exogenesis"));

        String url = IssueTemplateBuilder.buildIssueUrl(report, VersionVariant.VANILLA);
        assertNotNull(url);
        assertTrue(url.contains("mod_archive_corrupted"));
        assertTrue(url.contains("exogenesis"));
    }

    @Test
    void fallsBackToModsHeaderWhenNoDirectAttributionPresent() {
        String log = """
                Mods: new-horizon, testing-utilities
                java.lang.NullPointerException: Cannot read field
                    at mindustry.world.Tile.block(Tile.java:55)
                """;
        CrashReport report = MindustryCrashAnalyzer.parse(
                Path.of("crash.txt"), Instant.EPOCH, log);
        assertTrue(report.getSuspectedMods().contains("new-horizon"));
        assertTrue(report.getSuspectedMods().contains("testing-utilities"));
    }
}
