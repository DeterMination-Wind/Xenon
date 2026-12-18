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
package determination.xenon.upgrade;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests the update endpoint parsing and bootstrap footer detection.
@NotNullByDefault
public final class RemoteVersionTest {

    @Test
    public void optionalNullReleaseFieldsDoNotBreakUpdateChecks() throws IOException {
        JsonObject payload = JsonParser.parseString("""
                {"tag_name":"v2.2.3","body":null,"prerelease":null,"assets":[
                  null,{"name":null},{"name":"bad.jar","browser_download_url":null},
                  {"name":"Xenon.jar","browser_download_url":"https://example.com/x.jar"}
                ]}
                """).getAsJsonObject();
        RemoteVersion release = RemoteVersion.parse(UpdateChannel.STABLE, false, payload);
        assertNull(release.body());
        assertFalse(release.preview());
        assertEquals("https://example.com/x.jar", release.jarUrl());
        assertFalse(release.canAutoInstall(RemoteVersion.Type.JAR));
    }

    @Test
    public void updateCacheAndRedirectsRespectReleaseRequirements(@TempDir Path dir) throws IOException {
        Path cache = Files.writeString(dir.resolve("cache"), "current");
        String hash = determination.xenon.util.DigestUtils.digestToString("SHA-256", cache);
        JsonObject payload = JsonParser.parseString("""
                {"version":"2.3","jar":"https://example.com/latest.jar","jarsha256":"%s","force":null}
                """.formatted(hash)).getAsJsonObject();
        RemoteVersion release = RemoteVersion.parse(UpdateChannel.STABLE, false, payload);
        Path output = dir.resolve("update.jar");
        XenonDownloadTask task = new XenonDownloadTask(release, RemoteVersion.Type.JAR, output);
        assertTrue(task.allowRedirect(java.net.URI.create("https://example.com/asset.jar")));
        assertFalse(task.allowRedirect(java.net.URI.create("http://example.com/asset.jar")));
        task.useCachedResult(cache);
        assertEquals("current", Files.readString(output));
        Files.writeString(cache, "expired");
        assertThrows(IOException.class, () -> task.useCachedResult(cache));
        assertEquals("current", Files.readString(output));
    }

    /// GitHub releases expose both the portable jar and the Windows executable.
    @Test
    public void githubReleaseKeepsBothAssets() throws IOException {
        JsonObject payload = JsonParser.parseString("""
                {
                  "tag_name": "v2.0.0",
                  "prerelease": false,
                  "body": "notes",
                  "assets": [
                    {"name": "Xenon-2.0.0.exe", "browser_download_url": "https://example.com/Xenon-2.0.0.exe"},
                    {"name": "Xenon-2.0.0.jar", "browser_download_url": "https://example.com/Xenon-2.0.0.jar"}
                  ]
                }
                """).getAsJsonObject();

        RemoteVersion version = RemoteVersion.parse(UpdateChannel.STABLE, false, payload);

        assertEquals("2.0.0", version.version());
        assertEquals("https://example.com/Xenon-2.0.0.jar", version.assetUrl(RemoteVersion.Type.JAR));
        assertEquals("https://example.com/Xenon-2.0.0.exe", version.assetUrl(RemoteVersion.Type.EXE));
        assertEquals("notes", version.body());
        assertFalse(version.canAutoInstall(RemoteVersion.Type.JAR));
        assertFalse(version.canAutoInstall(RemoteVersion.Type.EXE));
    }

    /// A release with only one artifact still parses, and the missing one stays null.
    @Test
    public void githubReleaseToleratesSingleAsset() throws IOException {
        JsonObject payload = JsonParser.parseString("""
                {
                  "tag_name": "v2.0.0",
                  "assets": [
                    {"name": "Xenon-2.0.0.exe", "browser_download_url": "https://example.com/Xenon-2.0.0.exe"}
                  ]
                }
                """).getAsJsonObject();

        RemoteVersion version = RemoteVersion.parse(UpdateChannel.STABLE, false, payload);

        assertNull(version.assetUrl(RemoteVersion.Type.JAR));
        assertEquals("https://example.com/Xenon-2.0.0.exe", version.assetUrl(RemoteVersion.Type.EXE));
    }

