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

import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.dynamic.loading.ClassInjector;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Injects this agent's "Runtime" helper classes ({@link GoAwayMigrationRuntime},
 * {@link OnConnectedRuntime}, {@link AwaitChannelRuntime}, {@link DoCloseRuntime},
 * {@link ReflectionSupport}) directly into the <em>target application's</em> classloader,
 * instead of leaving them to resolve via the agent's own (system) classloader.
 *
 * <h2>Why this exists</h2>
 * Splitting Channel/NettyConnectionClient-typed logic out of the {@code @Advice} classes into
 * separate "Runtime" classes fixed {@code Advice.to(...)}'s {@code getDeclaredMethods()} sweep at
 * <em>transform</em> time (see {@link GoAwayMigrationRuntime}'s Javadoc). It does NOT fix
 * resolution at <em>execution</em> time: when inlined advice bytecode inside an application class
 * (e.g. {@code NettyConnectionHandler.onGoAway}, now containing an
 * {@code INVOKESTATIC GoAwayMigrationRuntime.handleGoAway} instruction) actually runs, the JVM
 * resolves {@code GoAwayMigrationRuntime} using the <em>referencing</em> class's classloader —
 * i.e. the application's. Under parent-first delegation (the default, and what Spring Boot's
 * {@code LaunchedURLClassLoader} uses), that classloader asks its parent (ultimately the system
 * classloader, since the agent jar sits on the system classpath) first, and the parent succeeds —
 * so {@code GoAwayMigrationRuntime} ends up <em>defined by the system classloader</em> regardless
 * of who referenced it. Its own bytecode then tries to resolve {@code io.netty.channel.Channel}
 * using that same system classloader, which cannot see into the application's child classloader
 * (parent can never see child) — throwing {@code NoClassDefFoundError} the first time any of this
 * logic actually runs. This was reproduced locally: {@code OnConnectedRuntime.handlePostConnect}
 * failed exactly this way on a real reconnect, well after the transform itself had already
 * reported success.
 *
 * <p>Explicitly defining a copy of these classes directly into the target classloader (this
 * class) makes them resolve from — and see {@code Channel}/{@code NettyConnectionClient} with the
 * <em>same</em> class identity as — the application's own classloader, matching how the
 * application's own code already resolves those types.
 */
final class RuntimeClassInjector {

    private static final Class<?>[] RUNTIME_CLASSES = {
        ReflectionSupport.class,
        GoAwayMigrationRuntime.class,
        OnConnectedRuntime.class,
        AwaitChannelRuntime.class,
        DoCloseRuntime.class,
    };

    /** Tracks classloaders already injected into, so repeated transforms don't redefine classes. */
    private static final Set<ClassLoader> INJECTED =
            Collections.newSetFromMap(new WeakHashMap<ClassLoader, Boolean>());

    private RuntimeClassInjector() {}

    static synchronized void ensureInjected(ClassLoader targetClassLoader) {
        if (targetClassLoader == null || INJECTED.contains(targetClassLoader)) {
            return;
        }
        try {
            ClassFileLocator agentLocator = ClassFileLocator.ForClassLoader.of(RuntimeClassInjector.class.getClassLoader());
            Map<TypeDescription, byte[]> toInject = new LinkedHashMap<>();
            for (Class<?> runtimeClass : RUNTIME_CLASSES) {
                TypeDescription typeDescription = new TypeDescription.ForLoadedType(runtimeClass);
                byte[] bytecode = agentLocator.locate(runtimeClass.getName()).resolve();
                toInject.put(typeDescription, bytecode);
            }
            ClassInjector injector = resolveInjector(targetClassLoader);
            injector.inject(toInject);
            INJECTED.add(targetClassLoader);
            System.out.println("[GoAwayFixAgent] Injected runtime helper classes into application classloader "
                    + targetClassLoader);
        } catch (Throwable e) {
            System.err.println("[GoAwayFixAgent] Failed to inject runtime helper classes into "
                    + targetClassLoader + ": " + e);
            e.printStackTrace(System.err);
        }
    }

    /**
     * Prefers reflection-based injection; falls back to the {@code sun.misc.Unsafe}-based
     * strategy on JVMs where {@code ClassLoader.defineClass} isn't reflectively accessible
     * (JDK 9+ module encapsulation without {@code --add-opens java.base/java.lang}).
     */
    private static ClassInjector resolveInjector(ClassLoader targetClassLoader) {
        if (ClassInjector.UsingReflection.isAvailable()) {
            return new ClassInjector.UsingReflection(targetClassLoader);
        }
        if (ClassInjector.UsingUnsafe.isAvailable()) {
            return new ClassInjector.UsingUnsafe(targetClassLoader);
        }
        throw new IllegalStateException(
                "No usable ClassInjector strategy available on this JVM (tried UsingReflection, UsingUnsafe)");
    }
}
