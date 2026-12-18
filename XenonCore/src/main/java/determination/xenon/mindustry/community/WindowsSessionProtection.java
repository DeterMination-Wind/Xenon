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
package determination.xenon.mindustry.community;

import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.win32.StdCallLibrary;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;

/// Windows per-user protection for the entire persisted OAuth session.
/// Restrict prompts and never fall back to plaintext on native errors.
@NotNullByDefault
final class WindowsSessionProtection {
    private static final int CRYPTPROTECT_UI_FORBIDDEN = 1;

    private WindowsSessionProtection() {
    }

    /// DATA_BLOB, with native pointer alignment on either word size.
    @Structure.FieldOrder({"length", "data"})
    public static final class Blob extends Structure {
        public int length;
        public @Nullable Pointer data;
    }

    private interface Crypt32 extends StdCallLibrary {
        boolean CryptProtectData(Blob source, @Nullable Pointer description, @Nullable Pointer entropy,
                                 @Nullable Pointer reserved, @Nullable Pointer prompt, int flags, Blob result);

        boolean CryptUnprotectData(Blob source, @Nullable Pointer description, @Nullable Pointer entropy,
                                   @Nullable Pointer reserved, @Nullable Pointer prompt, int flags, Blob result);
    }

    private interface Kernel32 extends StdCallLibrary {
        @Nullable Pointer LocalFree(Pointer memory);
    }

    /// The caller owns the returned bytes. Native output belongs to LocalFree.
    static byte[] transform(byte[] input, boolean protect) throws IOException {
        if (input.length == 0) throw new IOException("Empty session data");
        try (Memory buffer = new Memory(input.length)) {
            Crypt32 crypt = Native.load("crypt32", Crypt32.class);
            Kernel32 kernel = Native.load("kernel32", Kernel32.class);
            Blob source = new Blob();
            source.length = input.length;
            source.data = buffer;
            Blob result = new Blob();
            buffer.write(0, input, 0, input.length);
            try {
                boolean ok = protect
                        ? crypt.CryptProtectData(source, null, null, null, null, CRYPTPROTECT_UI_FORBIDDEN, result)
                        : crypt.CryptUnprotectData(source, null, null, null, null, CRYPTPROTECT_UI_FORBIDDEN, result);
                if (!ok || result.data == null) throw new IOException("Windows session protection failed");
                try {
                    return result.data.getByteArray(0, result.length);
                } finally {
                    result.data.clear(result.length);
                    kernel.LocalFree(result.data);
                }
            } finally {
                buffer.clear();
            }
        } catch (LinkageError | RuntimeException problem) {
            throw new IOException("Windows session protection unavailable", problem);
        }
    }
}
