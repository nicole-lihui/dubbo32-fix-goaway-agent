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

import org.apache.dubbo.remoting.transport.netty4.NettyConnectionClient;

import io.netty.channel.Channel;
import io.netty.util.concurrent.Promise;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Real implementation backing {@link AwaitChannelAdvice}. See {@link GoAwayMigrationRuntime}'s
 * Javadoc for why this logic lives in a plain, non-Advice class rather than inline in
 * {@code AwaitChannelAdvice} itself.
 */
public class AwaitChannelRuntime {

    /**
     * Total budget for waiting on a replacement connection during GOAWAY migration, in
     * milliseconds. Bounds how long a caller thread (e.g. one issuing an RPC while migration is
     * in progress) can block here — without this bound, a caller could wait far longer than its
     * own configured RPC timeout, tying up a business thread pool during a migration storm.
     * Configurable via -D; defaults close to the connection's own {@code connect.timeout}.
     */
    static final String MIGRATION_AWAIT_TIMEOUT_PROPERTY = "dubbo.agent.goaway.migration.await.timeout.ms";

    private static final int MIGRATION_AWAIT_MAX_ATTEMPTS = 3;

    private AwaitChannelRuntime() {}

    @SuppressWarnings("rawtypes")
    public static void awaitMigration(
            Object connectionClientObj,
            AtomicReference channelRef,
            AtomicReference connectingPromiseRef,
            AtomicBoolean migrating,
            AtomicReference migrationDraining) {

        if (!(connectionClientObj instanceof NettyConnectionClient)) {
            return;
        }
        NettyConnectionClient connectionClient = (NettyConnectionClient) connectionClientObj;

        int connectTimeoutMs = ReflectionSupport.invokeIntGetter(connectionClient, "getConnectTimeout", 3000);
        long budgetMs = GoAwayMigrationRuntime.resolveDelayMs(MIGRATION_AWAIT_TIMEOUT_PROPERTY, connectTimeoutMs);
        long deadline = System.currentTimeMillis() + budgetMs;

        for (int attempt = 0; attempt < MIGRATION_AWAIT_MAX_ATTEMPTS && migrating.get(); attempt++) {
            if (connectionClient.isClosed()) {
                return;
            }
            if (isUsable(channelRef, migrationDraining)) {
                return;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                return;
            }
            awaitConnectingPromise(connectingPromiseRef, remaining);
        }
    }

    @SuppressWarnings("rawtypes")
    private static boolean isUsable(AtomicReference channelRef, AtomicReference migrationDraining) {
        Object current = channelRef.get();
        Object draining = migrationDraining.get();
        return current instanceof Channel && ((Channel) current).isActive() && current != draining;
    }

    @SuppressWarnings("rawtypes")
    private static void awaitConnectingPromise(AtomicReference connectingPromiseRef, long timeoutMs) {
        Object promiseObj = connectingPromiseRef.get();
        if (promiseObj instanceof Promise) {
            Promise<?> promise = (Promise<?>) promiseObj;
            if (!promise.isDone()) {
                promise.awaitUninterruptibly(Math.max(timeoutMs, 0L), TimeUnit.MILLISECONDS);
            }
        }
    }
}
