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

package com.palantir.tritium.processor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.palantir.tritium.annotations.internal.InstrumentationBuilder;
import com.palantir.tritium.event.InvocationContext;
import com.palantir.tritium.event.InvocationEventHandler;
import com.palantir.tritium.examples.Simple;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class GeneratedInstrumentationTest {
    private static Method builder;

    private final List<Object> events = new ArrayList<>();
    private final IllegalStateException failure = new IllegalStateException("delegate failure");

    @BeforeAll
    static void compileWrapper() throws Exception {
        builder = TritiumProcessorTest.compileAndLoad(Simple.class).getMethod("builder", Simple.class);
    }

    @Test
    void throwingEnablementCheckPreservesDelegateOutcome() throws ReflectiveOperationException {
        Simple service = instrument(() -> {
            throw new AssertionError("enablement failed");
        });

        assertThat(service.bar(1)).isEqualTo((short) 2);
        assertThat(events).containsExactly("check", "delegate", "success", null, (short) 2);

        events.clear();
        assertThatThrownBy(service::foo).isSameAs(failure);
        assertThat(events).containsExactly("check", "delegate", "failure", null, failure);
    }

    @Test
    void disabledHandlerSkipsFilterAndCallbacks() throws ReflectiveOperationException {
        Simple service = instrument(() -> false);

        assertThat(service.bar(1)).isEqualTo((short) 2);
        assertThatThrownBy(service::foo).isSameAs(failure);
        assertThat(events).containsExactly("check", "delegate", "check", "delegate");
    }

    @Test
    void nullContextStillReceivesCallbacks() throws ReflectiveOperationException {
        Simple service = instrument(() -> true);

        assertThat(service.bar(1)).isEqualTo((short) 2);
        assertThat(events).containsExactly("check", "filter", "pre", 1.0, "delegate", "success", null, (short) 2);

        events.clear();
        assertThatThrownBy(service::foo).isSameAs(failure);
        assertThat(events).containsExactly("check", "filter", "pre", "delegate", "failure", null, failure);
    }

    private Simple instrument(BooleanSupplier enabled) throws ReflectiveOperationException {
        Simple delegate = new Simple() {
            @Override
            public void foo() {
                events.add("delegate");
                throw failure;
            }

            @Override
            public short bar(double value) {
                events.add("delegate");
                return (short) (value + 1);
            }
        };
        InstrumentationBuilder<?, ?> instrumentation = (InstrumentationBuilder<?, ?>) builder.invoke(null, delegate);
        return (Simple) instrumentation
                .withFilter((_instance, _method, _args) -> events.add("filter"))
                .withHandler(new InvocationEventHandler<>() {
                    @Override
                    public boolean isEnabled() {
                        events.add("check");
                        return enabled.getAsBoolean();
                    }

                    @Override
                    public @Nullable InvocationContext preInvocation(Object _instance, Method _method, Object[] args) {
                        events.add("pre");
                        events.addAll(Arrays.asList(args));
                        return null;
                    }

                    @Override
                    public void onSuccess(@Nullable InvocationContext context, @Nullable Object result) {
                        events.add("success");
                        events.add(context);
                        events.add(result);
                    }

                    @Override
                    public void onFailure(@Nullable InvocationContext context, Throwable cause) {
                        events.add("failure");
                        events.add(context);
                        events.add(cause);
                    }
                })
                .build();
    }
}
