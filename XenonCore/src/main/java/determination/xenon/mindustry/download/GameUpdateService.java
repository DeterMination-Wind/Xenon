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

import determination.xenon.mindustry.DataLease;
import determination.xenon.mindustry.InstanceUpdateLockRegistry;
import determination.xenon.mindustry.MindustryEra;
import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.MindustryVersion.GameRevision;
import determination.xenon.mindustry.XenonGameRepository;
import determination.xenon.mindustry.save.FullDataBackup;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.UUID;

/// Game binaries are immutable. The active binary and its fallback change in one manifest write.
@NotNullByDefault
public final class GameUpdateService {
    private GameUpdateService() {}

    /// Changing branches or eras starts in an isolated instance unless the user explicitly opts in.
    public static boolean preferNew(MindustryVersion current, MindustryRemoteVersion release) {
        return current.getVariant() != release.getVariant()
                || MindustryEra.of(current.getVariant(), current.getBuild())
                    != MindustryEra.of(release.getVariant(), release.getBuild())
                || (current.getJarPath() != null && Path.of(current.getJarPath()).isAbsolute());
    }

    /// Pin the selection to the instance manifest the user reviewed.
    public static String snapshot(Path root) throws IOException {
        return MindustryDownloadPolicy.sha256Hex(root.resolve("version.json"));
    }

    /// Get a verified, local rollback candidate for the preflight check.
    public static Path previous(Path root, MindustryVersion version) throws IOException {
        GameRevision previous = version.getPreviousGame();
        if (previous == null) throw new IOException("No previous game");
        Path path = managed(root, root.resolve(previous.jar()));
        verify(path, previous.sha256());
        return path;
    }

    /// Pin the exact bytes accepted during preflight, even for legacy feeds without a digest.
    public static String digest(Path candidate) throws IOException {
        return MindustryDownloadPolicy.sha256Hex(candidate);
    }

    /// Only binaries physically inside this version can participate in an in-place switch.
    private static Path managed(Path root, Path jar) throws IOException {
        Path path = jar.toAbsolutePath().normalize();
        if (!path.startsWith(root) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                || !path.toRealPath().startsWith(root.toRealPath()))
            throw new IOException("External or missing game JAR. Install as a new instance.");
        return path;
    }

    private static void verify(Path file, String hash) throws IOException {
        if (!digest(file).equalsIgnoreCase(hash)) throw new IOException("Game JAR changed after verification");
        GameJar.inspect(file);
    }

