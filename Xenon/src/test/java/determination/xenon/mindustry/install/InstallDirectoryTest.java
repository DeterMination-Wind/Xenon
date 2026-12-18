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
package determination.xenon.mindustry.install;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@NotNullByDefault
public final class InstallDirectoryTest {
    @Test
    public void refusingExistingDirectoryKeepsUnregisteredData(@TempDir Path root) throws IOException {
        Path target = root.resolve("versions/demo");
        XenonInstallWizardProvider.reserveVersionRoot(target);
        Path original = Files.writeString(target.resolve("player.msav"), "existing");
        assertThrows(IOException.class, () -> XenonInstallWizardProvider.reserveVersionRoot(target));
        assertEquals("existing", Files.readString(original));
    }
}
