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

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Thirteen Mindustry-specific crash diagnosis rules layered on top of generic
/// JVM/HMCL stack classification.
@NotNullByDefault
public enum MindustryCrashRule {

    /// High-version JDK module encapsulation blocking reflection (`--add-opens`).
    JAVA_MODULE_ACCESS(
            "java_module_access",
            CrashReport.Category.JVM,
            Pattern.compile(
                    "InaccessibleObjectException|Unable to make .* accessible: module .* does not \"(?:opens|exports)\""
                            + "|IllegalAccessError:.*cannot access class .* because module .* does not export",
                    Pattern.CASE_INSENSITIVE)),

    /// GPU VRAM or sprite texture atlas capacity exceeded.
    VRAM_ATLAS_LIMIT(
            "vram_atlas_limit",
            CrashReport.Category.NATIVE,
            Pattern.compile(
                    "GL_OUT_OF_MEMORY|OutOfMemoryError:\\s*Direct buffer memory"
                            + "|Image cannot fit in page|PixmapPacker|Error packing sprites|max texture size"
                            + "|TextureAtlas.*(?:overflow|failed|too large)",
                    Pattern.CASE_INSENSITIVE)),

    /// One or more required mod dependencies are missing.
    MOD_MISSING_DEPENDENCY(
            "mod_missing_dependency",
            CrashReport.Category.MOD,
            Pattern.compile(
                    "Missing dependencies|Missing mod\\b|Dependency ['\"]?[^'\"\\r\\n]+['\"]? not found"
                            + "|requires mod ['\"]?[^'\"\\r\\n]+['\"]?|Failed to find dependency",
                    Pattern.CASE_INSENSITIVE)),

    /// Mod metadata or HJSON/JSON content configuration failed to parse.
    MOD_CONFIG_PARSE_ERROR(
            "mod_config_parse_error",
            CrashReport.Category.MOD,
            Pattern.compile(
                    "(?:SerializationException|JsonException|ParseException).*(?:mod\\.h?json|\\.h?json|ContentParser)"
                            + "|Failed to parse (?:mod|content)|Error reading (?:mod\\.h?json|hjson)"
                            + "|mindustry\\.mod\\.ContentParser\\.",
                    Pattern.CASE_INSENSITIVE)),

    /// Mod zip/jar archive is truncated or corrupted.
    MOD_ARCHIVE_CORRUPTED(
            "mod_archive_corrupted",
            CrashReport.Category.MOD,
            Pattern.compile(
                    "(?:ZipException|ZipError).*(?:end of central directory|invalid LOC header|invalid CEN header|zip file is empty|error in opening zip file)"
                            + "|Failed to load mod .*ZipException",
                    Pattern.CASE_INSENSITIVE)),

    /// Game main JAR is truncated, corrupted, or missing core Mindustry classes.
    GAME_JAR_TRUNCATED(
            "game_jar_truncated",
            CrashReport.Category.JVM,
            Pattern.compile(
                    "Invalid or corrupt jarfile|ClassNotFoundException:\\s*mindustry\\.desktop\\.DesktopLauncher"
                            + "|NoClassDefFoundError:\\s*(?:mindustry|arc)/"
                            + "|Unexpected end of ZLIB input stream",
                    Pattern.CASE_INSENSITIVE)),

    /// Save or map file version or structure is incompatible with the game build.
    SAVE_OR_MAP_INCOMPATIBLE(
            "save_or_map_incompatible",
            CrashReport.Category.UNKNOWN,
            Pattern.compile(
                    "SaveException|MapException|Unsupported save version|Incompatible save"
                            + "|Invalid save header|Failed to load (?:save|map)"
                            + "|mindustry\\.io\\.SaveIO\\.",
                    Pattern.CASE_INSENSITIVE)),

    /// Audio backend (SoLoud / OpenAL) failed to initialize an output device.
    AUDIO_DEVICE_INIT_FAILED(
            "audio_device_init_failed",
            CrashReport.Category.NATIVE,
            Pattern.compile(
                    "Failed to initialize audio|AudioException|OpenAL|ALException|ALC_"
                            + "|Soloud.*(?:error|failed|init)|arc\\.audio\\.",
                    Pattern.CASE_INSENSITIVE)),