    /// Write a new private path. An interrupted copy is never named by version.json.
    private static Path copy(Path root, Path source, String digest) throws IOException {
        Path target = root.resolve("game-" + UUID.randomUUID() + ".jar");
        Files.createFile(target);
        try {
            Files.copy(source, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            verify(target, digest);
            return target;
        } catch (IOException | RuntimeException ex) {
            Files.deleteIfExists(target);
            throw ex;
        }
    }

    /// Install a clean instance without reading or migrating the source instance's data.
    public static void installNew(XenonGameRepository repo, String id, MindustryRemoteVersion release,
                                  Path source, String hash) throws IOException {
        Path root = repo.getVersionRoot(id);
        try (var lease = DataLease.acquire(root)) {
            Files.createDirectory(root);
            Path jar = null;
            try {
                jar = copy(root, source, hash);
                var version = new MindustryVersion();
                version.setId(id);
                version.setName(id);
                version.setJarPath(jar.getFileName().toString());
                GameJar.inspect(jar).applyTo(version, release);
                repo.save(version);
            } catch (IOException | RuntimeException failure) {
                if (jar != null) Files.deleteIfExists(jar);
                Files.deleteIfExists(root);
                throw failure;
            }
        }
    }

    /// Back up all active data locations and switch to a verified download.
    public static void update(XenonGameRepository repo, MindustryVersion version, String snapshot,
                              MindustryRemoteVersion release, Path source, String hash) throws IOException {
        update(repo, version, snapshot, release, source, hash, null);
    }

    /// Back up all active data locations and switch to a verified download, reusing `callerLock` if held.
    public static void update(XenonGameRepository repo, MindustryVersion version, String snapshot,
                              MindustryRemoteVersion release, Path source, String hash,
                              @Nullable InstanceUpdateLockRegistry.LockHandle callerLock) throws IOException {
        switchGame(repo, version, snapshot, release, source, hash, callerLock);
    }

    /// Swap the current and previous game. Never automatically downgrade player data.
    public static void rollback(XenonGameRepository repo, MindustryVersion version, String snapshot) throws IOException {
        rollback(repo, version, snapshot, null);
    }

    /// Swap the current and previous game, reusing `callerLock` if held.
    public static void rollback(XenonGameRepository repo, MindustryVersion version, String snapshot,
                                @Nullable InstanceUpdateLockRegistry.LockHandle callerLock) throws IOException {
        switchGame(repo, version, snapshot, null, null, null, callerLock);
    }

    private static void switchGame(XenonGameRepository repo, MindustryVersion version, String snapshot,
                                   @Nullable MindustryRemoteVersion release,
                                   @Nullable Path source, @Nullable String hash,
                                   @Nullable InstanceUpdateLockRegistry.LockHandle callerLock) throws IOException {
        Path root = repo.getVersionRoot(version);
        Path data = version.resolveDataDir(root);
        Path launch = MindustryLaunchSaveService.resolveLaunchDataDir(root, version);
        String lockId = version.getId() == null ? root.getFileName().toString() : version.getId();
        String reason = release == null ? "game-rollback" : "game-update";
        @Nullable var updateLock = (callerLock != null && callerLock.owns(lockId))
                ? null
                : InstanceUpdateLockRegistry.tryLock(lockId, reason);
        boolean acquiredHere = updateLock != null;
        if (!acquiredHere && (callerLock == null || !callerLock.owns(lockId))) {
            throw new IOException("Instance is currently locked by another update: " + lockId);
        }
        try (var lease = DataLease.acquire(root, data, launch)) {
            if (!snapshot.equals(snapshot(root))) throw new IOException("Instance has changed. Reopen the update dialog.");
            Path current = managed(root, version.resolveJar(root));
            var currentJar = GameJar.inspect(current);
            var old = new GameRevision(root.relativize(current).toString(), digest(current), version.getVariant(),
                    version.getReleaseTag(), version.getBuild(), version.getBuildType(), version.getJavaReq());
            GameRevision previous = version.getPreviousGame();
            GameRevision next;
            Path downloaded = null;
            if (release == null) {
                previous(root, version);
                next = java.util.Objects.requireNonNull(previous);
            } else {
                MindustryVersion staged = new MindustryVersion();
                GameJar.inspect(java.util.Objects.requireNonNull(source)).applyTo(staged, release);
                downloaded = copy(root, source, java.util.Objects.requireNonNull(hash));
                next = new GameRevision(root.relativize(downloaded).toString(), hash, staged.getVariant(),
                        staged.getReleaseTag(), staged.getBuild(), staged.getBuildType(), staged.getJavaReq());
            }
            try {

                if (Files.exists(data)) FullDataBackup.protect(root, data, reason);
                if (!DataLease.canonical(data).equals(DataLease.canonical(launch)) && Files.exists(launch))
                    FullDataBackup.protect(root, launch, reason);
                synchronized (repo) {
                    if (!snapshot.equals(snapshot(root))) throw new IOException("Instance changed during backup");
                    try {
                        apply(version, next);
                        version.setPreviousGame(new GameRevision(old.jar(), old.sha256(), old.variant(), old.tag(),
                                currentJar.metadata().build() == null ? old.build() : currentJar.metadata().build(),
                                old.buildType(), Math.max(old.javaReq(), currentJar.javaRelease())));
                        repo.save(version);
                    } catch (IOException | RuntimeException failure) {
                        apply(version, old);
                        version.setPreviousGame(previous);
                        throw failure;
                    }
                }
            } catch (IOException | RuntimeException failure) {
                if (downloaded != null) Files.deleteIfExists(downloaded);
                throw failure;
            }
        } finally {
            if (acquiredHere && updateLock != null) {
                updateLock.close();
            }
        }
    }

    private static void apply(MindustryVersion version, GameRevision revision) {
        version.setJarPath(revision.jar());
        version.setVariant(revision.variant());
        version.setReleaseTag(revision.tag());
        version.setBuild(revision.build());
        version.setBuildType(revision.buildType());
        version.setJavaReq(revision.javaReq());
    }
}
