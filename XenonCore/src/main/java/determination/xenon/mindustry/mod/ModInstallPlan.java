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
package determination.xenon.mindustry.mod;

import determination.xenon.util.DigestUtils;
import determination.xenon.util.io.FileUtils;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/// A non-destructive preview shared by local Mod installs and server imports.
/// Only archives with the same game ID can be replaced. All new files are
/// staged and compared with the preview before any old archive is moved.
@NotNullByDefault
public final class ModInstallPlan {
    private final Path mods;
    private final Map<Path, Input> writes = new LinkedHashMap<>();
    private final Map<Path, String> originalDigests = new LinkedHashMap<>();
    private final Set<String> incoming = new HashSet<>();
    private final List<Path> backups = new ArrayList<>();
    private final List<Path> destinations = new ArrayList<>();

    /// Source fingerprint captured when the user requested the preview.
    private record Input(Path file, String id, String digest) {
    }

    private ModInstallPlan(Path mods) {
        this.mods = mods;
    }

    /// Plans one or more archives. Keys are source paths and values are bare
    /// destination names. Broken or unrelated target files are never replaced.
    public static ModInstallPlan prepare(Path directory, Map<Path, String> sources) throws IOException {
        Path mods = directory.toAbsolutePath().normalize();
        ModInstallPlan plan = new ModInstallPlan(mods);
        Map<String, Set<Path>> installed = indexArchives(mods);
        for (var entry : sources.entrySet()) {
            Path source = entry.getKey();
            String id = MindustryModParser.parse(source).getInternalName();
            if (id.isBlank() || !plan.incoming.add(id)) {
                throw new IOException("Missing or duplicate Mod ID in " + source);
            }
            Set<Path> previous = installed.getOrDefault(id, Set.of());
            Path destination = plan.destination(entry.getValue(), previous);
            plan.destinations.add(destination);
            String sha = digest(source);
            boolean identical = false;
            for (Path old : previous) {
                String oldSha = digest(old);
                plan.originalDigests.put(old, oldSha);
                if (old.equals(destination) && oldSha.equals(sha)) {
                    identical = true;
                } else {
                    plan.backups.add(old);
                }
            }
            if (identical) {
                // Unchanged sources are not copied to staging, so verify them at commit as well.
                plan.originalDigests.put(source, sha);
            } else {
                plan.writes.put(destination, new Input(source, id, sha));
            }
        }
        return plan;
    }

