/*
 * (c) Copyright 2017 Palantir Technologies Inc. All rights reserved.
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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

import com.codahale.metrics.Counter;
import com.codahale.metrics.ExponentiallyDecayingReservoir;
import com.codahale.metrics.Gauge;
import com.codahale.metrics.Histogram;
import com.codahale.metrics.Meter;
import com.codahale.metrics.Metric;
import com.codahale.metrics.Timer;
import com.google.common.util.concurrent.Uninterruptibles;
import com.palantir.tritium.registry.test.TestTaggedMetricRegistries;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;

final class TaggedMetricRegistryTest {

    private static final MetricName METRIC_1 =
            MetricName.builder().safeName("name").build();
    private static final MetricName METRIC_2 =
            MetricName.builder().safeName("name").putSafeTags("key", "val").build();

    interface SuppliedMetricMethod<T extends Metric> {
        T metric(MetricName metricName, Supplier<T> supplier);
    }

    interface MetricMethod<T extends Metric> {
        T metric(MetricName metricName);
    }

    private static <T extends Metric> void testNonsuppliedCall(MetricMethod<T> registryMethod) {
        T metric1 = registryMethod.metric(METRIC_1);
        T metric2 = registryMethod.metric(METRIC_2);

        assertThat(metric1).isNotSameAs(metric2);
        assertThat(registryMethod.metric(METRIC_1)).isSameAs(metric1);
        assertThat(registryMethod.metric(METRIC_2)).isSameAs(metric2);
    }

    private static <T extends Metric> void testSuppliedCall(SuppliedMetricMethod<T> registryMethod, T mock1, T mock2) {
        @SuppressWarnings("unchecked")
        Supplier<T> mockSupplier = mock(Supplier.class);
        when(mockSupplier.get()).thenReturn(mock1).thenReturn(mock2);

        assertThat(registryMethod.metric(METRIC_1, mockSupplier)).isSameAs(mock1);
        assertThat(registryMethod.metric(METRIC_2, mockSupplier)).isSameAs(mock2);
        assertThat(registryMethod.metric(METRIC_1, mockSupplier))
                .describedAs("should be memoized")
                .isSameAs(mock1);
        assertThat(registryMethod.metric(METRIC_2, mockSupplier))
                .describedAs("should be memoized")
                .isSameAs(mock2);

        Mockito.verify(mockSupplier, times(2)).get();
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testCounter(TaggedMetricRegistry registry) {
        testNonsuppliedCall(registry::counter);
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testSuppliedCounter(TaggedMetricRegistry registry) {
        testSuppliedCall(registry::counter, new Counter(), new Counter());
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    @SuppressWarnings("deprecation") // explicitly testing
    void testGauge(TaggedMetricRegistry registry) {
        Gauge<Integer> gauge1 = registry.gauge(METRIC_1, intGauge(1));
        Gauge<Integer> gauge2 = registry.gauge(METRIC_2, intGauge(2));

        assertThat(gauge1.getValue()).isOne();
        assertThat(gauge2.getValue()).isEqualTo(2);

        assertThat(gauge1).isNotSameAs(gauge2);
        assertThat(registry.gauge(METRIC_1, intGauge(3))).isSameAs(gauge1);
        assertThat(registry.gauge(METRIC_2, intGauge(4))).isSameAs(gauge2);
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    @SuppressWarnings("deprecation") // explicitly testing
    void testReplaceGauge(TaggedMetricRegistry registry) {
        assertThat(registry.getMetrics()).doesNotContainKey(METRIC_1);
        Gauge<Integer> gauge1 = intGauge(1);
        registry.registerWithReplacement(METRIC_1, gauge1);
        assertThat(registry.getMetrics().get(METRIC_1))
                .isSameAs(registry.gauge(METRIC_1).orElseThrow())
                .isSameAs(gauge1);
        Gauge<Integer> gauge2 = intGauge(2);
        registry.registerWithReplacement(METRIC_2, gauge2);
        assertThat(registry.getMetrics().get(METRIC_2))
                .isSameAs(registry.gauge(METRIC_2).orElseThrow())
                .isSameAs(gauge2);

        assertThat(gauge1.getValue()).isOne();
        assertThat(gauge2.getValue()).isEqualTo(2);

        assertThat(gauge1).isNotSameAs(gauge2);
        assertThat(registry.gauge(METRIC_1, intGauge(3)))
                .isSameAs(registry.gauge(METRIC_1).orElseThrow())
                .isSameAs(gauge1);
        assertThat(registry.getMetrics().get(METRIC_1))
                .isSameAs(registry.gauge(METRIC_1).orElseThrow())
                .isSameAs(gauge1);
        Gauge<Integer> gauge3 = intGauge(3);
        registry.registerWithReplacement(METRIC_1, gauge3);
        assertThat(registry.getMetrics().get(METRIC_1))
                .isSameAs(registry.gauge(METRIC_1).orElseThrow())
                .isSameAs(gauge3);

        assertThat(registry.gauge(METRIC_2, intGauge(4)))
                .isSameAs(registry.gauge(METRIC_2).orElseThrow())
                .isSameAs(gauge2);
        assertThat(registry.getMetrics().get(METRIC_2))
                .isSameAs(registry.gauge(METRIC_2).orElseThrow())
                .isSameAs(gauge2);
        Gauge<Integer> gauge4 = intGauge(4);
        registry.registerWithReplacement(METRIC_2, gauge4);
        assertThat(registry.getMetrics().get(METRIC_2))
                .isSameAs(registry.gauge(METRIC_2).orElseThrow())
                .isSameAs(gauge4);
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void rejectedGaugeIsNeverVisible(TaggedMetricRegistry registry) {
        Counter counter = new Counter();
        MetricName name = new MetricName() {
            @Override
            public String safeName() {
                return "counter";
            }

            @Override
            public SortedMap<String, String> safeTags() {
                return Collections.emptySortedMap();
            }

            @Override
            public boolean equals(Object other) {
                return this == other;
            }

            @Override
            public int hashCode() {
                // Observe the registry between map operations, including any attempt to roll back a bad write.
                registry.forEachMetric((_name, metric) -> assertThat(metric).isSameAs(counter));
                return System.identityHashCode(this);
            }
        };
        registry.counter(name, () -> counter);

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> registry.registerWithReplacement(name, intGauge(1)))
                .withMessageContaining("metricName=counter")
                .withMessageContaining("existingMetricType=Counter");
        assertThat(registry.counter(name)).isSameAs(counter);
    }

    private static Gauge<Integer> intGauge(int value) {
        return new Gauge<Integer>() {
            @Override
            public Integer getValue() {
                return value;
            }

            @Override
            public String toString() {
                return "{gauge value=" + value + ", " + super.toString() + '}';
            }
        };
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testHistogram(TaggedMetricRegistry registry) {
        testNonsuppliedCall(registry::histogram);
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testSuppliedHistogram(TaggedMetricRegistry registry) {
        testSuppliedCall(
                registry::histogram,
                new Histogram(new ExponentiallyDecayingReservoir()),
                new Histogram(new ExponentiallyDecayingReservoir()));
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testMeter(TaggedMetricRegistry registry) {
        testNonsuppliedCall(registry::meter);
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testSuppliedMeter(TaggedMetricRegistry registry) {
        testSuppliedCall(registry::meter, new Meter(), new Meter());
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testTimer(TaggedMetricRegistry registry) {
        testNonsuppliedCall(registry::timer);
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testSuppliedTimer(TaggedMetricRegistry registry) {
        testSuppliedCall(registry::timer, new Timer(), new Timer());
    }

    @Test
    void defaultSuppliersCreateFreshReservoirsOnlyOnRegistration() {
        AtomicInteger created = new AtomicInteger();
        TaggedMetricRegistry registry = new AbstractTaggedMetricRegistry(() -> {
            created.incrementAndGet();
            return new ExponentiallyDecayingReservoir();
        }) {};
        MetricName[] names = collidingNames();
        Timer timer = registry.timer(names[0]);
        Histogram histogram = registry.histogram(names[1]);
        timer.update(1, TimeUnit.NANOSECONDS);
        histogram.update(2);
        assertThat(registry.timer(names[0]).getSnapshot().getValues()).containsExactly(1L);
        assertThat(registry.histogram(names[1]).getSnapshot().getValues()).containsExactly(2L);
        assertThat(created).hasValue(2);

        registry.remove(names[0]);
        registry.remove(names[1]);
        assertThat(registry.timer(names[0]).getSnapshot().size()).isZero();
        assertThat(registry.histogram(names[1]).getSnapshot().size()).isZero();
        assertThat(created).hasValue(4);
    }

    @Test
    void supplierOverridesAreCalledOnEveryDefaultLookup() {
        AtomicInteger timerCalls = new AtomicInteger();
        AtomicInteger histogramCalls = new AtomicInteger();
        Timer timer = new Timer();
        Histogram histogram = new Histogram(new ExponentiallyDecayingReservoir());
        TaggedMetricRegistry registry = new AbstractTaggedMetricRegistry(ExponentiallyDecayingReservoir::new) {
            @Override
            protected Supplier<Timer> timerSupplier() {
                timerCalls.incrementAndGet();
                return () -> timer;
            }

            @Override
            protected Supplier<Histogram> histogramSupplier() {
                histogramCalls.incrementAndGet();
                return () -> histogram;
            }
        };

        for (int i = 0; i < 2; i++) {
            assertThat(registry.timer(METRIC_1)).isSameAs(timer);
            assertThat(registry.histogram(METRIC_2)).isSameAs(histogram);
        }
        assertThat(timerCalls).hasValue(2);
        assertThat(histogramCalls).hasValue(2);
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testExistingMetric(TaggedMetricRegistry registry) {
        registry.counter(METRIC_1);

        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> registry.timer(METRIC_1))
                .withMessageStartingWith("Metric name already used for different metric type: ")
                .withMessageContaining("metricName=name")
                .withMessageContaining("existingMetricType=Counter")
                .withMessageContaining("newMetricType=Timer")
                .withMessageContaining("safeTags={}");
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    @SuppressWarnings("deprecation") // explicitly testing
    void testRemoveMetric(TaggedMetricRegistry registry) {
        Gauge<Integer> gauge = intGauge(42);
        Gauge<Integer> registeredGauge = registry.gauge(METRIC_1, gauge);
        assertThat(registeredGauge).isSameAs(gauge);

        Optional<Metric> removedGauge = registry.remove(METRIC_1);
        assertThat(removedGauge).isPresent().get().isSameAs(gauge);
        assertThat(registry.remove(METRIC_1)).isNotPresent();
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRY_SUPPLIERS)
    void testAddMetricRegistry(Supplier<TaggedMetricRegistry> registrySupplier) {
        TaggedMetricRegistry registry = registrySupplier.get();
        String name = "name";
        String tagKey = "tagKey";
        String tagValue = "tagValue";
        TaggedMetricRegistry child = registrySupplier.get();
        Meter meter = child.meter(MetricName.builder().safeName(name).build());
        registry.addMetrics(tagKey, tagValue, child);
        assertMetric(registry, name, tagKey, tagValue, meter);
        registry.removeMetrics(tagKey, tagValue);
        assertThat(registry.getMetrics()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRY_SUPPLIERS)
    void testReplaceMetricRegistry(Supplier<TaggedMetricRegistry> registrySupplier) {
        TaggedMetricRegistry registry = registrySupplier.get();
        String name = "name";
        String tagKey = "tagKey";
        String tagValue = "tagValue";

        TaggedMetricRegistry firstChild = registrySupplier.get();
        Meter firstMeter = firstChild.meter(MetricName.builder().safeName(name).build());
        registry.addMetrics(tagKey, tagValue, firstChild);

        assertMetric(registry, name, tagKey, tagValue, firstMeter);

        TaggedMetricRegistry secondChild = registrySupplier.get();
        Meter secondMeter =
                secondChild.meter(MetricName.builder().safeName(name).build());

        registry.addMetrics(tagKey, tagValue, secondChild);
        assertMetric(registry, name, tagKey, tagValue, secondMeter);

        assertThat(registry.removeMetrics(tagKey, tagValue, firstChild)).isFalse();

        assertMetric(registry, name, tagKey, tagValue, secondMeter);

        assertThat(registry.removeMetrics(tagKey, tagValue, secondChild)).isTrue();
        assertThat(registry.getMetrics()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testGetMetrics(TaggedMetricRegistry registry) {
        MetricName metricName = MetricName.builder()
                .safeName("counter1")
                .putSafeTags("tagA", Long.toString(1))
                .putSafeTags("tagB", Long.toString(2))
                .build();
        Counter counter = registry.counter(metricName);
        counter.inc();
        Metric metric = registry.getMetrics().get(metricName);
        assertThat(metric)
                .isInstanceOf(Counter.class)
                .isSameAs(counter)
                .isSameAs(registry.counter(MetricName.builder()
                        .safeName("counter1")
                        .putSafeTags("tagB", "2")
                        .putSafeTags("tagA", Long.toString(1))
                        .build()))
                .isSameAs(registry.getMetrics()
                        .get(MetricName.builder()
                                .safeName("counter1")
                                .putSafeTags("tagA", Long.toString(1))
                                .putSafeTags("tagB", Integer.toString(2))
                                .build()));
        assertThat(counter.getCount()).isOne();
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRY_SUPPLIERS)
    void testGetMetricsResolvesDuplicatesAtEachLevel(Supplier<TaggedMetricRegistry> registrySupplier) {
        TaggedMetricRegistry parent = registrySupplier.get();
        TaggedMetricRegistry child = registrySupplier.get();
        parent.counter(METRIC_2);
        parent.addMetrics("key", "val", child);
        MetricName childName = MetricName.builder()
                .safeName("name")
                .putSafeTags("key", "inner")
                .build();
        Counter childCounter = child.counter(childName);
        Map<MetricName, Metric> snapshot = parent.getMetrics();
        assertThat(snapshot).hasSize(1).containsEntry(METRIC_2, childCounter);

        TaggedMetricRegistry grandchild = registrySupplier.get();
        Counter grandchildCounter = grandchild.counter(METRIC_1);
        child.addMetrics("key", "inner", grandchild);
        assertThat(parent.getMetrics()).hasSize(1).containsEntry(METRIC_2, grandchildCounter);
        assertThat(snapshot).hasSize(1).containsEntry(METRIC_2, childCounter);
        assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(snapshot::clear);

        child.removeMetrics("key", "inner");
        assertThat(parent.getMetrics()).hasSize(1).containsEntry(METRIC_2, childCounter);
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testGetMetricsUsesCustomMetricSetMap(TaggedMetricRegistry registry) {
        Counter counter = new Counter();
        registry.addMetrics("key", "val", new TaggedMetricSet() {
            @Override
            public Map<MetricName, Metric> getMetrics() {
                return Collections.singletonMap(METRIC_1, counter);
            }

            @Override
            public void forEachMetric(BiConsumer<MetricName, Metric> _consumer) {
                throw new AssertionError("getMetrics must use the custom metric set's map");
            }
        });
        assertThat(registry.getMetrics()).hasSize(1).containsEntry(METRIC_2, counter);
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testDuplicateMetricNames(TaggedMetricRegistry registry) {
        registry.addMetrics(
                "tag1",
                "value",
                () -> Collections.singletonMap(
                        MetricName.builder()
                                .safeName("name")
                                .putSafeTags("tag2", "value")
                                .build(),
                        new Meter()));
        registry.addMetrics(
                "tag2",
                "value",
                () -> Collections.singletonMap(
                        MetricName.builder()
                                .safeName("name")
                                .putSafeTags("tag1", "value")
                                .build(),
                        new Meter()));
        assertThatCode(registry::getMetrics).doesNotThrowAnyException();
        assertThat(registry.getMetrics()).hasSize(1);
        AtomicInteger elements = new AtomicInteger();
        registry.forEachMetric((_name, _metric) -> elements.incrementAndGet());
        assertThat(elements).hasValue(2);
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testCollidingNamesReturnSameMetricOnHitAndMiss(TaggedMetricRegistry registry) {
        Supplier<Timer> failingSupplier = () -> {
            throw new AssertionError("metric should already exist");
        };
        MetricName[] names = collidingNames();
        Timer[] timers = new Timer[names.length];
        for (int i = 0; i < names.length; i++) {
            timers[i] = registry.timer(names[i]);
        }
        for (int i = 0; i < names.length; i++) {
            assertThat(registry.timer(names[i])).isSameAs(timers[i]);
            assertThat(registry.timer(names[i], failingSupplier)).isSameAs(timers[i]);
            assertThat(registry.timer(copyOf(names[i]))).isSameAs(timers[i]);
        }
        assertThat(timers).doesNotHaveDuplicates();
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testCollidingNamesTypeMismatchThrows(TaggedMetricRegistry registry) {
        MetricName[] names = collidingNames();
        registry.counter(names[0]);
        registry.meter(names[1]);
        registry.histogram(names[2]);

        // names[1] and names[2] are not the first node in their hash bin, so exercise the lock-free hit path.
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> registry.timer(names[1]))
                .withMessageStartingWith("Metric name already used for different metric type: ")
                .withMessageContaining("metricName=BB")
                .withMessageContaining("existingMetricType=Meter")
                .withMessageContaining("newMetricType=Timer")
                .withMessageContaining("safeTags={}");
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> registry.counter(names[2]))
                .withMessageStartingWith("Metric name already used for different metric type: ")
                .withMessageContaining("metricName=C#")
                .withMessageContaining("existingMetricType=Histogram")
                .withMessageContaining("newMetricType=Counter")
                .withMessageContaining("safeTags={}");
        assertThat(registry.getMetrics().get(names[1])).isInstanceOf(Meter.class);
        assertThat(registry.getMetrics().get(names[2])).isInstanceOf(Histogram.class);
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testLookupDoesNotWaitForRegistrationOfCollidingName(TaggedMetricRegistry registry) throws Exception {
        MetricName[] names = collidingNames();
        Timer existing = registry.timer(names[0]);
        Timer existingNonFirstInBin = registry.timer(names[1]);
        CountDownLatch creating = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            // Holds the hash bin lock shared by all colliding names until released.
            Future<Timer> registration = executor.submit(() -> registry.timer(names[2], () -> {
                creating.countDown();
                Uninterruptibles.awaitUninterruptibly(release);
                return new Timer();
            }));
            assertThat(creating.await(10, TimeUnit.SECONDS)).isTrue();

            Future<Timer> lookup = executor.submit(() -> registry.timer(names[1]));
            assertThat(lookup).succeedsWithin(Duration.ofSeconds(10)).isSameAs(existingNonFirstInBin);
            assertThat(registry.timer(names[0])).isSameAs(existing);

            release.countDown();
            assertThat(registration).succeedsWithin(Duration.ofSeconds(10)).isSameAs(registry.timer(names[2]));
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @ParameterizedTest
    @MethodSource(TestTaggedMetricRegistries.REGISTRIES)
    void testConcurrentFirstRegistrationCreatesOneMetric(TaggedMetricRegistry registry) throws Exception {
        int threads = 8;
        int metrics = 500;
        AtomicInteger[] created = new AtomicInteger[metrics];
        for (int i = 0; i < metrics; i++) {
            created[i] = new AtomicInteger();
        }
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Timer[]>> results = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                results.add(executor.submit(() -> {
                    Timer[] timers = new Timer[metrics];
                    for (int i = 0; i < metrics; i++) {
                        AtomicInteger counter = created[i];
                        MetricName name = MetricName.builder()
                                .safeName("concurrent")
                                .putSafeTags("index", Integer.toString(i))
                                .build();
                        barrier.await();
                        timers[i] = registry.timer(name, () -> {
                            counter.incrementAndGet();
                            return new Timer();
                        });
                    }
                    return timers;
                }));
            }
            Timer[] first = results.get(0).get(1, TimeUnit.MINUTES);
            for (Future<Timer[]> result : results) {
                assertThat(result.get(1, TimeUnit.MINUTES)).containsExactly(first);
            }
            assertThat(first).doesNotHaveDuplicates();
            assertThat(created).allSatisfy(counter -> assertThat(counter).hasValue(1));
        } finally {
            executor.shutdownNow();
        }
    }

    /** Names whose hash codes are equal, so they share a {@link java.util.concurrent.ConcurrentHashMap} bin. */
    private static MetricName[] collidingNames() {
        MetricName[] names = Stream.of("Aa", "BB", "C#")
                .map(name -> MetricName.builder().safeName(name).build())
                .toArray(MetricName[]::new);
        assertThat(names).extracting(MetricName::hashCode).containsOnly(names[0].hashCode());
        return names;
    }

    private static MetricName copyOf(MetricName name) {
        return MetricName.builder().from(name).build();
    }

    private static void assertMetric(
            TaggedMetricRegistry registry, String name, String tagKey, String tagValue, Meter meter) {
        assertThat(registry.getMetrics())
                .containsEntry(
                        MetricName.builder()
                                .safeName(name)
                                .putSafeTags(tagKey, tagValue)
                                .build(),
                        meter);
    }
}
