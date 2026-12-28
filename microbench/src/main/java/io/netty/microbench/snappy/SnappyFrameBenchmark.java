/*
 * Copyright 2026 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package io.netty.microbench.snappy;

import io.netty.buffer.AdaptiveByteBufAllocator;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.compression.Snappy;
import io.netty.handler.codec.compression.SnappyFrameDecoder;
import io.netty.handler.codec.compression.SnappyFrameEncoder;
import io.netty.microbench.util.AbstractMicrobenchmark;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.TearDown;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * One message on an established Snappy stream. Simulate transport by copying the encoded
 * bytes into fresh receive buffers. Include channel processing, allocation and release.
 * Run in separate JVM forks with {@code -Dio.netty.noUnsafe=true} and
 * {@code -Dio.netty.noUnsafe=false} to exercise Netty's buffer selection on the target JDK.
 * To check sensitivity to the decoder's branch profile, compare both values of
 * {@code consecutiveLiteralsDuringWarmup} with identical measured frames in separate forks.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class SnappyFrameBenchmark extends AbstractMicrobenchmark {

    @Param({ "POOLED_HEAP", "POOLED_DIRECT", "ADAPTIVE_DIRECT" })
    public String buffers;

    @Param({ "256", "8192" })
    public int size;

    @Param({ "false", "true" })
    public boolean fragmented;

    @Param({ "false", "true" })
    public boolean consecutiveLiteralsDuringWarmup;

    private final ByteBuf[] frames = new ByteBuf[64];
    private final byte[][] messages = new byte[frames.length][];
    private EmbeddedChannel sender;
    private EmbeddedChannel receiver;
    private ByteBufAllocator allocator;
    private int next;

    @Setup
    public void setup() throws Exception {
        boolean direct = buffers.endsWith("DIRECT");
        allocator = buffers.startsWith("POOLED") ? new PooledByteBufAllocator(direct)
                                                : new AdaptiveByteBufAllocator(direct);
        sender = new EmbeddedChannel(new SnappyFrameEncoder());
        receiver = new EmbeddedChannel(new SnappyFrameDecoder());
        sender.config().setAllocator(allocator);
        receiver.config().setAllocator(allocator);

        byte[] html = readHtml();
        Random random = new Random(42);
        for (int i = 0; i < frames.length; ++i) {
            int start = random.nextInt(html.length - size + 1);
            messages[i] = Arrays.copyOfRange(html, start, start + size);
            ByteBuf frame = encode(messages[i]);
            if (i == 0) {
                // Consume the stream identifier once, outside measurement.
                receiver.writeInbound(frame.readRetainedSlice(10));
            }
            // Keep the source of the simulated network copy identical for both benchmarks.
            frames[i] = frame;
            ByteBuf decoded = transfer(frame);
            try {
                if (decoded.isDirect() != direct || !Arrays.equals(messages[i], ByteBufUtil.getBytes(decoded))) {
                    throw new IllegalStateException("Unexpected output buffer or content");
                }
            } finally {
                decoded.release();
            }
        }
        warmUpLiterals();
    }

    // A second literal after a short one used to leave a non-inlined call in C2's copy loop.
    // Encode the first 16 bytes as either one literal or two literals of lengths 1 and 15.
    private void warmUpLiterals() {
        Snappy decoder = new Snappy();
        ByteBuf input = allocator.buffer(32);
        ByteBuf output = allocator.buffer(32);
        try {
            input.writeByte(32);
            if (consecutiveLiteralsDuringWarmup) {
                input.writeByte(0).writeZero(1).writeByte(14 << 2).writeZero(15);
            } else {
                input.writeByte(15 << 2).writeZero(16);
            }
            input.writeByte(2 | 15 << 2).writeShortLE(16); // COPY_2 repeats the 16 literal bytes.
            for (int i = 0; i < 8; i++) {
                decoder.reset();
                decoder.decode(input.readerIndex(0), output.clear());
            }
            if (input.isReadable() || output.readableBytes() != 32) {
                throw new IllegalStateException("Unexpected warmup block length");
            }
        } finally {
            input.release();
            output.release();
        }
    }

    private static byte[] readHtml() throws IOException {
        String path = "/io/netty/microbench/search/netty-io-news.html";
        try (InputStream stream = SnappyFrameBenchmark.class.getResourceAsStream(path)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            for (int n; (n = stream.read(chunk)) != -1;) {
                bytes.write(chunk, 0, n);
            }
            return bytes.toByteArray();
        }
    }

    private ByteBuf encode(byte[] message) throws Exception {
        sender.writeOutbound(allocator.buffer(size).writeBytes(message));
        return sender.readOutbound();
    }

    private ByteBuf transfer(ByteBuf frame) throws Exception {
        int position = frame.readerIndex();
        int remaining = frame.readableBytes();
        int chunk = fragmented ? Math.min(1460, (remaining + 1) / 2) : remaining;
        while (remaining > 0) {
            int n = Math.min(chunk, remaining);
            ByteBuf input = allocator.buffer(n).writeBytes(frame, position, n);
            receiver.writeInbound(input);
            position += n;
            remaining -= n;
        }
        return receiver.readInbound();
    }

    private int receive(ByteBuf frame) throws Exception {
        ByteBuf output = transfer(frame);
        try {
            return output.readableBytes() + output.getByte(0);
        } finally {
            output.release();
        }
    }

    @Benchmark
    public int decode() throws Exception {
        return receive(frames[next++ & (frames.length - 1)]);
    }

    @Benchmark
    public int roundTrip() throws Exception {
        ByteBuf frame = encode(messages[next++ & (messages.length - 1)]);
        try {
            return receive(frame);
        } finally {
            frame.release();
        }
    }

    @TearDown
    public void tearDown() throws Exception {
        for (ByteBuf frame : frames) {
            frame.release();
        }
        receiver.finishAndReleaseAll();
        sender.finishAndReleaseAll();
    }
}
