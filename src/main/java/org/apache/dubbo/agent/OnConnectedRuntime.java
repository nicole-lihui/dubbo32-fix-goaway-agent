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

import io.netty.channel.Channel;
import io.netty.util.concurrent.GlobalEventExecutor;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Real implementation backing {@link OnConnectedAdvice}. See {@link GoAwayMigrationRuntime}'s
 * Javadoc for why this logic lives in a plain, non-Advice class rather than inline in
 * {@code OnConnectedAdvice} itself.
 */
public class OnConnectedRuntime {

    /** How long to keep a draining channel alive after migration completes. Configurable via -D. */
    static final String DRAIN_TIMEOUT_PROPERTY = "dubbo.agent.goaway.drain.timeout.ms";

    static final long DEFAULT_DRAIN_TIMEOUT_MS = 30_000L;

    private OnConnectedRuntime() {}

    @SuppressWarnings("rawtypes")
    public static void handlePostConnect(
            Object previousObj, Object currentObj, AtomicBoolean migrating, AtomicReference migrationDraining) {
        if (!(previousObj instanceof Channel) || !(currentObj instanceof Channel)) {
            return; // first-ever connect (previous == null) — nothing to close
        }
        Channel previous = (Channel) previousObj;
        Channel current = (Channel) currentObj;
        if (previous == current) {
            return; // original method didn't actually swap (early-return path) — nothing to do
        }

        if (migrating.get()) {
            // Graceful migration just completed: the replacement channel is live. Keep the
            // draining channel open for whatever streams are still in flight on it instead of
            // severing them the instant the new connection is ready.
            migrationDraining.set(null);
            migrating.set(false);
            scheduleDrainClose(previous);
            System.out.printf(
                    "[GoAwayFixAgent] Graceful migration complete, active=%s, draining=%s (kept alive)%n",
                    current.remoteAddress(), previous.remoteAddress());
        } else {
            // Not a GOAWAY-triggered migration (e.g. plain reconnect after an unexpected drop) —
            // no in-flight streams to protect, so close the orphaned old channel right away.
            // This also backports apache/dubbo#16345's closeFuture fix: without it, the stock
            // onConnected() never closes the previous channel at all, leaking it.
            previous.close();
        }
    }

    private static void scheduleDrainClose(Channel draining) {
        long drainTimeoutMs = GoAwayMigrationRuntime.resolveDelayMs(DRAIN_TIMEOUT_PROPERTY, DEFAULT_DRAIN_TIMEOUT_MS);
        GlobalEventExecutor.INSTANCE.schedule(
                () -> {
                    if (draining.isActive()) {
                        draining.close();
                    }
                },
                drainTimeoutMs,
                TimeUnit.MILLISECONDS);
    }
}
