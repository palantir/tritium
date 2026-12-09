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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

/**
 * Priority sampling within one rescale interval. A snapshot filters the samples it collected, and can also evict
 * them from the live map if its observation spans no writes. Writers cancel an observation before modifying the map.
 * Once the snapshot commits its list of removals, any thread can finish them and publish the new count and budget.
 */
final class DecayingReservoirSamples<S> {
    private final int capacity;
    private final ConcurrentSkipListMap<Double, S> values;
    private final AtomicReference<Phase> current;
    private final AtomicInteger writers = new AtomicInteger();

    DecayingReservoirSamples(int capacity) {
        this(capacity, new ConcurrentSkipListMap<>(), 0, 0);
    }

    DecayingReservoirSamples(int capacity, ConcurrentSkipListMap<Double, S> values, int count, double evictedWeight) {
        this.capacity = capacity;
        this.values = values;
        this.current = new AtomicReference<>(new Slots(count, evictedWeight));
    }

    int size() {
        return current.get().finish().count.get();
    }

    double evictedWeight() {
        return current.get().finish().evictedWeight;
    }

    void forEach(BiConsumer<Double, S> consumer) {
        values.forEach(consumer);
    }

    boolean shouldAdd(double priority) {
        // Replacement inserts before polling, and an eviction always retains the heaviest sample.
        // Recheck capacity if eviction could have freed a slot while we were reading the first key.
        Slots slots = current.get().finish();
        return slots.count.get() < capacity
                || values.firstKey() < priority
                || (current.get() != slots && size() < capacity);
    }

    void add(double priority, S sample) {
        writers.incrementAndGet();
        try {
            Slots slots = writableSlots();
            if (values.putIfAbsent(priority, sample) == null && !slots.claimSlot(capacity)) {
                values.pollFirstEntry();
            }
        } finally {
            writers.decrementAndGet();
        }
    }

    private Slots writableSlots() {
        while (true) {
            Phase phase = current.get();
            Slots slots = phase.finish();
            // Cancel an observation before touching the map. If eviction committed first, help it finish and retry.
            if (phase == slots || current.compareAndSet(phase, slots)) {
                return slots;
            }
        }
    }

    void collect(SampleCollector<S> collector) {
        Slots slots = current.get().finish();
        Observation observation = new Observation(slots);
        boolean observing = current.compareAndSet(slots, observation);
        try {
            // An existing writer may already have passed writableSlots(). Later writers must cancel this observation.
            boolean canEvict = observing && writers.get() == 0;
            values.forEach(collector);
            double threshold = collector.evictionThreshold(evictedWeight());
            if (threshold > 0) {
                int originalSize = collector.size();
                double removedWeight = collector.retainAtLeast(threshold);
                if (canEvict && current.get() == observation) {
                    List<Map.Entry<Double, S>> removals = new ArrayList<>(originalSize - collector.size());
                    values.forEach((priority, sample) -> {
                        if (collector.sampleWeight(sample) < threshold) {
                            removals.add(Map.entry(priority, sample));
                        }
                    });
                    Slots retained = new Slots(collector.size(), slots.evictedWeight + removedWeight);
                    Eviction eviction = new Eviction(removals, retained);
                    if (current.compareAndSet(observation, eviction)) {
                        eviction.finish();
                    }
                }
            }
        } finally {
            if (observing) {
                current.compareAndSet(observation, slots);
            }
        }
    }

    private interface Phase {
        Slots finish();
    }

    /** A distinct identity per snapshot prevents a cancelled observation from being reused. */
    private static final class Observation implements Phase {
        private final Slots slots;

        Observation(Slots slots) {
            this.slots = slots;
        }

        @Override
        public Slots finish() {
            return slots;
        }
    }

    /**
     * Any caller can finish the batch before using the freed slots. The conditional removals are idempotent,
     * including when a delayed helper encounters a new sample at a reused priority. That relies on samples using
     * identity equality, as {@code WeightedSample} and {@code WeightedSampleWithExemplar} do.
     */
    private final class Eviction implements Phase {
        private final List<Map.Entry<Double, S>> removals;
        private final Slots retained;

        Eviction(List<Map.Entry<Double, S>> removals, Slots retained) {
            this.removals = removals;
            this.retained = retained;
        }

        @Override
        public Slots finish() {
            for (Map.Entry<Double, S> entry : removals) {
                if (current.get() != this) {
                    // Another thread finished the batch: the phase only moves on once every removal is done.
                    return retained;
                }
                values.remove(entry.getKey(), entry.getValue());
            }
            current.compareAndSet(this, retained);
            return retained;
        }
    }

    private static final class Slots implements Phase {
        private final AtomicInteger count;
        private final double evictedWeight;

        Slots(int count, double evictedWeight) {
            this.count = new AtomicInteger(count);
            this.evictedWeight = evictedWeight;
        }

        @Override
        public Slots finish() {
            return this;
        }

        boolean claimSlot(int capacity) {
            for (int occupied = count.get(); occupied < capacity; occupied = count.get()) {
                if (count.compareAndSet(occupied, occupied + 1)) {
                    return true;
                }
            }
            return false;
        }
    }
}