    /// The custom endpoint schema only offers a jar and its SHA-1.
    @Test
    public void customEndpointKeepsIntegrityCheck() throws IOException {
        JsonObject payload = JsonParser.parseString("""
                {
                  "version": "2.0.0",
                  "jar": "https://example.com/Xenon-2.0.0.jar",
                  "jarsha1": "0123456789abcdef",
                  "force": true
                }
                """).getAsJsonObject();

        RemoteVersion version = RemoteVersion.parse(UpdateChannel.STABLE, false, payload);

        assertEquals("https://example.com/Xenon-2.0.0.jar", version.assetUrl(RemoteVersion.Type.JAR));
        assertNull(version.assetUrl(RemoteVersion.Type.EXE));
        assertTrue(version.force());
        assertEquals("SHA-1", version.integrityCheck().algorithm());
        assertFalse(version.canAutoInstall(RemoteVersion.Type.JAR));
    }

    /// Releases without a launcher artifact are rejected instead of yielding a null URL.
    @Test
    public void releaseWithoutArtifactsIsRejected() {
        JsonObject payload = JsonParser.parseString("""
                {
                  "tag_name": "v2.0.0",
                  "assets": [
                    {"name": "notes.txt", "browser_download_url": "https://example.com/notes.txt"}
                  ]
                }
                """).getAsJsonObject();

        assertThrows(IOException.class, () -> RemoteVersion.parse(UpdateChannel.STABLE, false, payload));
    }

    /// A build with a java executable keeps using the portable jar.
    @Test
    public void jarIsPreferredWhenJavaIsAvailable() {
        RemoteVersion version = release("https://example.com/Xenon.jar", "https://example.com/Xenon.exe");

        assertEquals(RemoteVersion.Type.JAR, UpdateHandler.selectArtifact(version, true, true));
        assertEquals(RemoteVersion.Type.JAR, UpdateHandler.selectArtifact(version, true, false));
    }

    /// The packaged Windows build cannot start a jar and must use the exe.
    @Test
    public void executableIsUsedWhenNoJavaIsAvailable() {
        RemoteVersion version = release("https://example.com/Xenon.jar", "https://example.com/Xenon.exe");

        assertEquals(RemoteVersion.Type.EXE, UpdateHandler.selectArtifact(version, false, true));
        assertNull(UpdateHandler.selectArtifact(version, false, false));
    }

    /// A release without the artifact this build prefers uses the alternative,
    /// or falls back to a manual update when neither can run.
    @Test
    public void missingArtifactUsesAvailableAlternative() {
        assertNull(UpdateHandler.selectArtifact(release("https://example.com/Xenon.jar", null), false, true));
        assertEquals(RemoteVersion.Type.EXE,
                UpdateHandler.selectArtifact(release(null, "https://example.com/Xenon.exe"), true, true));
    }

    /// Builds a release record for artifact-selection tests.
    private static RemoteVersion release(@Nullable String jarUrl,
                                         @Nullable String executableUrl) {
        return new RemoteVersion(UpdateChannel.STABLE, "2.0.0", jarUrl, executableUrl,
                null, null, false, false);
    }

    /// The bootstrap footer hash is read from the last bytes of the executable.
    @Test
    public void bootstrapFooterHashIsRead(@TempDir Path directory) throws IOException {
        byte[] hash = hashOf(0);

        Path executable = directory.resolve("Xenon.exe");
        writeBootstrap(executable, hash);

        assertEquals(HexFormat.of().formatHex(hash), UpdateHandler.readPayloadHash(executable));
    }

    /// The bundle payload stamp selects the exact executable even when several
    /// Xenon builds share the directory.
    @Test
    public void bootstrapExecutableIsMatchedByPayloadHash(@TempDir Path directory) throws IOException {
        Path bundle = Files.createDirectory(directory.resolve("Xenon.bundle"));
        Files.writeString(bundle.resolve(".payload.sha256"), HexFormat.of().formatHex(hashOf(7)));

        Path current = directory.resolve("Xenon-1.14.0.exe");
        writeBootstrap(current, hashOf(7));
        writeBootstrap(directory.resolve("Xenon-1.17.0.exe"), hashOf(3));

        assertEquals(current.toAbsolutePath().normalize(),
                UpdateHandler.findBootstrapExecutableIn(bundle));
    }

    /// A missing stamp or a foreign directory cannot identify a bootstrap.
    @Test
    public void bootstrapLookupFailsClosed(@TempDir Path directory) throws IOException {
        Path bundle = Files.createDirectory(directory.resolve("Xenon.bundle"));
        writeBootstrap(directory.resolve("Xenon.exe"), hashOf(1));

        assertNull(UpdateHandler.findBootstrapExecutableIn(bundle));
        assertNull(UpdateHandler.findBootstrapExecutableIn(directory.resolve("other")));
    }

