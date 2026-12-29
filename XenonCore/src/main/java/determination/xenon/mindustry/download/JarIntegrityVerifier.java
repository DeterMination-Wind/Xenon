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

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;

/// Computes SHA-256 checksums and provenance risk classifications for external
/// or third-party mirror JAR imports.
@NotNullByDefault
public final class JarIntegrityVerifier {

    /// Origin category of a game or mod JAR.
    public enum SourceKind {
        OFFICIAL_RELEASE,
        THIRD_PARTY_MIRROR,
        EXTERNAL_LOCAL_IMPORT
    }

    /// Result of inspecting a JAR file's SHA-256 digest and source provenance.
    ///
    /// @param file             verified file path
    /// @param sizeBytes        file size in bytes
    /// @param sha256Hex        lowercase 64-character SHA-256 hex digest
    /// @param expectedSha256   expected SHA-256 hex digest when supplied, or `null`
    /// @param hashMatched      `true` when `expectedSha256` is absent or matches `sha256Hex`
    /// @param sourceKind       origin classification
    /// @param requiresWarning  `true` when the user should be shown a provenance/hash warning
    public record JarVerificationReport(
            Path file,
            long sizeBytes,
            String sha256Hex,
            @Nullable String expectedSha256,
            boolean hashMatched,
            SourceKind sourceKind,
            boolean requiresWarning
    ) {
        /// Short 12-character fingerprint for UI badges and dialogs.
        public String shortFingerprint() {
            return sha256Hex.length() >= 12 ? sha256Hex.substring(0, 12) : sha256Hex;
        }
    }

    private JarIntegrityVerifier() {}

    /// Computes SHA-256 and produces a verification report for `jarFile`.
    public static JarVerificationReport verify(Path jarFile,
                                               SourceKind sourceKind,
                                               @Nullable String expectedSha256) throws IOException {
        Objects.requireNonNull(jarFile, "jarFile");
        Objects.requireNonNull(sourceKind, "sourceKind");

        long size = Files.size(jarFile);
        String actual = sha256Hex(jarFile);
        @Nullable String normalizedExpected = expectedSha256 == null || expectedSha256.isBlank()
                ? null
                : expectedSha256.trim().toLowerCase(Locale.ROOT);
        boolean matched = normalizedExpected == null || normalizedExpected.equals(actual);
        boolean warn = !matched
                || sourceKind == SourceKind.EXTERNAL_LOCAL_IMPORT
                || (sourceKind == SourceKind.THIRD_PARTY_MIRROR && normalizedExpected == null);

        return new JarVerificationReport(
                jarFile, size, actual, normalizedExpected, matched, sourceKind, warn);
    }

    /// Computes the lowercase hex SHA-256 digest of `file`.
    public static String sha256Hex(Path file) throws IOException {
        MessageDigest md;
        try {
            md = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        byte[] buffer = new byte[64 * 1024];
        try (InputStream in = Files.newInputStream(file)) {
            int n;
            while ((n = in.read(buffer)) > 0) {
                md.update(buffer, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }
}
