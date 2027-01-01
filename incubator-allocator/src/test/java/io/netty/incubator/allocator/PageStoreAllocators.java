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
package io.netty.incubator.allocator;

import io.netty.buffer.ByteBuf;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.OutOfDirectMemoryError;
import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.SystemPropertyUtil;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static io.netty.incubator.allocator.PageStoreConfig.SEGMENT_REGION_SIZE_BYTES;
import static io.netty.incubator.allocator.PageStoreConfig.SLICE_SIZE_BYTES;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The allocators the page store tests build: the public type, with the two configurations of a {@link Geometry}, an
 * idle delay of one hour, a {@link MockTicker} as the clock, and the source of the mmap regions the test picks. The
 * clock moves only when a test advances it: a purge happens when a test advances it past the delay and allocates.
 */
final class PageStoreAllocators {
    static final long IDLE_DELAY_NANOS = TimeUnit.HOURS.toNanos(1);
    /** What each step of {@link #useUntilQuiet} moves the clock by. */
    private static final long STEP_NANOS = TimeUnit.HOURS.toNanos(2);
    /** How long the clock must move with nothing given back for {@link #useUntilQuiet} to return: 24 idle delays. */
    private static final long QUIET_NANOS = 24 * IDLE_DELAY_NANOS;
    /** How many buffers of {@link #POOLED_BUFFER_SIZE} one step of {@link #pooledBuffers} takes and releases. */
    private static final int POOLED_BUFFERS_PER_STEP = 256;
    private static final int LOW_MEM_LARGEST_SIZE_CLASS = 16896;
    static final boolean THREAD_LOCAL_HEAPS = !AdaptivePoolingAllocator.IS_LOW_MEM || !SystemPropertyUtil.getBoolean(
            "io.netty.allocator.pagestore.disableThreadLocalMagazinesOnLowMemory", true);
    private static final int SEGMENT_SIZE = PageStoreConfig.directDefaults().segmentSize;
    /** A size class with longer chunks than 1 KiB's: 16896 bytes in low-memory mode, which pools nothing larger. */
    static final int POOLED_BUFFER_SIZE =
            AdaptivePoolingAllocator.IS_LOW_MEM ? LOW_MEM_LARGEST_SIZE_CLASS : 100_000;

    /** The segment and region sizes of the direct allocator; the heap one has the same segment size in each. */
    enum Geometry {
        /** The sizes the system properties give. */
        DEFAULTS(SEGMENT_SIZE, SEGMENT_REGION_SIZE_BYTES),
        /** The smallest segment size. */
        TWO_MIB_SEGMENTS(2 * 1024 * 1024, 128 * 1024 * 1024),
        /** Regions of 2 segments, the fewest the property gives: a second region is soon needed. */
        SMALL_REGIONS(SEGMENT_SIZE, 2 * SEGMENT_SIZE),
        FOUR_SEGMENT_REGIONS(SEGMENT_SIZE, 4 * SEGMENT_SIZE);

        final PageStoreConfig direct;
        final PageStoreConfig heap;

        Geometry(int directSegment, int directRegion) {
            direct = new PageStoreConfig(directSegment, IDLE_DELAY_NANOS, directRegion);
            heap = new PageStoreConfig(PageStoreConfig.heapDefaults().segmentSize, IDLE_DELAY_NANOS, 0);
        }
    }

    /** The memory a test allocates from: direct with {@code malloc}'d regions, direct with mapped ones, or heap. */
    enum Memory {
        DIRECT_MALLOC(true, false),
        DIRECT_MAPPED(true, true),
        HEAP(false, false);

        final boolean direct;
        final boolean mapped;

        Memory(boolean direct, boolean mapped) {
            this.direct = direct;
            this.mapped = mapped;
        }

        PageStoreConfig config() {
            return direct ? Geometry.DEFAULTS.direct : Geometry.DEFAULTS.heap;
        }
    }

    private PageStoreAllocators() {
    }

