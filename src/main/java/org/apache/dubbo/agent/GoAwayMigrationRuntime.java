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
import io.netty.util.Attribute;
import io.netty.util.AttributeKey;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Real implementation of the GOAWAY graceful-migration logic, invoked from
 * {@link GoAwayMigrationAdvice#onEnter}.
 *
 * <h2>Why this is a separate class from {@code GoAwayMigrationAdvice}</h2>
 * {@code Advice.to(GoAwayMigrationAdvice.class, ...)} internally calls
 * {@code Class.getDeclaredMethods()} on the <em>whole</em> Advice class — not just the
 * {@code @Advice.OnMethodEnter}-annotated method — to build ByteBuddy's internal method
 * descriptor list. That reflective call resolves every declared method's parameter and return
 * types using the Advice class's own classloader, which for a {@code -javaagent} jar is the
 * system classloader. Dubbo/Netty are "provided" scope for this agent (present at compile time
 * for type-checking, deliberately not bundled in the shaded runtime jar — see pom.xml) and only
 * exist inside the target application's own classloader (e.g. Spring Boot's
 * {@code LaunchedURLClassLoader} for a fat jar), which a parent classloader can never see into.
 * So if the Advice class declares even one OTHER method with a {@code Channel} /
 * {@code NettyConnectionClient} / {@code EventLoop} parameter or return type — even one never
 * inlined, never used for {@code @Advice.OnMethodEnter} — {@code getDeclaredMethods()} throws
 * {@code NoClassDefFoundError} for the whole class, and the {@code onGoAway} transform fails.
 *
 * <p>This was diagnosed locally by attaching to a real Spring Boot consumer: the failure moved
 * from {@code NettyConnectionClient} to {@code Channel} as those types were removed one at a
 * time from {@code onEnter}'s own signature, without ever going away — until every
 * concretely-typed method was moved out of the Advice class entirely, onto this class instead.
 * Methods here are ordinary methods on an ordinary class that ByteBuddy never reflects over, so
 * they resolve lazily (and successfully) the first time they're actually invoked at runtime, by
 * which point the application's classloader has full, stable visibility of its own classes.
 *
 * <h2>Full parity with the source-patch migration state machine</h2>
 * This runtime sets {@code $goawayMigrating} / {@code $goawayMigrationDrainingChannel} — two
 * fields injected onto {@code NettyConnectionClient} by {@link GoAwayFixAgent} via ByteBuddy
 * {@code defineField} (Advice can only read/write <em>existing</em> fields; new ones have to be
 * added at the builder level before any Advice is attached). Since this method runs on behalf
 * of {@code NettyConnectionHandler} but needs to mutate fields that live on a <em>different</em>
 * object (the {@code NettyConnectionClient} reachable via {@code connectionClient}),
 * {@code @Advice.FieldValue} — which only ever reads/writes fields of {@code this} — can't reach
 * them; plain reflection (via {@link ReflectionSupport}) is used instead, consistent with how
 * {@code doConnect()} is already invoked reflectively below.
 */
public class GoAwayMigrationRuntime {

    /** Delay before attempting new connection (matches apache/dubbo#16345). Configurable via -D. */
    static final String MIGRATION_DELAY_PROPERTY = "dubbo.agent.goaway.migration.delay.ms";

    static final long DEFAULT_MIGRATION_DELAY_MS = 200;

    /** Delay before retrying a failed first migration attempt. Configurable via -D. */
    static final String MIGRATION_RETRY_DELAY_PROPERTY = "dubbo.agent.goaway.migration.retry.delay.ms";

    static final long DEFAULT_MIGRATION_RETRY_DELAY_MS = 1000;

    private static final String MIGRATING_FIELD = "$goawayMigrating";
    private static final String DRAINING_CHANNEL_FIELD = "$goawayMigrationDrainingChannel";

