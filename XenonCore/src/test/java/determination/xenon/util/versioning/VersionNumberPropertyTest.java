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
package determination.xenon.util.versioning;

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/// Property-based tests for [VersionNumber] ordering and canonicalization invariants.
///
/// Uses deterministic fixed-seed [Random] exploration over mixed numeric,
/// pre-release qualifier, non-pre-release qualifier, and multi-separator version
/// pools, reporting minimal counterexamples on any invariant violation.
@NotNullByDefault
public final class VersionNumberPropertyTest {

    private static final long SEED_REFLEXIVITY = 0x5645_525F_0001L;
    private static final long SEED_ANTISYMMETRY = 0x5645_525F_0002L;
    private static final long SEED_TRANSITIVITY = 0x5645_525F_0003L;
    private static final long SEED_NORMALIZE = 0x5645_525F_0004L;
    private static final long SEED_INT_VERSION = 0x5645_525F_0005L;

    private static final String[] PRE_QUALIFIERS = {
            "alpha", "ALPHA", "Alpha1", "beta", "Beta", "pre", "PRE",
            "rc", "RC", "experimental", "Experimental"
    };

    private static final String[] NON_PRE_QUALIFIERS = {
            "aaa", "a", "sp", "final", "ga", "release", "snapshot",
            "zzz", "build", "hotfix", "patch"
    };

    private static final char[] SEPARATORS = {'.', '-', '_', '+', '~', '/'};

    private static final List<String> EDGE_VERSIONS = List.of(
            "", "0", "0.0", "0.0.0", "1", "1.0", "1.0.0",
            "1-0", "1-alpha", "1-beta", "1-rc", "1-pre", "1-experimental",
            "1-aaa", "1-sp", "1-final", "1-zzz",
            "1.0-alpha.0", "1.0-aaa.0", "1..2", "--1", "1--0",
            "001.002.000", "99999999999999999999.1", "1a2b3", "1-alpha1-beta2"
    );

    /// Reflexivity: `v.compareTo(v) == 0`, `VersionNumber.compare(v, v) == 0`,
    /// and `v.equals(v)` for all generated and edge-case versions.
    @Test
    public void compareToIsReflexive() {
        Random rng = new Random(SEED_REFLEXIVITY);
        List<String> pool = buildVersionPool(rng, 250);

        for (int i = 0; i < pool.size(); i++) {
            String raw = pool.get(i);
            VersionNumber v = VersionNumber.asVersion(raw);
            int cmp = v.compareTo(v);
            if (cmp != 0) {
                fail(String.format(
                        "Reflexivity violated (seed=%d, index=%d): v='%s' (canonical='%s'), v.compareTo(v)=%d",
                        SEED_REFLEXIVITY, i, raw, v.getCanonical(), cmp));
            }
            assertEquals(0, VersionNumber.compare(raw, raw),
                    "Static compare reflexivity failed for v='" + raw + "'");
            assertEquals(v, VersionNumber.asVersion(raw),
                    "equals() reflexivity failed for v='" + raw + "'");
            assertEquals(v.hashCode(), VersionNumber.asVersion(raw).hashCode(),
                    "hashCode() consistency failed for v='" + raw + "'");
        }
    }

    /// Antisymmetry: `signum(a.compareTo(b)) == -signum(b.compareTo(a))`
    /// across all pairs in a deterministic mixed version pool.
    @Test
    public void compareToIsAntisymmetric() {
        Random rng = new Random(SEED_ANTISYMMETRY);
        List<String> rawPool = buildVersionPool(rng, 140);
        List<VersionNumber> versions = toVersions(rawPool);

        for (int i = 0; i < versions.size(); i++) {
            VersionNumber a = versions.get(i);
            for (int j = i + 1; j < versions.size(); j++) {
                VersionNumber b = versions.get(j);
                int ab = Integer.signum(a.compareTo(b));
                int ba = Integer.signum(b.compareTo(a));
                if (ab != -ba) {
                    fail(String.format(
                            "Antisymmetry violated (seed=%d): a='%s' (canonical='%s'), b='%s' (canonical='%s'), "
                                    + "signum(a,b)=%d, signum(b,a)=%d",
                            SEED_ANTISYMMETRY, a, a.getCanonical(), b, b.getCanonical(), ab, ba));
                }
            }
        }
    }

