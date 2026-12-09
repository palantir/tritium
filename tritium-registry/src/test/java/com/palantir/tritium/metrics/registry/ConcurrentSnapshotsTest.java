/*
 * (c) Copyright 2026 Palantir Technologies Inc. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.palantir.tritium.metrics.registry;

import static org.assertj.core.api.Assertions.assertThat;

import com.codahale.metrics.Clock;
import com.codahale.metrics.Reservoir;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Snapshots taken from one or several threads at once, racing updates and each other. */
class ConcurrentSnapshotsTest {
    private static final double ALPHA = 0.015;

    private static Function<Clock, Reservoir> factory(boolean exemplars) {
        return exemplars
                ? clock -> LockFreeExponentiallyDecayingReservoirWithExemplars.builder()
                        .clock(clock)
                        .build()
                : clock -> LockFreeExponentiallyDecayingReservoir.builder()
                        .clock(clock)
                        .build();
    }

    /**
     * A burst of 1,000 calls over 10 seconds, then single calls from 20 minutes 5 seconds later and every 30 seconds
     * after, each followed by that many snapshots released together. The burst carries enough weight that the budget
     * binds. Each value is unique, so the evicted weight share is computed exactly from what a snapshot lacks.
     */
    @ParameterizedTest
    @CsvSource({"false,1", "true,1", "false,4", "true,4"})
    void concurrentSnapshotsStayWithinTheEvictionBudget(boolean exemplars, int snapshotters) throws Exception {
        int trials = 2_000;
        double worstShare = 0;
        ExecutorService executor = Executors.newFixedThreadPool(snapshotters);
        try {
            for (int trial = 0; trial < trials; trial++) {
                MutableClock clock = new MutableClock();
                Reservoir reservoir = factory(exemplars).apply(clock);
                List<long[]> updates = new ArrayList<>(); // {value, tick}
                for (int i = 0; i < 1000; i++) {
                    clock.ticks = TimeUnit.MILLISECONDS.toNanos(i * 10L);
                    reservoir.update(i);
                    updates.add(new long[] {i, clock.ticks});
                }
                long next = TimeUnit.SECONDS.toNanos(10 + 20 * 60 + 5);
                for (int round = 0; round < 10; round++) {
                    clock.ticks = next;
                    reservoir.update(10_000 + round);
                    updates.add(new long[] {10_000 + round, clock.ticks});
                    snapshotTogether(executor, reservoir, snapshotters);
                    worstShare = Math.max(worstShare, evictedShare(reservoir, updates, clock.ticks));
                    next += TimeUnit.SECONDS.toNanos(30);
                }
                assertThat(reservoir.size()).isEqualTo(reservoir.getSnapshot().size());
            }
        } finally {
            executor.shutdownNow();
        }
        // Only one snapshot at a time may evict, so concurrent snapshots share a single budget.
        assertThat(worstShare)
                .isGreaterThan(NegligibleSamples.EVICTED_WEIGHT_BUDGET / 2)
                .isLessThanOrEqualTo(NegligibleSamples.EVICTED_WEIGHT_BUDGET * (1 + 1e-9));
    }

