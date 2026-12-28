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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.compression.Snappy;
import io.netty.microbench.util.AbstractMicrobenchmark;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.TearDown;

import java.io.IOException;
import java.io.InputStream;
import java.util.Random;

public class SnappyDecodeBenchmark extends AbstractMicrobenchmark {

    @Param({ "true", "false" })
    public boolean direct;

    @Param({ "HTML", "INTEGERS", "RUN", "RANDOM" })
    public String data;

    @Param({ "256", "16384", "65536" })
    public int size;

    private final Snappy snappy = new Snappy();
    private ByteBuf compressed;
    private ByteBuf output;

    @Setup
    public void setup() throws IOException {
        byte[] source = new byte[size];
        Random random = new Random(42);
        switch (data) {
            case "HTML":
                String resource = "/io/netty/microbench/search/netty-io-news.html";
                try (InputStream stream = getClass().getResourceAsStream(resource)) {
                    int n = 0;
                    while (n < size) {
                        int bytes = stream.read(source, n, size - n);
                        if (bytes < 0) {
                            break;
                        }
                        n += bytes;
                    }
                    for (int i = n; i < size; i++) {
                        source[i] = source[i - n];
                    }
                }
                break;
            case "INTEGERS":
                // Small values stored as little-endian 64-bit integers.
                for (int i = 0; i < size; i += 8) {
                    source[i] = (byte) random.nextInt();
                    source[i + 1] = (byte) random.nextInt();
                }
                break;
            case "RUN":
                break;
            case "RANDOM":
                random.nextBytes(source);
                break;
            default:
                throw new IllegalArgumentException(data);
        }

        PooledByteBufAllocator allocator = PooledByteBufAllocator.DEFAULT;
        compressed = direct ? allocator.directBuffer(size) : allocator.heapBuffer(size);
        output = direct ? allocator.directBuffer(size) : allocator.heapBuffer(size);
        ByteBuf input = Unpooled.wrappedBuffer(source);
        try {
            snappy.encode(input, compressed, size);
            if (!decode().equals(input.readerIndex(0)) || compressed.isReadable()) {
                throw new IllegalStateException("Invalid round trip");
            }
        } finally {
            input.release();
        }
    }

    @Benchmark
    public ByteBuf decode() {
        snappy.reset();
        snappy.decode(compressed.readerIndex(0), output.clear());
        return output;
    }

    @TearDown
    public void tearDown() {
        compressed.release();
        output.release();
    }
}
