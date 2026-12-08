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
package determination.xenon.mindustry.community;

import determination.xenon.mindustry.community.MdtbbsCloudSavesClient.Quota;
import determination.xenon.mindustry.community.MdtbbsCloudSavesClient.Snapshot;
import determination.xenon.mindustry.community.MindustryCloudSaveSync.CleanupPlan;
import determination.xenon.mindustry.community.MindustryCloudSaveSync.PlannedDeletion;
import determination.xenon.mindustry.community.MindustryCloudSaveSync.Verdict;
import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/// Property-based tests for [MindustryCloudSaveSync#planQuotaCleanup] and
/// [MindustryCloudSaveSync#verdictFor] invariants.
///
/// Covers retention safety (pinned & newest snapshots never deleted), strict
/// oldest-first ordering, `BigInteger`-oracle overflow safety, and sync verdict
/// symmetry.
@NotNullByDefault
public final class CloudSaveInvariantsPropertyTest {

    private static final long SEED_PINNED = 0x434C_4453_0001L;
    private static final long SEED_NEWEST = 0x434C_4453_0002L;
    private static final long SEED_ORDER = 0x434C_4453_0003L;
    private static final long SEED_OVERFLOW = 0x434C_4453_0004L;
    private static final long SEED_NOOP = 0x434C_4453_0005L;
    private static final long SEED_VERDICT = 0x434C_4453_0006L;

    private static final Instant BASE_TIME = Instant.parse("2026-01-01T00:00:00Z");

    /// `planQuotaCleanup` must never schedule a `pinned = true` snapshot for deletion,
    /// regardless of quota pressure or snapshot size.
    @Test
    public void planQuotaCleanupNeverDeletesPinnedSnapshots() {
        Random rng = new Random(SEED_PINNED);

        for (int trial = 0; trial < 300; trial++) {
            List<Snapshot> snapshots = randomSnapshots(rng, 1 + rng.nextInt(15), true);
            long totalSize = sumSizes(snapshots);
            long quotaBytes = Math.max(1L, rng.nextLong(Math.max(2L, totalSize + 10_000L)));
            long usedBytes = totalSize + rng.nextLong(10_000L);
            long neededBytes = 1L + rng.nextLong(Math.max(2L, quotaBytes * 2L));
            Quota quota = new Quota(usedBytes, quotaBytes, 0L);

            CleanupPlan plan = MindustryCloudSaveSync.planQuotaCleanup(quota, snapshots, neededBytes);
            Set<String> pinnedIds = new HashSet<>();
            for (Snapshot s : snapshots) {
                if (s.pinned()) pinnedIds.add(s.id());
            }

            for (PlannedDeletion d : plan.deletions()) {
                if (pinnedIds.contains(d.snapshotId())) {
                    fail(String.format(
                            "Pinned snapshot scheduled for deletion (seed=%d, trial=%d): id=%s, "
                                    + "quota=(used=%d, limit=%d), needed=%d",
                            SEED_PINNED, trial, d.snapshotId(), usedBytes, quotaBytes, neededBytes));
                }
            }
        }
    }

    /// `planQuotaCleanup` must never delete the newest snapshot (largest `createdAt`),
    /// even when every snapshot is unpinned and deleting it would have made the upload fit.
    @Test
    public void planQuotaCleanupNeverDeletesNewestSnapshot() {
        Random rng = new Random(SEED_NEWEST);

        for (int trial = 0; trial < 300; trial++) {
            int count = 1 + rng.nextInt(12);
            List<Snapshot> snapshots = randomSnapshots(rng, count, true);
            Snapshot newest = snapshots.stream()
                    .max(Comparator.comparing(Snapshot::createdAt))
                    .orElseThrow();
            long totalSize = sumSizes(snapshots);
            long quotaBytes = Math.max(1L, totalSize / 2L);
            long usedBytes = totalSize;
            long neededBytes = totalSize + 1024L; // Extreme pressure
            Quota quota = new Quota(usedBytes, quotaBytes, 0L);

            CleanupPlan plan = MindustryCloudSaveSync.planQuotaCleanup(quota, snapshots, neededBytes);
            for (PlannedDeletion d : plan.deletions()) {
                if (d.snapshotId().equals(newest.id())) {
                    fail(String.format(
                            "Newest snapshot was deleted (seed=%d, trial=%d): newestId=%s, createdAt=%s, "
                                    + "count=%d, quota=(used=%d, limit=%d), needed=%d",
                            SEED_NEWEST, trial, newest.id(), newest.createdAt(),
                            count, usedBytes, quotaBytes, neededBytes));
                }
            }
            if (count == 1) {
                assertTrue(plan.isEmpty(),
                        "Single snapshot must never be deleted (trial=" + trial + ")");
            }
        }
    }

