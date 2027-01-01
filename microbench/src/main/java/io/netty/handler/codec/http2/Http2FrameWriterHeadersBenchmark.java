/*
 * Copyright 2027 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License, version 2.0 (the
 * "License"); you may not use this file except in compliance with the License. You may obtain a
 * copy of the License at:
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package io.netty.handler.codec.http2;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.microbench.util.AbstractMicrobenchmark;
import io.netty.util.ReferenceCountUtil;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;

/**
 * Writes HEADERS frames whose header block fits into a single frame, which is the common case.
 */
@Fork(1)
@Warmup(iterations = 5)
@Measurement(iterations = 5)
@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class Http2FrameWriterHeadersBenchmark extends AbstractMicrobenchmark {
    @Param({ "0", "10" })
    public int padding;

    private EmbeddedChannel channel;
    private ChannelHandlerContext ctx;
    private DefaultHttp2FrameWriter writer;
    private Http2Headers headers;

    @Setup(Level.Trial)
    public void setup() {
        channel = new EmbeddedChannel(new ChannelOutboundHandlerAdapter());
        ctx = channel.pipeline().firstContext();
        writer = new DefaultHttp2FrameWriter();
        headers = new DefaultHttp2Headers()
                .status("200")
                .add("content-type", "text/html; charset=utf-8")
                .add("content-length", "1024")
                .add("server", "netty");
    }

    @TearDown(Level.Trial)
    public void teardown() {
        writer.close();
        channel.finishAndReleaseAll();
    }

    @Benchmark
    public int writeHeaders() {
        writer.writeHeaders(ctx, 1, headers, padding, true, ctx.newPromise());
        channel.flush();
        int count = 0;
        Object msg;
        while ((msg = channel.readOutbound()) != null) {
            ReferenceCountUtil.release(msg);
            count++;
        }
        return count;
    }
}
