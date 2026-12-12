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

import com.sun.net.httpserver.HttpServer;
import determination.xenon.mindustry.VersionVariant;
import determination.xenon.util.platform.OperatingSystem;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests GitHub release asset native `digest` parsing and pre-rename SHA-256 verification.
@NotNullByDefault
public final class GitHubDigestVerificationTest {

    /// Parses valid `sha256:` digests and rejects malformed or unsupported algorithms.
    @Test
    public void parsesSha256Digest() throws Exception {
        String hex = sha256("xenon-test".getBytes(StandardCharsets.UTF_8));
        assertEquals(hex, GitHubAsset.parseSha256Digest("sha256:" + hex));
        assertEquals(hex, GitHubAsset.parseSha256Digest("  SHA256:" + hex.toUpperCase(java.util.Locale.ROOT) + "  "));
        assertNull(GitHubAsset.parseSha256Digest(null));
        assertNull(GitHubAsset.parseSha256Digest(""));
        assertNull(GitHubAsset.parseSha256Digest("sha512:" + hex));
        assertNull(GitHubAsset.parseSha256Digest("sha256:short"));
        assertNull(GitHubAsset.parseSha256Digest("sha256:" + "z".repeat(64)));

        GitHubAsset asset = new GitHubAsset("Mindustry.jar", 10, "https://example.invalid/Mindustry.jar",
                "application/java-archive", "sha256:" + hex);
        assertEquals(hex, asset.getSha256Hex());

        MindustryRemoteVersion version = new MindustryRemoteVersion(
                160, "stable", VersionVariant.VANILLA,
                "https://example.invalid/Mindustry.jar", Instant.now(), 10, "v160", "Mindustry.jar")
                .withSha256(asset.getSha256Hex());
        MindustryRemoteVersion.Artifact artifact = version.getArtifactFor(OperatingSystem.CURRENT_OS);
        assertNotNull(artifact);
        assertEquals(hex, artifact.getHash());
    }

