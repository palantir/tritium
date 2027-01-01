/*
 * (c) Copyright 2016 Palantir Technologies Inc. All rights reserved.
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

package com.palantir.tritium.event;

import static com.palantir.logsafe.Preconditions.checkNotNull;

import java.lang.reflect.Method;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@NullMarked
public class DefaultInvocationContext implements InvocationContext {

    private static final Object[] NO_ARGS = {};

    private final long startTimeNanos;
    private final Object instance;
    private final Method method;
    private final @Nullable Object @NonNull [] args;

    /**
     * Constructs an invocation context.
     *
     * @param args argument array, or null to use an empty array; elements may be null
     */
    protected DefaultInvocationContext(
            long startTimeNanos, Object instance, Method method, @Nullable Object @Nullable [] args) {
        this.startTimeNanos = startTimeNanos;
        this.instance = instance;
        this.method = method;
        this.args = toNonNullClone(args);
    }

    private static @Nullable Object @NonNull [] toNonNullClone(@Nullable Object @Nullable [] args) {
        // Preserve the runtime type of covariant arrays, including empty ones.
        if (args == null || (args.length == 0 && args.getClass() == Object[].class)) {
            return NO_ARGS;
        }
        return args.clone();
    }

    /**
     * Creates an invocation context using the current time.
     *
     * @param args argument array, or null to use an empty array; elements may be null
     * @return a new invocation context
     */
    public static InvocationContext of(Object instance, Method method, @Nullable Object @Nullable [] args) {
        return new DefaultInvocationContext(
                System.nanoTime(), checkNotNull(instance, "instance"), checkNotNull(method, "method"), args);
    }

    @Override
    public final long getStartTimeNanos() {
        return startTimeNanos;
    }

    @Override
    public final Object getInstance() {
        return instance;
    }

    @Override
    public final Method getMethod() {
        return method;
    }

    @Override
    public final @Nullable Object @NonNull [] getArgs() {
        return args;
    }

    @Override
    @SuppressWarnings("DesignForExtension")
    public String toString() {
        return "DefaultInvocationContext [startTimeNanos="
                + startTimeNanos
                + ", instance="
                + instance
                + ", method="
                + method
                + ']';
    }
}
