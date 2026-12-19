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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import determination.xenon.mindustry.cloud.MindustryCloudSyncBaseline;
import determination.xenon.mindustry.playtime.MindustryPlaytimeStore;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.mindustry.save.FullDataBackup;
import determination.xenon.mindustry.migrate.InstanceDataMigration;
import determination.xenon.util.io.FileUtils;
import determination.xenon.util.logging.Logger;
import determination.xenon.util.platform.OperatingSystem;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * On-disk registry of Mindustry client versions installed under
 * {@code <config>/versions/<vid>/}.
 *
 * <p>Each subdirectory normally contains a {@code version.json} that
 * deserialises into a {@link MindustryVersion}; older global installs may
 * still use {@code <id>/<id>.json}. Minecraft manifests are ignored by
 * checking for Mindustry-specific fields before deserialisation.</p>
 *
 * <p>This is intentionally <em>parallel to</em> HMCL's
 * {@code HMCLGameRepository} rather than replacing it — the HMCL UI keeps
 * its repository for legacy code paths, and Mindustry-aware UI screens
 * read from this class instead.</p>
 */
public final class XenonGameRepository {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String VERSION_JSON = "version.json";
    /** Ids accepted for Mindustry instances; an id doubles as a directory name. */
    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9._-]+");

    private final Path versionsRoot;
    private final Map<String, MindustryVersion> versions = new LinkedHashMap<>();
    /// Timestamp of the last completed [#refresh()], or `0` before any scan.
    private long lastRefreshNanos;

    public XenonGameRepository(Path versionsRoot) {
        this.versionsRoot = versionsRoot.toAbsolutePath().normalize();
    }

    public Path getVersionsRoot() {
        return versionsRoot;
    }

    /**
     * Returns whether {@code id} is usable as a Mindustry instance id. The id
     * is also the version directory name and the default jar file name, so it
     * must not contain path separators or other special characters.
     *
     * @param id the candidate instance id
     * @return {@code true} when the id consists of letters, digits, dots,
     *         dashes and underscores only
     */
    public static boolean isValidId(@Nullable String id) {
        if (id == null || id.isBlank() || !VALID_ID.matcher(id).matches()) {
            return false;
        }
        return !id.equals(".") && !id.equals("..") && !id.chars().allMatch(c -> c == '.');
    }

    /** Re-read all version manifests under {@code versionsRoot}. Safe to call repeatedly. */
    public synchronized void refresh() {
        versions.clear();
        if (!Files.isDirectory(versionsRoot)) {
            lastRefreshNanos = System.nanoTime();
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(versionsRoot)) {
            for (Path dir : stream) {
                if (!Files.isDirectory(dir)) continue;
                String dirName = dir.getFileName().toString();
                // Accept both manifest layouts: the canonical
                // <id>/version.json and the legacy <id>/<id>.json that
                // earlier Xenon installs wrote out.
                Path json = dir.resolve(VERSION_JSON);
                if (!Files.isRegularFile(json)) {
                    Path legacy = dir.resolve(dirName + ".json");
                    if (Files.isRegularFile(legacy)) {
                        json = legacy;
                    } else {
                        continue;
                    }
                }
                try {
                    String text = Files.readString(json);
                    if (!isMindustryManifest(text)) {
                        continue;
                    }
                    MindustryVersion v = GSON.fromJson(text, MindustryVersion.class);
                    if (v == null) continue;
                    if (v.getId() == null || v.getId().isBlank()) {
                        v.setId(dirName);
                    } else if (!dirName.equals(v.getId())) {
                        // The directory name is authoritative. Renaming an
                        // instance used to rewrite only the legacy <id>.json
                        // scraped by HMCL, leaving id/jarPath pointing at the
                        // previous directory; adopt the directory name and
                        // repair the jar path so the instance stays usable.
                        String staleId = v.getId();
                        String displayName = v.getName();
                        Logger.LOG.warning("Mindustry instance directory " + dirName
                                + " contains manifest id " + staleId + "; adopting the directory name");
                        v.setId(dirName);
                        if (displayName.equals(staleId)) {
                            v.setName(dirName);
                        }
                        repairJarPath(dir, v, staleId);
                    }
                    v.setRepositoryRoot(versionsRoot);
                    versions.put(v.getId(), v);
                } catch (Exception ex) {
                    Logger.LOG.warning("Failed to load Mindustry version " + dirName + ": " + ex);
                }
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
        lastRefreshNanos = System.nanoTime();
    }

    /// Re-reads the version manifests at most once per `interval` when
    /// instances are already loaded.
    ///
    /// Callers that refresh on every UI navigation use this to avoid
    /// re-scanning the versions directory on each tab switch. An empty
    /// registry is always rescanned, so the first instance installed after
    /// startup appears immediately.
    ///
    /// @param interval minimum time between two full scans
    public synchronized void refreshThrottled(Duration interval) {
        if (!versions.isEmpty()
                && lastRefreshNanos != 0L
                && System.nanoTime() - lastRefreshNanos < interval.toNanos()) {
            return;
        }
        refresh();
    }

    public synchronized boolean has(String id) {
        if (versions.containsKey(id)) {
            return true;
        }
        return OperatingSystem.CURRENT_OS == OperatingSystem.WINDOWS
                && versions.keySet().stream().anyMatch(existing -> existing.equalsIgnoreCase(id));
    }

    public synchronized Optional<MindustryVersion> get(String id) {
        return Optional.ofNullable(versions.get(id));
    }

    /// Checks whether `file` duplicates an already-installed instance in this
    /// repository, prioritizing the recorded original file SHA-256 before
    /// falling back to the repack-resilient core fingerprint.
    ///
    /// @param file candidate local `.jar` or `.xenon` file
    /// @return matching installed instance details, or empty when unique
    /// @throws IOException when `file` cannot be read
    public Optional<ImportFingerprint.DuplicateMatch> findDuplicateImport(Path file) throws IOException {
        return ImportFingerprint.findDuplicate(this, file);
    }

    public synchronized Collection<MindustryVersion> all() {
        return new ArrayList<>(versions.values());
    }

    public synchronized int size() {
        return versions.size();
    }

    public Path getVersionRoot(String id) {
        if (!isValidId(id)) {
            throw new IllegalArgumentException("Invalid Mindustry version id: " + id);
        }
        Path resolved = versionsRoot.resolve(id).toAbsolutePath().normalize();
        if (!versionsRoot.equals(resolved.getParent())) {
            throw new IllegalArgumentException("Mindustry version id escapes versions root: " + id);
        }
        return resolved;
    }

    /**
     * Resolve a version using its owning repository marker when available.
     * This keeps instances loaded from another cached repository on their own
     * disk root even if a caller also has a current-profile repository.
     */
    public Path getVersionRoot(MindustryVersion version) {
        if (version == null || !isValidId(version.getId())) {
            throw new IllegalArgumentException("Mindustry version id must be valid");
        }
        Path base = (version.getRepositoryRoot() == null ? versionsRoot : version.getRepositoryRoot())
                .toAbsolutePath().normalize();
        Path resolved = base.resolve(version.getId()).toAbsolutePath().normalize();
        if (!base.equals(resolved.getParent())) {
            throw new IllegalArgumentException("Mindustry version id escapes versions root: " + version.getId());
        }
        return resolved;
    }

    public Path getDataDir(String id) throws VersionNotFoundException {
        MindustryVersion v = versions.get(id);
        if (v == null) throw new VersionNotFoundException(id);
        return v.resolveDataDir(getVersionRoot(v));
    }

    public Path getJar(String id) throws VersionNotFoundException {
        MindustryVersion v = versions.get(id);
        if (v == null) throw new VersionNotFoundException(id);
        return v.resolveJar(getVersionRoot(v));
    }

    /**
     * Persist a version (creating its directory if needed) and refresh
     * the in-memory cache. Returns the resolved version-root directory.
     */
    public synchronized Path save(MindustryVersion version) throws IOException {
        if (version.getId() == null || version.getId().isBlank()) {
            throw new IllegalArgumentException("Mindustry version id must be set");
        }
        version.setRepositoryRoot(versionsRoot);
        Path root = getVersionRoot(version);
        Files.createDirectories(root);
        Path json = root.resolve(VERSION_JSON);
        Path staged = Files.createTempFile(root, "version-", ".tmp");
        try {
            Files.writeString(staged, GSON.toJson(version), StandardCharsets.UTF_8);
            try {
                Files.move(staged, json, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                // Never remove an existing manifest before its replacement has committed.
                Files.move(staged, json);
            }
        } finally {
            Files.deleteIfExists(staged);
        }
        versions.put(version.getId(), version);
        return root;
    }

    /**
     * Renames an installed instance: moves {@code versionsRoot/<from>} to
     * {@code versionsRoot/<to>}, rewrites {@code version.json} and keeps the jar
     * file name in sync. Stale {@code <from>.json} copies that HMCL's Minecraft
     * repository scan used to write into Mindustry directories are removed.
     *
     * <p>Nothing is changed when the target id is invalid or taken, when the
     * instance directory cannot be moved (for example because the game is
     * running) or when the manifest cannot be rewritten; a partially completed
     * rename is rolled back.</p>
     *
     * @param from the current instance id
     * @param to the new instance id
     * @return {@code true} when the instance was renamed
     */
    public synchronized boolean renameVersion(@Nullable String from, @Nullable String to) {
        if (from == null || to == null || from.isBlank() || to.isBlank()
                || from.equals(to) || !isValidId(to)) {
            return false;
        }

        String sourceId = from;
        MindustryVersion version = versions.get(sourceId);
        if (version == null) {
            for (Map.Entry<String, MindustryVersion> entry : versions.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(from)) {
                    sourceId = entry.getKey();
                    version = entry.getValue();
                    break;
                }
            }
        }
        if (version == null) {
            Logger.LOG.warning("Cannot rename unknown Mindustry instance " + from);
            return false;
        }

        // A pure case change touches the same directory, so the regular
        // conflict check must not reject it.
        boolean caseOnlyRename = to.equalsIgnoreCase(sourceId) && !to.equals(sourceId);
        if (!caseOnlyRename && has(to)) {
            return false;
        }

        Path sourceRoot = versionsRoot.resolve(sourceId);
        Path targetRoot = versionsRoot.resolve(to);
        if (!Files.isDirectory(sourceRoot) || (!caseOnlyRename && Files.exists(targetRoot))) {
            Logger.LOG.warning("Cannot rename Mindustry instance " + sourceId + ": "
                    + sourceRoot + " is not a directory or " + targetRoot + " already exists");
            return false;
        }

        String previousId = version.getId();
        String previousName = version.getName();
        String previousJarPath = version.getJarPath();

        try {
            Files.move(sourceRoot, targetRoot);
        } catch (IOException | RuntimeException ex) {
            Logger.LOG.warning("Unable to move Mindustry instance " + sourceId + " to " + to, ex);
            return false;
        }

        try {
            version.setId(to);
            if (previousName.isBlank() || previousName.equals(previousId) || previousName.equals(sourceId)) {
                version.setName(to);
            }
            renameJarIfNeeded(targetRoot, version, sourceId, to);
            save(version);
            deleteLegacyManifestCopy(targetRoot, sourceId);
            versions.remove(sourceId);
            versions.put(to, version);
            return true;
        } catch (IOException | RuntimeException ex) {
            Logger.LOG.warning("Unable to rewrite the manifest after renaming "
                    + sourceId + " to " + to, ex);
            version.setId(previousId);
            version.setName(previousName);
            if (!java.util.Objects.equals(version.getJarPath(), previousJarPath)) {
                Path renamed = version.resolveJar(targetRoot);
                try {
                    Files.move(renamed, renamed.resolveSibling(sourceId + ".jar"));
                } catch (IOException failure) {
                    Logger.LOG.warning("Failed to restore renamed game JAR " + renamed, failure);
                }
            }
            version.setJarPath(previousJarPath);
            try {
                if (Files.exists(targetRoot) && !Files.exists(sourceRoot)) {
                    Files.move(targetRoot, sourceRoot);
                }
            } catch (IOException restoreFailure) {
                Logger.LOG.warning("Unable to restore " + sourceRoot + " after a failed rename", restoreFailure);
            }
            return false;
        }
    }

    /// Copies an installed instance to a new id, optionally taking the game
    /// data directory and the player settings with it.
    ///
    /// The destination always has isolated data. Optional data comes from the
    /// active runtime, including custom and shared roots. Identity removal also
    /// excludes old recovery paths and the source ZIP. Cloud slots are detached.
    ///
    /// A `xenon-playtime.jsonl` playtime journal is treated as game data as
    /// well, so a copy without data starts with a fresh playtime history. An
    /// absolute external jar path is shared as-is (the source install must
    /// stay in place); a default-named relative jar is renamed to the new id.
    ///
    /// @param fromId the source instance id
    /// @param toId the new instance id; must be valid, unused and different
    /// @param copyData whether to copy the active game data directory
    /// @param copySettings whether to retain player identity and server list
    /// @return the persisted copy of the source instance
    /// @throws IOException when validation fails or the copy cannot be written;
    ///                     a partially written target directory is removed
    public synchronized MindustryVersion copyVersion(String fromId, String toId,
                                                     boolean copyData, boolean copySettings) throws IOException {
        if (!isValidId(toId)) {
            throw new IOException("Invalid Mindustry instance id: " + toId);
        }

        // The directory name is authoritative, so resolve the source entry the
        // same case-insensitive way renameVersion does on Windows.
        MindustryVersion source = versions.get(fromId);
        String sourceId = fromId;
        if (source == null) {
            for (Map.Entry<String, MindustryVersion> entry : versions.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(fromId)) {
                    sourceId = entry.getKey();
                    source = entry.getValue();
                    break;
                }
            }
        }
        if (source == null) {
            throw new IOException("Cannot copy unknown Mindustry instance " + fromId);
        }
        if (sourceId.equals(toId) || has(toId)) {
            throw new IOException("Mindustry instance " + toId + " already exists");
        }

        Path sourceRoot = versionsRoot.resolve(sourceId);
        Path targetRoot = versionsRoot.resolve(toId);
        if (!Files.isDirectory(sourceRoot)) {
            throw new IOException("Mindustry instance directory does not exist: " + sourceRoot);
        }
        if (Files.exists(targetRoot)) {
            throw new IOException("Mindustry instance directory already exists: " + targetRoot);
        }

        Path active = MindustryLaunchSaveService.resolveLaunchDataDir(sourceRoot, source);
        try (var lease = DataLease.acquire(sourceRoot, active, targetRoot)) {
            Path baseData = DataLease.canonical(source.resolveDataDir(sourceRoot));
            Path physicalRoot = DataLease.canonical(sourceRoot);
            Predicate<String> filter = entry -> {
                Path relative = Path.of(entry).normalize();
                if (!baseData.equals(physicalRoot) && baseData.startsWith(physicalRoot)
                        && relative.startsWith(physicalRoot.relativize(baseData))) return false;
                String first = entry.replace('\\', '/').split("/", 2)[0];
                if (physicalRoot.equals(baseData) && FullDataBackup.isManaged(first)) return false;
                if (first.equalsIgnoreCase(MindustryCloudSyncBaseline.FILE_NAME)
                        || first.equalsIgnoreCase(".cloud-baselines")
                        || first.equalsIgnoreCase(".trash") || first.equalsIgnoreCase(".xenon-recovery")
                        || first.equalsIgnoreCase(".xenon-backups") || first.startsWith(".xenon-stage-")
                        || first.equalsIgnoreCase(FullDataBackup.DIRECTORY)) return false;
                return !first.equalsIgnoreCase(MindustryLaunchSaveService.RUNTIMES_DIR)
                        && !first.equalsIgnoreCase(".data")
                        && !first.equalsIgnoreCase(MindustryLaunchSaveService.ARCHIVES_DIR)
                        && !first.equalsIgnoreCase(MindustryLaunchSaveService.RUNTIME_BACKUPS_DIR)
                        && !first.equalsIgnoreCase(MindustryPlaytimeStore.FILE_NAME);
            };
            Files.createDirectory(targetRoot);
            try {
                FileUtils.copyDirectory(sourceRoot, targetRoot, filter);

                // Round-trip through Gson so the copy is a detached instance: the
                // transient repositoryRoot is never serialized, and later edits on
                // the copy cannot mutate the source manifest.
                MindustryVersion copy = GSON.fromJson(GSON.toJson(source), MindustryVersion.class);
                if (copy == null) {
                    throw new IOException("Failed to serialize Mindustry instance " + sourceId);
                }
                copy.setId(toId);
                copy.setName(toId);
                copy.setRepositoryRoot(versionsRoot);
                copy.setLaunchSaveFile(null);
                copy.setDataDirPolicy(DataDirectoryPolicy.ISOLATED);
                copy.setCustomDataDir(null);
                if (copyData) {
                    Path data = MindustryLaunchSaveService.ensureLaunchDataDir(sourceRoot, source);
                    InstanceDataMigration.runLeased(new InstanceDataMigration.Request(sourceRoot, data, targetRoot,
                            copy.resolveDataDir(targetRoot), java.util.EnumSet.allOf(InstanceDataMigration.Category.class),
                            false, !copySettings), null);
                }
                copy.setCloudAutoSync(false);
                copy.setCloudArchiveSlotId(null);
                // Keeps the default-named jar in sync with the new id; external
                // absolute jars are deliberately shared instead of copied.
                renameJarIfNeeded(targetRoot, copy, sourceId, toId);
                deleteLegacyManifestCopy(targetRoot, sourceId);
                save(copy);
                return copy;
            } catch (IOException | RuntimeException ex) {
                // Best-effort cleanup of a partial copy; the source instance and any
                // externally shared jar are left untouched.
                if (FileUtils.deleteDirectoryQuietly(targetRoot)) {
                    Logger.LOG.warning("Removed the incomplete Mindustry instance copy " + targetRoot);
                }
                throw ex;
            }
        }
    }

    /** Remove a version entry on disk. Returns true if anything was deleted. */
    public synchronized boolean delete(String id) throws IOException {
        Path root = getVersionRoot(id);
        boolean removed = versions.remove(id) != null;
        if (Files.isDirectory(root)) {
            // An instance root holds saves, mods and schematics, so prefer
            // the platform trash over an unrecoverable recursive delete.
            if (!FileUtils.moveToTrash(root)) {
                FileUtils.deleteDirectory(root);
            }
            removed = true;
        }
        return removed;
    }

    public synchronized List<String> ids() {
        return new ArrayList<>(versions.keySet());
    }

    /**
     * Repoints a manifest whose relative jar path no longer exists at the jar
     * file that is actually present in {@code directory}. This repairs entries
     * that were renamed while their manifest still referenced the old id.
     */
    private static void repairJarPath(Path directory, MindustryVersion version, String staleId) {
        String jarPath = version.getJarPath();
        if (jarPath == null || jarPath.isBlank()) {
            Path defaultJar = directory.resolve(version.getId() + ".jar");
            if (Files.isRegularFile(defaultJar)) {
                version.setJarPath(directory.relativize(defaultJar).toString());
            }
            return;
        }

        Path declared;
        try {
            declared = Path.of(jarPath);
        } catch (InvalidPathException ex) {
            return;
        }
        if (declared.isAbsolute() || Files.isRegularFile(directory.resolve(declared).normalize())) {
            return;
        }

        Path fallback = directory.resolve(version.getId() + ".jar");
        if (Files.isRegularFile(fallback)) {
            Logger.LOG.warning("Mindustry instance " + version.getId() + " referenced the missing jar "
                    + jarPath + " (renamed from " + staleId + "); using " + fallback.getFileName());
            version.setJarPath(directory.relativize(fallback).toString());
        }
    }

    /** Moves {@code <fromId>.jar} to {@code <toId>.jar} when the manifest uses the default naming. */
    private static void renameJarIfNeeded(Path directory, MindustryVersion version,
                                          String fromId, String toId) throws IOException {
        String jarPath = version.getJarPath();
        if (jarPath == null || jarPath.isBlank()) {
            renameJar(directory.resolve(fromId + ".jar"), directory.resolve(toId + ".jar"),
                    version, directory);
            return;
        }

        Path declared;
        try {
            declared = Path.of(jarPath);
        } catch (InvalidPathException ex) {
            return;
        }
        if (declared.isAbsolute()) {
            return;
        }
        Path sourceJar = directory.resolve(declared).normalize();
        if (!sourceJar.startsWith(directory) || sourceJar.getFileName() == null
                || !sourceJar.getFileName().toString().equals(fromId + ".jar")) {
            return;
        }
        renameJar(sourceJar, sourceJar.resolveSibling(toId + ".jar"), version, directory);
    }

    private static void renameJar(Path sourceJar, Path targetJar,
                                  MindustryVersion version, Path directory) throws IOException {
        if (!Files.isRegularFile(sourceJar) || Files.exists(targetJar)) {
            return;
        }
        Files.move(sourceJar, targetJar);
        version.setJarPath(directory.relativize(targetJar).toString());
    }

    /** Removes the legacy {@code <id>.json} copy of a Mindustry manifest, when present. */
    private static void deleteLegacyManifestCopy(Path directory, String id) {
        Path legacy = directory.resolve(id + ".json");
        if (!isMindustryManifestFile(legacy)) {
            return;
        }
        try {
            Files.deleteIfExists(legacy);
        } catch (IOException ex) {
            Logger.LOG.warning("Unable to delete the stale Mindustry manifest " + legacy, ex);
        }
    }

    /**
     * Returns whether {@code directory} holds a Xenon-managed Mindustry
     * instance. HMCL's Minecraft repository shares the same {@code versions}
     * directory, so it has to recognize and skip these entries before its scan
     * renames {@code version.json} or the instance jar.
     *
     * @param directory a candidate {@code versions/<id>} directory
     * @return {@code true} when the directory contains a Mindustry manifest
     */
    public static boolean isMindustryVersionDirectory(@Nullable Path directory) {
        if (directory == null || !Files.isDirectory(directory)) {
            return false;
        }
        if (isMindustryManifestFile(directory.resolve(VERSION_JSON))) {
            return true;
        }
        Path name = directory.getFileName();
        return name != null && isMindustryManifestFile(directory.resolve(name + ".json"));
    }

    /** Returns whether {@code json} exists and contains Mindustry-specific metadata. */
    public static boolean isMindustryManifestFile(@Nullable Path json) {
        if (json == null || !Files.isRegularFile(json)) {
            return false;
        }
        try {
            return isMindustryManifest(Files.readString(json));
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Returns whether a manifest contains Mindustry-specific metadata. */
    public static boolean isMindustryManifest(@Nullable String text) {
        if (text == null) {
            return false;
        }
        try {
            JsonElement element = JsonParser.parseString(text);
            if (!element.isJsonObject()) {
                return false;
            }
            JsonObject object = element.getAsJsonObject();
            return object.has("jarPath")
                    || object.has("variant")
                    || object.has("buildType")
                    || object.has("dataDirPolicy")
                    || object.has("javaReq")
                    || object.has("workingDirectory");
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** Thrown when a caller asks for a Mindustry version id that isn't installed. */
    public static final class VersionNotFoundException extends Exception {
        public VersionNotFoundException(String id) {
            super("Mindustry version not found: " + id);
        }
    }
}
