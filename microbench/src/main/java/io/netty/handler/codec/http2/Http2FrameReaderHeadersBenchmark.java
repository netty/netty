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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.microbench.util.AbstractMicrobenchmark;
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
import org.openjdk.jmh.infra.Blackhole;

import java.util.concurrent.TimeUnit;

import static io.netty.handler.codec.http2.Http2CodecUtil.writeFrameHeader;

/**
 * Reads HEADERS frames that contain the complete header block, which is the common case.
 */
@Fork(1)
@Warmup(iterations = 5)
@Measurement(iterations = 5)
@State(Scope.Benchmark)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class Http2FrameReaderHeadersBenchmark extends AbstractMicrobenchmark {
    @Param({ "false", "true" })
    public boolean padding;

    private EmbeddedChannel channel;
    private ChannelHandlerContext ctx;
    private DefaultHttp2FrameReader reader;
    private ByteBuf frame;
    private Http2FrameListener listener;

    @Setup(Level.Trial)
    public void setup(final Blackhole bh) throws Exception {
        channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        ctx = channel.pipeline().firstContext();
        reader = new DefaultHttp2FrameReader();
        listener = new Http2FrameAdapter() {
            @Override
            public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers, int padding,
                                      boolean endOfStream) {
                bh.consume(headers);
            }
        };

        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET")
                .scheme("https")
                .authority("example.com")
                .path("/index.html");
        ByteBuf block = Unpooled.buffer();
        // Encode with a new encoder every time, so the frame can be read again and again with the same decoder.
        new HpackEncoder().encodeHeaders(1, block, headers, Http2HeadersEncoder.NEVER_SENSITIVE);

        Http2Flags flags = new Http2Flags().endOfHeaders(true).endOfStream(true).paddingPresent(padding);
        frame = Unpooled.directBuffer();
        writeFrameHeader(frame, block.readableBytes() + (padding ? 9 : 0), Http2FrameTypes.HEADERS, flags, 1);
        if (padding) {
            frame.writeByte(8);
        }
        frame.writeBytes(block);
        if (padding) {
            frame.writeZero(8);
        }
        block.release();
    }

    @TearDown(Level.Trial)
    public void teardown() {
        reader.close();
        frame.release();
        channel.finishAndReleaseAll();
    }

    @Benchmark
    public void readHeaders() throws Http2Exception {
        // Each frame opens a new stream as far as the reader is concerned, it doesn't track streams.
        reader.readFrame(ctx, frame.readerIndex(0), listener);
    }
}
