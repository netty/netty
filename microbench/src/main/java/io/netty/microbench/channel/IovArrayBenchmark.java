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
package io.netty.microbench.channel;

import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.CompositeByteBuf;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.kqueue.KQueue;
import io.netty.channel.unix.IovArray;
import io.netty.microbench.util.AbstractMicrobenchmark;
import io.netty.util.internal.PlatformDependent;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.TearDown;

import java.util.concurrent.TimeUnit;

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class IovArrayBenchmark extends AbstractMicrobenchmark {
    @Param({ "1", "2", "8", "32" })
    public int components;

    // Non-zero offsets exercise lazy component slicing on the first write.
    @Param({ "0", "16" })
    public int prefix;

    private CompositeByteBuf buffer;
    private IovArray array;

    @Setup
    public void setup() {
        if (PlatformDependent.isOsx()) {
            KQueue.ensureAvailability();
        } else {
            Epoll.ensureAvailability();
        }
        array = new IovArray(components);
        buffer = newBuffer();
    }

    private CompositeByteBuf newBuffer() {
        ByteBufAllocator alloc = ByteBufAllocator.DEFAULT;
        CompositeByteBuf buf = alloc.compositeDirectBuffer(components);
        int length = 1024 / components;
        for (int i = 0; i < components; i++) {
            buf.addComponent(true, alloc.directBuffer(length + prefix)
                    .writeZero(length + prefix).readerIndex(prefix));
        }
        return buf;
    }

    @Benchmark
    public int add() {
        array.clear();
        array.add(buffer, 0, buffer.capacity());
        return array.count();
    }

    @Benchmark
    public int addFresh() {
        CompositeByteBuf buf = newBuffer();
        try {
            array.clear();
            array.add(buf, 0, buf.capacity());
            return array.count();
        } finally {
            buf.release();
        }
    }

    @TearDown
    public void tearDown() {
        buffer.release();
        array.release();
    }
}