    /// Steamworks API initialization failed or Steam client is not running.
    STEAM_API_UNAVAILABLE(
            "steam_api_unavailable",
            CrashReport.Category.NATIVE,
            Pattern.compile(
                    "SteamException|SteamAPI|steam_api|Steamworks|Steam is not running"
                            + "|Failed to initialize Steam",
                    Pattern.CASE_INSENSITIVE)),

    /// Native JVM crash or graphics driver fault (`hs_err_pid`, `SIGSEGV`, etc.).
    NATIVE_JVM_OR_DRIVER_CRASH(
            "native_jvm_or_driver_crash",
            CrashReport.Category.NATIVE,
            Pattern.compile(
                    "A fatal error has been detected by the Java Runtime Environment"
                            + "|EXCEPTION_ACCESS_VIOLATION|SIGSEGV|SIGBUS|hs_err_pid"
                            + "|(?:atio6axx|nvoglv64|nvoglv32|ig75icd64|ig9icd64|libGL\\.so|glfw)\\S*\\+0x",
                    Pattern.CASE_INSENSITIVE)),

    /// JVM heap exhaustion or OS OOM killer termination.
    SYSTEM_OOM_KILL(
            "system_oom_kill",
            CrashReport.Category.JVM,
            Pattern.compile(
                    "OutOfMemoryError:\\s*Java heap space|GC overhead limit exceeded"
                            + "|Native memory allocation \\(malloc\\) failed|Cannot allocate memory"
                            + "|Out of memory:\\s*Killed process|exit code\\s*137\\b|SIGKILL",
                    Pattern.CASE_INSENSITIVE)),

    /// Mod requires a newer Mindustry build or newer Java bytecode level.
    MOD_VERSION_INCOMPATIBLE(
            "mod_version_incompatible",
            CrashReport.Category.MOD,
            Pattern.compile(
                    "minGameVersion|incompatible with this version|requires Mindustry (?:build|v)?\\d+"
                            + "|UnsupportedClassVersionError:.*compiled by a more recent version of the Java Runtime",
                    Pattern.CASE_INSENSITIVE)),

    /// OpenGL context or GLFW window creation failed due to driver or GPU limits.
    OPENGL_CONTEXT_FAILED(
            "opengl_context_failed",
            CrashReport.Category.NATIVE,
            Pattern.compile(
                    "GLFW_VERSION_UNAVAILABLE|Couldn't create window|Failed to create (?:OpenGL context|window)"
                            + "|Pixel format not accelerated|WGL:|GLX:|arc\\.util\\.ArcRuntimeException:.*OpenGL",
                    Pattern.CASE_INSENSITIVE));

    private final String id;
    private final CrashReport.Category category;
    private final Pattern pattern;

    MindustryCrashRule(String id, CrashReport.Category category, Pattern pattern) {
        this.id = id;
        this.category = category;
        this.pattern = pattern;
    }

    /// Stable machine identifier used in i18n keys and diagnostics.
    public String getId() {
        return id;
    }

    /// Dominant crash category implied by this rule.
    public CrashReport.Category getCategory() {
        return category;
    }

    /// Localization key for the concise human-readable rule title.
    public String getTitleKey() {
        return "xenon.mindustry.crash.rule." + id + ".title";
    }

    /// Localization key for the actionable troubleshooting guidance.
    public String getHintKey() {
        return "xenon.mindustry.crash.rule." + id + ".hint";
    }

    /// Returns the first line matching this rule, or `null` if no line matches.
    public @Nullable String matchEvidence(String[] lines) {
        for (String line : lines) {
            Matcher m = pattern.matcher(line);
            if (m.find()) {
                return line.strip();
            }
        }
        return null;
    }

    /// Returns all rules in evaluation priority order.
    public static List<MindustryCrashRule> orderedRules() {
        return List.of(values());
    }
}
