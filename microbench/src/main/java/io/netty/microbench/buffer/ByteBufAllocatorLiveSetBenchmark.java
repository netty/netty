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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.microbench.util.AbstractMicrobenchmark;
import io.netty.util.concurrent.FastThreadLocalThread;
import io.netty.util.internal.MathUtil;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.CompilerControl;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

import java.util.Random;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * The benchmark threads, four by default, share one allocator. Each keeps {@code liveBuffers} buffers live: an
 * operation releases the buffer in the next slot of a shuffled cyclic slot order, after reading one byte of it, then
 * allocates the next size into that slot and writes one byte. Every buffer therefore lives exactly
 * {@code liveBuffers} operations of its thread: first-in first-out turnover, not random lifetimes. For a given
 * parameter set, all threads use the same seed-42 slot order and sampled size sequence, each advancing independently.
 * <p>
 * {@code API_GATEWAY_SYNTHETIC} is 2<sup>17</sup> log-normal sizes, {@code exp(7.6 + N(0, 1))} bytes clamped to
 * 8 bytes..1 MiB, drawn with {@link Random} seeded 42.
 */
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@Threads(4)
public class ByteBufAllocatorLiveSetBenchmark extends AbstractMicrobenchmark {

    private static final long SEED = 42;

    public enum SizePattern {
        API_GATEWAY_SYNTHETIC(ByteBufAllocatorLiveSetBenchmark::apiGatewaySynthetic),
        SIZE_512(() -> new int[] { 512 }),
        SIZE_1024(() -> new int[] { 1024 }),
        SIZE_2048(() -> new int[] { 2048 }),
        SIZE_4096(() -> new int[] { 4096 }),
        SIZE_8192(() -> new int[] { 8192 }),
        SIZE_16384(() -> new int[] { 16384 }),
        SIZE_32768(() -> new int[] { 32768 }),
        SIZE_65536(() -> new int[] { 65536 });

        private final Supplier<int[]> factory;

        SizePattern(Supplier<int[]> factory) {
            this.factory = factory;
        }
    }

    @Param({ "ADAPTIVE" })
    public ByteBufAllocatorAllocPatternBenchmark.AllocatorType allocatorType;

    @Param({ "API_GATEWAY_SYNTHETIC" })
    public SizePattern sizePattern;

    @Param({ "128" })
    public int liveBuffers;

    private ByteBufAllocator allocator;
    private int[] pattern;

    @Setup
    public void setup() {
        if (liveBuffers <= 0 || (liveBuffers & (liveBuffers - 1)) != 0) {
            throw new IllegalArgumentException("liveBuffers must be a positive power of two: " + liveBuffers);
        }
        allocator = allocatorType.create();
        pattern = sizePattern.factory.get();
    }

    private static int[] apiGatewaySynthetic() {
        Random random = new Random(SEED);
        int[] sizes = new int[1 << 17];
        for (int i = 0; i < sizes.length; i++) {
            long size = (long) Math.exp(7.6 + random.nextGaussian());
            sizes[i] = (int) Math.max(8, Math.min(size, 1024 * 1024));
        }
        return sizes;
    }

    @State(Scope.Thread)
    public static class LiveSet {
        private ByteBufAllocator allocator;
        private ByteBuf[] buffers;
        private int[] releaseOrder;
        private int[] sizes;
        private int releaseCursor;
        private int sizeCursor;

        @Setup
        public void setup(ByteBufAllocatorLiveSetBenchmark benchmark) {
            if (!FastThreadLocalThread.currentThreadWillCleanupFastThreadLocals()) {
                throw new IllegalStateException("Run with -Djmh.executor=CUSTOM -Djmh.executor.class=" +
                        HarnessExecutor.class.getName() + ": " + Thread.currentThread() +
                        " will not clean up its FastThreadLocals");
            }
            allocator = benchmark.allocator;
            buffers = new ByteBuf[benchmark.liveBuffers];
            releaseOrder = new int[benchmark.liveBuffers];
            SplittableRandom random = new SplittableRandom(SEED);
            for (int i = 0; i < releaseOrder.length; i++) {
                releaseOrder[i] = i;
            }
            for (int i = releaseOrder.length - 1; i > 0; i--) {
                int j = random.nextInt(i + 1);
                int slot = releaseOrder[i];
                releaseOrder[i] = releaseOrder[j];
                releaseOrder[j] = slot;
            }
            int[] pattern = benchmark.pattern;
            sizes = new int[MathUtil.findNextPositivePowerOfTwo(pattern.length)];
            for (int i = 0; i < sizes.length; i++) {
                sizes[i] = pattern[random.nextInt(pattern.length)];
            }
        }

        private int nextSlot() {
            int slot = releaseOrder[releaseCursor];
            releaseCursor = (releaseCursor + 1) & (releaseOrder.length - 1);
            return slot;
        }

        private int nextSize() {
            int size = sizes[sizeCursor];
            sizeCursor = (sizeCursor + 1) & (sizes.length - 1);
            return size;
        }

        // Keep both allocation wrappers as compile boundaries so each arm's allocation path compiles separately.
        @CompilerControl(CompilerControl.Mode.DONT_INLINE)
        private static ByteBuf allocateHeap(ByteBufAllocator allocator, int size) {
            return allocator.heapBuffer(size);
        }

        @CompilerControl(CompilerControl.Mode.DONT_INLINE)
        private static ByteBuf allocateDirect(ByteBufAllocator allocator, int size) {
            return allocator.directBuffer(size);
        }

        @CompilerControl(CompilerControl.Mode.DONT_INLINE)
        byte performDirectAllocation() {
            int slot = nextSlot();
            byte read = readAndRelease(slot);
            int size = nextSize();
            ByteBuf allocated = allocateDirect(allocator, size);
            allocated.writeByte(size);
            buffers[slot] = allocated;
            return read;
        }

        @CompilerControl(CompilerControl.Mode.DONT_INLINE)
        byte performHeapAllocation() {
            int slot = nextSlot();
            byte read = readAndRelease(slot);
            int size = nextSize();
            ByteBuf allocated = allocateHeap(allocator, size);
            allocated.writeByte(size);
            buffers[slot] = allocated;
            return read;
        }

        @CompilerControl(CompilerControl.Mode.DONT_INLINE)
        private byte readAndRelease(int slot) {
            ByteBuf released = buffers[slot];
            if (released == null) {
                return 0;
            }
            byte read = released.readByte();
            released.release();
            return read;
        }

        @TearDown
        public void drain() {
            for (int i = 0; i < buffers.length; i++) {
                if (buffers[i] != null) {
                    buffers[i].release();
                    buffers[i] = null;
                }
            }
        }
    }

    @Benchmark
    public byte directAllocation(LiveSet liveSet) {
        return liveSet.performDirectAllocation();
    }

    @Benchmark
    public byte heapAllocation(LiveSet liveSet) {
        return liveSet.performHeapAllocation();
    }
}
