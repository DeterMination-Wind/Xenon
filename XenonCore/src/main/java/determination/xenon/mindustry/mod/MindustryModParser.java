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
package determination.xenon.mindustry.mod;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import determination.xenon.util.logging.Logger;
import org.hjson.JsonValue;
import org.hjson.Stringify;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/// Parses Mindustry mod and plugin archives into local metadata snapshots.
///
/// Descriptors are checked at the archive root first. Archives whose files
/// all share one top-level directory are also checked inside that wrapper,
/// which covers GitHub-style source downloads without accepting arbitrary
/// nested descriptors such as `libs/mod.hjson`.
@NotNullByDefault
public final class MindustryModParser {
    /// Descriptor names checked in priority order.
    private static final String @Unmodifiable [] CANDIDATES = {
            "mod.hjson", "mod.json", "plugin.hjson", "plugin.json"
    };

    /// Descriptor names in the order Mindustry itself checks them.
    private static final String @Unmodifiable [] GAME_CANDIDATES = {
            "mod.json", "mod.hjson", "plugin.json", "plugin.hjson"
    };

    /// Result of locating both game-order and launcher-order descriptors in a single pass.
    private record DescriptorLookup(@Nullable ZipEntry gameEntry,
                                    @Unmodifiable List<ZipEntry> candidateEntries) {
    }

    /// Parsed game-side descriptor result, reused when the same entry is selected.
    private record GameDescriptorResult(String internalName,
                                        @Nullable String entryName,
                                        @Nullable JsonObject parsed) {
    }

    /// Prevents instantiation of this utility class.
    private MindustryModParser() {}