    /// Explicit regression property for the known non-transitivity triple:
    /// `"1-alpha"`, `"1"`, and `"1-aaa"`.
    ///
    /// A valid total preorder must satisfy: if `a < b` and `b < c`, then `a < c`.
    @Test
    public void compareToIsTransitiveOnKnownQualifierTriple() {
        VersionNumber alpha = VersionNumber.asVersion("1-alpha");
        VersionNumber release = VersionNumber.asVersion("1");
        VersionNumber aaa = VersionNumber.asVersion("1-aaa");

        assertTransitiveTriple(alpha, release, aaa, "explicit triple [1-alpha, 1, 1-aaa]");
        assertTransitiveTriple(release, aaa, alpha, "explicit triple [1, 1-aaa, 1-alpha]");
        assertTransitiveTriple(aaa, alpha, release, "explicit triple [1-aaa, 1-alpha, 1]");
    }

    /// Transitivity and equivalence congruence across a randomly generated pool
    /// containing pre-release tags, non-pre-release tags, numeric segments, and
    /// multi-separator combinations.
    @Test
    public void compareToIsTransitiveAcrossRandomPool() {
        Random rng = new Random(SEED_TRANSITIVITY);
        List<String> rawPool = buildVersionPool(rng, 60);
        List<VersionNumber> versions = toVersions(rawPool);

        for (int i = 0; i < versions.size(); i++) {
            VersionNumber a = versions.get(i);
            for (int j = 0; j < versions.size(); j++) {
                VersionNumber b = versions.get(j);
                int ab = Integer.signum(a.compareTo(b));
                for (int k = 0; k < versions.size(); k++) {
                    VersionNumber c = versions.get(k);
                    int bc = Integer.signum(b.compareTo(c));
                    int ac = Integer.signum(a.compareTo(c));
                    if (ab <= 0 && bc <= 0 && ac > 0) {
                        fail(String.format(
                                "Transitivity violated (seed=%d): a='%s' <= b='%s' <= c='%s', but a > c "
                                        + "(cmp(a,b)=%d, cmp(b,c)=%d, cmp(a,c)=%d)",
                                SEED_TRANSITIVITY, a, b, c, a.compareTo(b), b.compareTo(c), a.compareTo(c)));
                    }
                    if (ab == 0 && bc != ac) {
                        fail(String.format(
                                "Equivalence congruence violated (seed=%d): a='%s' == b='%s', "
                                        + "but signum(b,c)=%d != signum(a,c)=%d for c='%s'",
                                SEED_TRANSITIVITY, a, b, bc, ac, c));
                    }
                }
            }
        }
    }

    /// Normalization idempotence: `normalize(normalize(v)).equals(normalize(v))`
    /// and canonical form compares equal to the original version.
    @Test
    public void normalizeIsIdempotent() {
        Random rng = new Random(SEED_NORMALIZE);
        List<String> pool = buildVersionPool(rng, 400);

        for (int i = 0; i < pool.size(); i++) {
            String raw = pool.get(i);
            String once = VersionNumber.normalize(raw);
            String twice = VersionNumber.normalize(once);
            if (!once.equals(twice)) {
                fail(String.format(
                        "Normalization idempotence violated (seed=%d, index=%d): "
                                + "raw='%s', normalize(raw)='%s', normalize(normalize(raw))='%s'",
                        SEED_NORMALIZE, i, raw, once, twice));
            }
            int cmp = VersionNumber.compare(raw, once);
            if (cmp != 0) {
                fail(String.format(
                        "Normalized form not order-equivalent to original (seed=%d, index=%d): "
                                + "raw='%s', normalize(raw)='%s', compare=%d",
                        SEED_NORMALIZE, i, raw, once, cmp));
            }
        }
    }

