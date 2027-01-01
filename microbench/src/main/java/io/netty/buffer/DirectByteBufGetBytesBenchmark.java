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
package io.netty.buffer;

import io.netty.microbench.util.AbstractMicrobenchmark;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import java.util.concurrent.TimeUnit;

/**
 * Measures {@link ByteBuf#getBytes(int, byte[])} of direct buffers when {@code Unsafe} is not used, which is the
 * default on Java 25+. Run with {@code -prof gc} to see the allocations per operation.
 */
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = "-Dio.netty.noUnsafe=true")
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class DirectByteBufGetBytesBenchmark extends AbstractMicrobenchmark {

    public enum BufferType {
        UNPOOLED,
        POOLED,
        ADAPTIVE
    }

    @Param
    public BufferType bufferType;

    @Param({ "8", "256", "4096" })
    public int size;

    private ByteBuf buffer;
    private byte[] array;

    @Setup
    public void setup() {
        ByteBufAllocator alloc;
        switch (bufferType) {
            case UNPOOLED:
                alloc = new UnpooledByteBufAllocator(true);
                break;
            case POOLED:
                alloc = new PooledByteBufAllocator(true);
                break;
            case ADAPTIVE:
                alloc = new AdaptiveByteBufAllocator(true, false);
                break;
            default:
                throw new IllegalStateException();
        }
        buffer = alloc.directBuffer(size, size);
        buffer.writerIndex(size);
        array = new byte[size];
    }

    @TearDown
    public void tearDown() {
        buffer.release();
    }

    @Benchmark
    public byte[] getBytes() {
        buffer.getBytes(0, array);
        return array;
    }

    @Benchmark
    public byte[] readBytes() {
        buffer.readerIndex(0);
        buffer.readBytes(array);
        return array;
    }
}
