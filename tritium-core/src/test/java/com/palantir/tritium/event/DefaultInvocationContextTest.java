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

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

final class DefaultInvocationContextTest {

    @Test
    void testFactory() throws Exception {
        InvocationContext context = DefaultInvocationContext.of(
                this, Object.class.getDeclaredMethod("equals", Object.class), new Object[] {"testArgument"});

        assertThat(context.getInstance()).isEqualTo(this);
        assertThat(context.getArgs()).isEqualTo(new Object[] {"testArgument"});
        assertThat(context.getMethod()).isEqualTo(Object.class.getDeclaredMethod("equals", Object.class));

        assertThat(context)
                .asString()
                .contains("startTimeNanos")
                .contains("instance")
                .contains("method")
                .doesNotContain("args")
                .doesNotContain("testArgument");
    }

    @Test
    void nullAndEmptyArgumentsHaveNoElements() throws Exception {
        Method method = Object.class.getMethod("toString");
        assertThat(DefaultInvocationContext.of(this, method, null).getArgs()).isEmpty();
        assertThat(DefaultInvocationContext.of(this, method, new Object[0]).getArgs())
                .isEmpty();
    }

    @Test
    void typedEmptyArrayIsClonedWithItsRuntimeType() throws Exception {
        String[] args = new String[0];
        InvocationContext context = DefaultInvocationContext.of(this, Object.class.getMethod("toString"), args);
        assertThat(context.getArgs())
                .isNotSameAs(args)
                .isExactlyInstanceOf(String[].class)
                .isEmpty();
    }

    @Test
    void populatedArgumentsAreIsolatedFromLaterMutations() throws Exception {
        Object[] args = {"before", null};
        Method method = String.class.getMethod("replace", CharSequence.class, CharSequence.class);
        InvocationContext context = DefaultInvocationContext.of("before", method, args);

        args[0] = "after";
        assertThat(context.getArgs()).containsExactly("before", null);
        context.getArgs()[1] = "change";
        assertThat(args).containsExactly("after", null);
    }
}
