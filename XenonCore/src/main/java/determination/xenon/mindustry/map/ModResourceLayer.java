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
package determination.xenon.mindustry.map;

import determination.xenon.mindustry.mod.MindustryLocalMod;
import determination.xenon.mindustry.mod.MindustryModManager;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/// Dependency-ordered mod asset and block-attribute layer shared by map
/// resource analysis and sprite resolution.
///
/// Reads `sprites/` and `sprites-override/` (with `sprites-override/` winning
/// over `sprites/`, and dependent mods winning over their dependencies), plus
/// `content/blocks/*.json|hjson` to discover modded floor `itemDrop`,
/// `liquidDrop`, and custom `attributes` keys.
@NotNullByDefault
public final class ModResourceLayer {

    /// The seven built-in Mindustry floor attribute keys.
    public static final @Unmodifiable Set<String> VANILLA_ATTRIBUTES = Set.of(
            "heat", "spores", "water", "oil", "light", "steam", "sand"
    );

    /// Metadata extracted from a modded block definition file.
    public record BlockAttributes(
            @Nullable String itemDrop,
            @Nullable String liquidDrop,
            boolean isOre,
            boolean isWallOre,
            @Unmodifiable Map<String, Double> attributes
    ) {
        public BlockAttributes {
            attributes = attributes == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
        }
    }

    private static final Pattern ITEM_DROP_PATTERN = Pattern.compile(
            "(?:^|[\\s{,])\"?itemDrop\"?\\s*[:=]\\s*\"?([a-zA-Z0-9._\\-]+)\"?");
    private static final Pattern LIQUID_DROP_PATTERN = Pattern.compile(
            "(?:^|[\\s{,])\"?liquidDrop\"?\\s*[:=]\\s*\"?([a-zA-Z0-9._\\-]+)\"?");
    private static final Pattern TYPE_PATTERN = Pattern.compile(
            "(?:^|[\\s{,])\"?type\"?\\s*[:=]\\s*\"?([a-zA-Z0-9._\\-]+)\"?");
    private static final Pattern ATTRIBUTES_BLOCK = Pattern.compile(
            "\"?attributes\"?\\s*[:=]\\s*\\{([^}]*)}", Pattern.DOTALL);
    private static final Pattern ATTRIBUTE_ENTRY = Pattern.compile(
            "\"?([a-zA-Z0-9._\\-]+)\"?\\s*[:=]\\s*(-?\\d+(?:\\.\\d+)?)");

    private static final ModResourceLayer EMPTY = new ModResourceLayer(Map.of(), Map.of());

    private final @Unmodifiable Map<String, byte[]> sprites;
    private final @Unmodifiable Map<String, BlockAttributes> blockAttributes;

    private ModResourceLayer(Map<String, byte[]> sprites, Map<String, BlockAttributes> blockAttributes) {
        this.sprites = Collections.unmodifiableMap(sprites);
        this.blockAttributes = Collections.unmodifiableMap(blockAttributes);
    }

    /// Returns an empty resource layer with no mod overrides.
    public static ModResourceLayer empty() {
        return EMPTY;
    }

    /// Loads enabled mods from `dataDir/mods/` in dependency order.
    public static ModResourceLayer loadFromDataDir(@Nullable Path dataDir) {
        if (dataDir == null || !Files.isDirectory(dataDir)) {
            return EMPTY;
        }
        Path modsDir = dataDir.resolve("mods");
        if (!Files.isDirectory(modsDir)) {
            return EMPTY;
        }
        MindustryModManager manager = new MindustryModManager(modsDir, dataDir);
        List<MindustryLocalMod> mods = manager.scan().stream()
                .filter(MindustryLocalMod::isEnabled)
                .toList();
        return loadFromMods(mods);
    }

    /// Loads the provided mods in topological dependency order (dependencies first,
    /// dependents second so later layers override earlier ones).
    public static ModResourceLayer loadFromMods(List<MindustryLocalMod> mods) {
        if (mods.isEmpty()) {
            return EMPTY;
        }
        List<MindustryLocalMod> ordered = sortByDependencies(mods);
        Map<String, byte[]> sprites = new LinkedHashMap<>();
        Map<String, BlockAttributes> blockAttrs = new LinkedHashMap<>();

        for (MindustryLocalMod mod : ordered) {
            Path file = mod.getFile();
            if (file == null || !Files.exists(file)) {
                continue;
            }
            String modPrefix = mod.getName() == null ? "" : mod.getName().toLowerCase(Locale.ROOT);
            if (Files.isDirectory(file)) {
                readDirectoryMod(file, modPrefix, sprites, blockAttrs);
            } else {
                readArchiveMod(file, modPrefix, sprites, blockAttrs);
            }
        }
        return new ModResourceLayer(sprites, blockAttrs);
    }

    /// Resolves a sprite PNG payload by base name (e.g. `ore-copper`), or `null` if absent.
    public byte @Nullable [] findSprite(String name) {
        return sprites.get(name.toLowerCase(Locale.ROOT));
    }