    /// Replacing the outer executable swaps its bytes and leaves no staging file.
    @Test
    public void executableReplacementOverwritesBootstrap(@TempDir Path directory) throws IOException {
        byte[] payload = {1, 2, 3};
        Path downloaded = directory.resolve("download.exe");
        Files.write(downloaded, payload);
        Path target = directory.resolve("Xenon-1.14.0.exe");
        Files.write(target, new byte[]{9});

        assertEquals(target, UpdateHandler.replaceExecutable(downloaded, target));
        assertArrayEquals(payload, Files.readAllBytes(target));
        assertFalse(Files.exists(directory.resolve("Xenon-1.14.0.exe.new")));
    }

    /// When the outer executable is unavailable the download keeps a visible
    /// versioned name in the launcher directory.
    @Test
    public void executableFallbackUsesVersionedName(@TempDir Path directory) throws IOException {
        byte[] payload = {4, 5};
        Path downloaded = directory.resolve("download.exe");
        Files.write(downloaded, payload);
        RemoteVersion version = release("https://example.com/Xenon.jar", "https://example.com/Xenon.exe");

        Path installed = UpdateHandler.installExecutableFallback(downloaded, version, directory);

        assertEquals(directory.resolve("Xenon-2.0.0.exe"), installed);
        assertArrayEquals(payload, Files.readAllBytes(installed));
    }

    /// A launcher directory that refuses the write fails the update instead of
    /// starting the new version from a temporary directory.
    @Test
    public void executableFallbackDoesNotUseATempDirectory(@TempDir Path directory) throws IOException {
        Path downloaded = directory.resolve("download.exe");
        Files.write(downloaded, new byte[]{6});
        RemoteVersion version = release("https://example.com/Xenon.jar", "https://example.com/Xenon.exe");

        assertThrows(IOException.class,
                () -> UpdateHandler.installExecutableFallback(downloaded, version, directory.resolve("missing")));
    }

    /// The packaged layout points from `app/` back to the outer bundle.
    @Test
    public void bootstrapBundleIsFoundFromAppDirectory(@TempDir Path directory) throws IOException {
        Path bundle = Files.createDirectories(directory.resolve("Xenon.bundle").resolve("Xenon").resolve("app"));

        assertEquals(directory.resolve("Xenon.bundle"),
                UpdateHandler.bootstrapBundleOf(bundle));
        assertNull(UpdateHandler.bootstrapBundleOf(directory.resolve("install").resolve("app")));
    }

    /// Regular executables and truncated files do not expose a bootstrap hash.
    @Test
    public void nonBootstrapFilesHaveNoHash(@TempDir Path directory) throws IOException {
        Path executable = directory.resolve("other.exe");
        Files.write(executable, new byte[16 + 8 + 32]);

        assertNull(UpdateHandler.readPayloadHash(executable));
        assertNull(UpdateHandler.readPayloadHash(directory.resolve("missing.exe")));
    }

    /// Replacing an installed jar swaps its bytes, drops the staging file and
    /// renames the installed launcher to the running version.
    @Test
    public void installedJarIsReplacedAndRenamed(@TempDir Path directory) throws IOException {
        Path self = directory.resolve("xenon-update-1234.jar");
        byte[] launcher = writeJar(self);

        Path target = directory.resolve("Xenon-1.0.0.jar");
        Files.write(target, new byte[]{9});

        Path installed = UpdateHandler.installJar(self, target);

        assertArrayEquals(launcher, Files.readAllBytes(installed));
        assertFalse(Files.exists(directory.resolve("Xenon-1.0.0.jar.new")));
        if (!installed.equals(target)) {
            assertFalse(Files.exists(target));
            assertTrue(installed.getFileName().toString().endsWith(".jar"));
        }
    }

    /// A launcher without a version in its name is replaced but keeps its name.
    @Test
    public void unversionedLauncherKeepsItsName(@TempDir Path directory) throws IOException {
        Path self = directory.resolve("xenon-update-5678.jar");
        byte[] launcher = writeJar(self);

        Path target = directory.resolve("Xenon.jar");
        Files.write(target, new byte[3]);

        assertEquals(target, UpdateHandler.installJar(self, target));
        assertArrayEquals(launcher, Files.readAllBytes(target));
    }

