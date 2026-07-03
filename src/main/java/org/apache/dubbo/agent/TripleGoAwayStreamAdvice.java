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

import io.netty.handler.codec.http2.Http2GoAwayFrame;
import io.netty.util.ReferenceCountUtil;

/**
 * ByteBuddy {@link Advice} injected into
 * {@code TripleHttp2ClientResponseHandler#userEventTriggered(ChannelHandlerContext, Object)}.
 *
 * <h2>Problem</h2>
 * Netty's {@code Http2MultiplexHandler} fans the connection-level GOAWAY frame out as a
 * user event to every active HTTP/2 stream child channel — it is informational ("no new
 * streams beyond lastStreamId"), not a signal to abandon streams already in flight. The
 * original {@code userEventTriggered} calls {@code ctx.close()} on receipt, which forcibly
 * kills whatever request is currently running on that stream. Under concurrent traffic this
 * amplifies the outage: every in-flight request active at the moment GOAWAY arrives fails,
 * not just new ones — independent of whatever graceful migration happens at the connection
 * level (see {@link GoAwayMigrationAdvice}).
 *
 * <h2>Fix</h2>
 * Release the frame and return without closing the stream, letting the in-flight request
 * finish normally. Connection-level GOAWAY handling (which schedules the new connection)
 * happens separately in {@code TripleGoAwayHandler} / {@code NettyConnectionHandler} and is
 * unaffected by this change.
 *
 * <p>This does not require any new fields on the target class, so — unlike full parity with
 * the source patch's connection-migration state machine — it is a low-risk, self-contained
 * bytecode change.
 */
public class TripleGoAwayStreamAdvice {

    /**
     * Runs before the original {@code userEventTriggered} body.
     *
     * <p>Returns {@code true} → ByteBuddy skips the original method (GOAWAY handled: frame
     * released, stream left open).
     * <br>Returns {@code false} → the original method body executes unchanged (any other
     * event, including {@code Http2ResetFrame}, still closes/cancels as before).
     *
     * @param evt the {@code Object evt} argument of {@code userEventTriggered}
     */
    @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
    public static boolean onEnter(@Advice.Argument(1) Object evt) {
        if (!(evt instanceof Http2GoAwayFrame)) {
            return false; // not GOAWAY — fall through to original (handles Http2ResetFrame etc.)
        }
        ReferenceCountUtil.release(evt);
        System.out.println("[GoAwayFixAgent] GOAWAY user event on stream channel — "
                + "keeping stream open for in-flight completion (connection-level handler owns migration)");
        return true; // skip the original body — do not ctx.close()
    }
}
