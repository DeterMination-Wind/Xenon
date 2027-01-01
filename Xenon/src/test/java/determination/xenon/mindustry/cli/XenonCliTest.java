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
package determination.xenon.mindustry.cli;

import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.XenonGameRepository;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/// Use disposable repositories without touching the launcher's actual settings.
@NotNullByDefault
public final class XenonCliTest {
    @Test
    public void refusesAmbiguousNamesAndPrefersAnExactMatch(@TempDir Path dir) throws IOException {
        XenonGameRepository repo = new XenonGameRepository(dir);
        MindustryVersion first = new MindustryVersion();
        first.setId("first");
        first.setName("Mindustry 146");
        repo.save(first);
        MindustryVersion second = new MindustryVersion();
        second.setId("second");
        second.setName("v146");
        repo.save(second);

        assertSame(second, XenonCli.find(repo, "v146"));
        assertNull(XenonCli.find(repo, "146"));
        second.setName(first.getName());
        assertNull(XenonCli.find(repo, first.getName()));
        assertSame(first, XenonCli.find(repo, "first"));
    }

    @Test
    public void invalidProfileCannotFallBackToAnotherRepository(@TempDir Path dir) throws IOException {
        Path config = dir.resolve("xenon.json");
        Files.writeString(config, "{broken");
        assertThrows(IOException.class, () -> XenonCli.versionsRoot(config));
        Files.writeString(config, """
                {"last":"deleted", "configurations":{}}
                """);
        assertThrows(IOException.class, () -> XenonCli.versionsRoot(config));
        Files.writeString(config, """
                {"last":"alternate","configurations":{"alternate":{"gameDir":"custom-folder"}}}
                """);
        assertEquals(Path.of("custom-folder/versions").toAbsolutePath().normalize(),
                XenonCli.versionsRoot(config));
    }

    @Test
    public void versionsRootUnwrapsQuotedGameDir(@TempDir Path dir) throws IOException {
        Path config = dir.resolve("xenon.json");
        Files.writeString(config, """
                {"last":"alternate","configurations":{"alternate":{"gameDir":"  \\"custom-folder\\"  "}}}
                """);
        assertEquals(Path.of("custom-folder/versions").toAbsolutePath().normalize(),
                XenonCli.versionsRoot(config));
    }

    @Test
    public void misplacedPrivacyFlagCannotBecomeAnExportPath() {
        assertEquals(Integer.valueOf(XenonCli.USAGE),
                XenonCli.runIfCli(new String[]{"--export", "world", "--keep-personal"}));
        assertEquals(Integer.valueOf(XenonCli.USAGE),
                XenonCli.runIfCli(new String[]{"--export", "--keep-personal", "world", "test.xenon"}));
    }

    @Test
    public void latestBackupUsesNumericSuffixWithinTheSameSecond(@TempDir Path dir) throws IOException {
        Path backups = Files.createDirectories(dir.resolve("saves/backups"));
        Path original = Files.createFile(backups.resolve("map-20261204-210101.msav"));
        Path second = Files.createFile(backups.resolve("map-20261204-210101-2.msav"));
        Path last = Files.createFile(backups.resolve("map-20261204-210101-10.msav"));
        assertEquals(List.of(last, second, original), XenonCli.listBackupFiles(backups));
    }
}
