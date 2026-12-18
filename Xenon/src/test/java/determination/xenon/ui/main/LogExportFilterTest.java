/*
 * Xenon Launcher
 * Copyright (C) 2026-2026  Xenon contributors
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
package determination.xenon.ui.main;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@NotNullByDefault
public final class LogExportFilterTest {
    @Test
    public void redactsSensitiveArgumentsAndAddressesAcrossBuffers() throws Exception {
        String sample = "普通日志\n" + " ".repeat(8190) + "Authorization: Bearer private-value\n"
                + "nickname = tester\n--connect private.example:6567\n"
                + "{\"refresh_token\":\"fake-secret\"}\n"
                + "C:\\Users\\测试 用户\\game\\game.log /home/someone/配置\n"
                + "https://private.example/secret 10.0.0.7:6567 [2001:db8::42] test@example.com\n"
                + "demo.org:6567 b911e20c-9f7c-4c74-9784-6ae61aad2ae1\n";
        var output = new ByteArrayOutputStream();
        LogExportFilter.copy(new StringReader(sample), output);
        String text = output.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("普通日志") && text.contains("game.log") && text.contains("配置"));
        for (String value : new String[]{"private", "tester", "secret", "测试 用户", "someone",
                "10.0.0.7", "db8", "example", "demo.org", "b911e20c"}) {
            assertFalse(text.contains(value), value);
        }
    }

    @Test
    public void preservesOrdinaryDiagnostics() {
        String sample = "WARN Could not open game.jar (NoSuchFileException)";
        assertEquals(sample, LogExportFilter.redact(sample));
    }
}