    /**
     * An allocator that serves the threads without an event loop from heaps of their own too, closed with the test.
     *
     * @param mmap where the direct regions come from, or {@code null} for one-segment regions (see
     *             {@link AdaptiveByteBufAllocator})
     */
    static AdaptiveByteBufAllocator newAllocator(AllocatorCloser closer, Ticker ticker, Geometry geometry,
            Function<? super AdaptiveByteBufAllocator, ? extends MmapRegionSource> mmap) {
        return closer.add(new AdaptiveByteBufAllocator(true, true, geometry.direct, geometry.heap, mmap, ticker, null));
    }

    /** The public allocator's configuration with heap segments of three slices and the least direct segments. */
    static AdaptiveByteBufAllocator withSmallSegments() {
        int heapSegment = 3 * SLICE_SIZE_BYTES;
        int directSegment = 2 * 1024 * 1024;
        PageStoreConfig direct = new PageStoreConfig(directSegment, PageStoreConfig.directDefaults().idleDelayNanos,
                128 * 1024 * 1024);
        PageStoreConfig heap = new PageStoreConfig(heapSegment, PageStoreConfig.heapDefaults().idleDelayNanos, 0);
        return new AdaptiveByteBufAllocator(!PlatformDependent.isExplicitNoPreferDirect(), false, direct, heap,
                mmapWhereLinked(), Ticker.systemTicker(), null);
    }

