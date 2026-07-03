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
 * ByteBuddy {@link Advice} injected into {@code NettyConnectionClient#doClose()}.
 *
 * <h2>The bug this fixes</h2>
 * {@code doClose()} is registered as a listener on every channel's {@code closeFuture}
 * (including the draining channel our migration keeps around, and the replacement channel that
 * eventually closes it). Its body only acts {@code if (isClosed())}, but nothing stops it being
 * entered twice concurrently once the client actually is closed: closing the "current" channel
 * from inside the first {@code doClose()} call fires that very channel's own {@code closeFuture}
 * listener, re-entering {@code doClose()} a second time — and {@code closePromise.setSuccess(null)}
 * is not idempotent, so the second call throws {@code IllegalStateException: complete already}.
 * This was reproduced directly (not assumed) while validating the source-patch branch this agent
 * backports, via a test that simply calls {@code connectionClient.close()}.
 *
 * <p>The guard only engages once {@code isClosed()} is actually true — otherwise every routine
 * channel closure (a normal reconnect, a drained migration channel reaching its timeout) would
 * permanently mark close-completed before the client was ever told to close, and the real
 * {@code close()} call later would then be wrongly skipped. See {@link DoCloseRuntime} for that
 * check, kept out of this class for the same classloader reason documented on
 * {@link GoAwayMigrationRuntime}.
 */
public class DoCloseAdvice {

    @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
    public static boolean onEnter(
            @Advice.This Object thisObj,
            @Advice.FieldValue(value = "$goawayCloseCompleted", readOnly = false) AtomicBoolean closeCompleted) {
        if (closeCompleted == null) {
            closeCompleted = new AtomicBoolean(false);
        }
        return DoCloseRuntime.shouldSkip(thisObj, closeCompleted);
    }
}
