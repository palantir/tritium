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

import java.util.Arrays;
import org.junit.jupiter.api.Test;

class NegligibleSamplesTest {

    private static final double NEGLIGIBLE = NegligibleSamples.RELATIVE_WEIGHT_THRESHOLD;
    private static final double BUDGET = NegligibleSamples.EVICTED_WEIGHT_BUDGET;

    @Test
    void evictsEveryNegligibleSampleWithinBudget() {
        // one heavy sample and a few negligible ones, far inside the budget
        double[] weights = {1e-9, 1, 2e-9, 3e-9};
        assertThat(threshold(weights, 0)).isEqualTo(NEGLIGIBLE);
    }

    @Test
    void evictsNothingWithoutNegligibleSamples() {
        assertThat(threshold(new double[] {0.5, 1, 0.9}, 0)).isZero();
    }

    @Test
    void keepsAnOldBurstThatStillCarriesWeight() {
        // 1,027 equal negligible samples next to one newer one: together 1.5 times the budget
        double[] weights = new double[1028];
        Arrays.fill(weights, 1);
        weights[1027] = 7e7;
        assertThat(threshold(weights, 0)).isZero();
    }

    @Test
    void evictsOnlyTheLightestThatFitTheBudget() {
        double[] weights = new double[1001];
        for (int i = 0; i < 1000; i++) {
            weights[i] = 1 + i * 1e-3;
        }
        weights[1000] = 1.4e8;
        double total = Arrays.stream(weights).sum();
        double removed = evicted(weights, 0);
        assertThat(removed).isPositive().isLessThanOrEqualTo(BUDGET * total);
        // the next lightest wouldn't have fit
        double threshold = threshold(weights, 0);
        assertThat(removed + threshold).isGreaterThan(BUDGET * total);
    }

    @Test
    void countsWhatWasAlreadyEvicted() {
        double[] weights = {1e-9, 1};
        double total = Arrays.stream(weights).sum();
        assertThat(threshold(weights, BUDGET * total * 0.5)).isEqualTo(NEGLIGIBLE);
        // the reservoir already evicted its whole budget
        assertThat(threshold(weights, BUDGET * total * 2)).isZero();
    }

    @Test
    void neverSplitsEqualWeights() {
        // the 1 and one 5 would fit a budget of 8, but a strict cutoff can't take one 5 without the others
        double[] weights = {5, 1e9, 1, 5, 5};
        assertThat(threshold(weights, evictedLeaving(weights, 8))).isEqualTo(5);
        assertThat(evicted(weights, evictedLeaving(weights, 8))).isEqualTo(1);
        // nor the lightest group, which leaves nothing to evict
        double[] tied = {2, 1e9, 2, 2};
        assertThat(threshold(tied, evictedLeaving(tied, 5))).isZero();
    }

    @Test
    void evictsNothingOnceWeightsOverflow() {
        // a negligible burst that the budget must keep, as in keepsAnOldBurstThatStillCarriesWeight
        double[] weights = new double[1028];
        Arrays.fill(weights, 1);
        weights[1027] = 7e7;
        assertThat(threshold(weights, Double.NaN)).isZero();
        assertThat(threshold(weights, Double.POSITIVE_INFINITY)).isZero();
        assertThat(threshold(new double[] {1, Double.POSITIVE_INFINITY}, 0)).isZero();
    }

    private static double threshold(double[] weights, double evicted) {
        double min = Arrays.stream(weights).min().orElseThrow();
        double max = Arrays.stream(weights).max().orElseThrow();
        double total = Arrays.stream(weights).sum();
        return NegligibleSamples.evictionThreshold(weights, weights.length, min, max, total, evicted);
    }

    private static double evicted(double[] weights, double evicted) {
        double threshold = threshold(weights, evicted);
        return Arrays.stream(weights).filter(weight -> weight < threshold).sum();
    }

    /** The weight already evicted that leaves about {@code budget} for these weights. */
    private static double evictedLeaving(double[] weights, double budget) {
        double total = Arrays.stream(weights).sum();
        return (BUDGET * total - budget) / (1 - BUDGET);
    }
}
