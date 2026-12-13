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
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/// Deterministic architecture tests encoding module and invariant rules for `XenonCore`.
@NotNullByDefault
final class CoreArchitectureRulesTest {

    private static final Path CORE_MAIN_JAVA = Path.of("src/main/java").toAbsolutePath().normalize();
    private static final Path MINDUSTRY_MAIN_JAVA = CORE_MAIN_JAVA.resolve("determination/xenon/mindustry");

    private static final Pattern JAVAFX_IMPORT = Pattern.compile("^\\s*import\\s+(?:static\\s+)?(?:javafx|com\\.sun\\.javafx)\\.");
    private static final Pattern JNA_PLATFORM_IMPORT = Pattern.compile("^\\s*import\\s+(?:static\\s+)?com\\.sun\\.jna\\.platform\\.");
    private static final Pattern UI_OR_LAUNCHER_IMPORT = Pattern.compile(
            "^\\s*import\\s+(?:static\\s+)?determination\\.xenon\\.(?:ui\\.|Launcher\\b|Metadata\\b|EntryPoint\\b)");
    private static final Pattern SCENE_OR_STAGE_CONSTRUCTION = Pattern.compile("\\bnew\\s+(?:Scene|Stage)\\s*\\(");
    private static final Pattern RESOLVE_DOT_DATA = Pattern.compile("\\.resolve\\(\\s*\"\\.data\"\\s*\\)");
    private static final Pattern API_GITHUB_LITERAL = Pattern.compile("\"[^\"]*api\\.github\\.com[^\"]*\"");

    private static final Set<String> DOT_DATA_ALLOWLIST = Set.of(
            "determination/xenon/mindustry/MindustryVersion.java",
            "determination/xenon/mindustry/server/ServerInstance.java",
            "determination/xenon/mindustry/modpack/XenonModpackInstaller.java"
    );

    private static final Set<String> API_GITHUB_ALLOWLIST = Set.of(
            "determination/xenon/mindustry/download/GitHubAuth.java",
            "determination/xenon/mindustry/download/GitHubReleaseClient.java",
            "determination/xenon/mindustry/download/MirrorDownloader.java",
            "determination/xenon/mindustry/download/MirrorSelector.java"
    );

    /// `determination.xenon.mindustry.*` must stay JavaFX-free so backend logic and
    /// `MindustryDownloadPolicy` run cleanly on headless CI.
    @Test
    void mindustryPackageHasZeroJavaFxImports() throws IOException {
        List<String> violations = scanMatchingLines(MINDUSTRY_MAIN_JAVA, JAVAFX_IMPORT, Set.of());
        assertTrue(violations.isEmpty(),
                "determination.xenon.mindustry.* must not import JavaFX:\n" + String.join("\n", violations));
    }

    /// `XenonCore` must not import `Xenon` UI/launcher classes or construct JavaFX scenes/stages.
    @Test
    void coreDoesNotDependOnXenonUiOrConstructStages() throws IOException {
        List<String> importViolations = scanMatchingLines(CORE_MAIN_JAVA, UI_OR_LAUNCHER_IMPORT, Set.of());
        List<String> stageViolations = scanMatchingLines(CORE_MAIN_JAVA, SCENE_OR_STAGE_CONSTRUCTION, Set.of());
        List<String> all = new ArrayList<>();
        all.addAll(importViolations);
        all.addAll(stageViolations);
        assertTrue(all.isEmpty(),
                "XenonCore must not depend on Xenon UI/Launcher or construct Scene/Stage:\n" + String.join("\n", all));
    }

    /// Data-directory resolution (`.resolve(".data")`) is centralized in `MindustryVersion` and `ServerInstance`
    /// (plus initial extraction in `XenonModpackInstaller`).
    @Test
    void dataDirResolutionIsCentralized() throws IOException {
        List<String> violations = scanMatchingLines(CORE_MAIN_JAVA, RESOLVE_DOT_DATA, DOT_DATA_ALLOWLIST);
        assertTrue(violations.isEmpty(),
                "Do not hand-build .data paths; use MindustryVersion#resolveDataDir or ServerInstance#resolveDataDir:\n"
                        + String.join("\n", violations));
    }

    /// `api.github.com` host references in `XenonCore` are confined to the download client/mirror layer.
    @Test
    void apiGitHubHostIsConfinedToDownloadClients() throws IOException {
        List<String> violations = scanMatchingLines(CORE_MAIN_JAVA, API_GITHUB_LITERAL, API_GITHUB_ALLOWLIST);
        assertTrue(violations.isEmpty(),
                "Do not scatter api.github.com literals outside mindustry.download clients:\n"
                        + String.join("\n", violations));
    }

    /// `jna-platform` is test-only; production sources in `XenonCore` must use hand-rolled `Native.load` bindings.
    @Test
    void jnaPlatformIsTestOnlyInCore() throws IOException {
        List<String> violations = scanMatchingLines(CORE_MAIN_JAVA, JNA_PLATFORM_IMPORT, Set.of());
        assertTrue(violations.isEmpty(),
                "jna-platform is test-only and must not be imported in XenonCore main sources:\n"
                        + String.join("\n", violations));
    }

    private static List<String> scanMatchingLines(Path root, Pattern pattern, Set<String> allowlist) throws IOException {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> javaFiles = walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java")).toList();
            for (Path file : javaFiles) {
                String relative = CORE_MAIN_JAVA.relativize(file).toString().replace('\\', '/');
                if (allowlist.contains(relative)) {
                    continue;
                }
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
