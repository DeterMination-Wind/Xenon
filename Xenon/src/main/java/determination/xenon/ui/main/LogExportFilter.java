/*
 * Xenon Launcher
 * Copyright (C) 2020-2026  Xenon contributors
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
import java.io.BufferedReader;
import java.io.IOException;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/// Best-effort filtering for shared diagnostics. Raw logs on disk remain local.
/// Do not assume a particular logger prefix or the order of command line flags.
@NotNullByDefault
final class LogExportFilter {
    private LogExportFilter() {
    }

    private static final Pattern PRIVATE_LINE = Pattern.compile(
            "(?i)authorization|bearer\\s|cookie\\s*[:=]|(?:access|refresh|id)[_-]?token"
                    + "|\\b(?:password|passwd|token|secret|uuid|user[._-]?name|nick[._-]?name|player[._-]?name|name|server|address|host|connect)\\b[\"']?\\s*[:=]"
                    + "|--?(?:name|user|player|server|uuid|connect|token|password)\\b"
                    + "|(?:command line|launch command|launch arguments|启动命令|启动参数|玩家名称|昵称|服务器地址)");
    private static final Pattern PERSONAL_VALUE = Pattern.compile(
            "(?i)(?:https?|wss?|ftp)://\\S+"
                    + "|(?:[a-z]:)?[/\\\\](?:users|home)[/\\\\][^/\\\\\\r\\n]+"
                    + "|\\b[\\w.+-]{1,128}@[\\w.-]+"
                    + "|\\b[0-9a-f]{8}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{12}\\b"
                    + "|\\b(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?::[0-9]+)?\\b"
                    + "|(?<![\\w:])(?:(?:[a-f0-9]{0,4}:){3,7}[a-f0-9]{0,4}|[a-f0-9]{0,4}::[a-f0-9]{0,4})(?![\\w:])"
                    + "|\\b[\\w-]{1,63}(?:\\.[\\w-]{1,63}){1,10}:\\d{1,5}\\b");

    static String redact(String line) {
        if (line.length() > 16384 || PRIVATE_LINE.matcher(line).find()) {
            return "[log line redacted]";
        }
        return PERSONAL_VALUE.matcher(line).replaceAll("[redacted]");
    }

    /// Read whole UTF-8 lines so that buffer boundaries cannot split private fields.
    /// The caller owns both streams, which may be entries in a larger archive.
    static void copy(Reader source, OutputStream output) throws IOException {
        var input = new BufferedReader(source);
        for (String line; (line = input.readLine()) != null; ) {
            output.write(redact(line).getBytes(StandardCharsets.UTF_8));
            output.write('\n');
        }
    }
}