    /**
     * Full reservoirs whose samples keep becoming negligible, hammered by 4 writers and that many
     * snapshotters at once. Nothing may throw, and once quiet the count must match the samples held.
     */
    @ParameterizedTest
    @CsvSource({"false,1", "true,1", "false,4", "true,4"})
    void concurrentSnapshotsAndUpdatesKeepTheReservoirConsistent(boolean exemplars, int snapshotters) throws Exception {
        int trials = 200;
        int writers = 4;
        List<String> inconsistent = new ArrayList<>();
        Thrown thrown = new Thrown();
        ExecutorService executor = Executors.newFixedThreadPool(writers + snapshotters);
        try {
            for (int trial = 0; trial < trials; trial++) {
                AtomicClock clock = new AtomicClock();
                Reservoir reservoir = factory(exemplars).apply(clock);
                AtomicBoolean writing = new AtomicBoolean(true);
                CyclicBarrier start = new CyclicBarrier(writers + snapshotters);
                List<Future<?>> futures = new ArrayList<>();
                for (int t = 0; t < writers; t++) {
                    futures.add(executor.submit(() -> write(start, clock, reservoir, thrown)));
                }
                for (int t = 0; t < snapshotters; t++) {
                    futures.add(executor.submit(() -> snapshotWhile(writing, start, reservoir, thrown)));
                }
                for (int t = 0; t < writers; t++) {
                    futures.get(t).get(1, TimeUnit.MINUTES);
                }
                writing.set(false);
                for (Future<?> future : futures) {
                    future.get(1, TimeUnit.MINUTES);
                }
                reservoir.getSnapshot();
                int count = reservoir.size();
                int held = reservoir.getSnapshot().size();
                if (count != held || held > 1028) {
                    inconsistent.add("trial " + trial + ": count " + count + ", held " + held);
                }
            }
        } finally {
            executor.shutdownNow();
        }
        thrown.assertNone();
        assertThat(inconsistent).isEmpty();
    }

    /** 5,000 updates, occasionally jumping the clock far enough that held samples become negligible. */
    private static Void write(CyclicBarrier start, AtomicClock clock, Reservoir reservoir, Thrown thrown)
            throws Exception {
        start.await();
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < 5_000; i++) {
            if (random.nextInt(500) == 0) {
                clock.advance(TimeUnit.MINUTES.toNanos(random.nextInt(1, 25)));
            }
            try {
                reservoir.update(random.nextLong(1_000_000));
            } catch (RuntimeException e) {
                thrown.add(e);
            }
        }
        return null;
    }

    private static Void snapshotWhile(AtomicBoolean writing, CyclicBarrier start, Reservoir reservoir, Thrown thrown)
            throws Exception {
        start.await();
        while (writing.get()) {
            try {
                reservoir.getSnapshot();
            } catch (RuntimeException e) {
                thrown.add(e);
            }
        }
        return null;
    }

    /** The weight share of every update so far that the reservoir no longer holds, after one more snapshot. */
    private static double evictedShare(Reservoir reservoir, List<long[]> updates, long now) {
        Set<Long> retained = new HashSet<>();
        for (long value : reservoir.getSnapshot().getValues()) {
            retained.add(value);
        }
        double total = 0;
        double evicted = 0;
        for (long[] update : updates) {
            double weight = Math.exp(ALPHA * (update[1] - now) / 1e9);
            total += weight;
            if (!retained.contains(update[0])) {
                evicted += weight;
            }
        }
        return evicted / total;
    }

    private static void snapshotTogether(ExecutorService executor, Reservoir reservoir, int snapshotters)
            throws Exception {
        CyclicBarrier start = new CyclicBarrier(snapshotters);
        List<Future<?>> futures = new ArrayList<>();
        for (int t = 0; t < snapshotters; t++) {
            futures.add(executor.submit(() -> {
                start.await();
                return reservoir.getSnapshot();
            }));
        }
        for (Future<?> future : futures) {
            future.get(1, TimeUnit.MINUTES);
        }
    }

    /** Counts exceptions from writers and snapshotters, keeping the first so a failure shows its stack trace. */
    private static final class Thrown {
        private final AtomicInteger count = new AtomicInteger();
        private final AtomicReference<RuntimeException> first = new AtomicReference<>();

        void add(RuntimeException exception) {
            count.incrementAndGet();
            first.compareAndSet(null, exception);
        }

        void assertNone() {
            RuntimeException exception = first.get();
            if (exception != null) {
                throw new AssertionError(count.get() + " updates or snapshots threw", exception);
            }
        }
    }

    private static final class MutableClock extends Clock {
        private long ticks;

        @Override
        public long getTick() {
            return ticks;
        }
    }

    private static final class AtomicClock extends Clock {
        private final AtomicLong ticks = new AtomicLong();

        void advance(long nanos) {
            ticks.addAndGet(nanos);
        }

        @Override
        public long getTick() {
            return ticks.get();
        }
    }
}
