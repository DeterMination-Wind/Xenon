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

import org.jetbrains.annotations.NotNullByDefault;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/// Property-based tests for [DownloadThrottle] clock-origin, rate-shaping,
/// unlimited fast-path, and abort-gate reservation-release invariants.
@NotNullByDefault
public final class DownloadThrottlePropertyTest {

    private static final long NANOS_PER_MILLI = 1_000_000L;
    private static final long NANOS_PER_SECOND = 1_000_000_000L;
    private static final long BYTES_PER_KB = 1024L;

    private static final long SEED_ORIGIN = 0x5448_524F_0001L;
    private static final long SEED_THROUGHPUT = 0x5448_524F_0002L;
    private static final long SEED_UNLIMITED = 0x5448_524F_0003L;
    private static final long SEED_ABORT = 0x5448_524F_0004L;
    private static final long SEED_CLAMP = 0x5448_524F_0005L;

    /// Deterministic virtual monotonic clock and sleeper that tracks exact
    /// elapsed nanoseconds and guards against runaway waits.
    private static final class BoundedVirtualClock implements DownloadThrottle.NanoClock,
            DownloadThrottle.Sleeper {
        private long nowNanos;
        private long elapsedNanos;
        private int clockReads;
        private final int maxSlices;
        private final List<Long> slices = new ArrayList<>();
        private final String counterexampleContext;

        BoundedVirtualClock(long initialNanos, int maxSlices, String counterexampleContext) {
            this.nowNanos = initialNanos;
            this.maxSlices = maxSlices;
            this.counterexampleContext = counterexampleContext;
        }

        @Override
        public long nanoTime() {
            clockReads++;
            return nowNanos;
        }

        @Override
        public void sleepMillis(long millis) {
            if (millis <= 0L || millis > DownloadThrottle.MAX_SLICE_MILLIS) {
                fail("Invalid sleep slice=" + millis + "ms (allowed 1.."
                        + DownloadThrottle.MAX_SLICE_MILLIS + "): " + counterexampleContext);
            }
            if (slices.size() >= maxSlices) {
                fail("Excessive wait detected (> " + maxSlices + " slices, elapsedMillis="
                        + elapsedMillis() + "): " + counterexampleContext);
            }
            slices.add(millis);
            long delta = millis * NANOS_PER_MILLI;
            nowNanos += delta; // Intentional two's-complement wraparound like System.nanoTime()
            elapsedNanos += delta;
        }

        void advanceMillis(long millis) {
            long delta = millis * NANOS_PER_MILLI;
            nowNanos += delta;
            elapsedNanos += delta;
        }

        long elapsedNanos() {
            return elapsedNanos;
        }

        long elapsedMillis() {
            return elapsedNanos / NANOS_PER_MILLI;
        }

        int sliceCount() {
            return slices.size();
        }

        int clockReads() {
            return clockReads;
        }
    }

