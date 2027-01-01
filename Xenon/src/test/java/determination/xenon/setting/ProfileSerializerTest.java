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
package determination.xenon.setting;

import com.google.gson.JsonParser;
import determination.xenon.mindustry.MindustryVersion;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/// Verifies that profile configuration tolerates quoted and malformed game directory paths.
public final class ProfileSerializerTest {
    @Test
    public void deserializesQuotedGameDir() {
        Profile profile = deserialize("{\"gameDir\":\"  \\\"custom-folder\\\"  \"}");
        assertNotNull(profile);
        assertEquals(Path.of("custom-folder"), profile.getGameDir());
    }

    @Test
    public void deserializesSingleQuotedGameDir() {
        Profile profile = deserialize("{\"gameDir\":\"'quoted folder'\"}");
        assertNotNull(profile);
        assertEquals(Path.of("quoted folder"), profile.getGameDir());
    }

    @Test
    public void malformedGameDirFallsBackToDefaultInsteadOfThrowing() {
        Path fallback = MindustryVersion.defaultMindustryDataDir();
        for (String json : new String[]{
                "{\"gameDir\":\"\"}",
                "{\"gameDir\":\"   \"}",
                "{\"gameDir\":\"\\\"\\\"\"}",
                "{\"gameDir\":\"\\\"unclosed\"}",
                "{\"gameDir\":\"unclosed\\\"\"}",
                "{\"gameDir\":null}",
                "{\"gameDir\":123}",
                "{\"gameDir\":true}",
                "{\"gameDir\":{\"unexpected\":1}}"
        }) {
            Profile profile = deserialize(json);
            assertNotNull(profile, json);
            assertEquals(fallback, profile.getGameDir(), json);
        }
    }

    @Test
    public void configFromJsonToleratesMalformedProfileGameDir() {
        String json = """
                {"_version":2,"last":"Default","configurations":{"Default":{"gameDir":"\\"\\"","selectedVersion":"v1"}}}
                """;
        Config config = Config.fromJson(json);
        assertNotNull(config);
        Profile profile = config.getConfigurations().get("Default");
        assertNotNull(profile);
        assertEquals(MindustryVersion.defaultMindustryDataDir(), profile.getGameDir());
        assertEquals("v1", profile.getSelectedVersion());
    }

    private static Profile deserialize(String json) {
        return new Profile.Serializer().deserialize(
                JsonParser.parseString(json), Profile.class, null);
    }
}
