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

import org.jetbrains.annotations.NotNullByDefault;
import org.jetbrains.annotations.Unmodifiable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/// Dependency-graph helpers for the mods installed in one instance.
///
/// A dependency loop makes Mindustry's loader fail with a generic crash rather
/// than a "mod X requires Y" message, and nothing in the game lists the loop
/// before launch. This helper walks the graph Xenon already parses from the
/// descriptors and reports each loop once.
@NotNullByDefault
public final class MindustryModDependencies {

    /// Built-in dependency names that always resolve.
    private static final Set<String> BUILT_IN = Set.of("mindustry", "arc", "mindustryx");

    /// Prevents instantiation of this utility class.
    private MindustryModDependencies() {}

    /// Finds every dependency loop among `mods`.
    ///
    /// Each loop is returned in dependency order with the first name repeated at
    /// the end (`alpha → beta → alpha`), and every loop is reported once no
    /// matter which mod the walk started from.
    ///
    /// Runs Tarjan's strongly connected components algorithm first so acyclic
    /// graphs finish in strict `O(V + E)` time and cycle enumeration is confined
    /// to components that actually contain a loop.
    ///
    /// @param mods mods to inspect; entries without an internal name are ignored
    /// @return one name list per loop, empty when the graph is acyclic
    public static @Unmodifiable List<List<String>> findCycles(List<MindustryLocalMod> mods) {
        Map<String, MindustryLocalMod> byName = new LinkedHashMap<>();
        for (MindustryLocalMod mod : mods) {
            String name = mod.getInternalName();
            if (name == null || name.isBlank()) {
                continue;
            }
            byName.putIfAbsent(name.toLowerCase(Locale.ROOT), mod);
        }
        if (byName.isEmpty()) {
            return List.of();
        }

        Map<String, List<String>> graph = new LinkedHashMap<>(byName.size());
        for (Map.Entry<String, MindustryLocalMod> entry : byName.entrySet()) {
            Set<String> deps = new LinkedHashSet<>();
            for (String dependency : entry.getValue().getDependencies()) {
                if (dependency == null || dependency.isBlank()) {
                    continue;
                }
                String depKey = dependency.toLowerCase(Locale.ROOT);
                if (BUILT_IN.contains(depKey) || !byName.containsKey(depKey)) {
                    continue;
                }
                deps.add(depKey);
            }
            graph.put(entry.getKey(), deps.isEmpty() ? List.of() : List.copyOf(deps));
        }

        TarjanState tarjan = new TarjanState(graph);
        tarjan.run();
        if (tarjan.cyclicSccs.isEmpty()) {
            return List.of();
        }

        List<List<String>> cycles = new ArrayList<>();
        Set<List<String>> reported = new LinkedHashSet<>();
        for (Set<String> scc : tarjan.cyclicSccs) {
            List<String> orderedNodes = new ArrayList<>(scc.size());
            for (String node : graph.keySet()) {
                if (scc.contains(node)) {
                    orderedNodes.add(node);
                }
            }
            Set<String> allowed = new HashSet<>(orderedNodes);
            for (String start : orderedNodes) {
                Deque<String> path = new ArrayDeque<>();
                Set<String> pathSet = new HashSet<>();
                path.addLast(start);
                pathSet.add(start);
                walkInScc(start, start, graph, allowed, path, pathSet, reported, cycles);
                allowed.remove(start);
            }
        }
        return List.copyOf(cycles);
    }

    /// Enumerates elementary cycles inside one strongly connected component that
    /// begin and end at `start`, traversing only nodes still in `allowed`.
    private static void walkInScc(String start, String current,
                                  Map<String, List<String>> graph,
                                  Set<String> allowed,
                                  Deque<String> path, Set<String> pathSet,
                                  Set<List<String>> reported, List<List<String>> out) {
        List<String> deps = graph.get(current);
        if (deps == null || deps.isEmpty()) {
            return;
        }
        for (String dep : deps) {
            if (!allowed.contains(dep)) {
                continue;
            }
            if (dep.equals(start)) {
                List<String> loop = new ArrayList<>(path.size() + 1);
                loop.addAll(path);
                loop.add(start);
                if (reported.add(canonicalLoop(loop))) {
                    out.add(List.copyOf(loop));
                }
            } else if (!pathSet.contains(dep)) {
                pathSet.add(dep);
                path.addLast(dep);
                walkInScc(start, dep, graph, allowed, path, pathSet, reported, out);
                path.removeLast();
                pathSet.remove(dep);
            }
        }
    }

    /// Rotates a loop so the same cycle always produces the same canonical key
    /// without string-delimiter collisions.
    ///
    /// @param loop nodes of the loop, with the first node repeated at the end
    /// @return canonical immutable node sequence for the cycle
    private static @Unmodifiable List<String> canonicalLoop(List<String> loop) {
        int size = loop.size() - 1;
        if (size <= 0) {
            return List.copyOf(loop);
        }
        int smallest = 0;
        for (int i = 1; i < size; i++) {
            if (loop.get(i).compareTo(loop.get(smallest)) < 0) {
                smallest = i;
            }
        }
        List<String> rotated = new ArrayList<>(size + 1);
        for (int i = 0; i < size; i++) {
            rotated.add(loop.get((smallest + i) % size));
        }
        rotated.add(rotated.get(0));
        return List.copyOf(rotated);
    }

    /// Tarjan's `O(V + E)` strongly connected component finder.
    private static final class TarjanState {
        private final Map<String, List<String>> graph;
        private final Map<String, Integer> index = new HashMap<>();
        private final Map<String, Integer> lowlink = new HashMap<>();
        private final Deque<String> stack = new ArrayDeque<>();
        private final Set<String> onStack = new HashSet<>();
        private final List<Set<String>> cyclicSccs = new ArrayList<>();
        private int nextIndex = 0;

        private TarjanState(Map<String, List<String>> graph) {
            this.graph = graph;
        }

        private void run() {
            for (String node : graph.keySet()) {
                if (!index.containsKey(node)) {
                    strongConnect(node);
                }
            }
        }

        private void strongConnect(String v) {
            int vIndex = nextIndex++;
            index.put(v, vIndex);
            lowlink.put(v, vIndex);
            stack.push(v);
            onStack.add(v);

            List<String> deps = graph.get(v);
            if (deps != null) {
                for (String w : deps) {
                    if (!index.containsKey(w)) {
                        strongConnect(w);
                        lowlink.put(v, Math.min(lowlink.get(v), lowlink.get(w)));
                    } else if (onStack.contains(w)) {
                        lowlink.put(v, Math.min(lowlink.get(v), index.get(w)));
                    }
                }
            }

            if (lowlink.get(v) == vIndex) {
                List<String> component = new ArrayList<>();
                while (true) {
                    String w = stack.pop();
                    onStack.remove(w);
                    component.add(w);
                    if (w.equals(v)) {
                        break;
                    }
                }
                if (component.size() > 1 || (deps != null && deps.contains(v))) {
                    cyclicSccs.add(new HashSet<>(component));
                }
            }
        }
    }
}
