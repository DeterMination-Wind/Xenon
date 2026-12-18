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

import determination.xenon.mindustry.uuid.MindustrySettingsBin;
import determination.xenon.mindustry.uuid.SanitizedSettings;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/// Property-based tests for [MindustryModDependencies#findCycles],
/// [MindustrySettingsBin] binary round-trip serialization, and
/// [SanitizedSettings] privacy filtering invariants.
@NotNullByDefault
public final class ModAndSettingsInvariantsPropertyTest {

    private static final long SEED_DAG = 0x4D4F_4453_0001L;
    private static final long SEED_PERM = 0x4D4F_4453_0002L;
    private static final long SEED_ARROW = 0x4D4F_4453_0003L;
    private static final long SEED_SETTINGS = 0x4D4F_4453_0004L;
    private static final long SEED_SANITIZE = 0x4D4F_4453_0005L;

    private static final List<String> PERSONAL_EXACT_KEYS = List.of(
            "uuid", "ip", "servers", "bans", "banned-ips", "bannedips", "name", "name-forced");

    /// Acyclic DAG invariant: `findCycles` returns empty on random acyclic DAGs
    /// and completes in linear time on a 16-layer acyclic diamond DAG (which has
    /// `2^16` distinct paths and blows up exponential DFS without memoization).
    @Test
    public void findCyclesReturnsEmptyInLinearTimeOnAcyclicDags() {
        // 1. Explicit 16-layer acyclic diamond DAG (34 nodes, 2^16 root-to-sink paths).
        List<MindustryLocalMod> diamond16 = buildDiamondDag(16);
        List<List<String>> diamondCycles = assertTimeoutPreemptively(
                Duration.ofSeconds(2),
                () -> MindustryModDependencies.findCycles(diamond16),
                "16-layer acyclic diamond DAG exceeded linear-time budget");
        assertTrue(diamondCycles.isEmpty(),
                "16-layer acyclic diamond DAG must have no cycles, got: " + diamondCycles);

        // Also check 22-layer diamond DAG (46 nodes, 2^22 paths) to separate O(V+E) from O(2^L).
        List<MindustryLocalMod> diamond22 = buildDiamondDag(22);
        List<List<String>> diamond22Cycles = assertTimeoutPreemptively(
                Duration.ofSeconds(2),
                () -> MindustryModDependencies.findCycles(diamond22),
                "22-layer acyclic diamond DAG exceeded linear-time budget (exponential blowup)");
        assertTrue(diamond22Cycles.isEmpty(),
                "22-layer acyclic diamond DAG must have no cycles, got: " + diamond22Cycles);

        // 2. Random acyclic DAGs (edges only go from lower index to higher index).
        Random rng = new Random(SEED_DAG);
        for (int trial = 0; trial < 120; trial++) {
            int n = 1 + rng.nextInt(14);
            List<MindustryLocalMod> dag = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                List<String> deps = new ArrayList<>();
                for (int j = i + 1; j < n; j++) {
                    if (rng.nextInt(4) == 0) {
                        deps.add("mod-" + j);
                    }
                }
                dag.add(mod("mod-" + i, deps));
            }
            Collections.shuffle(dag, rng);
            List<List<String>> cycles = MindustryModDependencies.findCycles(dag);
            if (!cycles.isEmpty()) {
                fail(String.format(
                        "Acyclic DAG reported cycles (seed=%d, trial=%d, n=%d): %s",
                        SEED_DAG, trial, n, cycles));
            }
        }
    }

    /// Permutation invariance: shuffling the input mod list must yield the exact
    /// same set of canonical cycles (independent of traversal start order).
    @Test
    public void findCyclesIsInvariantUnderInputPermutations() {
        Random rng = new Random(SEED_PERM);

        for (int trial = 0; trial < 100; trial++) {
            int n = 3 + rng.nextInt(6);
            List<MindustryLocalMod> mods = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                List<String> deps = new ArrayList<>();
                for (int j = 0; j < n; j++) {
                    if (rng.nextInt(3) == 0) {
                        deps.add("m" + j);
                    }
                }
                mods.add(mod("m" + i, deps));
            }

            Set<List<String>> baseline = canonicalizeCycleSet(MindustryModDependencies.findCycles(mods));
            for (int perm = 0; perm < 6; perm++) {
                List<MindustryLocalMod> shuffled = new ArrayList<>(mods);
                Collections.shuffle(shuffled, rng);
                Set<List<String>> actual = canonicalizeCycleSet(MindustryModDependencies.findCycles(shuffled));
                if (!baseline.equals(actual)) {
                    fail(String.format(
                            "Permutation invariance violated (seed=%d, trial=%d, perm=%d): "
                                    + "baseline=%s, actual=%s",
                            SEED_PERM, trial, perm, baseline, actual));
                }
            }
        }
    }

    /// Key-collision immunity: mod internal names containing `"->"` must not collide
    /// during cycle deduplication.
    ///
    /// Specifically, the 2-cycle `[a, b->c, a]` and the 3-cycle `[a, b, c, a]` are
    /// distinct cycles even though both flatten to `"a->b->c->a"` under naive string join.
    @Test
    public void findCyclesDoesNotCollideOnArrowInModNames() {
        // Explicit minimal counterexample:
        List<MindustryLocalMod> explicit = List.of(
                mod("a", List.of("b->c", "b")),
                mod("b->c", List.of("a")),
                mod("b", List.of("c")),
                mod("c", List.of("a")));

        List<List<String>> cycles = MindustryModDependencies.findCycles(explicit);
        Set<List<String>> canonical = canonicalizeCycleSet(cycles);
        Set<List<String>> expected = Set.of(
                List.of("a", "b->c", "a"),
                List.of("a", "b", "c", "a"));
        if (!expected.equals(canonical)) {
            fail("Arrow delimiter collision in findCycles (explicit counterexample): expected="
                    + expected + ", actual=" + canonical);
        }

        // Randomized arrow-containing mod names:
        Random rng = new Random(SEED_ARROW);
        for (int trial = 0; trial < 80; trial++) {
            String p = "a" + trial;
            String q = "m" + rng.nextInt(100);
            String r = "z" + rng.nextInt(100);
            String merged = q + "->" + r;

            List<MindustryLocalMod> graph = List.of(
                    mod(p, List.of(merged, q)),
                    mod(merged, List.of(p)),
                    mod(q, List.of(r)),
                    mod(r, List.of(p)));

            Set<List<String>> found = canonicalizeCycleSet(MindustryModDependencies.findCycles(graph));
            if (found.size() != 2) {
                fail(String.format(
                        "Arrow delimiter collision (seed=%d, trial=%d): expected 2 distinct cycles for "
                                + "p='%s', q='%s', r='%s', merged='%s', got %s",
                        SEED_ARROW, trial, p, q, r, merged, found));
            }
        }
    }

    /// Binary round-trip property for [MindustrySettingsBin]: writing and reading back
    /// random maps covering all 6 supported value types (`Boolean`, `Integer`, `Long`,
    /// `Float` including `NaN`/`-0.0f`/`±Infinity`/`MAX_VALUE`/`MIN_VALUE`, Unicode
    /// `String` keys & values, and empty/random `byte[]`), as well as an empty map.
    @Test
    public void settingsBinRoundTripsAllSixTypesAndEmptyMap(@TempDir Path tempDir) throws IOException {
        Random rng = new Random(SEED_SETTINGS);
        float[] extremeFloats = {
                0.0f, -0.0f, 1.0f, -1.0f,
                Float.MAX_VALUE, -Float.MAX_VALUE, Float.MIN_VALUE, Float.MIN_NORMAL,
                Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN
        };
        String[] unicodeSamples = {
                "", "ascii", "中文设置键", "日本語テスト", "한국어", "emoji-🚀-🎮", "line\nbreak\t\0null"
        };

        // 1. Randomized maps containing all 6 value types.
        for (int trial = 0; trial < 80; trial++) {
            LinkedHashMap<String, Object> expected = new LinkedHashMap<>();
            // Guarantee coverage of all 6 types on every trial.
            expected.put("bool-" + trial, rng.nextBoolean());
            expected.put("int-" + trial, rng.nextInt());
            expected.put("long-" + trial, rng.nextLong());
            expected.put("float-" + trial, extremeFloats[trial % extremeFloats.length]);
            expected.put("str-" + unicodeSamples[trial % unicodeSamples.length],
                    unicodeSamples[(trial + 3) % unicodeSamples.length]);
            expected.put("bytes-empty-" + trial, new byte[0]);

            int extraEntries = rng.nextInt(15);
            for (int e = 0; e < extraEntries; e++) {
                String key = "k" + e + "-" + unicodeSamples[rng.nextInt(unicodeSamples.length)];
                Object value = switch (rng.nextInt(6)) {
                    case 0 -> rng.nextBoolean();
                    case 1 -> rng.nextInt();
                    case 2 -> rng.nextLong();
                    case 3 -> rng.nextBoolean()
                            ? extremeFloats[rng.nextInt(extremeFloats.length)]
                            : rng.nextFloat() * 1e6f - 5e5f;
                    case 4 -> unicodeSamples[rng.nextInt(unicodeSamples.length)] + "-" + rng.nextInt(1000);
                    default -> {
                        byte[] buf = new byte[rng.nextInt(64)];
                        rng.nextBytes(buf);
                        yield buf;
                    }
                };
                expected.put(key, value);
            }

            Path dir = tempDir.resolve("trial-" + trial);
            MindustrySettingsBin.replaceWith(dir, expected);
            MindustrySettingsBin.ReadResult result = MindustrySettingsBin.read(dir);

            assertEquals(MindustrySettingsBin.ReadStatus.OK, result.status(),
                    "Expected ReadStatus.OK on trial=" + trial);
            assertMapsEqualByValue(expected, result.values(),
                    "seed=" + SEED_SETTINGS + ", trial=" + trial);
        }

        // 2. Empty map round-trip invariant: write(empty) then read() should return empty map.
        Path emptyDir = tempDir.resolve("empty-map");
        LinkedHashMap<String, Object> empty = new LinkedHashMap<>();
        MindustrySettingsBin.replaceWith(emptyDir, empty);
        MindustrySettingsBin.ReadResult emptyResult = MindustrySettingsBin.read(emptyDir);
        assertEquals(MindustrySettingsBin.ReadStatus.OK, emptyResult.status(),
                "Empty map round-trip must return ReadStatus.OK");
        assertTrue(emptyResult.values().isEmpty(),
                "Empty map round-trip must return empty values, got: " + emptyResult.values());
    }

    /// [SanitizedSettings] privacy invariants:
    /// - No personal key (`uuid`, `usid-*`, `ip`, `servers`, `bans`, `banned-ips`,
    ///   `bannedips`, `name`, `name-forced`, any casing) ever survives `filter`.
    /// - Every non-personal key and value is preserved in its exact original order.
    /// - `values.keySet()` and `removedKeys` form a disjoint partition of input keys.
    /// - `filter` is idempotent (`filter(filter(m).values())` has `!changed()`).
    /// - `isPersonalFile` matches `server_list.json` regardless of casing or separator.
    @Test
    public void sanitizedSettingsRemovesPersonalKeysAndIsIdempotent() {
        Random rng = new Random(SEED_SANITIZE);

        for (int trial = 0; trial < 200; trial++) {
            LinkedHashMap<String, Object> input = new LinkedHashMap<>();
            List<String> expectedKeptOrder = new ArrayList<>();
            List<String> expectedRemovedOrder = new ArrayList<>();

            int entries = rng.nextInt(25);
            for (int i = 0; i < entries; i++) {
                boolean personal = rng.nextBoolean();
                String key;
                if (personal) {
                    if (rng.nextInt(3) == 0) {
                        key = randomCase(rng, "usid-") + "192.168.0." + i;
                    } else {
                        String base = PERSONAL_EXACT_KEYS.get(rng.nextInt(PERSONAL_EXACT_KEYS.size()));
                        key = randomCase(rng, base);
                    }
                } else {
                    key = "gameplay-opt-" + i;
                }
                if (input.containsKey(key)) {
                    continue;
                }
                Object value = rng.nextBoolean() ? "val-" + i : i;
                input.put(key, value);
                if (personal) {
                    expectedRemovedOrder.add(key);
                } else {
                    expectedKeptOrder.add(key);
                }
            }

            SanitizedSettings sanitized = SanitizedSettings.filter(input);

            // Partition & order invariants
            assertEquals(expectedKeptOrder, new ArrayList<>(sanitized.values().keySet()),
                    "Kept key order mismatch (seed=" + SEED_SANITIZE + ", trial=" + trial + ")");
            assertEquals(expectedRemovedOrder, sanitized.removedKeys(),
                    "Removed key list mismatch (seed=" + SEED_SANITIZE + ", trial=" + trial + ")");
            assertEquals(!expectedRemovedOrder.isEmpty(), sanitized.changed(),
                    "changed() flag mismatch (trial=" + trial + ")");

            // Zero personal keys survive
            for (String keptKey : sanitized.values().keySet()) {
                assertFalse(SanitizedSettings.isPersonal(keptKey),
                        "Personal key leaked through filter: '" + keptKey + "'");
                assertEquals(input.get(keptKey), sanitized.values().get(keptKey),
                        "Kept value mutated for key '" + keptKey + "'");
            }

            // Idempotence
            SanitizedSettings secondPass = SanitizedSettings.filter(sanitized.values());
            assertFalse(secondPass.changed(),
                    "Second sanitize pass must not remove anything (trial=" + trial + ")");
            assertEquals(sanitized.values(), secondPass.values(),
                    "Second sanitize pass must preserve map (trial=" + trial + ")");

            // Personal file path matching across separators and case
            String fileName = randomCase(rng, SanitizedSettings.SERVER_LIST_FILE_NAME);
            assertTrue(SanitizedSettings.isPersonalFile(fileName));
            assertTrue(SanitizedSettings.isPersonalFile("sub/dir/" + fileName));
            assertTrue(SanitizedSettings.isPersonalFile("sub\\dir\\" + fileName));
            assertFalse(SanitizedSettings.isPersonalFile("saves/world-" + trial + ".msav"));
        }
    }

    private static List<MindustryLocalMod> buildDiamondDag(int layers) {
        List<MindustryLocalMod> mods = new ArrayList<>(layers * 2 + 2);
        mods.add(mod("root", List.of("l1a", "l1b")));
        for (int i = 1; i < layers; i++) {
            List<String> next = List.of("l" + (i + 1) + "a", "l" + (i + 1) + "b");
            mods.add(mod("l" + i + "a", next));
            mods.add(mod("l" + i + "b", next));
        }
        mods.add(mod("l" + layers + "a", List.of("sink")));
        mods.add(mod("l" + layers + "b", List.of("sink")));
        mods.add(mod("sink", List.of()));
        return mods;
    }

    private static MindustryLocalMod mod(String name, List<String> dependencies) {
        return new MindustryLocalMod(
                // Keep the graph label intact, but use a portable dummy file name.
                Path.of(name.replace('/', '_').replace('>', '_') + ".zip"),
                name, name, "author", "1.0", "desc", "", 146, false, dependencies);
    }

    private static Set<List<String>> canonicalizeCycleSet(List<List<String>> cycles) {
        Set<List<String>> result = new LinkedHashSet<>();
        for (List<String> cycle : cycles) {
            result.add(rotateToSmallest(cycle));
        }
        return result;
    }

    private static List<String> rotateToSmallest(List<String> loop) {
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

    private static void assertMapsEqualByValue(Map<String, Object> expected,
                                               Map<String, Object> actual,
                                               String context) {
        assertEquals(new ArrayList<>(expected.keySet()), new ArrayList<>(actual.keySet()),
                "Key set/order mismatch (" + context + ")");
        for (Map.Entry<String, Object> entry : expected.entrySet()) {
            String key = entry.getKey();
            Object left = entry.getValue();
            Object right = actual.get(key);
            if (left instanceof byte[] lb && right instanceof byte[] rb) {
                if (!Arrays.equals(lb, rb)) {
                    fail("byte[] mismatch for key '" + key + "' (" + context + "): expected="
                            + Arrays.toString(lb) + ", actual=" + Arrays.toString(rb));
                }
            } else if (!Objects.equals(left, right)) {
                fail("Value mismatch for key '" + key + "' (" + context + "): expected="
                        + left + ", actual=" + right);
            }
        }
    }

    private static String randomCase(Random rng, String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(rng.nextBoolean()
                    ? Character.toUpperCase(c)
                    : Character.toLowerCase(c));
        }
        return sb.toString();
    }
}