    /// Rejecting a corrupt `.part` in [ResumableDownloader] leaves an existing target intact.
    @Test
    public void resumableDownloaderRejectsCorruptPartBeforeRename(@TempDir Path dir) throws Exception {
        byte[] good = "known-good-jar-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] bad = "corrupt-mirror-bytes".getBytes(StandardCharsets.UTF_8);
        String expectedHex = sha256(good);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/bad.jar", ex -> {
            ex.sendResponseHeaders(200, bad.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(bad);
            }
        });
        server.createContext("/good.jar", ex -> {
            ex.sendResponseHeaders(200, good.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(good);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            Path target = dir.resolve("Mindustry.jar");
            byte[] previous = "previous-working-jar".getBytes(StandardCharsets.UTF_8);
            Files.write(target, previous);

            ResumableDownloader downloader = new ResumableDownloader();
            assertThrows(MindustryDownloadPolicy.ArtifactIntegrityException.class, () ->
                    downloader.download("http://127.0.0.1:" + port + "/bad.jar",
                            target, bad.length, expectedHex, null, null));

            assertArrayEquals(previous, Files.readAllBytes(target));
            assertFalse(ResumableDownloader.hasPartial(target));

            downloader.download("http://127.0.0.1:" + port + "/good.jar",
                    target, good.length, expectedHex, null, null);
            assertArrayEquals(good, Files.readAllBytes(target));
        } finally {
            server.stop(0);
        }
    }

    /// Stale corrupt `.part` hitting HTTP 416 is discarded and cleanly re-downloaded from byte 0.
    @Test
    public void resumableDownloaderRecoversFromStaleCorruptPartOn416(@TempDir Path dir) throws Exception {
        byte[] good = "fresh-authentic-jar-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] stale = "stale-corrupted-jar-bytes".getBytes(StandardCharsets.UTF_8);
        assertEquals(good.length, stale.length);
        String expectedHex = sha256(good);
        AtomicInteger requests = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/file.jar", ex -> {
            requests.incrementAndGet();
            if (ex.getRequestHeaders().containsKey("Range")) {
                ex.getResponseHeaders().add("Content-Range", "bytes */" + good.length);
                ex.sendResponseHeaders(416, -1);
                ex.close();
                return;
            }
            ex.sendResponseHeaders(200, good.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(good);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            String url = "http://127.0.0.1:" + port + "/file.jar";
            Path target = dir.resolve("Mindustry.jar");
            Files.write(ResumableDownloader.partPath(target), stale);
            Files.writeString(ResumableDownloader.metaPath(target),
                    "url=" + url + "\netag=\"v1\"\ntotal=" + good.length + "\n");

            ResumableDownloader downloader = new ResumableDownloader();
            downloader.download(url, target, good.length, expectedHex, null, null);

            assertArrayEquals(good, Files.readAllBytes(target));
            assertFalse(ResumableDownloader.hasPartial(target));
            assertEquals(2, requests.get());
        } finally {
            server.stop(0);
        }
    }

    /// [MindustryDownloadPolicy#hasCause] finds wrapped [MindustryDownloadPolicy.ArtifactIntegrityException].
    @Test
    public void hasCauseDetectsWrappedIntegrityException() {
        IOException wrapped = new IOException("mirror failed",
                new MindustryDownloadPolicy.ArtifactIntegrityException("sha256 mismatch"));
        assertTrue(MindustryDownloadPolicy.hasCause(wrapped,
                MindustryDownloadPolicy.ArtifactIntegrityException.class));
        assertFalse(MindustryDownloadPolicy.hasCause(new IOException("plain"),
                MindustryDownloadPolicy.ArtifactIntegrityException.class));
    }

    /// A racing download drops a mirror that serves corrupt bytes and lets the healthy mirror win.
    @Test
    public void mirrorRaceRejectsCorruptMirrorAndAcceptsHealthy(@TempDir Path dir) throws Exception {
        byte[] good = "authentic-release-jar-payload-123456".getBytes(StandardCharsets.UTF_8);
        byte[] corrupt = "tampered--release-jar-payload-123456".getBytes(StandardCharsets.UTF_8);
        String expectedHex = sha256(good);

        HttpServer badMirror = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        badMirror.createContext("/", ex -> {
            if (ex.getRequestHeaders().containsKey("Range")) {
                ex.getResponseHeaders().add("Content-Range", "bytes 0-0/" + corrupt.length);
                ex.sendResponseHeaders(206, 1);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(corrupt[0]);
                }
                return;
            }
            ex.sendResponseHeaders(200, corrupt.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(corrupt);
            }
        });
        HttpServer goodMirror = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        goodMirror.createContext("/", ex -> {
            if (ex.getRequestHeaders().containsKey("Range")) {
                ex.getResponseHeaders().add("Content-Range", "bytes 0-0/" + good.length);
                ex.sendResponseHeaders(206, 1);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(good[0]);
                }
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            ex.sendResponseHeaders(200, good.length);
            try (OutputStream out = ex.getResponseBody()) {
                out.write(good);
            }
        });
        badMirror.start();
        goodMirror.start();
        try {
            String badBase = "http://127.0.0.1:" + badMirror.getAddress().getPort();
            String goodBase = "http://127.0.0.1:" + goodMirror.getAddress().getPort();
            MirrorDownloader downloader = new MirrorDownloader(
                    dir.resolve("cache"), List.of(badBase, goodBase), false, 300);

            Path target = dir.resolve("asset.jar");
            downloader.download("https://github.com/Anuken/Mindustry/releases/download/v160/Mindustry.jar",
                    target, good.length, expectedHex, null, null);
            assertArrayEquals(good, Files.readAllBytes(target));
        } finally {
            badMirror.stop(0);
            goodMirror.stop(0);
        }
    }

    /// Failed fast corrupt mirrors must not occupy KEEP_FASTEST slots and evict healthy slower mirrors.
    @Test
    public void mirrorRaceDoesNotLetFailedCorruptMirrorsEvictHealthySlowMirror(@TempDir Path dir) throws Exception {
        byte[] good = ("authentic-3-mirror-race-" + "x".repeat(4096)).getBytes(StandardCharsets.UTF_8);
        byte[] corrupt = ("tampered--3-mirror-race-" + "y".repeat(4096)).getBytes(StandardCharsets.UTF_8);
        assertEquals(good.length, corrupt.length);
        String expectedHex = sha256(good);

        HttpServer corrupt1 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer corrupt2 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        HttpServer healthySlow = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

        for (HttpServer bad : List.of(corrupt1, corrupt2)) {
            bad.createContext("/", ex -> {
                if (ex.getRequestHeaders().containsKey("Range")) {
                    ex.getResponseHeaders().add("Content-Range", "bytes 0-0/" + corrupt.length);
                    ex.sendResponseHeaders(206, 1);
                    try (OutputStream out = ex.getResponseBody()) {
                        out.write(corrupt[0]);
                    }
                    return;
                }
                ex.sendResponseHeaders(200, corrupt.length);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(corrupt);
                }
            });
        }
        healthySlow.createContext("/", ex -> {
            if (ex.getRequestHeaders().containsKey("Range")) {
                ex.getResponseHeaders().add("Content-Range", "bytes 0-0/" + good.length);
                ex.sendResponseHeaders(206, 1);
                try (OutputStream out = ex.getResponseBody()) {
                    out.write(good[0]);
                }
                return;
            }
            ex.sendResponseHeaders(200, good.length);
            try (OutputStream out = ex.getResponseBody()) {
                int half = good.length / 2;
                out.write(good, 0, half);
                out.flush();
                try {
                    Thread.sleep(250);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                out.write(good, half, good.length - half);
            }
        });

        corrupt1.start();
        corrupt2.start();
        healthySlow.start();
        try {
            List<String> mirrors = List.of(
                    "http://127.0.0.1:" + corrupt1.getAddress().getPort(),
                    "http://127.0.0.1:" + corrupt2.getAddress().getPort(),
                    "http://127.0.0.1:" + healthySlow.getAddress().getPort()
            );
            MirrorDownloader downloader = new MirrorDownloader(dir.resolve("cache"), mirrors, false, 150);
            Path target = dir.resolve("Mindustry.jar");
            downloader.download("https://github.com/Anuken/Mindustry/releases/download/v160/Mindustry.jar",
                    target, good.length, expectedHex, null, null);
            assertArrayEquals(good, Files.readAllBytes(target));
        } finally {
            corrupt1.stop(0);
            corrupt2.stop(0);
            healthySlow.stop(0);
        }
    }

    private static String sha256(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(data));
    }
}
