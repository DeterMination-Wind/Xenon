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

import determination.xenon.mindustry.VersionVariant;
import determination.xenon.mindustry.mod.GitHubDirectInstaller;
import determination.xenon.mindustry.mod.MindustryLocalMod;
import determination.xenon.mindustry.mod.MindustryModParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DownloadAndModBoundaryTest {

    @Test
    void cacheBodyIntegrityDetectsEmptyAndCorruptJson(@TempDir Path tempDir) throws IOException {
        Path empty = tempDir.resolve("empty.json");
        Files.writeString(empty, "   ");
        assertFalse(GitHubReleaseClient.isCacheBodyIntact(empty));

        Path corrupt = tempDir.resolve("corrupt.json");
        Files.writeString(corrupt, "{\"broken\": [1, 2");
        assertFalse(GitHubReleaseClient.isCacheBodyIntact(corrupt));

        Path valid = tempDir.resolve("valid.json");
        Files.writeString(valid, "[{\"tag_name\":\"v146\"}]");
        assertTrue(GitHubReleaseClient.isCacheBodyIntact(valid));
    }

    @Test
    void modParserHandlesMacOsWrapperAndDetectsJavaBytecode(@TempDir Path tempDir) throws IOException {
        Path modZip = tempDir.resolve("nested-java-mod.jar");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(modZip))) {
            zos.putNextEntry(new ZipEntry("__MACOSX/._mod.hjson"));
            zos.write(new byte[]{0, 1});
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("my-mod-main/mod.hjson"));
            zos.write("name: \"nested-mod\"\ndisplayName: \"Nested Mod\"\nversion: \"1.0\"\n"
                    .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
            zos.putNextEntry(new ZipEntry("my-mod-main/com/example/ModMain.class"));
            zos.write(new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
            zos.closeEntry();
        }

        assertTrue(MindustryModParser.containsDescriptor(modZip));
        assertTrue(MindustryModParser.hasJavaBytecode(modZip));
        MindustryLocalMod parsed = MindustryModParser.parse(modZip);
        assertEquals("nested-mod", parsed.getName());
    }

    @Test
    void multiJarReleaseRanksDesktopClientAheadOfServerAndAndroid() {
        GitHubAsset android = new GitHubAsset("claj-android.jar", 100L, "https://example/a", "application/java-archive");
        GitHubAsset server = new GitHubAsset("claj-server.jar", 100L, "https://example/s", "application/java-archive");
        GitHubAsset javadoc = new GitHubAsset("claj-javadoc.jar", 100L, "https://example/j", "application/java-archive");
        GitHubAsset client = new GitHubAsset("claj-client.jar", 100L, "https://example/c", "application/java-archive");
        GitHubAsset sources = new GitHubAsset("claj-sources.jar", 100L, "https://example/src", "application/java-archive");

        List<GitHubAsset> picked = GitHubDirectInstaller.pickAssets(
                List.of(android, server, javadoc, sources, client));
        assertEquals(3, picked.size());
        assertEquals("claj-client.jar", picked.get(0).getName());
        assertEquals("claj-server.jar", picked.get(1).getName());
        assertEquals("claj-android.jar", picked.get(2).getName());
    }

    @Test
    void versionCompatibilityFilterAndJarIntegrityVerifierWorkAsExpected(@TempDir Path tempDir) throws IOException {
        assertTrue(VersionCompatibilityFilter.isDesktopClientAsset("Mindustry.jar"));
        assertFalse(VersionCompatibilityFilter.isDesktopClientAsset("server-release.jar"));
        assertFalse(VersionCompatibilityFilter.isDesktopClientAsset("Mindustry.apk"));
        assertTrue(VersionCompatibilityFilter.isExtraReleaseAttachment("server-release.jar"));
        assertTrue(VersionCompatibilityFilter.isExtraReleaseAttachment("Mindustry.jar.sha256"));
        assertTrue(VersionCompatibilityFilter.isModCompatibleWithBuild("146", 146));
        assertFalse(VersionCompatibilityFilter.isModCompatibleWithBuild("146", 135));
        assertFalse(VersionCompatibilityFilter.supportsDataDirIsolation(VersionVariant.VANILLA, 104));
        assertTrue(VersionCompatibilityFilter.supportsDataDirIsolation(VersionVariant.VANILLA, 146));
        assertTrue(VersionCompatibilityFilter.isHighRiskBranch(VersionVariant.BE));

        Path jar = tempDir.resolve("custom.jar");
        Files.writeString(jar, "fake-jar-bytes");
        String sha = JarIntegrityVerifier.sha256Hex(jar);
        assertEquals(64, sha.length());

        var externalReport = JarIntegrityVerifier.verify(
                jar, JarIntegrityVerifier.SourceKind.EXTERNAL_LOCAL_IMPORT, null);
        assertTrue(externalReport.hashMatched());
        assertTrue(externalReport.requiresWarning());

        var mismatchReport = JarIntegrityVerifier.verify(
                jar, JarIntegrityVerifier.SourceKind.OFFICIAL_RELEASE, "0".repeat(64));
        assertFalse(mismatchReport.hashMatched());
        assertTrue(mismatchReport.requiresWarning());

        var verifiedOfficial = JarIntegrityVerifier.verify(
                jar, JarIntegrityVerifier.SourceKind.OFFICIAL_RELEASE, sha);
        assertTrue(verifiedOfficial.hashMatched());
        assertFalse(verifiedOfficial.requiresWarning());
    }
}
