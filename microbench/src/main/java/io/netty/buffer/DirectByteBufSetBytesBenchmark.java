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

import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

/**
 * Measures {@link ByteBuf#setBytes(int, ByteBuf, int, int)} and {@link ByteBuf#getBytes(int, ByteBuffer)} of direct
 * buffers when {@code Unsafe} is not used, which is the default on Java 25+. Run with {@code -prof gc} to see the
 * allocations per operation.
 */
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 2, jvmArgsAppend = "-Dio.netty.noUnsafe=true")
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class DirectByteBufSetBytesBenchmark extends AbstractMicrobenchmark {

    public enum BufferType {
        UNPOOLED,
        POOLED
    }

    public enum SourceType {
        DIRECT,
        HEAP,
        COMPOSITE
    }

    @Param
    public BufferType bufferType;

    @Param
    public SourceType sourceType;

    @Param({ "8", "256" })
    public int size;

    private ByteBuf buffer;
    private ByteBuf source;
    private ByteBuffer nioBuffer;

    @Setup
    public void setup() {
        ByteBufAllocator alloc = bufferType == BufferType.POOLED ?
                new PooledByteBufAllocator(true) : new UnpooledByteBufAllocator(true);
        buffer = alloc.directBuffer(size, size);
        switch (sourceType) {
            case DIRECT:
                source = alloc.directBuffer(size, size);
                break;
            case HEAP:
                source = alloc.heapBuffer(size, size);
                break;
            case COMPOSITE:
                int half = size / 2;
                source = alloc.compositeDirectBuffer().addComponents(true,
                        alloc.directBuffer(half).writerIndex(half),
                        alloc.directBuffer(size - half).writerIndex(size - half));
                break;
            default:
                throw new IllegalStateException();
        }
        if (sourceType != SourceType.COMPOSITE) {
            source.writerIndex(size);
        }
        buffer.writerIndex(size);
        nioBuffer = ByteBuffer.allocateDirect(size);
    }

    @TearDown
    public void tearDown() {
        buffer.release();
        source.release();
    }

    @Benchmark
    public ByteBuf setBytes() {
        return buffer.setBytes(0, source, 0, size);
    }

    @Benchmark
    public ByteBuffer getBytesByteBuffer() {
        nioBuffer.clear();
        buffer.getBytes(0, nioBuffer);
        return nioBuffer;
    }
}