    /// `isIntVersionNumber` accepts dotted non-empty <= 9-digit segments and
    /// rejects empty strings, leading/trailing/double dots, non-digits, and 10+ digit segments.
    @Test
    public void isIntVersionNumberMatchesSpecification() {
        Random rng = new Random(SEED_INT_VERSION);
        for (int trial = 0; trial < 300; trial++) {
            int segments = 1 + rng.nextInt(5);
            StringBuilder valid = new StringBuilder();
            for (int s = 0; s < segments; s++) {
                if (s > 0) valid.append('.');
                int digits = 1 + rng.nextInt(9);
                for (int d = 0; d < digits; d++) {
                    valid.append((char) ('0' + rng.nextInt(10)));
                }
            }
            String validStr = valid.toString();
            assertTrue(VersionNumber.isIntVersionNumber(validStr),
                    "Expected valid int version (seed=" + SEED_INT_VERSION + "): '" + validStr + "'");

            assertFalse(VersionNumber.isIntVersionNumber("." + validStr),
                    "Leading dot must be rejected: '." + validStr + "'");
            assertFalse(VersionNumber.isIntVersionNumber(validStr + "."),
                    "Trailing dot must be rejected: '" + validStr + ".'");
            assertFalse(VersionNumber.isIntVersionNumber(validStr + "..1"),
                    "Double dot must be rejected: '" + validStr + "..1'");
            assertFalse(VersionNumber.isIntVersionNumber(validStr + "-alpha"),
                    "Qualifier suffix must be rejected: '" + validStr + "-alpha'");
            assertFalse(VersionNumber.isIntVersionNumber(validStr + ".1234567890"),
                    "10-digit segment must be rejected: '" + validStr + ".1234567890'");
        }
        assertFalse(VersionNumber.isIntVersionNumber(""));
    }

    private static void assertTransitiveTriple(VersionNumber a, VersionNumber b, VersionNumber c,
                                               String context) {
        int ab = Integer.signum(a.compareTo(b));
        int bc = Integer.signum(b.compareTo(c));
        int ac = Integer.signum(a.compareTo(c));
        if (ab <= 0 && bc <= 0 && ac > 0) {
            fail(String.format(
                    "Transitivity violated (%s): a='%s' <= b='%s' <= c='%s', but a > c "
                            + "(cmp(a,b)=%d, cmp(b,c)=%d, cmp(a,c)=%d)",
                    context, a, b, c, a.compareTo(b), b.compareTo(c), a.compareTo(c)));
        }
        if (ab < 0 && bc <= 0 && ac >= 0) {
            fail(String.format(
                    "Strict transitivity violated (%s): a='%s' < b='%s' <= c='%s', but a >= c "
                            + "(cmp(a,b)=%d, cmp(b,c)=%d, cmp(a,c)=%d)",
                    context, a, b, c, a.compareTo(b), b.compareTo(c), a.compareTo(c)));
        }
    }

    private static List<String> buildVersionPool(Random rng, int randomCount) {
        List<String> pool = new ArrayList<>(EDGE_VERSIONS.size() + randomCount);
        pool.addAll(EDGE_VERSIONS);
        for (int i = 0; i < randomCount; i++) {
            pool.add(randomVersion(rng));
        }
        return pool;
    }

    private static List<VersionNumber> toVersions(List<String> rawPool) {
        List<VersionNumber> result = new ArrayList<>(rawPool.size());
        for (String raw : rawPool) {
            result.add(VersionNumber.asVersion(raw));
        }
        return result;
    }

    private static String randomVersion(Random rng) {
        int parts = 1 + rng.nextInt(5);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts; i++) {
            if (i > 0) {
                int sepChoice = rng.nextInt(10);
                if (sepChoice < 7) {
                    sb.append(SEPARATORS[rng.nextInt(SEPARATORS.length)]);
                } else if (sepChoice == 7) {
                    // Consecutive separators
                    sb.append(SEPARATORS[rng.nextInt(SEPARATORS.length)]);
                    sb.append(SEPARATORS[rng.nextInt(SEPARATORS.length)]);
                }
                // Otherwise concatenate directly to exercise digit/letter transitions
            }
            int tokenKind = rng.nextInt(6);
            switch (tokenKind) {
                case 0 -> sb.append(rng.nextInt(4));
                case 1 -> sb.append("0".repeat(1 + rng.nextInt(3))).append(rng.nextInt(5));
                case 2 -> sb.append(PRE_QUALIFIERS[rng.nextInt(PRE_QUALIFIERS.length)]);
                case 3 -> sb.append(NON_PRE_QUALIFIERS[rng.nextInt(NON_PRE_QUALIFIERS.length)]);
                case 4 -> sb.append(rng.nextInt(100));
                default -> {
                    // Large integer (> 18 digits) to exercise BigIntegerItem
                    sb.append("1");
                    for (int d = 0; d < 19; d++) {
                        sb.append(rng.nextInt(10));
                    }
                }
            }
        }
        return sb.toString();
    }
}