    /// Parses one mod archive, trying all supported descriptor candidates.
    ///
    /// <p>The returned entry also carries the internal name Mindustry itself
    /// would derive (from the descriptor the game reads first), so settings
    /// keys written for it are the keys the game looks up.</p>
    ///
    /// @throws MindustryModParseException if no descriptor exists or every
    ///     descriptor candidate is malformed
    /// @throws IOException if the archive cannot be read
    public static MindustryLocalMod parse(Path file) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            DescriptorLookup lookup = locateDescriptors(zip);
            GameDescriptorResult gameResult = resolveGameInternalName(file, zip, lookup.gameEntry());
            String gameInternalName = gameResult.internalName();
            @Nullable MindustryModParseException firstFailure = null;
            for (ZipEntry entry : lookup.candidateEntries()) {
                if (gameResult.parsed() != null && entry.getName().equals(gameResult.entryName())) {
                    return build(file, gameResult.parsed(), gameInternalName);
                }
                try (InputStream in = zip.getInputStream(entry)) {
                    String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    return build(file, parseDescriptor(file, entry.getName(), raw), gameInternalName);
                } catch (MindustryModParseException ex) {
                    if (firstFailure == null) {
                        firstFailure = ex;
                    }
                }
            }
            if (firstFailure != null) {
                throw new MindustryModParseException(
                        "Failed to parse Mindustry mod descriptor in " + file
                                + " (first failure: " + firstFailure.getMessage() + ")",
                        firstFailure);
            }
        }
        throw new MindustryModParseException(
                "No mod.json / mod.hjson / plugin.json / plugin.hjson in " + file);
    }

    /// Returns whether an archive carries a mod descriptor the game would accept.
    ///
    /// Checks the archive root and a single archive-wide wrapper directory,
    /// mirroring Mindustry's own descriptor lookup without reading the
    /// descriptor itself. Use this to reject release bundles (`Mod.zip`
    /// wrapping `Mod.jar`) before installing them: such archives look like
    /// mods by name but the game ignores them.
    ///
    /// @param file archive to inspect
    /// @return whether a `mod.json` / `mod.hjson` / `plugin.json` / `plugin.hjson` entry exists
    /// @throws IOException if the archive cannot be opened or listed
    public static boolean containsDescriptor(Path file) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            return !locateDescriptors(zip).candidateEntries().isEmpty();
        }
    }

    /// Returns whether the mod archive contains compiled JVM bytecode (`.class`
    /// entries) or Android DEX payloads (`classes.dex`), matching Mindustry's
    /// `ZipFi` / `Mods` Java-mod classification.
    public static boolean hasJavaBytecode(Path file) throws IOException {
        try (ZipFile zip = new ZipFile(file.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String lower = entry.getName().replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
                if (lower.startsWith("__macosx/") || lower.contains("/__macosx/")) {
                    continue;
                }
                if (lower.endsWith(".class") || lower.endsWith("classes.dex")) {
                    return true;
                }
            }
            return false;
        }
    }

    /// Locates both the game-priority descriptor and all candidate descriptors
    /// with at most one pass over `zip.entries()`.
    private static DescriptorLookup locateDescriptors(ZipFile zip) {
        DescriptorLookup root = locateDescriptorsAtPrefix(zip, "");
        if (!root.candidateEntries().isEmpty()) {
            return root;
        }

        @Nullable String wrapper = findCommonTopLevelDirectory(zip);
        if (wrapper == null) {
            return new DescriptorLookup(null, List.of());
        }
        return locateDescriptorsAtPrefix(zip, wrapper + "/");
    }

    /// Looks up descriptors at one exact archive path prefix in both candidate
    /// and game priority orders.
    private static DescriptorLookup locateDescriptorsAtPrefix(ZipFile zip, String prefix) {
        List<ZipEntry> candidates = new ArrayList<>(CANDIDATES.length);
        for (String candidate : CANDIDATES) {
            ZipEntry entry = zip.getEntry(prefix + candidate);
            if (entry != null && !entry.isDirectory()) {
                candidates.add(entry);
            }
        }
        if (candidates.isEmpty()) {
            return new DescriptorLookup(null, List.of());
        }
        @Nullable ZipEntry gameEntry = null;
        for (String candidate : GAME_CANDIDATES) {
            String targetName = prefix + candidate;
            for (ZipEntry found : candidates) {
                if (found.getName().equals(targetName)) {
                    gameEntry = found;
                    break;
                }
            }
            if (gameEntry != null) {
                break;
            }
        }
        return new DescriptorLookup(gameEntry, List.copyOf(candidates));
    }

    /// Resolves the internal name Mindustry itself derives for this archive.
    ///
    /// <p>The game reads the first existing descriptor in its own priority
    /// order and skips the mod when that descriptor is malformed. A name is
    /// only returned when that exact descriptor parses, so launcher-written
    /// settings keys always match what the game looks up.</p>
    ///
    /// @param file  archive being parsed, used for diagnostics
    /// @param zip   open archive
    /// @param entry game-priority descriptor entry, or `null` when absent
    /// @return the game-normalized internal name and parsed descriptor when valid
    private static GameDescriptorResult resolveGameInternalName(Path file, ZipFile zip,
                                                                @Nullable ZipEntry entry) {
        if (entry == null) {
            return new GameDescriptorResult("", null, null);
        }
        try (InputStream in = zip.getInputStream(entry)) {
            String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject obj = parseDescriptor(file, entry.getName(), raw);
            return new GameDescriptorResult(
                    MindustryGameModNaming.keyName(string(obj, "name")),
                    entry.getName(),
                    obj);
        } catch (IOException | RuntimeException ex) {
            Logger.LOG.log(System.Logger.Level.DEBUG,
                    "Game-side descriptor in " + file + " does not parse (" + ex.getMessage()
                            + "); the game would skip it, so no settings key is used");
            return new GameDescriptorResult("", null, null);
        }
    }

    /// Returns the shared top-level directory when every file is wrapped by it.
    private static @Nullable String findCommonTopLevelDirectory(ZipFile zip) {
        @Nullable String common = null;
        Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (entry.isDirectory()) {
                continue;
            }
            String name = entry.getName().replace('\\', '/');
            if (name.startsWith("__MACOSX/") || name.endsWith("/.DS_Store") || ".DS_Store".equals(name)) {
                continue;
            }
            int slash = name.indexOf('/');
            if (slash <= 0) {
                return null;
            }
            String topLevel = name.substring(0, slash);
            if (common == null) {
                common = topLevel;
            } else if (!common.equals(topLevel)) {
                return null;
            }
        }
        return common;
    }

    /// Parses one descriptor while preserving JSON-first behavior for `.json` files.
    private static JsonObject parseDescriptor(Path file, String descriptorName, String raw)
            throws MindustryModParseException {
        if (descriptorName.endsWith(".hjson")) {
            return parseHjsonOrJson(raw, file, descriptorName);
        }
        try {
            return JsonParser.parseString(raw).getAsJsonObject();
        } catch (JsonSyntaxException | IllegalStateException strictFailure) {
            Logger.LOG.log(System.Logger.Level.DEBUG,
                    "Strict JSON parse failed for " + file + " (" + descriptorName + "): "
                            + strictFailure.getMessage() + "; retrying as hjson");
            return parseHjsonOrJson(raw, file, descriptorName);
        }
    }

    /// Parses full Hjson syntax and converts the result to Gson's object model.
    private static JsonObject parseHjsonOrJson(String raw, Path file, String descriptorName)
            throws MindustryModParseException {
        try {
            JsonValue hjson = JsonValue.readHjson(raw);
            return JsonParser.parseString(hjson.toString(Stringify.PLAIN)).getAsJsonObject();
        } catch (RuntimeException hjsonFailure) {
            try {
                String arcCompatible = escapeNewlinesInQuotedStrings(raw);
                JsonValue hjson = JsonValue.readHjson(arcCompatible);
                return JsonParser.parseString(hjson.toString(Stringify.PLAIN)).getAsJsonObject();
            } catch (RuntimeException arcCompatibleFailure) {
                hjsonFailure.addSuppressed(arcCompatibleFailure);
                throw new MindustryModParseException(
                        "Failed to parse " + descriptorName + " in " + file,
                        hjsonFailure);
            }
        }
    }

    /// Escapes raw line breaks inside quoted strings, matching Arc's permissive Hjson reader.
    private static String escapeNewlinesInQuotedStrings(String raw) {
        StringBuilder result = new StringBuilder(raw.length());
        boolean quoted = false;
        boolean escaped = false;
        for (int index = 0; index < raw.length(); index++) {
            char current = raw.charAt(index);
            if (!quoted) {
                result.append(current);
                if (current == '"') {
                    quoted = true;
                }
                continue;
            }

            if (escaped) {
                result.append(current);
                escaped = false;
            } else if (current == '\\') {
                result.append(current);
                escaped = true;
            } else if (current == '"') {
                result.append(current);
                quoted = false;
            } else if (current == '\r') {
                result.append("\\n");
                if (index + 1 < raw.length() && raw.charAt(index + 1) == '\n') {
                    index++;
                }
            } else if (current == '\n') {
                result.append("\\n");
            } else {
                result.append(current);
            }
        }
        return result.toString();
    }

    /// Builds the launcher metadata model from a parsed descriptor object.
    ///
    /// @param file archive the descriptor belongs to
    /// @param obj parsed descriptor object
    /// @param gameInternalName game-faithful internal name for settings keys
    private static MindustryLocalMod build(Path file, JsonObject obj, String gameInternalName) {
        @Nullable String name = string(obj, "name");
        @Nullable String displayName = string(obj, "displayName");
        @Nullable String author = string(obj, "author");
        @Nullable String version = string(obj, "version");
        @Nullable String description = string(obj, "description");
        @Nullable String main = string(obj, "main");
        int minGameVersion = minGameVersion(obj);
        boolean java = booleanValue(obj, "java");
        List<String> dependencies = stringList(obj, "dependencies");
        return new MindustryLocalMod(file, name, displayName, author, version,
                description, main, minGameVersion, java, dependencies, gameInternalName);
    }

    /// Reads the optional minimum game build, accepting numeric and string values.
    private static int minGameVersion(JsonObject obj) {
        if (!obj.has("minGameVersion") || obj.get("minGameVersion").isJsonNull()) {
            return 0;
        }
        JsonElement value = obj.get("minGameVersion");
        try {
            if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                return value.getAsInt();
            }
            if (value.isJsonPrimitive()) {
                String text = value.getAsString().trim();
                int dot = text.indexOf('.');
                if (dot >= 0) {
                    text = text.substring(0, dot);
                }
                return text.isEmpty() ? 0 : Integer.parseInt(text);
            }
        } catch (RuntimeException ignored) {
            // Invalid metadata should not hide an otherwise loadable mod.
        }
        return 0;
    }

    /// Reads an optional boolean descriptor value.
    private static boolean booleanValue(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonPrimitive()) {
            return false;
        }
        try {
            return obj.get(key).getAsBoolean();
        } catch (RuntimeException ignored) {
            return "true".equalsIgnoreCase(obj.get(key).getAsString());
        }
    }

    /// Reads an optional array of primitive strings.
    private static @Unmodifiable List<String> stringList(JsonObject obj, String key) {
        if (!obj.has(key) || !obj.get(key).isJsonArray()) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        JsonArray values = obj.getAsJsonArray(key);
        for (JsonElement value : values) {
            if (value != null && value.isJsonPrimitive()) {
                result.add(value.getAsString());
            }
        }
        return List.copyOf(result);
    }

    /// Reads one optional primitive string property.
    private static @Nullable String string(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull()) {
            return null;
        }
        JsonElement value = obj.get(key);
        return value.isJsonPrimitive() ? value.getAsString() : null;
    }
}