    /// For any initial `nanoTime()` — including negative values such as `-10^14`
    /// and timestamps immediately below `Long.MAX_VALUE` that wrap across
    /// `Long.MIN_VALUE` — any `limitKbps >= 32`, and any chunk sequence, the
    /// first chunk must never hang longer than its own shaped duration plus
    /// rounding headroom, and every sleep slice stays in `[1, MAX_SLICE_MILLIS]`.
    @Test
    public void firstChunkNeverHangsForArbitraryInitialNanoTime() throws InterruptedException {
        Random rng = new Random(SEED_ORIGIN);
        long[] edgeOrigins = {
                -100_000_000_000_000L,              // -10^14 ns (~-27.7 hours)
                Long.MIN_VALUE + 5_000_000_000L,    // near Long.MIN_VALUE
                -1_000_000_000L,                    // -1s
                -1L,                                // -1ns
                0L,                                 // zero origin
                1L,                                 // +1ns
                Long.MAX_VALUE - 500_000_000L,      // 500ms before wraparound
                Long.MAX_VALUE - 1_000L,            // 1us before wraparound
                Long.MAX_VALUE                      // exact wraparound boundary
        };

        for (int trial = 0; trial < 200; trial++) {
            long initialNanos = trial < edgeOrigins.length
                    ? edgeOrigins[trial]
                    : rng.nextLong();
            int limitKbps = DownloadThrottle.MIN_LIMIT_KBPS + rng.nextInt(4096);
            long firstChunkBytes = 1L + rng.nextInt(256 * 1024);

            long expectedNanos = expectedDurationNanos(firstChunkBytes, limitKbps);
            // Allow at most 1ms ceiling rounding + 1 slice of headroom.
            long maxAllowedMillis = (expectedNanos / NANOS_PER_MILLI) + DownloadThrottle.MAX_SLICE_MILLIS + 5L;
            int maxSlices = (int) Math.min(10_000L, (maxAllowedMillis / DownloadThrottle.MAX_SLICE_MILLIS) + 50L);

            String ctx = String.format(
                    "seed=%d, trial=%d, initialNanos=%d, limitKbps=%d, firstChunkBytes=%d, expectedMillis=%d",
                    SEED_ORIGIN, trial, initialNanos, limitKbps, firstChunkBytes, expectedNanos / NANOS_PER_MILLI);
            BoundedVirtualClock clock = new BoundedVirtualClock(initialNanos, maxSlices, ctx);
            DownloadThrottle throttle = new DownloadThrottle(limitKbps, clock, clock);

            assertTrue(throttle.acquire(firstChunkBytes), "acquire returned false: " + ctx);
            if (clock.elapsedMillis() > maxAllowedMillis) {
                fail("First chunk hung excessively: elapsedMillis=" + clock.elapsedMillis()
                        + " > maxAllowedMillis=" + maxAllowedMillis + " (" + ctx + ")");
            }

            // Follow with a short chunk sequence to ensure monotonicity across wraparound.
            int followUps = 1 + rng.nextInt(6);
            for (int k = 0; k < followUps; k++) {
                long chunk = 1L + rng.nextInt(64 * 1024);
                long beforeElapsed = clock.elapsedMillis();
                long chunkExpectedMillis = expectedDurationNanos(chunk, limitKbps) / NANOS_PER_MILLI;
                assertTrue(throttle.acquire(chunk), "follow-up acquire returned false: " + ctx);
                long deltaMillis = clock.elapsedMillis() - beforeElapsed;
                if (deltaMillis > chunkExpectedMillis + DownloadThrottle.MAX_SLICE_MILLIS + 5L) {
                    fail("Follow-up chunk hung: deltaMillis=" + deltaMillis
                            + ", chunkExpectedMillis=" + chunkExpectedMillis + " (" + ctx + ")");
                }
            }
        }
    }

    /// Long-term throughput over random chunk sequences and arbitrary `limitKbps >= 32`
    /// must never exceed the configured rate limit.
    @Test
    public void longTermRateNeverExceedsConfiguredLimit() throws InterruptedException {
        Random rng = new Random(SEED_THROUGHPUT);

        for (int trial = 0; trial < 120; trial++) {
            int limitKbps = DownloadThrottle.MIN_LIMIT_KBPS + rng.nextInt(2048);
            // Start from positive timestamps well above IDLE_RESET_NANOS so this property
            // isolates steady-state shaping accuracy.
            long initialNanos = 1_000_000_000L + (rng.nextLong() & 0x0FFF_FFFF_FFFFL);
            int chunks = 10 + rng.nextInt(40);
            long[] chunkSizes = new long[chunks];
            long totalBytes = 0L;
            for (int i = 0; i < chunks; i++) {
                chunkSizes[i] = 1024L + rng.nextInt(64 * 1024);
                totalBytes += chunkSizes[i];
            }

            long expectedTotalNanos = expectedDurationNanos(totalBytes, limitKbps);
            int maxSlices = (int) ((expectedTotalNanos / (DownloadThrottle.MAX_SLICE_MILLIS * NANOS_PER_MILLI)) + chunks * 4L + 100L);
            String ctx = String.format(
                    "seed=%d, trial=%d, limitKbps=%d, chunks=%d, totalBytes=%d",
                    SEED_THROUGHPUT, trial, limitKbps, chunks, totalBytes);
            BoundedVirtualClock clock = new BoundedVirtualClock(initialNanos, maxSlices, ctx);
            DownloadThrottle throttle = new DownloadThrottle(limitKbps, clock, clock);

            for (long chunk : chunkSizes) {
                assertTrue(throttle.acquire(chunk), "acquire returned false: " + ctx);
            }

            long elapsedNanos = clock.elapsedNanos();
            // Total elapsed time must be at least the ideal wire time for totalBytes
            // (so observed rate <= limitKbps).
            if (elapsedNanos < expectedTotalNanos - NANOS_PER_MILLI) {
                fail(String.format(
                        "Throughput exceeded configured limit: elapsedNanos=%d < expectedTotalNanos=%d (%s)",
                        elapsedNanos, expectedTotalNanos, ctx));
            }
            // And it must not over-sleep by more than one rounding millisecond per chunk plus 1 slice.
            long maxReasonableNanos = expectedTotalNanos + (chunks + 2L) * NANOS_PER_MILLI
                    + DownloadThrottle.MAX_SLICE_MILLIS * NANOS_PER_MILLI;
            if (elapsedNanos > maxReasonableNanos) {
                fail(String.format(
                        "Shaper over-slept significantly: elapsedNanos=%d > maxReasonableNanos=%d (%s)",
                        elapsedNanos, maxReasonableNanos, ctx));
            }
        }
    }