    /// Deletions must be strictly ascending by `createdAt` (for distinct timestamps),
    /// must never skip an older eligible snapshot in favor of a newer one, and must
    /// stop as soon as the quota is satisfied (minimal prefix).
    @Test
    public void planQuotaCleanupDeletesInStrictAscendingCreatedAtOrder() {
        Random rng = new Random(SEED_ORDER);

        for (int trial = 0; trial < 300; trial++) {
            List<Snapshot> snapshots = randomSnapshots(rng, 2 + rng.nextInt(18), true);
            long totalSize = sumSizes(snapshots);
            long quotaBytes = Math.max(1L, 1L + rng.nextLong(Math.max(2L, totalSize)));
            long usedBytes = quotaBytes + rng.nextLong(Math.max(2L, totalSize));
            long neededBytes = 1L + rng.nextLong(Math.max(2L, totalSize));
            Quota quota = new Quota(usedBytes, quotaBytes, 0L);

            CleanupPlan plan = MindustryCloudSaveSync.planQuotaCleanup(quota, snapshots, neededBytes);
            List<PlannedDeletion> deletions = plan.deletions();

            // 1. Strictly ascending createdAt across consecutive planned deletions.
            for (int i = 1; i < deletions.size(); i++) {
                Instant prev = deletions.get(i - 1).createdAt();
                Instant curr = deletions.get(i).createdAt();
                if (!prev.isBefore(curr)) {
                    fail(String.format(
                            "Deletions not strictly ascending by createdAt (seed=%d, trial=%d): "
                                    + "index %d (%s) >= index %d (%s)",
                            SEED_ORDER, trial, i - 1, prev, i, curr));
                }
            }

            // 2. Every deleted snapshot must be older than every surviving eligible snapshot.
            Snapshot newest = snapshots.stream()
                    .max(Comparator.comparing(Snapshot::createdAt))
                    .orElseThrow();
            Set<String> deletedIds = new HashSet<>();
            for (PlannedDeletion d : deletions) {
                deletedIds.add(d.snapshotId());
            }
            Instant latestDeleted = deletions.isEmpty()
                    ? Instant.MIN
                    : deletions.get(deletions.size() - 1).createdAt();
            for (Snapshot s : snapshots) {
                if (s.pinned() || s.id().equals(newest.id()) || deletedIds.contains(s.id())) {
                    continue;
                }
                if (!s.createdAt().isAfter(latestDeleted)) {
                    fail(String.format(
                            "Older eligible snapshot skipped (seed=%d, trial=%d): surviving=%s (%s) <= latestDeleted (%s)",
                            SEED_ORDER, trial, s.id(), s.createdAt(), latestDeleted));
                }
            }

            // 3. Minimal prefix: removing the last deletion must make the plan insufficient.
            if (!deletions.isEmpty()) {
                long freedWithoutLast = 0L;
                for (int i = 0; i < deletions.size() - 1; i++) {
                    freedWithoutLast += Math.max(0L, deletions.get(i).size());
                }
                BigInteger remainingBeforeLast = BigInteger.valueOf(usedBytes)
                        .subtract(BigInteger.valueOf(freedWithoutLast))
                        .max(BigInteger.ZERO)
                        .add(BigInteger.valueOf(neededBytes));
                if (remainingBeforeLast.compareTo(BigInteger.valueOf(quotaBytes)) <= 0) {
                    fail(String.format(
                            "Plan deleted beyond sufficiency (seed=%d, trial=%d): deletions=%d, "
                                    + "remainingBeforeLast=%s <= quotaBytes=%d",
                            SEED_ORDER, trial, deletions.size(), remainingBeforeLast, quotaBytes));
                }
            }
        }
    }