    /** The direct half of {@code alloc}. */
    static AdaptivePoolingAllocator directAllocator(AdaptiveByteBufAllocator alloc) {
        try {
            Field field = AdaptiveByteBufAllocator.class.getDeclaredField("direct");
            field.setAccessible(true);
            return (AdaptivePoolingAllocator) field.get(alloc);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** The mapped regions where mmap(2) works and the property allows them, else one-segment regions. */
    static Function<AdaptiveByteBufAllocator, MmapRegionSource> mmapWhereLinked() {
        if (!PageStoreConfig.MMAP || !LinuxMmapLinker.isAvailable()) {
            return null;
        }
        return MmapRegionSource::new;
    }

    /**
     * An allocator for {@code memory} on the default geometry, closed with the test; skipped where the memory is mapped
     * and the execution does not link mmap(2).
     */
    static AdaptiveByteBufAllocator newAllocator(AllocatorCloser closer, Ticker ticker, Memory memory) {
        if (memory.mapped) {
            assumeTrue(directRegionsAreMapped(), "mmap regions are not linked in this execution");
            return newAllocator(closer, ticker, Geometry.DEFAULTS, mmapWhereLinked());
        }
        return newAllocator(closer, ticker, Geometry.DEFAULTS, null);
    }

    /**
     * Whether a direct {@link AdaptiveByteBufAllocator} cuts its segments from {@code mmap} regions, and so counts
     * their slices as they are committed rather than a region whole: it does where
     * {@code -Dio.netty.allocator.pagestore.mmap} is not false, the defaults have regions and they can be mapped
     * (see its constructor).
     */
    static boolean directRegionsAreMapped() {
        return PageStoreConfig.MMAP && PageStoreConfig.directDefaults().regionSize > 0
                && LinuxMmapLinker.isAvailable();
    }

    /** Steps the clock, running {@code use} on the thread owning the memory, until a day of it gives nothing back. */
    static void useUntilQuiet(AdaptiveByteBufAllocator alloc, MockTicker ticker, Runnable use) {
        long used = used(alloc);
        long quietNanos = 0;
        for (int steps = 0; steps < 1000; steps++) {
            ticker.advance(STEP_NANOS, TimeUnit.NANOSECONDS);
            use.run();
            long after = used(alloc);
            if (after < used) {
                quietNanos = 0;
            } else {
                quietNanos += STEP_NANOS;
                if (quietNanos >= QUIET_NANOS) {
                    return;
                }
            }
            used = after;
        }
        fail("the allocator still gave memory back after 1000 steps");
    }

    /**
     * Buffers of one size class, each released before the next: reach the store's purge and give nothing back to it.
     */
    static Runnable pooledBuffers(AdaptiveByteBufAllocator alloc, boolean direct) {
        return () -> {
            for (int i = 0; i < POOLED_BUFFERS_PER_STEP; i++) {
                (direct ? alloc.directBuffer(POOLED_BUFFER_SIZE) : alloc.heapBuffer(POOLED_BUFFER_SIZE)).release();
            }
        };
    }

    /** A buffer of {@code size} bytes: direct or heap, as {@code memory} is. */
    static ByteBuf allocate(AdaptiveByteBufAllocator alloc, Memory memory, int size) {
        return memory.direct ? alloc.directBuffer(size) : alloc.heapBuffer(size);
    }

    /** {@code count} buffers of a whole segment each, for an allocator with the default segment size. */
    static List<ByteBuf> wholeSegments(AdaptiveByteBufAllocator alloc, Memory memory, int count) {
        List<ByteBuf> buffers = new ArrayList<ByteBuf>();
        for (int i = 0; i < count; i++) {
            buffers.add(allocate(alloc, memory, memory.config().segmentSize));
        }
        return buffers;
    }

    /** The used direct and heap memory together. */
    static long used(AdaptiveByteBufAllocator alloc) {
        return alloc.usedDirectMemory() + alloc.usedHeapMemory();
    }

    /** The used direct or heap memory, as {@code memory} is. */
    static long used(AdaptiveByteBufAllocator alloc, Memory memory) {
        return memory.direct ? alloc.usedDirectMemory() : alloc.usedHeapMemory();
    }

    /**
     * Whether a heap pools a buffer of {@code size} bytes, for a size of at most a segment of the allocator it comes
     * from (above a segment no mode pools it, which this does not check): in low-memory mode only the size classes up
     * to 16896 bytes, so a larger buffer, a whole segment included, is an allocation of its own. With mapped regions
     * low-memory mode also serves the sizes above {@link AdaptivePoolingAllocator#MAX_POOLED_BUF_SIZE} from the
     * store, which this does not report: a test that picks its size with it takes the allocation of its own there, or
     * skips.
     */
    static boolean pooled(int size) {
        return !AdaptivePoolingAllocator.IS_LOW_MEM || size <= LOW_MEM_LARGEST_SIZE_CLASS;
    }

    /** The tests of buffers a heap pools outside low-memory mode only: spans, whole segments, large classes. */
    static void assumePooled(int size) {
        assumeTrue(pooled(size), "low-memory mode does not pool buffers of " + size + " bytes");
    }

    /** The tests that need the heap of the calling thread: none in low-memory mode unless the property keeps them. */
    static void assumeThreadLocalHeaps() {
        assumeTrue(THREAD_LOCAL_HEAPS, "no thread-local heaps in this mode");
    }

    /** Skips where Netty counts no direct memory for a buffer: the counter is off, or Netty cannot free the buffer. */
    static void assumeDirectMemoryCounted() {
        assumeTrue(PlatformDependent.usedDirectMemory() >= 0 && PlatformDependent.canReliabilyFreeDirectBuffers(),
                "Netty does not count direct memory here");
    }

    /** Charges the counter with checked increments until one byte is left, and returns what it charged. */
    static long fillAllButOneByte() {
        long filler = PlatformDependent.maxDirectMemory() - PlatformDependent.usedDirectMemory() - 1;
        assertTrue(filler > 0, "the counter is full already");
        long charged = 0;
        try {
            while (charged < filler) {
                int step = (int) Math.min(filler - charged, Integer.MAX_VALUE);
                PlatformDependent.incrementMemoryCounter(step);
                charged += step;
            }
        } catch (Throwable t) {
            credit(charged);
            throw t;
        }
        return charged;
    }

    /** The buffer, or an {@link AssertionError}: an {@link OutOfMemoryError} would end the whole JUnit run. */
    static ByteBuf allocateOrFail(AdaptiveByteBufAllocator alloc, int size) {
        try {
            return alloc.directBuffer(size);
        } catch (OutOfDirectMemoryError e) {
            throw new AssertionError("the limit refused a charge while the store held free memory", e);
        }
    }

    static void credit(long bytes) {
        for (long left = bytes; left > 0; left -= Integer.MAX_VALUE) {
            PlatformDependent.decrementMemoryCounter((int) Math.min(left, Integer.MAX_VALUE));
        }
    }
}