    /// The jar of a packaged launcher keeps its name because the packaged
    /// configuration names the exact file.
    @Test
    public void packagedLauncherJarIsNotRenamed(@TempDir Path directory) throws IOException {
        Path app = Files.createDirectory(directory.resolve("app"));
        Files.writeString(app.resolve("Xenon.cfg"), "app.classpath=$APPDIR\\Xenon-1.0.0.jar");

        Path self = directory.resolve("xenon-update-9012.jar");
        byte[] launcher = writeJar(self);

        Path target = app.resolve("Xenon-1.0.0.jar");
        Files.write(target, new byte[3]);

        assertTrue(UpdateHandler.isPackagedInstall(app));
        assertEquals(target, UpdateHandler.installJar(self, target));
        assertArrayEquals(launcher, Files.readAllBytes(target));
    }

    /// Only bundle and jpackage layouts count as packaged installations.
    @Test
    public void portableDirectoryIsNotAPackagedInstall(@TempDir Path directory) throws IOException {
        Path portable = Files.createDirectory(directory.resolve("portable"));
        Path app = Files.createDirectory(directory.resolve("app"));
        Path bundledApp = Files.createDirectories(
                directory.resolve("Xenon.bundle").resolve("Xenon").resolve("app"));

        assertFalse(UpdateHandler.isPackagedInstall(portable));
        assertFalse(UpdateHandler.isPackagedInstall(app));
        assertTrue(UpdateHandler.isPackagedInstall(bundledApp));
        assertFalse(UpdateHandler.isPackagedInstall(null));
    }

    /// Moving over an existing file replaces its content.
    @Test
    public void moveReplacesTheDestination(@TempDir Path directory) throws IOException {
        Path source = directory.resolve("staged.jar");
        Path target = directory.resolve("Xenon-2.0.0.jar");
        Files.write(source, new byte[]{1, 2, 3});
        Files.write(target, new byte[]{9});

        UpdateHandler.moveWithRetry(source, target);

        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(target));
        assertFalse(Files.exists(source));
    }

    /// Builds a deterministic 32-byte hash for the given seed.
    private static byte[] hashOf(int seed) {
        byte[] hash = new byte[32];
        for (int i = 0; i < hash.length; i++) {
            hash[i] = (byte) (seed + i);
        }
        return hash;
    }

    /// Writes a minimal launcher jar and returns its bytes.
    private static byte[] writeJar(Path jar) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
            zip.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            zip.write("Manifest-Version: 1.0\n".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        byte[] bytes = buffer.toByteArray();
        Files.write(jar, bytes);
        return bytes;
    }

    /// Writes an executable with a valid bootstrap footer.
    private static void writeBootstrap(Path executable, byte[] hash) throws IOException {
        ByteBuffer footer = ByteBuffer.allocate(16 + 8 + 32);
        footer.put("XENONPAYLOADV1!!".getBytes(StandardCharsets.US_ASCII));
        footer.putLong(1234L);
        footer.put(hash);
        Files.write(executable, footer.array());
    }

    @Test
    public void automaticUpdatesRequireSecureMetadataAndMatchingArtifactDigest(@TempDir Path tmp)
            throws IOException {
        assertThrows(IOException.class, () -> RemoteVersion.fetch(UpdateChannel.STABLE, false,
                "http://example.invalid/releases"));
        JsonObject payload = JsonParser.parseString("""
                {"tag_name":"v2.3.0","assets":[
                {"name":"Xenon.jar","browser_download_url":"https://example.com/a.jar","digest":"sha256:%s"},
                {"name":"Xenon.exe","browser_download_url":"https://example.com/a.exe","digest":"sha256:%s"}
                ]}
                """.formatted("1".repeat(64), "2".repeat(64))).getAsJsonObject();
        RemoteVersion release = RemoteVersion.parse(UpdateChannel.STABLE, false, payload);
        assertTrue(release.canAutoInstall(RemoteVersion.Type.JAR));
        assertTrue(release.canAutoInstall(RemoteVersion.Type.EXE));
        assertEquals("1".repeat(64), release.integrityFor(RemoteVersion.Type.JAR).checksum());
        assertEquals("2".repeat(64), release.integrityFor(RemoteVersion.Type.EXE).checksum());
        payload.getAsJsonArray("assets").get(0).getAsJsonObject().addProperty("digest", "sha256:broken");
        payload.getAsJsonArray("assets").get(1).getAsJsonObject()
                .addProperty("browser_download_url", "http://example.invalid/app.exe");
        RemoteVersion invalid = RemoteVersion.parse(UpdateChannel.STABLE, false, payload);
        for (RemoteVersion.Type type : RemoteVersion.Type.values()) {
            assertFalse(invalid.canAutoInstall(type));
            assertThrows(IllegalArgumentException.class,
                    () -> new XenonDownloadTask(invalid, type, tmp.resolve("test.jar")));
        }
    }
}
