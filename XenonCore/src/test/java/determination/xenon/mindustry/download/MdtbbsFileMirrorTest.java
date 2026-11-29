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
package determination.xenon.mindustry.download;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

public final class MdtbbsFileMirrorTest {
    private static final String MANIFEST = """
            {"games":[{"id":"mindustry","releases":[{"tag":"v160.5","source_repository":"Anuken/Mindustry","assets":[
              {"file_name":"Mindustry.jar","download_url":"/d/Mindustry/Main/Stable/v160.5/desktop/Mindustry.jar"},
              {"file_name":"Mindustry.jar","download_url":"/d/Mindustry/v8/build-160.5-stable/Mindustry.jar"},
              {"file_name":"server-release.jar","download_url":"/d/Mindustry/v8/build-160.5-stable/server-release.jar"}
            ]}]}]}
            """;

    @Test
    public void prefersFileStationCopyOfAGitHubReleaseAsset() {
        Map<String, String> index = MdtbbsFileMirror.indexFrom(MANIFEST,
                "https://file.mdtbbs.cn/api/v1/mindustry/manifest.json");
        assertEquals("https://file.mdtbbs.cn/d/Mindustry/v8/build-160.5-stable/Mindustry.jar",
                index.get("anuken/mindustry\nv160.5\nmindustry.jar"));
        assertEquals("https://file.mdtbbs.cn/d/Mindustry/v8/build-160.5-stable/server-release.jar",
                index.get("anuken/mindustry\nv160.5\nserver-release.jar"));
        assertNull(index.get("anuken/mindustry\nv1\nmissing.jar"));
    }
}
