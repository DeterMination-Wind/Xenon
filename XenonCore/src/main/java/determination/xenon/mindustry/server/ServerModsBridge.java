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
package determination.xenon.mindustry.server;

import determination.xenon.mindustry.MindustryVersion;
import determination.xenon.mindustry.mod.MindustryLocalMod;
import determination.xenon.mindustry.mod.MindustryModManager;
import determination.xenon.mindustry.mod.ModInstallPlan;
import determination.xenon.mindustry.save.MindustryLaunchSaveService;
import determination.xenon.util.logging.Logger;
import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.UnmodifiableView;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Adapter that hands the existing W5.1 {@link MindustryModManager} a
 * server-scoped {@code mods/} directory.
 *
 * <p>Dedicated servers store their mods at {@code <dataDir>/mods}
 * (Mindustry treats client and server mod folders identically), so the
 * bridge simply resolves the data directory for the given
 * {@link ServerInstance}, ensures {@code mods/} exists, and returns a
 * fresh manager pointed at it. Each call returns a new manager
 * instance — the manager itself holds no state worth caching.</p>
 */
@NotNullByDefault
public final class ServerModsBridge {

    private ServerModsBridge() {
    }

    /**
     * Build a {@link MindustryModManager} that operates on
     * {@code <dataDir>/mods} for {@code inst}. The directory is created
     * if it does not exist yet.
     *
     * @throws UncheckedIOException if the {@code mods/} directory cannot
     *         be created
     */
    public static MindustryModManager forServer(ServerInstance inst,
                                                ServerInstanceManager mgr) {
        Objects.requireNonNull(inst, "inst");
        Objects.requireNonNull(mgr, "mgr");
        Path modsDir = inst.resolveDataDir(mgr.getServerRoot(inst.getId()))
                .resolve("mods");
        try {
            Files.createDirectories(modsDir);
        } catch (IOException ex) {
            Logger.LOG.warning("Failed to create server mods dir "
                    + modsDir + ": " + ex.getMessage());
            throw new UncheckedIOException(ex);
        }
        return new MindustryModManager(modsDir);
    }

    /// The source, destination and precise changes the user is being asked to approve.
    public record SyncPlan(Path source, Path target, ModInstallPlan changes) {
    }

    /// Inspect the active client (including selected save runtimes) without
    /// creating or removing server files. Reject a missing or empty selection
    /// instead of interpreting it as authorization to erase the server.
    public static SyncPlan previewSync(ServerInstance inst, ServerInstanceManager mgr,
                                       MindustryVersion clientVersion, Path clientVersionRoot) throws IOException {
        Path source = MindustryLaunchSaveService.ensureLaunchDataDir(clientVersionRoot, clientVersion)
                .resolve("mods").toAbsolutePath().normalize();
        Path target = inst.resolveDataDir(mgr.getServerRoot(inst.getId()))
                .resolve("mods").toAbsolutePath().normalize();
        checkDirectories(source, target);

        Map<Path, String> incoming = new LinkedHashMap<>();
        Set<String> ids = new HashSet<>();
        // scanAll places enabled entries first and marks the game's duplicate losers.
        for (MindustryLocalMod mod : new MindustryModManager(source).scanAll()) {
            if (mod.isUnparsable() || mod.getInternalName().isBlank()) {
                throw new IOException("Unreadable client Mod: " + mod.getFile());
            }
            if (mod.isIgnoredByDuplicate() || !ids.add(mod.getInternalName())) continue;
            String name = mod.getFile().getFileName().toString();
            if (!mod.isEnabled() && !name.toLowerCase(Locale.ROOT).endsWith(".disabled")) {
                name += ".disabled";
            }
            incoming.put(mod.getFile(), name);
        }
        if (incoming.isEmpty()) {
            throw new IOException("No client Mods to sync from " + source);
        }
        return new SyncPlan(source, target, ModInstallPlan.prepare(target, incoming));
    }

    /// Validate both paths again after the confirmation dialog.
    private static void checkDirectories(Path source, Path target) throws IOException {
        if (!Files.isDirectory(source) || !Files.isReadable(source)) {
            throw new IOException("Cannot read client Mods directory: " + source);
        }
        if (source.equals(target) || (Files.exists(target) && Files.isSameFile(source, target))) {
            throw new IOException("Client and server use the same Mods directory: " + source);
        }
    }

    /// Apply only the approved changes, retaining displaced archives for recovery.
    public static Optional<Path> applySync(SyncPlan plan) throws IOException {
        checkDirectories(plan.source(), plan.target());
        return plan.changes().commit();
    }

    /// Merge client Mods into the server. Unrelated plugins and files stay untouched.
    public static void syncFromClient(ServerInstance inst,
                                      ServerInstanceManager mgr,
                                      MindustryVersion clientVersion,
                                      Path clientVersionRoot) throws IOException {
        applySync(previewSync(inst, mgr, clientVersion, clientVersionRoot));
    }

    /// Snapshot of local mods currently installed for `inst`.
    public static @UnmodifiableView List<MindustryLocalMod> listServerMods(ServerInstance inst,
                                                                           ServerInstanceManager mgr) {
        MindustryModManager manager = forServer(inst, mgr);
        return List.copyOf(new ArrayList<>(manager.scan()));
    }
}