    /// `UNLIMITED` (and any non-positive limit or non-positive byte count) must take
    /// the zero-wait fast path: zero sleeps and zero clock reads.
    @Test
    public void unlimitedFastPathNeverWaitsOrReadsClock() throws InterruptedException {
        Random rng = new Random(SEED_UNLIMITED);
        int[] unlimitedLimits = {0, -1, -32, -1024, Integer.MIN_VALUE};

        for (int trial = 0; trial < 150; trial++) {
            int rawLimit = trial < unlimitedLimits.length
                    ? unlimitedLimits[trial]
                    : -rng.nextInt(100_000);
            long bytes = 1L + rng.nextInt(10 * 1024 * 1024);
            String ctx = String.format("seed=%d, trial=%d, rawLimit=%d, bytes=%d",
                    SEED_UNLIMITED, trial, rawLimit, bytes);

            BoundedVirtualClock clock = new BoundedVirtualClock(rng.nextLong(), 1, ctx);
            DownloadThrottle throttle = new DownloadThrottle(rawLimit, clock, clock);
            assertEquals(DownloadThrottle.UNLIMITED, throttle.getLimitKbps(), ctx);
            assertTrue(throttle.acquire(bytes), ctx);
            assertEquals(0, clock.sliceCount(), "Expected zero sleeps on UNLIMITED: " + ctx);
            assertEquals(0, clock.clockReads(), "Expected zero clock reads on UNLIMITED: " + ctx);
        }

        // Switching from limited -> UNLIMITED clears backlog and takes zero-wait fast path.
        BoundedVirtualClock clock = new BoundedVirtualClock(10_000_000_000L, 100, "switch-to-unlimited");
        DownloadThrottle throttle = new DownloadThrottle(DownloadThrottle.MIN_LIMIT_KBPS, clock, clock);
        assertTrue(throttle.acquire(32 * 1024L));
        int slicesBefore = clock.sliceCount();
        int readsBefore = clock.clockReads();

        throttle.setLimitKbps(DownloadThrottle.UNLIMITED);
        assertTrue(throttle.acquire(1024 * 1024L));
        assertEquals(slicesBefore, clock.sliceCount(), "No sleep allowed after switching to UNLIMITED");
        assertEquals(readsBefore, clock.clockReads(), "No clock read allowed after switching to UNLIMITED");

        // Non-positive bytes on a limited throttle also take the zero-wait fast path.
        throttle.setLimitKbps(128);
        assertTrue(throttle.acquire(0L));
        assertTrue(throttle.acquire(-4096L));
        assertEquals(slicesBefore, clock.sliceCount(), "Zero/negative bytes must not sleep");
        assertEquals(readsBefore, clock.clockReads(), "Zero/negative bytes must not read clock");
    }

