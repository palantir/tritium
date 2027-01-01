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

package com.palantir.tritium.microbenchmarks;

import com.palantir.tritium.event.DefaultInvocationContext;
import com.palantir.tritium.event.InvocationContext;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/** Reuse input arrays to isolate the cost of capturing an invocation context. */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@State(Scope.Thread)
@SuppressWarnings({"designforextension", "NullAway"})
public class InvocationContextBenchmark {
    private final Object[] empty = new Object[0];
    private final Object[] populated = {"value"};
    private Method noArgsMethod;
    private Method oneArgMethod;

    @Setup
    public void before() throws NoSuchMethodException {
        noArgsMethod = Object.class.getMethod("toString");
        oneArgMethod = Object.class.getMethod("equals", Object.class);
    }

    @Benchmark
    public InvocationContext emptyArguments() {
        return DefaultInvocationContext.of(this, noArgsMethod, empty);
    }

    @Benchmark
    public InvocationContext populatedArguments() {
        return DefaultInvocationContext.of(this, oneArgMethod, populated);
    }
}
