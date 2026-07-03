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

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Small reflection helpers shared by the runtime classes (never by the Advice classes
 * themselves — see {@link GoAwayMigrationRuntime}'s Javadoc for why that split matters).
 */
final class ReflectionSupport {

    private ReflectionSupport() {}

    /** Walk the class hierarchy to find a declared no-arg method by name. */
    static Method findMethod(Class<?> clazz, String name) throws NoSuchMethodException {
        for (Class<?> c = clazz; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name);
            } catch (NoSuchMethodException ignored) {
                // continue up the hierarchy
            }
        }
        throw new NoSuchMethodException("Method '" + name + "' not found in class hierarchy of " + clazz.getName());
    }

    /** Invoke a no-arg method reflectively, unwrapping {@link InvocationTargetException}. */
    static Object invokeNoArg(Object target, Method method) throws Throwable {
        method.setAccessible(true);
        try {
            return method.invoke(target);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            throw (cause != null) ? cause : e;
        }
    }

    /**
     * Reads an {@code int}-returning no-arg method (e.g. {@code protected int getConnectTimeout()})
     * via reflection, walking the class hierarchy to find it declared on a supertype.
     */
    static int invokeIntGetter(Object target, String methodName, int defaultValue) {
        try {
            Object result = invokeNoArg(target, findMethod(target.getClass(), methodName));
            return result instanceof Integer ? (Integer) result : defaultValue;
        } catch (Throwable e) {
            return defaultValue;
        }
    }

    /**
     * Gets the value of a declared field via reflection, lazily initializing it to a fresh
     * {@link AtomicBoolean} (defaulting to {@code false}) the first time it's observed as
     * {@code null} — fields added via ByteBuddy {@code defineField} start out uninitialized,
     * and only methods advised with {@code @Advice.FieldValue} get automatic lazy-init support
     * built in; reflection-based access (used when the field lives on a <em>different</em>
     * object than the one the advice's own method belongs to, e.g. GOAWAY handling reaching
     * across from {@code NettyConnectionHandler} into its {@code NettyConnectionClient}) needs
     * to do this by hand.
     */
    static AtomicBoolean getOrInitAtomicBoolean(Object target, String fieldName) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        synchronized (target) {
            Object current = field.get(target);
            if (current instanceof AtomicBoolean) {
                return (AtomicBoolean) current;
            }
            AtomicBoolean created = new AtomicBoolean(false);
            field.set(target, created);
            return created;
        }
    }

    /** Same as {@link #getOrInitAtomicBoolean} but for {@link AtomicReference} fields (default {@code null}). */
    @SuppressWarnings("rawtypes")
    static AtomicReference getOrInitAtomicReference(Object target, String fieldName) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        synchronized (target) {
            Object current = field.get(target);
            if (current instanceof AtomicReference) {
                return (AtomicReference) current;
            }
            AtomicReference created = new AtomicReference();
            field.set(target, created);
            return created;
        }
    }
}