    /// When an [DownloadThrottle.AwaitGate] aborts a wait, `acquire` returns `false`
    /// and releases the tail reservation so the next caller does not inherit the
    /// abandoned chunk's delay.
    @Test
    public void abortGateReleasesTailReservation() throws InterruptedException {
        Random rng = new Random(SEED_ABORT);

        for (int trial = 0; trial < 100; trial++) {
            int limitKbps = DownloadThrottle.MIN_LIMIT_KBPS + rng.nextInt(512);
            long abortedBytes = (long) limitKbps * BYTES_PER_KB * (2 + rng.nextInt(4)); // 2-5 seconds
            long followUpBytes = 8 * 1024L + rng.nextInt(32 * 1024);
            int abortAfterSlices = rng.nextInt(3); // 0, 1, or 2 slices before aborting
            long initialNanos = 5_000_000_000L + (rng.nextLong() & 0x0FFF_FFFF_FFFFL);

            String ctx = String.format(
                    "seed=%d, trial=%d, limitKbps=%d, abortedBytes=%d, followUpBytes=%d, abortAfterSlices=%d",
                    SEED_ABORT, trial, limitKbps, abortedBytes, followUpBytes, abortAfterSlices);
            BoundedVirtualClock clock = new BoundedVirtualClock(initialNanos, 2000, ctx);
            DownloadThrottle throttle = new DownloadThrottle(limitKbps, clock, clock);

            AtomicInteger polls = new AtomicInteger();
            boolean admitted = throttle.acquire(abortedBytes, () -> polls.getAndIncrement() >= abortAfterSlices);
            assertFalse(admitted, "Aborted acquire must return false: " + ctx);

            long elapsedAfterAbort = clock.elapsedMillis();
            long expectedFollowUpMillis = expectedDurationNanos(followUpBytes, limitKbps) / NANOS_PER_MILLI;
            long abortedDurationMillis = expectedDurationNanos(abortedBytes, limitKbps) / NANOS_PER_MILLI;

            assertTrue(throttle.acquire(followUpBytes), "Follow-up acquire must succeed: " + ctx);
            long followUpElapsedMillis = clock.elapsedMillis() - elapsedAfterAbort;

            // Because the tail reservation was released back to `start`, the follow-up chunk
            // must take at most its own duration (+ small rounding), never the remaining
            // aborted chunk duration.
            long maxAllowed = expectedFollowUpMillis + 5L;
            if (followUpElapsedMillis > maxAllowed) {
                fail(String.format(
                        "Tail reservation was not released on abort: followUpElapsedMillis=%d > maxAllowed=%d "
                                + "(abortedDurationMillis=%d, %s)",
                        followUpElapsedMillis, maxAllowed, abortedDurationMillis, ctx));
            }
        }
    }

    /// Clamping invariant: non-positive rates clamp to `UNLIMITED`, positive rates
    /// below `MIN_LIMIT_KBPS` clamp to `MIN_LIMIT_KBPS`, and rates `>= MIN_LIMIT_KBPS`
    /// are preserved verbatim.
    @Test
    public void limitClampingRespectsBounds() {
        Random rng = new Random(SEED_CLAMP);
        BoundedVirtualClock clock = new BoundedVirtualClock(0L, 1, "clamp");
        DownloadThrottle throttle = new DownloadThrottle(clock, clock);

        for (int trial = 0; trial < 300; trial++) {
            int raw = rng.nextInt(500) - 100;
            throttle.setLimitKbps(raw);
            int actual = throttle.getLimitKbps();
            int expected = raw <= DownloadThrottle.UNLIMITED
                    ? DownloadThrottle.UNLIMITED
                    : Math.max(raw, DownloadThrottle.MIN_LIMIT_KBPS);
            assertEquals(expected, actual,
                    "Clamp mismatch for raw=" + raw + " (seed=" + SEED_CLAMP + ")");
        }
    }

    private static long expectedDurationNanos(long bytes, int limitKbps) {
        double nanos = bytes * (double) NANOS_PER_SECOND / ((double) limitKbps * BYTES_PER_KB);
        if (nanos < 1.0d) return 1L;
        if (nanos >= Long.MAX_VALUE) return Long.MAX_VALUE;
        long whole = (long) nanos;
        return nanos > whole ? whole + 1L : whole;
    }
}
