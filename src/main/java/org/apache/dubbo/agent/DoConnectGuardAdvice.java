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

/**
 * ByteBuddy {@link Advice} injected into {@code NettyConnectionClient#doConnect()}.
 *
 * <p>Stock {@code doConnect()} has no protection at all against concurrent invocation: the
 * GOAWAY migration path (via reflection, on its own dedicated executor — see
 * {@link GoAwayMigrationRuntime}) can call it at the same time as the stock reconnect paths
 * ({@code NettyConnectionHandler#reconnect}, fired from {@code channelInactive} on an unexpected
 * drop, or its own {@code ConnectionListener} retry). Both would race to {@code bootstrap.connect()}
 * concurrently. This isn't a correctness disaster on its own — {@link OnConnectedRuntime} already
 * closes/drains whichever channel loses the race the moment the other one calls
 * {@code onConnected()} — but it wastes a socket and a full round of TLS/H2 handshake for no
 * reason. A simple compare-and-set skip removes that waste: if a connect attempt is already in
 * flight, a second concurrent call just no-ops instead of opening a redundant connection.
 *
 * <p>Every type in this class's own signature is {@code AtomicBoolean} — no netty/dubbo types at
 * all — so unlike the other Advice classes here, this one needs no separate Runtime class; see
 * {@link GoAwayMigrationRuntime}'s Javadoc for why that split matters elsewhere.
 */
public class DoConnectGuardAdvice {

    @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
    public static boolean onEnter(
            @Advice.FieldValue(value = "$goawayConnectInProgress", readOnly = false) AtomicBoolean inProgress) {
        if (inProgress == null) {
            inProgress = new AtomicBoolean(false);
        }
        // true (skip) if another call already holds it; false (proceed) if this call just claimed it.
        return !inProgress.compareAndSet(false, true);
    }

    @Advice.OnMethodExit(onThrowable = Throwable.class)
    public static void onExit(
            @Advice.Enter boolean skipped,
            @Advice.FieldValue(value = "$goawayConnectInProgress", readOnly = false) AtomicBoolean inProgress) {
        // Only the call that actually claimed the flag in onEnter releases it — a call that was
        // itself skipped must not clear the flag out from under whichever call is really in flight.
        if (!skipped && inProgress != null) {
            inProgress.set(false);
        }
    }
}
