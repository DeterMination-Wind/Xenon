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
package determination.xenon.mindustry.modpack;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import determination.xenon.mindustry.ImportFingerprint;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.util.DigestUtils;
import determination.xenon.util.io.FileUtils;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/// Replay a [XenonModpackPacker]-produced zip onto a fresh Mindustry version
/// directory. Manifest-listed files are extracted verbatim; the launcher hands
/// the user back a ready-to-launch [MindustryVersion] with its original and
/// core import fingerprints recorded for duplicate detection.
@NotNullByDefault
public final class XenonModpackInstaller {
    private static final Gson GSON = new Gson();

    private XenonModpackInstaller() {
    }

    /// Install `zipFile` into `versions/<targetId>/`. The caller-provided
    /// [XenonGameRepository] is updated with a fresh [MindustryVersion] entry.
    ///
    /// @param repo     repository owning the target version directory
    /// @param zipFile  `.xenon` modpack archive to extract
    /// @param targetId instance id for the newly created version
    /// @return the registered version
    /// @throws IOException when the archive is invalid or extraction fails
    public static MindustryVersion install(XenonGameRepository repo,
                                           Path zipFile,
                                           String targetId) throws IOException {
        ImportFingerprint fingerprint = ImportFingerprint.forModpack(zipFile);

        Path versionRoot = repo.getVersionRoot(targetId);
        Files.createDirectories(versionRoot.getParent());
        if (Files.exists(versionRoot, LinkOption.NOFOLLOW_LINKS) || repo.has(targetId)) {
            throw new IOException("Instance directory already exists: " + targetId);
        }
        Path stage = Files.createTempDirectory(versionRoot.getParent(), ".import-");
        boolean published = false;
        try {
            MindustryVersion version = extract(zipFile, targetId, stage, fingerprint);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            // A competing import may have claimed this id during extraction.
            Files.move(stage, versionRoot);
            published = true;
            repo.save(version);
            return version;
        } catch (IOException | RuntimeException failure) {
            try {
                FileUtils.deleteDirectory(published ? versionRoot : stage);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /// Validate the archive in a private directory before registering the instance.
    private static MindustryVersion extract(Path zipFile, String targetId, Path versionRoot,
                                            ImportFingerprint fingerprint) throws IOException {
        Path dataDir = versionRoot.resolve(".data");
        Files.createDirectories(dataDir);

        @Nullable XenonModpackPacker.XenonModpackManifest manifest = null;
        Path targetJar = versionRoot.resolve(targetId + ".jar");
        var actual = new HashMap<String, XenonModpackPacker.XenonModpackManifest.Entry>();

        try (ZipFile archive = new ZipFile(zipFile.toFile());
             InputStream is = Files.newInputStream(zipFile);
             ZipInputStream zip = new ZipInputStream(is)) {
            if (archive.getEntry(XenonModpackPacker.MANIFEST) == null) {
                throw new IOException("Missing archive manifest");
            }
            ZipEntry e;
            boolean sawManifest = false;
            while ((e = zip.getNextEntry()) != null) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                String name = e.getName();
                if (e.isDirectory()) continue;
                if (name.equals(XenonModpackPacker.MANIFEST)) {
                    if (sawManifest) throw new IOException("Duplicate archive manifest");
                    sawManifest = true;
                    String json = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                    manifest = GSON.fromJson(json, XenonModpackPacker.XenonModpackManifest.class);
                    continue;
                }
                Path dst = dataDir.resolve(name).normalize();
                if (!dst.startsWith(dataDir) || dst.equals(dataDir)) {
                    throw new IOException("Invalid modpack entry: " + name);
                }
                if (name.equals(XenonModpackPacker.GAME_JAR)) dst = targetJar;
                Files.createDirectories(dst.getParent());
                var digest = DigestUtils.getDigest("SHA-1");
                long size = Files.copy(new DigestInputStream(zip, digest), dst);
                actual.put(name, new XenonModpackPacker.XenonModpackManifest.Entry(
                        name, size, HexFormat.of().formatHex(digest.digest()), "bundled"));
            }
        } catch (JsonParseException | IllegalArgumentException malformed) {
            throw new IOException("Invalid modpack archive", malformed);
        }

        if (manifest == null) {
            throw new IOException("Modpack missing " + XenonModpackPacker.MANIFEST);
        }
        if (!Files.isRegularFile(targetJar) || Files.size(targetJar) == 0) {
            throw new IOException("Modpack missing bundled Mindustry client jar");
        }

        // Older packs supplied no file list. When present, validate every bundled entry.
        if (manifest.files != null && !manifest.files.isEmpty()) {
            for (var expected : manifest.files) {
                if (expected == null || expected.path == null) throw new IOException("Invalid manifest entry");
                if (!"bundled".equals(expected.source)) continue;
                var entry = actual.remove(expected.path);
                if (entry == null || entry.size != expected.size || entry.sha1 == null
                        || !entry.sha1.equalsIgnoreCase(expected.sha1)) {
                    throw new IOException("Modpack content mismatch: " + expected.path);
                }
            }
        }

        MindustryVersion v = new MindustryVersion();
        v.setId(targetId);
        v.setName(manifest.name == null ? targetId : manifest.name);
        v.setVariant(manifest.variant);
        v.setBuild(manifest.minBuild);
        v.setBuildType(manifest.buildType == null ? "custom" : manifest.buildType);
        v.setReleaseTag(manifest.releaseTag == null ? "" : manifest.releaseTag);
        if (!manifest.sanitized) {
            if (manifest.keep > 0) v.setAutoBackupKeep(manifest.keep);
            if (manifest.budgetMiB > 0) v.setBackupBudgetMiB(manifest.budgetMiB);
        }
        v.setJarPath(targetId + ".jar");
        int minimum = v.getVariant() != determination.xenon.mindustry.VersionVariant.MINDUSTRY_X
                && manifest.minBuild > 0 && manifest.minBuild < 140 ? 8 : 17;
        v.setJavaReq(Math.max(minimum, manifest.javaRelease));
        v.setImportSourceSha256(fingerprint.sourceSha256());
        v.setImportCoreFingerprint(fingerprint.coreFingerprint());
        return v;
    }
}
