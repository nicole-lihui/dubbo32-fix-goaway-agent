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

import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.utility.JavaModule;

import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Java Agent — patches {@code NettyConnectionHandler}/{@code NettyConnectionClient} in a running
 * Dubbo 3.2.10 Consumer to implement graceful HTTP/2 GOAWAY migration, with full parity to the
 * {@code dubbo/backport/16345-goaway-graceful-migration} source branch this backports.
 *
 * <p>This is a bytecode-level backport of
 * <a href="https://github.com/apache/dubbo/pull/16345">apache/dubbo#16345</a>, extended with a
 * stream-level fix (see {@link TripleGoAwayStreamAdvice}) that isn't part of the upstream PR.
 *
 * <h2>Problem</h2>
 * When a gateway / mesh sidecar (Envoy, Higress, Istio) sends an HTTP/2
 * {@code GOAWAY(errorCode=0, lastStreamId=MAX_INT)} frame to rotate connections, stock 3.2.10:
 * <ul>
 *   <li>immediately nulls the channel reference and closes every in-flight stream on it, and</li>
 *   <li>only starts reconnecting afterwards, leaving a window where {@code isAvailable()} returns
 *       {@code false} and requests fail with "No provider available" — outside FailoverCluster's
 *       retry loop, so {@code retries=N} does not help.</li>
 * </ul>
 *
 * <h2>Fix — six patch points</h2>
 * <ol>
 *   <li>{@code NettyConnectionHandler#onGoAway} — keep the draining channel alive, schedule the
 *       replacement connect on a dedicated executor (never the shared Netty I/O EventLoop).</li>
 *   <li>{@code NettyConnectionClient#onConnected} — migrating: keep the draining channel open for
 *       a configurable grace period instead of closing it the instant the replacement is ready;
 *       not migrating: close the orphaned previous channel immediately (stock never does either).</li>
 *   <li>{@code NettyConnectionClient#getNettyChannel} — block new callers until the replacement
 *       connection is ready (bounded, configurable) instead of possibly handing out the draining
 *       channel; covers {@code getChannel}/{@code getChannel(Boolean)}/{@code isAvailable}/
 *       {@code write} for free since stock funnels all four through this one method.</li>
 *   <li>{@code NettyConnectionClient#doClose} — idempotency guard; the stock body isn't safe
 *       against the re-entrant call its own {@code current.close()} triggers.</li>
 *   <li>{@code NettyConnectionClient#doConnect} — skip a redundant concurrent connect attempt
 *       instead of racing two {@code bootstrap.connect()} calls.</li>
 *   <li>{@code TripleHttp2ClientResponseHandler#userEventTriggered} — don't close the HTTP/2
 *       stream on GOAWAY; the frame means "no new streams", not "abandon this one".</li>
 * </ol>
 *
 * <h2>Usage</h2>
 * See README.md in the project root for full build and attachment instructions.
 */
public class GoAwayFixAgent {

    private static final String TARGET_HANDLER_CLASS =
            "org.apache.dubbo.remoting.transport.netty4.NettyConnectionHandler";

    private static final String TARGET_CLIENT_CLASS =
            "org.apache.dubbo.remoting.transport.netty4.NettyConnectionClient";

    private static final String TARGET_STREAM_HANDLER_CLASS =
            "org.apache.dubbo.rpc.protocol.tri.transport.TripleHttp2ClientResponseHandler";

    // Field names injected onto NettyConnectionClient. $-prefixed to make clear at a glance,
    // in any log or heap dump, that these were added by this agent rather than present in stock.
    private static final String FIELD_MIGRATING = "$goawayMigrating";
    private static final String FIELD_MIGRATION_DRAINING_CHANNEL = "$goawayMigrationDrainingChannel";
    private static final String FIELD_CLOSE_COMPLETED = "$goawayCloseCompleted";
    private static final String FIELD_CONNECT_IN_PROGRESS = "$goawayConnectInProgress";

    /**
     * Entry point when added via {@code -javaagent} flag (before {@code main}).
     * The JVM calls this before the application's main class is loaded.
     */
    public static void premain(String args, Instrumentation inst) {
        install(inst, "premain");
    }

    /**
     * Entry point when attached to an already-running process via the Attach API.
     * The JVM calls this after the agent JAR is loaded by {@code VirtualMachine.loadAgent()}.
     */
    public static void agentmain(String args, Instrumentation inst) {
        install(inst, "agentmain");
    }

    /**
     * Self-attach convenience entry point.
     *
     * <pre>
     *   # Find the pid of the running Dubbo process first, then:
     *   java -cp dubbo32-fix-goaway-agent-1.0.0.jar \
     *        org.apache.dubbo.agent.GoAwayFixAgent &lt;pid&gt;
     * </pre>
     */
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: GoAwayFixAgent <pid>");
            System.err.println("Example: GoAwayFixAgent 12345");
            System.exit(1);
        }
        String pid = args[0];
        // VirtualMachine is in tools.jar (JDK 8) or jdk.attach module (JDK 9+)
        Class<?> vmClass;
        try {
            vmClass = Class.forName("com.sun.tools.attach.VirtualMachine");
        } catch (ClassNotFoundException e) {
            System.err.println("[GoAwayFixAgent] VirtualMachine class not found. "
                    + "Run with a JDK (not JRE) or add tools.jar to classpath.");
            throw e;
        }
        Object vm = vmClass.getMethod("attach", String.class).invoke(null, pid);
        String agentJar = GoAwayFixAgent.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI().getPath();
        vmClass.getMethod("loadAgent", String.class, String.class).invoke(vm, agentJar, "");
        vmClass.getMethod("detach").invoke(vm);
        System.out.println("[GoAwayFixAgent] Successfully attached to PID " + pid);
    }

    // -------------------------------------------------------------------------

    /**
     * Builds a {@link ClassFileLocator} that can resolve both the Advice classes' own bytecode
     * and the application-space types they reference ({@code Channel}, {@code NettyConnectionClient}, ...).
     *
     * <p>The Advice classes are loaded by the agent's own classloader (the system classloader for
     * a {@code -javaagent} jar), because they live inside the agent jar. But they can reference
     * Dubbo/Netty types that only exist inside the target application's classloader — for a
     * Spring Boot fat jar, that is a {@code LaunchedURLClassLoader} extracting classes from nested
     * {@code BOOT-INF/lib/*.jar} entries, and is a <em>child</em> of the system classloader.
     * Combining a locator for the agent's own classloader (to find the Advice class bytes and any
     * bundled ByteBuddy classes) with one for the target class's classloader (to find application
     * types, on the rare Advice class that still needs one directly) resolves both reliably.
     *
     * <p>This alone does NOT fix the deeper issue documented on {@link GoAwayMigrationRuntime} —
     * that fix is keeping every Advice class free of non-JDK types in its own signature — but it's
     * cheap, correct, and covers the {@code Advice.to(...)} call itself finding its target methods
     * across the classloader boundary, so it stays in place as defense in depth.
     */
    private static ClassFileLocator adviceLocator(ClassLoader targetClassLoader) {
        return new ClassFileLocator.Compound(
                ClassFileLocator.ForClassLoader.of(GoAwayFixAgent.class.getClassLoader()),
                ClassFileLocator.ForClassLoader.of(targetClassLoader));
    }

    private static void install(Instrumentation inst, String mode) {
        System.out.println("[GoAwayFixAgent] Installing GOAWAY graceful migration patch"
                + " (mode=" + mode + ", targets=" + TARGET_HANDLER_CLASS + ", " + TARGET_CLIENT_CLASS
                + ", " + TARGET_STREAM_HANDLER_CLASS + ")");

        new AgentBuilder.Default()
                // (1) NettyConnectionHandler.onGoAway — graceful migration instead of immediate null
                .type(ElementMatchers.named(TARGET_HANDLER_CLASS))
                .transform(new AgentBuilder.Transformer() {
                    @Override
                    public DynamicType.Builder<?> transform(
                            DynamicType.Builder<?> builder,
                            TypeDescription typeDescription,
                            ClassLoader classLoader,
                            JavaModule module,
                            ProtectionDomain protectionDomain) {

                        RuntimeClassInjector.ensureInjected(classLoader);
                        return builder
                                .method(ElementMatchers.named("onGoAway")
                                        .and(ElementMatchers.takesArguments(1)))
                                .intercept(Advice.to(GoAwayMigrationAdvice.class, adviceLocator(classLoader)));
                    }
                })
                // (2) NettyConnectionClient — new fields, then onConnected / getNettyChannel /
                // doClose / doConnect, all chained on the same builder so the fields only get
                // defined once for the class.
                .type(ElementMatchers.named(TARGET_CLIENT_CLASS))
                .transform(new AgentBuilder.Transformer() {
                    @Override
                    public DynamicType.Builder<?> transform(
                            DynamicType.Builder<?> builder,
                            TypeDescription typeDescription,
                            ClassLoader classLoader,
                            JavaModule module,
                            ProtectionDomain protectionDomain) {

                        RuntimeClassInjector.ensureInjected(classLoader);
                        ClassFileLocator locator = adviceLocator(classLoader);
                        return builder
                                .defineField(FIELD_MIGRATING, AtomicBoolean.class, Visibility.PRIVATE)
                                .defineField(FIELD_MIGRATION_DRAINING_CHANNEL, AtomicReference.class, Visibility.PRIVATE)
                                .defineField(FIELD_CLOSE_COMPLETED, AtomicBoolean.class, Visibility.PRIVATE)
                                .defineField(FIELD_CONNECT_IN_PROGRESS, AtomicBoolean.class, Visibility.PRIVATE)
                                .method(ElementMatchers.named("onConnected")
                                        .and(ElementMatchers.takesArguments(1)))
                                .intercept(Advice.to(OnConnectedAdvice.class, locator))
                                .method(ElementMatchers.named("getNettyChannel")
                                        .and(ElementMatchers.takesArguments(0)))
                                .intercept(Advice.to(AwaitChannelAdvice.class, locator))
                                .method(ElementMatchers.named("doClose").and(ElementMatchers.takesArguments(0)))
                                .intercept(Advice.to(DoCloseAdvice.class, locator))
                                .method(ElementMatchers.named("doConnect").and(ElementMatchers.takesArguments(0)))
                                .intercept(Advice.to(DoConnectGuardAdvice.class, locator));
                    }
                })
                // (3) TripleHttp2ClientResponseHandler.userEventTriggered — don't close the
                // stream on GOAWAY; it only means "no new streams", not "abandon this one".
                .type(ElementMatchers.named(TARGET_STREAM_HANDLER_CLASS))
                .transform(new AgentBuilder.Transformer() {
                    @Override
                    public DynamicType.Builder<?> transform(
                            DynamicType.Builder<?> builder,
                            TypeDescription typeDescription,
                            ClassLoader classLoader,
                            JavaModule module,
                            ProtectionDomain protectionDomain) {

                        return builder
                                .method(ElementMatchers.named("userEventTriggered")
                                        .and(ElementMatchers.takesArguments(2)))
                                .intercept(Advice.to(TripleGoAwayStreamAdvice.class, adviceLocator(classLoader)));
                    }
                })
                .with(new AgentBuilder.Listener.Adapter() {
                    @Override
                    public void onTransformation(
                            TypeDescription typeDescription,
                            ClassLoader classLoader,
                            JavaModule module,
                            boolean loaded,
                            DynamicType dynamicType) {
                        System.out.println("[GoAwayFixAgent] SUCCESS — patched: "
                                + typeDescription.getName());
                    }

                    @Override
                    public void onError(
                            String typeName,
                            ClassLoader classLoader,
                            JavaModule module,
                            boolean loaded,
                            Throwable throwable) {
                        System.err.println("[GoAwayFixAgent] FAILED to patch " + typeName
                                + ": " + throwable.getMessage());
                        throwable.printStackTrace(System.err);
                    }

                    @Override
                    public void onIgnored(
                            TypeDescription typeDescription,
                            ClassLoader classLoader,
                            JavaModule module,
                            boolean loaded) {
                        // suppress — most classes are intentionally ignored
                    }
                })
                // Allow retransformation of already-loaded classes (needed for agentmain)
                .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
                .installOn(inst);
    }
}
