/*
 * Copyright 2026 The Netty Project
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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.microbench.util.AbstractMicrobenchmark;
import io.netty.util.ReferenceCountUtil;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;

/**
 * Writes DATA frames through {@link DefaultHttp2ConnectionEncoder} and the remote flow controller, which is how
 * all DATA frames are written.
 */
@Fork(1)
@Warmup(iterations = 5)
@Measurement(iterations = 5)
@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class Http2ConnectionEncoderDataBenchmark extends AbstractMicrobenchmark {
    private static final int STREAM_ID = 3;
    private static final int DATA_SIZE = 1024;

    private EmbeddedChannel channel;
    private ChannelHandlerContext ctx;
    private Http2ConnectionEncoder encoder;
    private Http2RemoteFlowController flowController;
    private Http2Stream stream;
    private Http2Stream connectionStream;
    private ByteBuf data;

    @Setup(Level.Trial)
    public void setup() throws Exception {
        Http2ConnectionHandler handler = new Http2ConnectionHandlerBuilder()
                .frameListener(new Http2FrameAdapter())
                .server(false)
                .build();
        channel = new EmbeddedChannel(handler);
        ctx = channel.pipeline().context(handler);
        encoder = handler.encoder();
        flowController = handler.connection().remote().flowController();
        encoder.writeHeaders(ctx, STREAM_ID, new DefaultHttp2Headers(), 0, false, ctx.newPromise());
        channel.flush();
        drainOutbound();
        stream = handler.connection().stream(STREAM_ID);
        connectionStream = handler.connection().connectionStream();
        data = Unpooled.directBuffer(DATA_SIZE).writeZero(DATA_SIZE);
    }

    @TearDown(Level.Trial)
    public void teardown() {
        drainOutbound();
        channel.finishAndReleaseAll();
        data.release();
    }

    @Benchmark
    public int writeData() throws Http2Exception {
        encoder.writeData(ctx, STREAM_ID, data.retainedSlice(), 0, false, ctx.newPromise());
        channel.flush();
        // Give the bytes back to the flow-control windows, so the next write is not blocked.
        flowController.incrementWindowSize(stream, DATA_SIZE);
        flowController.incrementWindowSize(connectionStream, DATA_SIZE);
        return drainOutbound();
    }

    private int drainOutbound() {
        int count = 0;
        Object msg;
        while ((msg = channel.readOutbound()) != null) {
            ReferenceCountUtil.release(msg);
            count++;
        }
        return count;
    }
}