    /// Returns all resolved sprite names in this layer.
    public @Unmodifiable Set<String> spriteNames() {
        return sprites.keySet();
    }

    /// Returns extracted modded block attributes for `blockName`, or `null` if not defined by a mod.
    public @Nullable BlockAttributes findBlockAttributes(String blockName) {
        return blockAttributes.get(blockName.toLowerCase(Locale.ROOT));
    }

    /// Returns all modded block attribute definitions keyed by lowercase block name.
    public @Unmodifiable Map<String, BlockAttributes> allBlockAttributes() {
        return blockAttributes;
    }

    /// Orders mods so dependencies appear before dependents, with alphabetical tie-breaking.
    static List<MindustryLocalMod> sortByDependencies(List<MindustryLocalMod> mods) {
        Map<String, MindustryLocalMod> byName = new LinkedHashMap<>();
        for (MindustryLocalMod mod : mods) {
            if (mod.getName() != null) {
                byName.put(mod.getName().toLowerCase(Locale.ROOT), mod);
            }
        }

        Map<String, Integer> inDegree = new HashMap<>();
        Map<String, List<String>> dependents = new HashMap<>();
        for (String name : byName.keySet()) {
            inDegree.put(name, 0);
            dependents.put(name, new ArrayList<>());
        }
        for (Map.Entry<String, MindustryLocalMod> entry : byName.entrySet()) {
            String name = entry.getKey();
            for (String dep : entry.getValue().getDependencies()) {
                String depKey = dep.toLowerCase(Locale.ROOT);
                if (byName.containsKey(depKey) && !depKey.equals(name)) {
                    dependents.get(depKey).add(name);
                    inDegree.merge(name, 1, Integer::sum);
                }
            }
        }

        List<String> ready = new ArrayList<>();
        for (Map.Entry<String, Integer> e : inDegree.entrySet()) {
            if (e.getValue() == 0) {
                ready.add(e.getKey());
            }
        }
        Collections.sort(ready);
        Deque<String> queue = new ArrayDeque<>(ready);
        Set<String> visited = new LinkedHashSet<>();
        List<MindustryLocalMod> ordered = new ArrayList<>(mods.size());

        while (!queue.isEmpty()) {
            String current = queue.poll();
            if (!visited.add(current)) continue;
            ordered.add(byName.get(current));
            List<String> next = dependents.getOrDefault(current, List.of());
            Collections.sort(next);
            for (String child : next) {
                int deg = inDegree.merge(child, -1, Integer::sum);
                if (deg == 0) {
                    queue.add(child);
                }
            }
        }
        // Append any cycle members deterministically so no mod is dropped.
        List<MindustryLocalMod> remaining = new ArrayList<>();
        for (MindustryLocalMod mod : mods) {
            String key = mod.getName() == null ? "" : mod.getName().toLowerCase(Locale.ROOT);
            if (!visited.contains(key)) {
                remaining.add(mod);
            }
        }
        remaining.sort(Comparator.comparing(m -> m.getName() == null ? "" : m.getName()));
        ordered.addAll(remaining);
        return ordered;
    }

