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
package io.netty.handler.codec.http.websocketx.extensions.compression;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.microbench.util.AbstractMicrobenchmark;
import io.netty.util.CharsetUtil;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

@State(Scope.Thread)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class PerMessageDeflateEncoderBenchmark extends AbstractMicrobenchmark {

    @Param({ "64", "1024", "16384" })
    public int size;

    @Param({ "true", "false" })
    public boolean noContext;

    @Param({ "true", "false" })
    public boolean direct;

    private EmbeddedChannel channel;
    private ByteBuf payload;

    @Setup
    public void setup() {
        StringBuilder text = new StringBuilder(size + 64);
        for (int i = 0; text.length() < size; i++) {
            text.append("{\"id\":").append(i * 7919)
                    .append(",\"name\":\"user").append(i).append("\",\"active\":true},");
        }
        byte[] bytes = text.substring(0, size).getBytes(CharsetUtil.US_ASCII);
        payload = direct ? PooledByteBufAllocator.DEFAULT.directBuffer(size) :
                PooledByteBufAllocator.DEFAULT.heapBuffer(size);
        payload.writeBytes(bytes);
        channel = new EmbeddedChannel(new PerMessageDeflateEncoder(6, 15, noContext));
        channel.config().setAllocator(PooledByteBufAllocator.DEFAULT);
    }

    @TearDown
    public void tearDown() {
        channel.finishAndReleaseAll();
        payload.release();
    }

    @Benchmark
    public int encode() {
        channel.writeOutbound(new BinaryWebSocketFrame(payload.retainedDuplicate()));
        BinaryWebSocketFrame frame = channel.readOutbound();
        int length = frame.content().readableBytes();
        frame.release();
        return length;
    }
}