    /// Arithmetic overflow invariant: compare `plan.sufficient()` and `plan.freedBytes()`
    /// against an exact [BigInteger] oracle across extreme `Long.MAX_VALUE`-adjacent
    /// `usedBytes`, `quotaBytes`, `neededBytes`, and snapshot `size` values.
    @Test
    public void planQuotaCleanupMatchesBigIntegerOracleWithoutLongOverflow() {
        // Explicit overflow counterexamples:
        // 1) usedBytes + neededBytes overflows long into negative, fooling `used + need <= quota`.
        Quota nearMaxQuota = new Quota(Long.MAX_VALUE - 100L, Long.MAX_VALUE - 50L, 0L);
        List<Snapshot> singleOldAndNew = List.of(
                new Snapshot("old", 10L, "h1", "a.msav", false, BASE_TIME),
                new Snapshot("new", 10L, "h2", "b.msav", false, BASE_TIME.plusSeconds(60)));
        assertBigIntegerOracle(nearMaxQuota, singleOldAndNew, 1_000L, "explicit used+need overflow");

        // 2) reclaimed sum overflows long across huge snapshot sizes.
        Quota hugeQuota = new Quota(Long.MAX_VALUE - 10L, 1_000L, 0L);
        List<Snapshot> hugeSnapshots = List.of(
                new Snapshot("s1", Long.MAX_VALUE - 500L, "h1", "a.msav", false, BASE_TIME),
                new Snapshot("s2", Long.MAX_VALUE - 500L, "h2", "b.msav", false, BASE_TIME.plusSeconds(10)),
                new Snapshot("s3", 100L, "h3", "c.msav", false, BASE_TIME.plusSeconds(20)));
        assertBigIntegerOracle(hugeQuota, hugeSnapshots, 500L, "explicit reclaimed overflow");

        // 3) Randomized extreme-value exploration.
        Random rng = new Random(SEED_OVERFLOW);
        for (int trial = 0; trial < 250; trial++) {
            long quotaBytes = extremePositiveLong(rng);
            long usedBytes = extremePositiveLong(rng);
            long neededBytes = rng.nextBoolean() ? extremePositiveLong(rng) : -rng.nextLong(1000L);
            int count = rng.nextInt(8);
            List<Snapshot> snapshots = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                long size = rng.nextBoolean() ? extremePositiveLong(rng) : rng.nextLong(1_000_000L);
                snapshots.add(new Snapshot(
                        "snap-" + i,
                        size,
                        "hash-" + i,
                        "save-" + i + ".msav",
                        rng.nextInt(4) == 0,
                        BASE_TIME.plusSeconds((long) i * 10L)));
            }
            Quota quota = new Quota(usedBytes, quotaBytes, 0L);
            assertBigIntegerOracle(quota, snapshots, neededBytes,
                    "seed=" + SEED_OVERFLOW + ", trial=" + trial);
        }
    }

    /// Unlimited quota (`quotaBytes <= 0`) or already-sufficient space returns an
    /// empty deletion list with `freedBytes == 0` and `sufficient == true`.
    @Test
    public void planQuotaCleanupNoOpsWhenUnlimitedOrAlreadySufficient() {
        Random rng = new Random(SEED_NOOP);
        for (int trial = 0; trial < 150; trial++) {
            List<Snapshot> snapshots = randomSnapshots(rng, rng.nextInt(10), true);
            long quotaBytes = trial % 2 == 0
                    ? -rng.nextLong(10_000L) // <= 0 => unlimited
                    : 100_000L + rng.nextLong(1_000_000L);
            long usedBytes = quotaBytes <= 0L ? rng.nextLong(1_000_000L) : rng.nextLong(quotaBytes);
            long neededBytes = quotaBytes <= 0L
                    ? rng.nextLong(1_000_000L)
                    : rng.nextLong(quotaBytes - usedBytes + 1L);

            CleanupPlan plan = MindustryCloudSaveSync.planQuotaCleanup(
                    new Quota(usedBytes, quotaBytes, 0L), snapshots, neededBytes);
            assertTrue(plan.isEmpty(), "Expected empty plan on trial=" + trial);
            assertEquals(0L, plan.freedBytes(), "Expected 0 freedBytes on trial=" + trial);
            assertTrue(plan.sufficient(), "Expected sufficient=true on trial=" + trial);
        }
    }

    /// `verdictFor` invariants: matching non-blank hashes always yield `IN_SYNC`
    /// regardless of casing or timestamps; swapping local and cloud flips
    /// `LOCAL_NEWER <-> CLOUD_NEWER` while preserving `IN_SYNC` and `CONFLICT`.
    @Test
    public void verdictForIsSymmetricAndHashDominates() {
        Random rng = new Random(SEED_VERDICT);
        for (int trial = 0; trial < 300; trial++) {
            Instant localTime = BASE_TIME.plusSeconds(rng.nextLong(86_400L));
            Instant cloudTime = BASE_TIME.plusSeconds(rng.nextLong(86_400L));

            // Identical non-blank hashes (different case) always produce IN_SYNC.
            String hash = Long.toHexString(rng.nextLong() | 1L);
            assertEquals(Verdict.IN_SYNC,
                    MindustryCloudSaveSync.verdictFor(hash.toLowerCase(Locale.ROOT), localTime, hash.toUpperCase(Locale.ROOT), cloudTime),
                    "Matching hashes must be IN_SYNC (trial=" + trial + ")");

            // Different or blank hashes obey symmetry and unanimous window.
            String localHash = rng.nextBoolean() ? "" : "a" + trial;
            String cloudHash = rng.nextBoolean() ? "" : "b" + trial;
            Verdict forward = MindustryCloudSaveSync.verdictFor(localHash, localTime, cloudHash, cloudTime);
            Verdict reverse = MindustryCloudSaveSync.verdictFor(cloudHash, cloudTime, localHash, localTime);

            Duration skew = Duration.between(localTime, cloudTime).abs();
            if (skew.compareTo(MindustryCloudSaveSync.UNANIMOUS_WINDOW) <= 0) {
                assertEquals(Verdict.CONFLICT, forward, "Inside window must be CONFLICT (trial=" + trial + ")");
                assertEquals(Verdict.CONFLICT, reverse, "Reverse inside window must be CONFLICT (trial=" + trial + ")");
            } else {
                assertFalse(forward == Verdict.IN_SYNC || forward == Verdict.CONFLICT,
                        "Outside window with differing hashes must pick a winner (trial=" + trial + ")");
                Verdict expectedReverse = forward == Verdict.CLOUD_NEWER
                        ? Verdict.LOCAL_NEWER
                        : Verdict.CLOUD_NEWER;
                assertEquals(expectedReverse, reverse,
                        "Swapping sides must flip verdict (trial=" + trial + ")");
            }
        }
    }

    private static void assertBigIntegerOracle(Quota quota, List<Snapshot> snapshots,
                                               long neededBytes, String context) {
        CleanupPlan plan = MindustryCloudSaveSync.planQuotaCleanup(quota, snapshots, neededBytes);

        BigInteger used = BigInteger.valueOf(quota.usedBytes());
        BigInteger limit = BigInteger.valueOf(quota.quotaBytes());
        BigInteger need = BigInteger.valueOf(Math.max(0L, neededBytes));

        Map<String, Snapshot> byId = new HashMap<>();
        for (Snapshot s : snapshots) {
            byId.put(s.id(), s);
        }

        BigInteger reclaimedOracle = BigInteger.ZERO;
        for (PlannedDeletion d : plan.deletions()) {
            Snapshot source = byId.get(d.snapshotId());
            if (source == null) {
                fail("Planned deletion references unknown snapshot id=" + d.snapshotId() + " (" + context + ")");
            }
            reclaimedOracle = reclaimedOracle.add(BigInteger.valueOf(Math.max(0L, source.size())));
        }

        boolean expectedSufficient = quota.quotaBytes() <= 0L
                || used.subtract(reclaimedOracle).max(BigInteger.ZERO).add(need).compareTo(limit) <= 0;

        if (plan.sufficient() != expectedSufficient) {
            fail(String.format(
                    "Overflow/oracle mismatch on sufficient (%s): actual=%s, expected=%s, "
                            + "used=%d, quota=%d, need=%s, reclaimedOracle=%s, deletions=%d",
                    context, plan.sufficient(), expectedSufficient,
                    quota.usedBytes(), quota.quotaBytes(), need, reclaimedOracle, plan.deletions().size()));
        }

        if (plan.freedBytes() < 0L) {
            fail(String.format(
                    "freedBytes overflowed to negative (%s): freedBytes=%d, reclaimedOracle=%s",
                    context, plan.freedBytes(), reclaimedOracle));
        }

        if (reclaimedOracle.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) <= 0
                && plan.freedBytes() != reclaimedOracle.longValueExact()) {
            fail(String.format(
                    "freedBytes mismatch (%s): actual=%d, expected=%s",
                    context, plan.freedBytes(), reclaimedOracle));
        }
    }

    private static List<Snapshot> randomSnapshots(Random rng, int count, boolean distinctTimestamps) {
        List<Snapshot> list = new ArrayList<>(count);
        Set<Long> usedOffsets = new HashSet<>();
        for (int i = 0; i < count; i++) {
            long offset;
            do {
                offset = rng.nextInt(100_000);
            } while (distinctTimestamps && !usedOffsets.add(offset));
            long size = 100L + rng.nextInt(50_000);
            boolean pinned = rng.nextInt(3) == 0;
            list.add(new Snapshot(
                    "snap-" + i,
                    size,
                    "sha-" + i,
                    "world-" + i + ".msav",
                    pinned,
                    BASE_TIME.plusSeconds(offset)));
        }
        return list;
    }

    private static long sumSizes(List<Snapshot> snapshots) {
        long total = 0L;
        for (Snapshot s : snapshots) {
            total += Math.max(0L, s.size());
        }
        return total;
    }

    private static long extremePositiveLong(Random rng) {
        return switch (rng.nextInt(5)) {
            case 0 -> Long.MAX_VALUE;
            case 1 -> Long.MAX_VALUE - rng.nextInt(10_000);
            case 2 -> (Long.MAX_VALUE / 2L) + rng.nextInt(10_000);
            case 3 -> 1L + rng.nextInt(10_000);
            default -> Math.abs(rng.nextLong() & Long.MAX_VALUE);
        };
    }
}
