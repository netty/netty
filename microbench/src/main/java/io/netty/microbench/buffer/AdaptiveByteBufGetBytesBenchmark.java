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
package io.netty.microbench.buffer;

import io.netty.buffer.AdaptiveByteBufAllocator;
import io.netty.buffer.ByteBuf;
import io.netty.microbench.util.AbstractMicrobenchmark;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.TearDown;

/**
 * Copies a slice of a direct adaptive buffer into a fresh or reused direct adaptive buffer.
 * Run with {@code -prof gc -jvmArgsAppend -Dio.netty.noUnsafe=true} to measure first-use allocations.
 */
public class AdaptiveByteBufGetBytesBenchmark extends AbstractMicrobenchmark {

    @Param({ "64", "8192" })
    public int size;

    private final AdaptiveByteBufAllocator allocator = new AdaptiveByteBufAllocator();
    private ByteBuf source;
    private ByteBuf destination;

    @Setup
    public void setup() {
        source = allocator.directBuffer(size + 8, size + 8).writeZero(size + 8).slice(8, size);
        destination = allocator.directBuffer(size, size);
    }

    @Benchmark
    public byte freshDestination() {
        ByteBuf dst = allocator.directBuffer(size, size);
        try {
            source.getBytes(0, dst, 0, size);
            return dst.getByte(size - 1);
        } finally {
            dst.release();
        }
    }

    @Benchmark
    public byte reusedDestination() {
        source.getBytes(0, destination, 0, size);
        return destination.getByte(size - 1);
    }

    @Benchmark
    public byte reusedSliceSetBytes() {
        destination.setBytes(0, source, 0, size);
        return destination.getByte(size - 1);
    }

    @TearDown
    public void tearDown() {
        destination.release();
        source.release();
    }
}
