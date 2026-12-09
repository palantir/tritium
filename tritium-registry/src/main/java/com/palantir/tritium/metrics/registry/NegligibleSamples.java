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

import java.util.Arrays;

/**
 * Removes samples from an exponentially decaying reservoir whose weight is negligible next to its newest sample.
 *
 * <p>Without this, a sample only leaves the reservoir when the reservoir is full or when its weight underflows to
 * zero on a rescale, which takes about 14 hours with the default alpha of 0.015. A reservoir updated once a minute
 * therefore holds about 900 samples even though only the last few minutes of them influence its quantiles.
 *
 * <p>Samples weighing less than {@link #RELATIVE_WEIGHT_THRESHOLD} of the newest sample (about 20 minutes older with
 * the default alpha) are candidates. Removing weight moves every quantile's rank by at most the removed share of the
 * total weight, but a rank error can still change a value. At the default size, even a reservoir full of candidates
 * carries under 1.6e-5 of the weight (1,027 times the threshold), too little to move p99.9 or p99.99, but a reservoir
 * full of old slow samples followed by one fast one would lose its p99.999 and some of its mean if all of them went. So
 * candidates are removed only while the total evicted weight stays within {@link #EVICTED_WEIGHT_BUDGET} of the weight
 * before eviction, lightest (oldest) first. For a fixed set of samples, deleting this much weight bounds the quantile
 * rank change at 0.001% and the mean change at 0.001% of the value range. Once a full reservoir frees a slot, later
 * admission decisions can differ from a reservoir without eviction. Under steady traffic the samples past the threshold
 * only carry about {@code RELATIVE_WEIGHT_THRESHOLD} of the weight. After a burst followed by a trickle the budget can
 * keep the burst until newer samples outweigh it.
 *
 * <p>Comparing against the newest sample rather than the clock means an idle reservoir keeps its last samples, and so
 * keeps reporting the same quantiles.
 */
final class NegligibleSamples {

    // 20 minutes at the default alpha of 0.015: clear of the 15 and 30 minute durations monitors commonly use, so a
    // single slow call reliably shows in max and min for longer than the former and shorter than the latter
    static final double RELATIVE_WEIGHT_THRESHOLD = Math.exp(-18);
    static final double EVICTED_WEIGHT_BUDGET = 1e-5;

    private NegligibleSamples() {}

    /**
     * The weight below which samples can be removed, or 0 if none can: below {@link #RELATIVE_WEIGHT_THRESHOLD} of
     * {@code maxWeight}, and only as many of the lightest as keep everything evicted, {@code evicted} so far plus these,
     * within {@link #EVICTED_WEIGHT_BUDGET} of the weight the reservoir would hold without eviction.
     */
    static double evictionThreshold(
            double[] weights, int size, double minWeight, double maxWeight, double totalWeight, double evicted) {
        double threshold = maxWeight * RELATIVE_WEIGHT_THRESHOLD;
        double budget = EVICTED_WEIGHT_BUDGET * (totalWeight + evicted) - evicted;
        // A non-finite budget means the weights overflowed, which takes a much larger alpha or rescale threshold than
        // the defaults. Evict nothing rather than let NaN or infinity slip past the comparisons.
        if (!Double.isFinite(budget) || budget <= 0 || minWeight >= threshold || minWeight > budget) {
            return 0;
        }
        int candidates = 0;
        double candidateWeight = 0;
        for (int i = 0; i < size; i++) {
            double weight = weights[i];
            if (weight < threshold) {
                candidates++;
                candidateWeight += weight;
            }
        }
        if (candidateWeight <= budget) {
            return threshold;
        }
        // Over budget, which takes a burst followed by a trickle: take the lightest candidates that fit.
        return lightestWithin(weights, size, threshold, candidates, budget);
    }

    /** The weight below which the lightest of the {@code candidates} under {@code threshold} sum to {@code budget}. */
    private static double lightestWithin(double[] weights, int size, double threshold, int candidates, double budget) {
        double[] lightest = new double[candidates];
        for (int i = 0, j = 0; i < size; i++) {
            if (weights[i] < threshold) {
                lightest[j++] = weights[i];
            }
        }
        Arrays.sort(lightest);
        double removed = 0;
        for (int i = 0; i < lightest.length; i++) {
            if (removed + lightest[i] > budget) {
                // Everything strictly lighter than this one fits. A strict cutoff can't split a group of equal
                // weights, so if this one ties with the lightest, nothing can go.
                return lightest[i] == lightest[0] ? 0 : lightest[i];
            }
            removed += lightest[i];
        }
        return threshold;
    }
}
