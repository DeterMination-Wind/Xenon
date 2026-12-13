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

/// Deterministic architecture tests encoding Java-8 bootstrap constraints for `XenonBoot`.
final class BootArchitectureRulesTest {

    private static final Path BOOT_MAIN_JAVA = Path.of("src/main/java").toAbsolutePath().normalize();
    private static final Path BUILD_GRADLE_KTS = Path.of("build.gradle.kts").toAbsolutePath().normalize();

    private static final Pattern FORBIDDEN_IMPORTS = Pattern.compile(
            "^\\s*import\\s+(?:static\\s+)?(?:javafx\\.|com\\.sun\\.javafx\\.|com\\.sun\\.jna\\.platform\\.|determination\\.xenon\\.(?:mindustry|ui|upgrade)\\.)");

    /// `XenonBoot/build.gradle.kts` must pin `compileJava` to Java 8 and `compileTestJava` to Java 17.
    @Test
    void bootBuildEnforcesJava8Release() throws IOException {
        String buildScript = Files.readString(BUILD_GRADLE_KTS, StandardCharsets.UTF_8);
        assertTrue(buildScript.contains("options.release.set(8)"), "XenonBoot compileJava must enforce --release 8");
        assertTrue(buildScript.contains("options.release.set(17)"), "XenonBoot compileTestJava must enforce --release 17");
    }

    /// `XenonBoot` main sources must remain free of JavaFX, `jna-platform`, and `Xenon`/`XenonCore` domain imports.
    @Test
    void bootMainHasNoJavaFxOrDomainImports() throws IOException {
        List<String> violations = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(BOOT_MAIN_JAVA)) {
            List<Path> javaFiles = walk.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java")).toList();
            for (Path file : javaFiles) {
                String relative = BOOT_MAIN_JAVA.relativize(file).toString().replace('\\', '/');
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    String line = lines.get(i);
                    if (FORBIDDEN_IMPORTS.matcher(line).find()) {
                        violations.add(relative + ":" + (i + 1) + ": " + line.trim());
                    }
                }
            }
        }
        assertTrue(violations.isEmpty(),
                "XenonBoot main sources must stay self-contained and JavaFX-free:\n" + String.join("\n", violations));
    }
}
