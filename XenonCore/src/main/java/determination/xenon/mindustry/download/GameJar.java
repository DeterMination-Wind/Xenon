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

import determination.xenon.mindustry.MindustryJarMetadata;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.VersionVariant;
import org.jetbrains.annotations.NotNullByDefault;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.jar.JarFile;

/// Desktop entry point and embedded game build. A valid structure alone cannot authenticate a download.
@NotNullByDefault
public record GameJar(MindustryJarMetadata metadata, int javaRelease) {
    /// Inspect the actual entry point without loading classes or executing downloaded code.
    public static GameJar inspect(Path path) throws IOException {
        try (JarFile jar = new JarFile(path.toFile())) {
            var metadata = MindustryJarMetadata.read(path);
            String main = metadata.mainClass();
            if (main == null || main.contains(".server.") ||
                    !(metadata.isMindustryClient() || main.startsWith("io.anuke.mindustry.")) ||
                    !(jar.getEntry("mindustry/desktop/DesktopLauncher.class") != null ||
                            jar.getEntry("io/anuke/mindustry/desktop/DesktopLauncher.class") != null ||
                            main.startsWith("mindustry.desktop.") || main.startsWith("io.anuke.mindustry.desktop."))) {
                throw new IOException("Expected a Mindustry desktop client with Main-Class");
            }
            var entry = jar.getJarEntry(main.replace('.', '/') + ".class");
            if (entry == null || entry.isDirectory() || entry.getSize() < 24)
                throw new IOException("Missing desktop entry point " + main);
            try (var in = new DataInputStream(jar.getInputStream(entry))) {
                if (in.readInt() != 0xcafebabe) throw new IOException("Invalid desktop class " + main);
                in.readUnsignedShort();
                int major = in.readUnsignedShort();
                if (major < 45) throw new IOException("Invalid class version " + major);
                return new GameJar(metadata, major - 44);
            }
        } catch (IllegalArgumentException | SecurityException ex) {
            throw new IOException("Invalid desktop JAR metadata", ex);
        }
    }

    /// A fork's release number is independent of its underlying Mindustry build.
    public static int estimatedJava(MindustryRemoteVersion release) {
        return release.getVariant() == VersionVariant.VANILLA && release.getBuild() > 0
                && release.getBuild() < 140 ? 8 : 17;
    }

    /// Keep the feed's variant and channel, since X can contain type=official.
    public void applyTo(MindustryVersion version, MindustryRemoteVersion release) {
        version.setVariant(release.getVariant());
        version.setBuildType(release.getBuildType());
        version.setBuild(metadata.build() == null ? release.getBuild() : metadata.build());
        version.setJavaReq(Math.max(javaRelease, estimatedJava(release)));
        version.setReleaseTag(release.getTagName());
    }
}
