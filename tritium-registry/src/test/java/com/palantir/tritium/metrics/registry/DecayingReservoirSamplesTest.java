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

import com.codahale.metrics.Snapshot;
import com.codahale.metrics.WeightedSnapshot.WeightedSample;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.BiConsumer;
import org.junit.jupiter.api.Test;

class DecayingReservoirSamplesTest {
    private static final double FRESH = 1e9;

    @Test
    void snapshotBetweenInsertionAndReplacementKeepsTheFreshSample() {
        InterleavedMap values = new InterleavedMap();
        DecayingReservoirSamples<WeightedSample> samples = new DecayingReservoirSamples<>(2, values, 0, 0);
        samples.add(1, new WeightedSample(10, 1));
        samples.add(2, new WeightedSample(20, 1));

        values.beforePoll = () -> assertThat(snapshot(samples).getValues()).containsExactly(30);
        samples.add(FRESH, new WeightedSample(30, FRESH));

        assertThat(snapshot(samples).getValues()).containsExactly(30);
        assertThat(samples.size()).isOne();
        samples.add(FRESH * 2, new WeightedSample(40, FRESH));
        assertThat(snapshot(samples).getValues()).containsExactly(30, 40);
    }

    @Test
    void writersReplacingAnEvictionCandidateInvalidateTheSelection() {
        InterleavedMap values = new InterleavedMap();
        DecayingReservoirSamples<WeightedSample> samples = new DecayingReservoirSamples<>(2, values, 0, 0);
        samples.add(1, new WeightedSample(10, 1));
        samples.add(FRESH, new WeightedSample(20, FRESH));

        // Run two complete replacements after the snapshot selects its candidate, before it commits the eviction.
        values.afterSelection = () -> {
            samples.add(FRESH * 2, new WeightedSample(30, FRESH));
            samples.add(FRESH * 3, new WeightedSample(40, FRESH));
        };
        assertThat(snapshot(samples).getValues()).containsExactly(20);
        assertThat(samples.evictedWeight()).isZero();
        assertThat(samples.size()).isEqualTo(2);
        assertThat(snapshot(samples).getValues()).containsExactly(30, 40);
    }

    @Test
    void writerFinishesPendingEvictionAndReusesItsSlotAndPriority() {
        InterleavedMap values = new InterleavedMap();
        DecayingReservoirSamples<WeightedSample> samples = new DecayingReservoirSamples<>(2, values, 0, 0);
        samples.add(FRESH * 2, new WeightedSample(10, 1));
        samples.add(FRESH, new WeightedSample(20, FRESH));

        // Pause the reporter before its first removal. The writer can finish eviction and reuse the same key.
        values.beforeRemove = () -> samples.add(FRESH * 2, new WeightedSample(30, FRESH));
        assertThat(snapshot(samples).getValues()).containsExactly(20);
        assertThat(samples.evictedWeight()).isEqualTo(1);
        assertThat(samples.size()).isEqualTo(2);
        assertThat(snapshot(samples).getValues()).containsExactly(20, 30);
    }

    private static Snapshot snapshot(DecayingReservoirSamples<WeightedSample> samples) {
        SampleCollector<WeightedSample> collector = new SampleCollector<>(samples.size()) {
            @Override
            long sampleValue(WeightedSample sample) {
                return sample.value;
            }

            @Override
            double sampleWeight(WeightedSample sample) {
                return sample.weight;
            }
        };
        samples.collect(collector);
        return collector.snapshot();
    }

    /** Runs each interleaving synchronously at the corresponding map operation. */
    private static final class InterleavedMap extends ConcurrentSkipListMap<Double, WeightedSample> {
        private static final long serialVersionUID = 1L;
        private transient Runnable beforePoll = () -> {};
        private transient Runnable afterSelection = () -> {};
        private transient Runnable beforeRemove = () -> {};
        private int traversals;

        @Override
        public Map.Entry<Double, WeightedSample> pollFirstEntry() {
            beforePoll.run();
            return super.pollFirstEntry();
        }

        @Override
        public boolean remove(Object key, Object value) {
            Runnable action = beforeRemove;
            beforeRemove = () -> {};
            action.run();
            return super.remove(key, value);
        }

        @Override
        public void forEach(BiConsumer<? super Double, ? super WeightedSample> action) {
            super.forEach(action);
            if (++traversals == 2) {
                afterSelection.run();
            }
        }
    }
}