    /**
     * Must match the {@code AttributeKey} name used in stock {@code NettyConnectionHandler}.
     * Netty interns {@code AttributeKey} instances by name, so this resolves to the exact same
     * key the (now bypassed) original {@code onGoAway} body would have set.
     *
     * <p>Setting it is not optional bookkeeping: {@code NettyConnectionHandler#channelInactive}
     * — a method this agent does not patch — checks this same attribute to decide whether a
     * channel closing is an already-handled GOAWAY or an unexpected drop. Skip setting it (as an
     * earlier version of this class did) and every draining channel's eventual close gets
     * mistaken for an unexpected drop, firing the stock blocking {@code reconnect()} path
     * redundantly on top of the migration that already completed — reproduced against a real
     * Istio sidecar as spurious "Client-side timeout" errors a few seconds after a successful
     * "Graceful migration complete" log line.
     */
    private static final AttributeKey<Boolean> GO_AWAY_KEY = AttributeKey.valueOf("dubbo_channel_goaway");

    /**
     * Dedicated single-thread scheduler for GOAWAY migration connect attempts.
     *
     * <p>Deliberately NOT {@code nettyChannel.eventLoop()}: that event loop is shared by every
     * other channel registered on the same Netty worker thread, and {@code doConnect()} blocks
     * synchronously (via {@code Promise#awaitUninterruptibly}) for up to {@code connect.timeout}
     * — running it on the shared I/O event loop would stall every other channel on that loop for
     * the same duration. This is exactly the "doConnect blocks the I/O thread" gap called out as
     * missing from the earlier, minimal version of this agent.
     */
    private static final ScheduledExecutorService MIGRATION_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "dubbo-goaway-agent-migration");
                thread.setDaemon(true);
                return thread;
            });

    private GoAwayMigrationRuntime() {}

    /**
     * Reads a millisecond delay from a system property, falling back to the given default.
     * Not a {@code static final} constant with a literal initializer: javac would constant-fold
     * a literal at compile time, making a later {@code -D} override have no effect.
     */
    static long resolveDelayMs(String property, long defaultMs) {
        String value = System.getProperty(property);
        if (value == null) {
            return defaultMs;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            System.err.printf(
                    "[GoAwayFixAgent] Invalid value for -D%s=%s, falling back to %dms%n", property, value, defaultMs);
            return defaultMs;
        }
    }

    /**
     * Does the actual GOAWAY handling. Called from {@link GoAwayMigrationAdvice#onEnter}.
     *
     * @return {@code true} to have the caller skip {@code NettyConnectionHandler}'s original
     *     {@code onGoAway} body (we handled it, or intentionally chose not to act), {@code false}
     *     to let the original body run (unexpected argument type).
     */
    public static boolean handleGoAway(Object channelObj, Object connectionClientObj) {
        if (!(channelObj instanceof Channel)) {
            return false; // unexpected arg type — fall through to original
        }
        Channel nettyChannel = (Channel) channelObj;

        // Idempotency guard — same logic (and same interned AttributeKey) as the original
        // handler, and load-bearing for channelInactive()'s own unrelated check; see GO_AWAY_KEY.
        Attribute<Boolean> attr = nettyChannel.attr(GO_AWAY_KEY);
        if (Boolean.TRUE.equals(attr.get())) {
            return true; // already handled — skip
        }
        attr.set(true);

        if (!(connectionClientObj instanceof NettyConnectionClient)) {
            return true; // unexpected field type — skip defensively
        }
        NettyConnectionClient connectionClient = (NettyConnectionClient) connectionClientObj;
        if (connectionClient.isClosed()) {
            return true; // client is shutting down — skip
        }

        try {
            AtomicBoolean migrating = ReflectionSupport.getOrInitAtomicBoolean(connectionClient, MIGRATING_FIELD);
            @SuppressWarnings("rawtypes")
            AtomicReference draining =
                    ReflectionSupport.getOrInitAtomicReference(connectionClient, DRAINING_CHANNEL_FIELD);

            draining.set(nettyChannel);
            migrating.set(true);

            long delayMs = resolveDelayMs(MIGRATION_DELAY_PROPERTY, DEFAULT_MIGRATION_DELAY_MS);
            System.out.printf(
                    "[GoAwayFixAgent] GOAWAY received on %s -> %s, "
                            + "scheduling graceful migration in %dms (draining channel kept alive)%n",
                    nettyChannel.localAddress(), nettyChannel.remoteAddress(), delayMs);

            MIGRATION_EXECUTOR.schedule(
                    () -> attemptGracefulMigration(nettyChannel, connectionClient, migrating, draining, true),
                    delayMs,
                    TimeUnit.MILLISECONDS);
        } catch (Throwable e) {
            System.err.println("[GoAwayFixAgent] Failed to start graceful migration, "
                    + "falling back to onGoaway: " + e);
            connectionClient.onGoaway(nettyChannel);
        }

        return true; // skip the original method body — draining channel stays alive
    }

    /**
     * Attempt {@code doConnect()} and handle retry / fallback.
     *
     * <ul>
     *   <li>Success → {@code onConnected()} (see {@link OnConnectedRuntime}) sees
     *       {@code $goawayMigrating == true}, swaps the channel, clears migration state, and
     *       schedules a delayed close of the draining channel instead of closing it immediately.</li>
     *   <li>First failure → schedule one retry after the configured retry delay.</li>
     *   <li>Second failure → call {@code onGoaway()} (existing stock method, nulls the channel)
     *       as fallback, matching original pre-migration behavior.</li>
     * </ul>
     */
    @SuppressWarnings("rawtypes")
    private static void attemptGracefulMigration(
            Channel nettyChannel,
            NettyConnectionClient connectionClient,
            AtomicBoolean migrating,
            AtomicReference draining,
            boolean canRetry) {

        if (connectionClient.isClosed()) {
            return;
        }
        try {
            invokeDoConnect(connectionClient);
            System.out.printf(
                    "[GoAwayFixAgent] Graceful migration complete: new channel for %s%n", nettyChannel.remoteAddress());

        } catch (Throwable e) {
            if (canRetry) {
                long retryDelayMs = resolveDelayMs(MIGRATION_RETRY_DELAY_PROPERTY, DEFAULT_MIGRATION_RETRY_DELAY_MS);
                System.err.printf(
                        "[GoAwayFixAgent] Migration attempt failed for %s, retrying in %dms: %s%n",
                        nettyChannel.remoteAddress(), retryDelayMs, e.getMessage());
                MIGRATION_EXECUTOR.schedule(
                        () -> attemptGracefulMigration(nettyChannel, connectionClient, migrating, draining, false),
                        retryDelayMs,
                        TimeUnit.MILLISECONDS);
            } else {
                // Both attempts failed — clear migration state and fall back to nulling the
                // channel via the existing onGoaway(), so the client's normal reconnect-on-demand
                // path (isAvailable()/ConnectionListener) takes over recovery.
                System.err.printf(
                        "[GoAwayFixAgent] Graceful migration failed for %s (both attempts), "
                                + "falling back to onGoaway: %s%n",
                        nettyChannel.remoteAddress(), e.getMessage());
                draining.set(null);
                migrating.set(false);
                connectionClient.onGoaway(nettyChannel);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Reflection helper for protected doConnect()
    // -------------------------------------------------------------------------

    /**
     * Invoke {@code doConnect()} via reflection.
     *
     * <p>{@code doConnect()} is {@code protected} in {@code AbstractConnectionClient},
     * so it cannot be called directly from this package. Reflection with
     * {@code setAccessible(true)} is required.
     */
    private static void invokeDoConnect(NettyConnectionClient client) throws Throwable {
        ReflectionSupport.invokeNoArg(client, ReflectionSupport.findMethod(client.getClass(), "doConnect"));
    }
}
