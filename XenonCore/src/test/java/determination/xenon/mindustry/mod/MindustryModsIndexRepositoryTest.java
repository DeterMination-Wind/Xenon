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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonDeserializer;
import determination.xenon.mindustry.download.GitHubRelease;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests per-tag `modType` parsing, normalization, and release fallback rules.
@NotNullByDefault
public final class MindustryModsIndexRepositoryTest {

    private static final Gson GSON = new GsonBuilder()
            .registerTypeAdapter(Instant.class,
                    (JsonDeserializer<Instant>) (el, type, ctx) -> Instant.parse(el.getAsString()))
            .create();

    /// Normalizes common `modType` aliases and rejects unknown or blank values.
    @Test
    public void normalizesModTypeValues() {
        assertEquals("java", MindustryModVersion.normalizeModType("Java"));
        assertEquals("java", MindustryModVersion.normalizeModType("  JAR "));
        assertEquals("js", MindustryModVersion.normalizeModType("JS"));
        assertEquals("js", MindustryModVersion.normalizeModType("JavaScript"));
        assertEquals("json", MindustryModVersion.normalizeModType("JSON"));
        assertEquals("json", MindustryModVersion.normalizeModType("hjson"));
        assertNull(MindustryModVersion.normalizeModType(null));
        assertNull(MindustryModVersion.normalizeModType("   "));
        assertNull(MindustryModVersion.normalizeModType("rust"));
    }

    /// Parses per-tag `versions` arrays for mixed mods migrating from JSON/JS to Java.
    @Test
    public void parsesPerTagVersionsArray() {
        String json = """
                [
                  {
                    "repo": "author/hybrid-mod",
                    "name": "hybrid-mod",
                    "displayName": "Hybrid Mod",
                    "modType": "java",
                    "versions": [
                      {"tag": "v1.0.0", "modType": "json", "publishedAt": "2024-01-01T00:00:00Z"},
                      {"tag": "v1.5.0", "type": "JavaScript"},
                      {"tag": "v2.0.0", "modType": "java", "downloadUrl": "https://example.invalid/v2.jar"},
                      {"tag": "v2.1.0"}
                    ]
                  }
                ]
                """;

        List<MindustryRemoteMod> mods = MindustryModsIndexRepository.parse(json);
        assertEquals(1, mods.size());

        MindustryRemoteMod mod = mods.get(0);
        assertEquals("java", mod.getModType());
        assertEquals(4, mod.getVersions().size());

        assertEquals("json", mod.resolveModType("v1.0.0"));
        assertEquals("json", mod.resolveModType("1.0.0"));
        assertEquals("js", mod.resolveModType("v1.5.0"));
        assertEquals("java", mod.resolveModType("v2.0.0"));
        // Tag entry without explicit modType falls back to top-level modType.
        assertEquals("java", mod.resolveModType("v2.1.0"));
        assertEquals(Instant.parse("2024-01-01T00:00:00Z"), mod.findVersion("v1.0.0").publishedAt());
        assertEquals("https://example.invalid/v2.jar", mod.findVersion("v2.0.0").downloadUrl());
    }

    /// Parses per-tag `tagModTypes` maps and handles legacy entries missing all type metadata.
    @Test
    public void parsesTagModTypesMapAndMissingFallback() {
        String json = """
                [
                  {
                    "repo": "author/mapped-mod",
                    "name": "mapped-mod",
                    "tagModTypes": {
                      "v1.0": "json",
                      "v2.0": {"modType": "java"}
                    }
                  },
                  {
                    "repo": "author/legacy-mod",
                    "name": "legacy-mod",
                    "stars": 42
                  }
                ]
                """;

        List<MindustryRemoteMod> mods = MindustryModsIndexRepository.parse(json);
        assertEquals(2, mods.size());

        MindustryRemoteMod mapped = mods.get(0);
        assertNull(mapped.getModType());
        assertEquals("json", mapped.resolveModType("v1.0"));
        assertEquals("java", mapped.resolveModType("v2.0"));
        assertNull(mapped.resolveModType("v3.0"));

        MindustryRemoteMod legacy = mods.get(1);
        assertNull(legacy.getModType());
        assertTrue(legacy.getVersions().isEmpty());
        assertNull(legacy.resolveModType("v1.0"));
    }

    /// Resolves `modType` for a GitHub release using per-tag index data first,
    /// then `.jar` asset inference, then top-level fallback.
    @Test
    public void resolvesModTypeFromReleaseWithPriority() {
        MindustryRemoteMod mod = new MindustryRemoteMod(
                "hybrid", "Hybrid", "author", "desc", "author/hybrid",
                "v2.0", null, 10, 0, null, null, List.of(),
                "json",
                List.of(
                        new MindustryModVersion.RemoteVersion("v1.0", null, null, "js"),
                        new MindustryModVersion.RemoteVersion("v1.1", null, null)
                )
        );

        GitHubRelease taggedJs = GSON.fromJson("""
                {"tag_name":"v1.0","assets":[{"name":"hybrid.jar","size":100,"browser_download_url":"https://x/a.jar"}]}
                """, GitHubRelease.class);
        assertEquals("js", mod.resolveModType(taggedJs));

        GitHubRelease untaggedJar = GSON.fromJson("""
                {"tag_name":"v2.0","assets":[{"name":"hybrid-2.0.jar","size":200,"browser_download_url":"https://x/b.jar"}]}
                """, GitHubRelease.class);
        assertEquals("java", mod.resolveModType(untaggedJar));

        GitHubRelease untaggedZip = GSON.fromJson("""
                {"tag_name":"v1.1","assets":[{"name":"hybrid-1.1.zip","size":100,"browser_download_url":"https://x/c.zip"}]}
                """, GitHubRelease.class);
        assertEquals("json", mod.resolveModType(untaggedZip));

        MindustryModVersion.RemoteVersion fromRelease = MindustryModVersion.RemoteVersion.fromRelease(untaggedJar, null);
        assertEquals("v2.0", fromRelease.tag());
        assertEquals("java", fromRelease.modType());
    }

    /// Parses the wrapped `{"mods":[...]}` payload emitted by `mindustry-mod-index`.
    @Test
    public void parsesSelfMaintainedModIndexFormat() {
        String json = """
                {
                  "formatVersion": 1,
                  "mods": [
                    {
                      "repo": "Twcash/Aquarion",
                      "name": "aquarion",
                      "displayName": "Aquarion",
                      "author": "Twcash",
                      "description": "Ocean planet mod",
                      "modType": "java",
                      "stars": 136,
                      "releaseUpdatedAt": "2026-12-01T10:00:00Z",
                      "latestRelease": {
                        "tag": "4.5.1",
                        "downloadUrl": "https://example.invalid/aquarion.jar"
                      }
                    }
                  ]
                }
                """;

        List<MindustryRemoteMod> mods = MindustryModsIndexRepository.parse(json);
        assertEquals(1, mods.size());
        MindustryRemoteMod mod = mods.get(0);
        assertEquals("Twcash/Aquarion", mod.getRepo());
        assertEquals("4.5.1", mod.getLatestTag());
        assertEquals("https://example.invalid/aquarion.jar", mod.getDownloadUrl());
        assertEquals("java", mod.getModType());
        assertEquals(Instant.parse("2026-12-01T10:00:00Z"), mod.getLastUpdated());
    }
}
