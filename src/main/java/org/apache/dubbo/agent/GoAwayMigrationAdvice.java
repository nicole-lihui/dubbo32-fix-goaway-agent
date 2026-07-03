/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.dubbo.agent;

import net.bytebuddy.asm.Advice;

/**
 * ByteBuddy {@link Advice} injected into {@code NettyConnectionHandler#onGoAway(Object)}.
 *
 * <h2>How @Advice works</h2>
 * ByteBuddy does NOT instantiate this class at runtime. Instead, it reads the bytecode of
 * {@link #onEnter} and inlines it at the START of the target method's bytecode.
 * The original method body only executes if {@code onEnter} returns the default value
 * ({@code false} / zero / null) — controlled by {@code skipOn = Advice.OnNonDefaultValue.class}.
 *
 * <pre>
 * Transformed onGoAway(Object channel):
 *   ┌─────────────────────────────────────────┐
 *   │ [inlined onEnter bytecode]              │
 *   │   → returns true  → SKIP original body │
 *   │   → returns false → RUN  original body │
 *   └─────────────────────────────────────────┘
 * </pre>
 *
 * <h2>Deliberately empty of Dubbo/Netty types</h2>
 * This class must not declare ANY method — not just {@link #onEnter} — with a {@code Channel},
 * {@code NettyConnectionClient}, or other app-space type in its signature. {@code Advice.to(...)}
 * reflects over every declared method of this class via {@code Class.getDeclaredMethods()}, using
 * this class's own classloader (the agent's, since it lives in the {@code -javaagent} jar). Those
 * types are only present in the target application's classloader, so any such reference —
 * anywhere in this class — throws a {@code NoClassDefFoundError} and aborts the whole transform.
 * All real logic lives in {@link GoAwayMigrationRuntime}, an ordinary class ByteBuddy never
 * reflects over, resolved lazily on first actual invocation instead. See that class's Javadoc for
 * the full diagnosis (this was found by attaching to a real Spring Boot app locally, not derived
 * from documentation).
 */
public class GoAwayMigrationAdvice {

    /**
     * Runs before the original {@code onGoAway} body.
     *
     * <p>Returns {@code true} → ByteBuddy skips the original method (we handled it).
     * <br>Returns {@code false} → the original method body executes unchanged.
     *
     * @param channelObj          the {@code Object channel} argument of {@code onGoAway}
     * @param connectionClientObj the {@code private final connectionClient} field read directly
     *                            by ByteBuddy — no reflection needed for field access. Declared
     *                            {@code Object}, not {@code NettyConnectionClient} — see class
     *                            Javadoc for why.
     */
    @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
    public static boolean onEnter(
            @Advice.Argument(0) Object channelObj,
            @Advice.FieldValue("connectionClient") Object connectionClientObj) {
        return GoAwayMigrationRuntime.handleGoAway(channelObj, connectionClientObj);
    }
}
