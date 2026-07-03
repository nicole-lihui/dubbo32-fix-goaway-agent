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

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ByteBuddy {@link Advice} injected into the package-private
 * {@code NettyConnectionClient#getNettyChannel()}.
 *
 * <h2>Why this single method is enough to cover getChannel/getChannel(Boolean)/isAvailable/write</h2>
 * In stock 3.2.10, all four of {@code getChannel()}, {@code getChannel(Boolean)},
 * {@code isAvailable()}, and (transitively, via {@code isAvailable()} and {@code getChannel()})
 * {@code write(Object)} funnel through this one method to read the current channel. The source
 * patch's {@code awaitActiveChannel()} is called from each of those four sites individually
 * because in that rewritten codebase they no longer share a single choke point the way stock
 * does — here, blocking at the one place they all already go through achieves the same effect
 * with one Advice instead of four, and without needing to touch any of those methods' own bodies
 * (some of which — see {@code write(Object)} — have their own pre-existing quirks unrelated to
 * GOAWAY that this patch has no business trying to fix).
 *
 * <p>This just delays entry into the original method body until a usable channel is ready (or a
 * bounded timeout elapses); the original {@code return this.channel.get();} then runs normally
 * and picks up whatever the wait produced. Only {@code java.util.concurrent.atomic} types appear
 * in this class's own signature — see {@link GoAwayMigrationRuntime}'s Javadoc for why that
 * matters.
 */
public class AwaitChannelAdvice {

    @Advice.OnMethodEnter
    public static void onEnter(
            @Advice.This Object thisObj,
            @Advice.FieldValue("channel") AtomicReference channelRef,
            @Advice.FieldValue("connectingPromise") AtomicReference connectingPromiseRef,
            @Advice.FieldValue(value = "$goawayMigrating", readOnly = false) AtomicBoolean migrating,
            @Advice.FieldValue(value = "$goawayMigrationDrainingChannel", readOnly = false)
                    AtomicReference migrationDraining) {
        if (migrating == null) {
            migrating = new AtomicBoolean(false);
        }
        if (migrationDraining == null) {
            migrationDraining = new AtomicReference();
        }
        if (migrating.get()) {
            AwaitChannelRuntime.awaitMigration(thisObj, channelRef, connectingPromiseRef, migrating, migrationDraining);
        }
    }
}
