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
package determination.xenon.mindustry;

import determination.xenon.mindustry.modpack.XenonModpackInstaller;
import determination.xenon.mindustry.modpack.XenonModpackPacker;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/// Tests original file SHA-256 and repack-resilient core fingerprint recording
/// and duplicate-import detection in [ImportFingerprint].
@NotNullByDefault
public final class ImportFingerprintTest {

    /// Identical jar re-imported under a different file name matches by
    /// original file SHA-256 first.
    @Test
    public void jarDuplicatePrioritizesOriginalFingerprint(@TempDir Path tempDir) throws IOException {
        XenonGameRepository repo = new XenonGameRepository(tempDir.resolve("versions"));
        Path originalJar = createSampleJar(tempDir.resolve("Mindustry-160.jar"), 160, "official", 1_700_000_000_000L);
        Path renamedCopy = tempDir.resolve("renamed-client.jar");
        Files.copy(originalJar, renamedCopy);

        ImportFingerprint fp = ImportFingerprint.forJar(originalJar);
        assertEquals(64, fp.sourceSha256().length());
        assertNotNull(fp.coreFingerprint());

        MindustryVersion installed = new MindustryVersion();
        installed.setId("v160");
        installed.setName("Mindustry 160");
        installed.setVariant(VersionVariant.VANILLA);
        installed.setBuild(160);
        installed.setImportSourceSha256(fp.sourceSha256());
        installed.setImportCoreFingerprint(fp.coreFingerprint());
        repo.save(installed);
        repo.refresh();

        MindustryVersion reloaded = repo.get("v160").orElseThrow();
        assertEquals(fp.sourceSha256(), reloaded.getImportSourceSha256());
        assertEquals(fp.coreFingerprint(), reloaded.getImportCoreFingerprint());

        Optional<ImportFingerprint.DuplicateMatch> match = repo.findDuplicateImport(renamedCopy);
        assertTrue(match.isPresent());
        assertEquals("v160", match.get().existing().getId());
        assertEquals(ImportFingerprint.MatchKind.ORIGINAL_FINGERPRINT, match.get().kind());
    }

    /// A repacked jar with different zip entry timestamps has a different outer
    /// SHA-256 but still matches via core fingerprint.
    @Test
    public void repackedJarMatchesByCoreFingerprint(@TempDir Path tempDir) throws IOException {
        XenonGameRepository repo = new XenonGameRepository(tempDir.resolve("versions"));
        Path originalJar = createSampleJar(tempDir.resolve("orig.jar"), 160, "official", 1_700_000_000_000L);
        Path repackedJar = createSampleJar(tempDir.resolve("repacked.jar"), 160, "official", 1_710_000_000_000L);

        ImportFingerprint origFp = ImportFingerprint.forJar(originalJar);
        ImportFingerprint repackedFp = ImportFingerprint.forJar(repackedJar);
        assertNotEquals(origFp.sourceSha256(), repackedFp.sourceSha256());
        assertEquals(origFp.coreFingerprint(), repackedFp.coreFingerprint());

        MindustryVersion installed = new MindustryVersion();
        installed.setId("v160");
        installed.setImportSourceSha256(origFp.sourceSha256());
        installed.setImportCoreFingerprint(origFp.coreFingerprint());
        repo.save(installed);

        Optional<ImportFingerprint.DuplicateMatch> match = repo.findDuplicateImport(repackedJar);
        assertTrue(match.isPresent());
        assertEquals("v160", match.get().existing().getId());
        assertEquals(ImportFingerprint.MatchKind.CORE_FINGERPRINT, match.get().kind());
    }

    /// Different build jars do not produce false duplicate matches.
    @Test
    public void distinctJarDoesNotMatch(@TempDir Path tempDir) throws IOException {
        XenonGameRepository repo = new XenonGameRepository(tempDir.resolve("versions"));
        Path jar160 = createSampleJar(tempDir.resolve("v160.jar"), 160, "official", 1_700_000_000_000L);
        Path jar161 = createSampleJar(tempDir.resolve("v161.jar"), 161, "official", 1_700_000_000_000L);

        ImportFingerprint fp160 = ImportFingerprint.forJar(jar160);
        MindustryVersion installed = new MindustryVersion();
        installed.setId("v160");
        installed.setImportSourceSha256(fp160.sourceSha256());
        installed.setImportCoreFingerprint(fp160.coreFingerprint());
        repo.save(installed);

        assertTrue(repo.findDuplicateImport(jar161).isEmpty());
    }

    /// Legacy instances imported before fingerprint tracking still detect
    /// duplicates against their on-disk jar.
    @Test
    public void legacyInstanceWithoutStoredFingerprintsStillDetectsDuplicate(@TempDir Path tempDir) throws IOException {
        XenonGameRepository repo = new XenonGameRepository(tempDir.resolve("versions"));
        Path sourceJar = createSampleJar(tempDir.resolve("legacy-src.jar"), 159, "official", 1_700_000_000_000L);

        MindustryVersion legacy = new MindustryVersion();
        legacy.setId("legacy-159");
        legacy.setJarPath("legacy-159.jar");
        Path root = repo.save(legacy);
        Files.copy(sourceJar, root.resolve("legacy-159.jar"));

        Optional<ImportFingerprint.DuplicateMatch> match = repo.findDuplicateImport(sourceJar);
        assertTrue(match.isPresent());
        assertEquals("legacy-159", match.get().existing().getId());
        assertEquals(ImportFingerprint.MatchKind.ORIGINAL_FINGERPRINT, match.get().kind());
    }

