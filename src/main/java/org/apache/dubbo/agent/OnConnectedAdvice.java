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
 * ByteBuddy {@link Advice} injected into {@code NettyConnectionClient#onConnected(Object)}.
 *
 * <h2>How this works</h2>
 * {@link #onEnter} captures the channel reference as it stood <em>before</em> the original
 * method body runs (which unconditionally overwrites it — the stock method never closes the
 * previous channel at all, simply orphaning it). {@link #onExit} then reads the field again
 * <em>after</em> the original body has run and delegates the close-vs-drain decision to
 * {@link OnConnectedRuntime}:
 * <ul>
 *   <li>Not migrating → close the previous channel immediately (this restores the leak-prevention
 *       behavior the very first version of this agent added, backporting apache/dubbo#16345's
 *       fix for the closeFuture / orphaned-channel issue).</li>
 *   <li>Migrating → keep the previous (draining) channel alive for its in-flight streams, clear
 *       the migration flags, and schedule a delayed close instead — this is the piece that was
 *       missing before: without it, the draining channel got closed the instant the replacement
 *       was ready, cutting off whatever was still in flight on it.</li>
 * </ul>
 *
 * <p>Only {@code java.util.concurrent.atomic} types appear in this class's signatures —
 * deliberately, to avoid the same {@code NoClassDefFoundError} trap documented on
 * {@link GoAwayMigrationRuntime}. All {@code Channel}-typed logic lives in
 * {@link OnConnectedRuntime}, a class {@code Advice.to(...)} never reflects over.
 */
public class OnConnectedAdvice {

    @Advice.OnMethodEnter
    public static Object onEnter(@Advice.FieldValue("channel") AtomicReference channelRef) {
        return channelRef.get(); // "previous" channel, captured before the original body overwrites it
    }

    @Advice.OnMethodExit
    public static void onExit(
            @Advice.Enter Object previousChannelObj,
            @Advice.FieldValue("channel") AtomicReference channelRef,
            @Advice.FieldValue(value = "$goawayMigrating", readOnly = false) AtomicBoolean migrating,
            @Advice.FieldValue(value = "$goawayMigrationDrainingChannel", readOnly = false)
                    AtomicReference migrationDraining) {
        if (migrating == null) {
            migrating = new AtomicBoolean(false);
        }
        if (migrationDraining == null) {
            migrationDraining = new AtomicReference();
        }
        OnConnectedRuntime.handlePostConnect(previousChannelObj, channelRef.get(), migrating, migrationDraining);
    }
}
