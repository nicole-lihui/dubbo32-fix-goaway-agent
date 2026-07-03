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

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Real implementation backing {@link DoCloseAdvice}. See {@link GoAwayMigrationRuntime}'s
 * Javadoc for why this logic lives in a plain, non-Advice class rather than inline in
 * {@code DoCloseAdvice} itself.
 */
public class DoCloseRuntime {

    private DoCloseRuntime() {}

    /**
     * @return {@code true} to skip the original {@code doClose()} body (already completed once
     *     since the client was closed), {@code false} to let it run — including the common case
     *     where the client isn't closed yet at all, in which case the original body's own
     *     {@code if (isClosed())} check already safely no-ops on its own.
     */
    public static boolean shouldSkip(Object connectionClientObj, AtomicBoolean closeCompleted) {
        if (!(connectionClientObj instanceof NettyConnectionClient)) {
            return false;
        }
        if (!((NettyConnectionClient) connectionClientObj).isClosed()) {
            return false;
        }
        return !closeCompleted.compareAndSet(false, true);
    }
}