    /// Installing a `.xenon` modpack records both fingerprints; re-importing
    /// the exact file matches by original hash, while a sanitized/repacked copy
    /// with a new export timestamp and modified `settings.bin` matches by core
    /// fingerprint.
    @Test
    public void modpackInstallRecordsFingerprintsAndDetectsRepackedDuplicate(@TempDir Path tempDir) throws IOException {
        XenonGameRepository repo = new XenonGameRepository(tempDir.resolve("versions"));
        Path gameJar = createSampleJar(tempDir.resolve("game.jar"), 160, "official", 1_700_000_000_000L);

        Path modpack1 = createSampleModpack(
                tempDir.resolve("pack.xenon"),
                gameJar,
                "2026-12-01T00:00:00Z",
                "settings-with-uuid",
                1_700_000_000_000L);
        Path modpackRepacked = createSampleModpack(
                tempDir.resolve("pack-sanitized.xenon"),
                gameJar,
                "2026-12-03T12:34:56Z",
                "settings-sanitized",
                1_710_000_000_000L);

        MindustryVersion installed = XenonModpackInstaller.install(repo, modpack1, "pack-inst");
        assertNotNull(installed.getImportSourceSha256());
        assertNotNull(installed.getImportCoreFingerprint());
        assertEquals(ImportFingerprint.sha256(modpack1), installed.getImportSourceSha256());

        Optional<ImportFingerprint.DuplicateMatch> exactMatch = repo.findDuplicateImport(modpack1);
        assertTrue(exactMatch.isPresent());
        assertEquals("pack-inst", exactMatch.get().existing().getId());
        assertEquals(ImportFingerprint.MatchKind.ORIGINAL_FINGERPRINT, exactMatch.get().kind());

        assertNotEquals(ImportFingerprint.sha256(modpack1), ImportFingerprint.sha256(modpackRepacked));
        Optional<ImportFingerprint.DuplicateMatch> repackedMatch = repo.findDuplicateImport(modpackRepacked);
        assertTrue(repackedMatch.isPresent());
        assertEquals("pack-inst", repackedMatch.get().existing().getId());
        assertEquals(ImportFingerprint.MatchKind.CORE_FINGERPRINT, repackedMatch.get().kind());
    }

    private static Path createSampleJar(Path target, int build, String type, long entryTimeMillis) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, "mindustry.desktop.DesktopLauncher");
        try (OutputStream os = Files.newOutputStream(target);
             JarOutputStream jos = new JarOutputStream(os, manifest)) {
            ZipEntry props = new ZipEntry(MindustryJarMetadata.VERSION_PROPERTIES);
            props.setTime(entryTimeMillis);
            jos.putNextEntry(props);
            jos.write(("number=8\nbuild=" + build + "\ntype=" + type + "\nmodifier=release\n")
                    .getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();

            ZipEntry classStub = new ZipEntry("mindustry/desktop/DesktopLauncher.class");
            classStub.setTime(entryTimeMillis);
            jos.putNextEntry(classStub);
            jos.write(("stub-" + build).getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return target;
    }

    private static Path createSampleModpack(Path target,
                                            Path gameJar,
                                            String exportedAt,
                                            String settingsContent,
                                            long entryTimeMillis) throws IOException {
        String manifestJson = """
                {
                  "name": "Demo Pack",
                  "version": "1",
                  "variant": "VANILLA",
                  "minBuild": 160,
                  "exportedAt": "%s",
                  "sanitized": true
                }
                """.formatted(exportedAt);
        try (OutputStream os = Files.newOutputStream(target);
             ZipOutputStream zos = new ZipOutputStream(os)) {
            writeZipEntry(zos, XenonModpackPacker.MANIFEST,
                    manifestJson.getBytes(StandardCharsets.UTF_8), entryTimeMillis);
            writeZipEntry(zos, XenonModpackPacker.GAME_JAR,
                    Files.readAllBytes(gameJar), entryTimeMillis);
            writeZipEntry(zos, "mods/example-mod.zip",
                    "mod-content".getBytes(StandardCharsets.UTF_8), entryTimeMillis);
            writeZipEntry(zos, "settings.bin",
                    settingsContent.getBytes(StandardCharsets.UTF_8), entryTimeMillis);
        }
        return target;
    }

    private static void writeZipEntry(ZipOutputStream zos,
                                      String name,
                                      byte[] data,
                                      long entryTimeMillis) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setTime(entryTimeMillis);
        zos.putNextEntry(entry);
        zos.write(data);
        zos.closeEntry();
    }
}
