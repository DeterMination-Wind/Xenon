/*
 * Xenon Launcher
 * Copyright (C) 2025-2026  Xenon contributors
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
package determination.xenon;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/// Deterministic architecture tests encoding shell, updater, and dependency rules for `Xenon`.
@NotNullByDefault
final class XenonArchitectureRulesTest {

    private static final Path XENON_MAIN_JAVA = Path.of("src/main/java").toAbsolutePath().normalize();
    private static final Path LAUNCHER_JAVA = XENON_MAIN_JAVA.resolve("determination/xenon/Launcher.java");
    private static final Path BUILD_GRADLE_KTS = Path.of("build.gradle.kts").toAbsolutePath().normalize();

    private static final Pattern API_GITHUB_LITERAL = Pattern.compile("\"[^\"]*api\\.github\\.com[^\"]*\"");
    private static final Pattern JNA_PLATFORM_IMPORT = Pattern.compile("^\\s*import\\s+(?:static\\s+)?com\\.sun\\.jna\\.platform\\.");
    private static final Pattern RESOLVE_DOT_DATA = Pattern.compile("\\.resolve\\(\\s*\"\\.data\"\\s*\\)");

    /// `Xenon` UI and updater must use `Metadata.XENON_UPDATE_URL` / mirror overrides instead of hardcoding `api.github.com`.
    @Test
    void xenonNeverHardcodesApiGitHub() throws IOException {
        List<String> violations = scanMatchingLines(XENON_MAIN_JAVA, API_GITHUB_LITERAL);
        assertTrue(violations.isEmpty(),
                "Do not hardcode api.github.com in Xenon main sources; use Metadata.XENON_UPDATE_URL:\n"
                        + String.join("\n", violations));
    }

    /// `jna-platform` is test-only; production sources in `Xenon` must use hand-rolled `Native.load` bindings.
    @Test
    void jnaPlatformIsTestOnlyInXenon() throws IOException {
        List<String> violations = scanMatchingLines(XENON_MAIN_JAVA, JNA_PLATFORM_IMPORT);
        assertTrue(violations.isEmpty(),
                "jna-platform is test-only and must not be imported in Xenon main sources:\n"
                        + String.join("\n", violations));
    }

    /// `Xenon` UI must never hand-build `.data` paths; delegate to `MindustryVersion#resolveDataDir` or `ServerInstance#resolveDataDir`.
    @Test
    void xenonNeverResolvesDotDataByHand() throws IOException {
        List<String> violations = scanMatchingLines(XENON_MAIN_JAVA, RESOLVE_DOT_DATA);
        assertTrue(violations.isEmpty(),
                "Do not hand-build .data paths in Xenon; use MindustryVersion#resolveDataDir or ServerInstance#resolveDataDir:\n"
                        + String.join("\n", violations));
    }

    /// `setAppUserModelID` must remain disabled in `Launcher` so Win11 dev runs do not lose their taskbar icon.
    @Test
    void setAppUserModelIdStaysDisabledInLauncher() throws IOException {
        List<String> lines = Files.readAllLines(LAUNCHER_JAVA, StandardCharsets.UTF_8);
        List<String> activeCalls = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String trimmed = lines.get(i).trim();
            if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                continue;
            }
            if (trimmed.contains("setAppUserModelID(")) {
                activeCalls.add("Launcher.java:" + (i + 1) + ": " + trimmed);
            }
        }
        assertTrue(activeCalls.isEmpty(),
                "setAppUserModelID must remain commented out in dev builds:\n" + String.join("\n", activeCalls));
    }

    /// `Launcher` must preserve Win11 undecorated stage hooks and tray installation after showing the primary stage.
    @Test
    void launcherPreservesWin11ShellHooks() throws IOException {
        String source = Files.readString(LAUNCHER_JAVA, StandardCharsets.UTF_8);
        assertTrue(source.contains("ensureTaskbarVisible"), "Launcher must call WindowsNativeUtils.ensureTaskbarVisible");
        assertTrue(source.contains("applyDwmRoundedCorners"), "Launcher must call WindowsNativeUtils.applyDwmRoundedCorners");
        assertTrue(source.contains("TrayIconManager.install"), "Launcher must call TrayIconManager.install");
    }

    /// `Xenon/build.gradle.kts` must keep the authoritative `addOpens` list and `runtimeCriticalClasses` shadowJar verification.
    @Test
    void buildGradleMaintainsAddOpensAndCriticalClasses() throws IOException {
        String buildScript = Files.readString(BUILD_GRADLE_KTS, StandardCharsets.UTF_8);
        assertTrue(buildScript.contains("val addOpens = listOf("), "Xenon/build.gradle.kts must define addOpens");
        assertTrue(buildScript.contains("val runtimeCriticalClasses = listOf("),
                "Xenon/build.gradle.kts must define runtimeCriticalClasses");
        assertTrue(buildScript.contains("verifyJarContains(jarPath, runtimeCriticalClasses)"),
                "shadowJar must verify runtimeCriticalClasses");
    }

    private static List<String> scanMatchingLines(Path root, Pattern pattern) throws IOException {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> javaFiles = walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java")).toList();
            for (Path file : javaFiles) {
                String relative = XENON_MAIN_JAVA.relativize(file).toString().replace('\\', '/');
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    String trimmed = line.trim();
                    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                        continue;
                    }
                    if (pattern.matcher(line).find()) {
                        violations.add(relative + ":" + (i + 1) + ": " + trimmed);
                    }
                }
            }
        }
        return violations;
    }
}