    private static void readArchiveMod(Path archive, String modPrefix,
                                       Map<String, byte[]> sprites,
                                       Map<String, BlockAttributes> blockAttrs) {
        Map<String, byte[]> regularSprites = new LinkedHashMap<>();
        Map<String, byte[]> overrideSprites = new LinkedHashMap<>();
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String normalized = normalizeEntryName(entry.getName());
                if (normalized.startsWith("__macosx/") || normalized.contains("/__macosx/")) continue;
                if (normalized.endsWith(".png")) {
                    if (entry.getSize() > 2 * 1024 * 1024) continue;
                    if (isUnderFolder(normalized, "sprites-override/")) {
                        byte[] raw = readBoundedStrict(zip.getInputStream(entry), 2 * 1024 * 1024);
                        if (raw != null) overrideSprites.put(baseSpriteName(normalized), raw);
                    } else if (isUnderFolder(normalized, "sprites/")) {
                        byte[] raw = readBoundedStrict(zip.getInputStream(entry), 2 * 1024 * 1024);
                        if (raw != null) regularSprites.put(baseSpriteName(normalized), raw);
                    }
                } else if (isUnderFolder(normalized, "content/blocks/")
                        && (normalized.endsWith(".json") || normalized.endsWith(".hjson"))) {
                    if (entry.getSize() > 512 * 1024) continue;
                    byte[] raw = readBoundedStrict(zip.getInputStream(entry), 512 * 1024);
                    if (raw == null) continue;
                    String text = new String(raw, StandardCharsets.UTF_8);
                    BlockAttributes parsed = parseBlockAttributes(text);
                    if (parsed != null) {
                        String blockName = baseFileName(normalized);
                        blockAttrs.put(blockName, parsed);
                        if (!modPrefix.isEmpty()) {
                            blockAttrs.put(modPrefix + "-" + blockName, parsed);
                        }
                    }
                }
            }
        } catch (IOException e) {
            Logger.LOG.debug("Skipping unreadable mod archive in resource layer: " + archive + " (" + e.getMessage() + ")");
        }
        sprites.putAll(regularSprites);
        sprites.putAll(overrideSprites);
    }

    private static void readDirectoryMod(Path dir, String modPrefix,
                                         Map<String, byte[]> sprites,
                                         Map<String, BlockAttributes> blockAttrs) {
        Map<String, byte[]> regularSprites = new LinkedHashMap<>();
        Map<String, byte[]> overrideSprites = new LinkedHashMap<>();
        try (var walk = Files.walk(dir, 8)) {
            walk.filter(Files::isRegularFile).forEach(path -> {
                String normalized = normalizeEntryName(dir.relativize(path).toString());
                try {
                    if (normalized.startsWith("__macosx/") || normalized.contains("/__macosx/")) return;
                    if (normalized.endsWith(".png")) {
                        if (Files.size(path) > 2 * 1024 * 1024) return;
                        if (isUnderFolder(normalized, "sprites-override/")) {
                            overrideSprites.put(baseSpriteName(normalized), Files.readAllBytes(path));
                        } else if (isUnderFolder(normalized, "sprites/")) {
                            regularSprites.put(baseSpriteName(normalized), Files.readAllBytes(path));
                        }
                    } else if (isUnderFolder(normalized, "content/blocks/")
                            && (normalized.endsWith(".json") || normalized.endsWith(".hjson"))) {
                        if (Files.size(path) > 512 * 1024) return;
                        String text = Files.readString(path, StandardCharsets.UTF_8);
                        BlockAttributes parsed = parseBlockAttributes(text);
                        if (parsed != null) {
                            String blockName = baseFileName(normalized);
                            blockAttrs.put(blockName, parsed);
                            if (!modPrefix.isEmpty()) {
                                blockAttrs.put(modPrefix + "-" + blockName, parsed);
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // Best-effort asset indexing.
                }
            });
        } catch (IOException e) {
            Logger.LOG.debug("Skipping unreadable mod directory in resource layer: " + dir);
        }
        sprites.putAll(regularSprites);
        sprites.putAll(overrideSprites);
    }

    static @Nullable BlockAttributes parseBlockAttributes(String text) {
        @Nullable String itemDrop = firstGroup(ITEM_DROP_PATTERN, text);
        @Nullable String liquidDrop = firstGroup(LIQUID_DROP_PATTERN, text);
        @Nullable String type = firstGroup(TYPE_PATTERN, text);
        boolean isOre = type != null && type.toLowerCase(Locale.ROOT).contains("oreblock");
        boolean isWallOre = type != null && type.toLowerCase(Locale.ROOT).contains("ore")
                && type.toLowerCase(Locale.ROOT).contains("wall");

        Map<String, Double> attrs = new LinkedHashMap<>();
        Matcher blockMatcher = ATTRIBUTES_BLOCK.matcher(text);
        if (blockMatcher.find()) {
            String body = blockMatcher.group(1);
            Matcher entryMatcher = ATTRIBUTE_ENTRY.matcher(body);
            while (entryMatcher.find()) {
                String key = entryMatcher.group(1).trim().toLowerCase(Locale.ROOT);
                try {
                    double val = Double.parseDouble(entryMatcher.group(2));
                    if (val > 0.0) {
                        attrs.put(key, val);
                    }
                } catch (NumberFormatException ignored) {
                    // ignore malformed number
                }
            }
        }
        if (itemDrop == null && liquidDrop == null && !isOre && !isWallOre && attrs.isEmpty()) {
            return null;
        }
        return new BlockAttributes(itemDrop, liquidDrop, isOre, isWallOre, attrs);
    }

    private static @Nullable String firstGroup(Pattern pattern, String text) {
        Matcher m = pattern.matcher(text);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String normalizeEntryName(String raw) {
        String normalized = raw.replace('\\', '/');
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        return normalized;
    }

    private static boolean isUnderFolder(String normalizedPath, String folderPrefix) {
        String lower = normalizedPath.toLowerCase(Locale.ROOT);
        return lower.startsWith(folderPrefix) || lower.contains("/" + folderPrefix);
    }

    private static String baseSpriteName(String normalizedPath) {
        return baseFileName(normalizedPath);
    }

    private static String baseFileName(String normalizedPath) {
        int slash = normalizedPath.lastIndexOf('/');
        String name = slash >= 0 ? normalizedPath.substring(slash + 1) : normalizedPath;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        return stem.toLowerCase(Locale.ROOT);
    }

    private static @Nullable byte[] readBoundedStrict(InputStream in, int maxBytes) throws IOException {
        try (InputStream stream = in) {
            byte[] buf = stream.readNBytes(maxBytes + 1);
            return buf.length > maxBytes ? null : buf;
        }
    }
}