    /// Re-read the target index before commit. A different filename can still
    /// introduce a conflicting Mod without modifying any archive in the preview.
    private static Map<String, Set<Path>> indexArchives(Path mods) throws IOException {
        Map<String, Set<Path>> installed = new HashMap<>();
        if (Files.exists(mods)) {
            try (var entries = Files.list(mods)) {
                for (Path path : entries.sorted().toList()) {
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                            || !MindustryModManager.isModArchive(path)) continue;
                    String id;
                    try {
                        id = MindustryModParser.parse(path).getInternalName();
                    } catch (IOException ex) {
                        // Preserve unreadable archives, even in a filename collision.
                        continue;
                    }
                    if (!id.isBlank()) {
                        installed.computeIfAbsent(id, ignored -> new java.util.LinkedHashSet<>()).add(path);
                    }
                }
            }
        }
        return installed;
    }

    /// Preserve unrelated files, including server plugins or directories that
    /// share the requested name. Reuse a previously numbered sibling by ID.
    private Path destination(String name, Set<Path> previous) throws IOException {
        Path requested = mods.resolve(name);
        if (!mods.equals(requested.getParent()) || !MindustryModManager.isModArchive(requested)) {
            throw new IOException("Invalid Mod filename: " + name);
        }
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = lower.endsWith(".disabled") ? name.length() - ".jar.disabled".length() : name.length() - 4;
        for (int i = 1; i <= 10000; i++) {
            Path candidate = i == 1 ? requested : mods.resolve(name.substring(0, dot) + "-" + i + name.substring(dot));
            if (!destinations.contains(candidate)
                    && (previous.contains(candidate) || Files.notExists(candidate, LinkOption.NOFOLLOW_LINKS))) {
                return candidate;
            }
        }
        throw new IOException("No free Mod filename for " + requested);
    }

    /// Destination of each input in iteration order, including unchanged files.
    public @Unmodifiable List<Path> destinations() {
        return List.copyOf(destinations);
    }

    /// New or changed destination paths, in commit order.
    public @Unmodifiable List<Path> writes() {
        return List.copyOf(writes.keySet());
    }

    /// Paths of old archives that will be moved aside.
    public @Unmodifiable List<Path> backups() {
        return List.copyOf(backups);
    }

    /// Commit the preview and return the recovery directory if files were replaced.
    public Optional<Path> commit() throws IOException {
        if (writes.isEmpty() && backups.isEmpty()) {
            synchronized (ModInstallPlan.class) {
                verifyOriginals();
                return Optional.empty();
            }
        }
        Files.createDirectories(mods);
        Path stage = Files.createTempDirectory(mods.getParent(), ".xenon-mod-stage-");
        try {
            for (var entry : writes.entrySet()) {
                Path staged = stage.resolve(entry.getKey().getFileName());
                Input input = entry.getValue();
                Files.copy(input.file(), staged);
                if (!input.digest().equals(digest(staged))
                        || !input.id().equals(MindustryModParser.parse(staged).getInternalName())) {
                    throw new IOException("Source changed since preview: " + input.file());
                }
            }
            synchronized (ModInstallPlan.class) {
                return publish(stage);
            }
        } finally {
            FileUtils.deleteDirectoryQuietly(stage);
        }
    }

    /// Verify the retained copy as well before removing any same-ID duplicates.
    private void verifyOriginals() throws IOException {
        for (var installed : indexArchives(mods).entrySet()) {
            if (incoming.contains(installed.getKey()) && !originalDigests.keySet().containsAll(installed.getValue())) {
                throw new IOException("Another copy of the Mod appeared since preview: " + installed.getKey());
            }
        }
        for (var entry : originalDigests.entrySet()) {
            Path old = entry.getKey();
            if (!Files.isRegularFile(old, LinkOption.NOFOLLOW_LINKS) || !entry.getValue().equals(digest(old))) {
                throw new IOException("Mod changed since preview: " + old);
            }
        }
    }

    /// Same-volume moves preserve originals and refuse to overwrite newly
    /// appeared files. A failed rollback leaves its backup available to recover.
    private Optional<Path> publish(Path stage) throws IOException {
        verifyOriginals();
        Path saved = backups.isEmpty() ? stage : Files.createTempDirectory(
                Files.createDirectories(mods.getParent().resolve(".xenon-backups").resolve("mods")), "install-");
        List<Path> moved = new ArrayList<>();
        List<Path> installed = new ArrayList<>();
        try {
            for (Path old : backups) {
                Files.move(old, saved.resolve(old.getFileName()));
                moved.add(old);
                MindustryModManager.invalidateArchive(old);
            }
            for (Path destination : writes.keySet()) {
                Files.move(stage.resolve(destination.getFileName()), destination);
                installed.add(destination);
                MindustryModManager.invalidateArchive(destination);
            }
        } catch (IOException | RuntimeException ex) {
            for (Path added : installed) {
                restore(added, stage.resolve(added.getFileName()), ex);
            }
            for (Path original : moved) {
                restore(saved.resolve(original.getFileName()), original, ex);
            }
            if (ex.getSuppressed().length > 0 && !backups.isEmpty()) {
                throw new IOException("Could not fully roll back Mod install. Backups: " + saved, ex);
            }
            throw ex;
        }
        return backups.isEmpty() ? Optional.empty() : Optional.of(saved);
    }

    /// Try every rollback even if a previous move failed.
    private static void restore(Path from, Path to, Throwable failure) {
        try {
            Files.move(from, to);
        } catch (IOException | RuntimeException ex) {
            failure.addSuppressed(ex);
            Logger.LOG.warning("Could not roll back " + from + " to " + to, ex);
        }
    }

    private static String digest(Path path) throws IOException {
        return DigestUtils.digestToString("SHA-256", path);
    }
}
