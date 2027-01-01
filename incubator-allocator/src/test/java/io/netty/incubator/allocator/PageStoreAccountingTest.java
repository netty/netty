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
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.incubator.allocator.PageStoreAllocators.Geometry;
import io.netty.incubator.allocator.PageStoreAllocators.Memory;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.CleanableDirectBuffer;
import io.netty.util.internal.PlatformDependent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static io.netty.incubator.allocator.BufferChecks.releaseAll;
import static io.netty.incubator.allocator.PageStoreAllocators.POOLED_BUFFER_SIZE;
import static io.netty.incubator.allocator.PageStoreAllocators.allocate;
import static io.netty.incubator.allocator.PageStoreAllocators.assumePooled;
import static io.netty.incubator.allocator.PageStoreAllocators.assumeThreadLocalHeaps;
import static io.netty.incubator.allocator.PageStoreAllocators.directRegionsAreMapped;
import static io.netty.incubator.allocator.PageStoreAllocators.mmapWhereLinked;
import static io.netty.incubator.allocator.PageStoreAllocators.newAllocator;
import static io.netty.incubator.allocator.PageStoreAllocators.pooled;
import static io.netty.incubator.allocator.PageStoreAllocators.pooledBuffers;
import static io.netty.incubator.allocator.PageStoreAllocators.useUntilQuiet;
import static io.netty.incubator.allocator.PageStoreAllocators.used;
import static io.netty.incubator.allocator.PageStoreAllocators.wholeSegments;
import static io.netty.incubator.allocator.TestThreads.runOnThread;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** What {@code usedDirectMemory()} and {@code usedHeapMemory()} report: live memory, reuse, the purge, the close. */
@Isolated("System.gc() can do nothing while another thread is in a JNI critical section, as when it reads a jar")
class PageStoreAccountingTest {
    /** Buffers a step of {@link #batches} takes: enough for a heap to get to its maintenance, idle check included. */
    private static final int BATCH = 16384;
    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();
    private final MockTicker ticker = Ticker.newMockTicker();

    /** What is used covers every live buffer's capacity, and a second round of the same buffers takes no more. */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void usedMemoryCoversTheLiveBuffersAndAnotherRoundTakesNoMore(Memory kind) {
        int segment = kind.config().segmentSize;
        int[] sizes = {1, 1024, 5 * kind.config().sliceSize, segment, segment + 1};
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, kind);
        List<ByteBuf> live = new ArrayList<ByteBuf>();
        long firstRound = 0;
        try {
            for (int round = 0; round < 2; round++) {
                long capacity = 0;
                for (int size : sizes) {
                    ByteBuf buf = allocate(alloc, kind, size);
                    live.add(buf);
                    capacity += buf.capacity();
                    long used = used(alloc, kind);
                    assertTrue(used >= capacity, "used " + used + " is below the live " + capacity + " bytes");
                }
                long used = used(alloc, kind);
                if (round == 0) {
                    firstRound = used;
                } else {
                    assertTrue(used <= firstRound, "the second round took memory");
                }
                releaseAll(live);
            }
        } finally {
            releaseAll(live);
        }
    }

    // on the default segments: 8 direct buffers of 64 KiB or 4 of 128 KiB fill a 512 KiB chunk, 7 heap buffers of
    // 64 KiB a 448 KiB one
    static Stream<Arguments> exactFits() {
        return Stream.of(
                Arguments.of(Memory.DIRECT_MALLOC, 64 * 1024),
                Arguments.of(Memory.DIRECT_MAPPED, 64 * 1024),
                Arguments.of(Memory.DIRECT_MALLOC, 128 * 1024),
                Arguments.of(Memory.DIRECT_MAPPED, 128 * 1024),
                Arguments.of(Memory.HEAP, 64 * 1024));
    }

    @ParameterizedTest(name = "{0}, buffers of {1}")
    @MethodSource("exactFits")
    void aBlockOfBuffersThatFillTheirChunkExactlyTakesOneBlock(Memory kind, int size) {
        assumePooled(size);
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, kind);
        int block = kind.config().segmentSize;
        List<ByteBuf> live = new ArrayList<ByteBuf>();
        try {
            for (int i = 0; i < block / size; i++) {
                live.add(allocate(alloc, kind, size));
            }
            assertThat(used(alloc, kind))
                    .as("memory used by %d buffers of %d bytes", live.size(), size)
                    .isEqualTo(block);
        } finally {
            releaseAll(live);
        }
    }

    static Stream<Arguments> rounds() {
        List<Arguments> rounds = new ArrayList<Arguments>();
        for (Memory kind : Memory.values()) {
            for (boolean threadLocal : new boolean[] {true, false}) {
                for (boolean remote : new boolean[] {false, true}) {
                    rounds.add(Arguments.of(kind, threadLocal, remote));
                }
            }
        }
        return rounds.stream();
    }

    /** Buffers released by the owner or by another thread are the memory the same round takes again. */
    @ParameterizedTest(name = "{0}, thread-local heap {1}, released by another thread {2}")
    @MethodSource("rounds")
    void aSecondRoundAfterTheReleasesNeedsNoMoreMemory(Memory kind, boolean threadLocal, boolean remote)
            throws Exception {
        if (threadLocal) {
            assumeThreadLocalHeaps();
        }
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, kind);
        int count = 3 * kind.config().segmentSize / 1024;
        long[] firstRound = new long[1];
        runOnThread(threadLocal, () -> {
            List<ByteBuf> live = new ArrayList<ByteBuf>();
            for (int pass = 0; pass < 2; pass++) {
                for (int i = 0; i < count; i++) {
                    live.add(allocate(alloc, kind, 1024));
                }
                long used = used(alloc, kind);
                if (pass == 0) {
                    firstRound[0] = used;
                } else {
                    assertEquals(firstRound[0], used, "the second round took memory");
                }
                if (remote) {
                    runOnThread(false, () -> releaseAll(live));
                } else {
                    releaseAll(live);
                }
            }
        });
        assertEquals(firstRound[0], used(alloc, kind), "the releases changed what is used");
    }

    /** After a purge, the heap arrays that stay reachable are no more than the memory reported as used. */
    @Test
    void purgedHeapMemoryIsLeftToTheCollector() {
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, Memory.HEAP);
        int segment = Memory.HEAP.config().segmentSize;
        List<WeakReference<byte[]>> arrays = writeAndRelease(alloc, 4 * segment);
        long usedAfterTheReleases = alloc.usedHeapMemory();
        useUntilQuiet(alloc, ticker, pooledBuffers(alloc, false));
        long used = alloc.usedHeapMemory();
        assertTrue(used < usedAfterTheReleases, "the purge gave nothing back");
        long reachable = reachableBytes(arrays);
        for (int i = 0; i < 10 && reachable > used; i++) {
            System.gc();
            reachable = reachableBytes(arrays);
        }
        assertThat(reachable).as("bytes of heap arrays still reachable").isLessThanOrEqualTo(used);
    }

    private static long reachableBytes(List<WeakReference<byte[]>> arrays) {
        long bytes = 0;
        for (WeakReference<byte[]> reference : arrays) {
            byte[] array = reference.get();
            if (array != null) {
                bytes += array.length;
            }
        }
        return bytes;
    }

    /** Fills {@code bytes} of heap buffers, releases them and returns their backing arrays, weakly held. */
    private static List<WeakReference<byte[]>> writeAndRelease(AdaptiveByteBufAllocator alloc, int bytes) {
        byte[] content = new byte[8192];
        Map<byte[], Boolean> seen = new IdentityHashMap<byte[], Boolean>();
        List<WeakReference<byte[]>> arrays = new ArrayList<WeakReference<byte[]>>();
        List<ByteBuf> live = new ArrayList<ByteBuf>();
        try {
            for (int written = 0; written < bytes; written += content.length) {
                ByteBuf buf = alloc.heapBuffer(content.length);
                live.add(buf);
                buf.writeBytes(content);
                if (seen.put(buf.array(), Boolean.TRUE) == null) {
                    arrays.add(new WeakReference<byte[]>(buf.array()));
                }
            }
        } finally {
            releaseAll(live);
        }
        return arrays;
    }

    /**
     * A released direct root cleans its memory once, and holds on to neither it nor its {@code ByteBuffer}.
     * Uses the internal {@code Roots}: released direct buffers retained memory that needed garbage collection,
     * causing later allocations to fail.
     */
    @Test
    void aReleasedDirectRootDoesNotKeepItsMemory() {
        AtomicInteger cleaned = new AtomicInteger();
        List<ByteBuf> released = new ArrayList<ByteBuf>();
        WeakReference<ByteBuffer> memory = releaseDirectRoot(released, cleaned);
        assertEquals(1, cleaned.get());
        assertTrue(isCollected(memory), "the released root still holds its memory");
        // this also keeps the released root reachable up to here
        assertEquals(0, released.get(0).refCnt());
    }

    private static WeakReference<ByteBuffer> releaseDirectRoot(List<ByteBuf> released, final AtomicInteger cleaned) {
        final ByteBuffer buffer = ByteBuffer.allocateDirect(64);
        ByteBuf root = Roots.direct(UnpooledByteBufAllocator.DEFAULT, new CleanableDirectBuffer() {
            @Override
            public ByteBuffer buffer() {
                return buffer;
            }

            @Override
            public void clean() {
                cleaned.incrementAndGet();
            }
        }, buffer.capacity());
        root.release();
        released.add(root);
        return new WeakReference<ByteBuffer>(buffer);
    }

    private static boolean isCollected(WeakReference<?> reference) {
        for (int i = 0; i < 10 && reference.get() != null; i++) {
            System.gc();
        }
        return reference.get() == null;
    }

    /** With nothing live, the close gives back everything, and closing again is harmless. */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void closeReturnsEverything(Memory kind) throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, kind);
        List<ByteBuf> live = new ArrayList<ByteBuf>();
        for (int size : new int[] {100, 5000, 300_000, kind.config().segmentSize, kind.config().segmentSize + 1}) {
            live.add(allocate(alloc, kind, size));
        }
        runOnThread(false, () -> live.add(allocate(alloc, kind, 2000)));
        assertTrue(used(alloc, kind) > 0);
        releaseAll(live);
        alloc.close();
        assertEquals(0, alloc.usedDirectMemory());
        assertEquals(0, alloc.usedHeapMemory());
        alloc.close();
        assertEquals(0, alloc.usedDirectMemory());
        assertEquals(0, alloc.usedHeapMemory());
    }

    /**
     * A close with a buffer still live leaves its memory alone, whichever the memory.
     */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void closeWithALiveBufferKeepsItsMemory(Memory kind) {
        // the allocator's cleanup must not unmap memory a live buffer still uses
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, kind);
        ByteBuf live = allocate(alloc, kind, 1024);
        live.setLong(0, 42);
        ByteBuffer view = live.nioBuffer(0, 8);
        alloc.close();
        assertTrue(used(alloc, kind) >= 1024, "the close gave back the memory of a live buffer");
        assertEquals(42, view.getLong(0));
        view.putLong(0, 43);
        assertEquals(43, live.getLong(0));
        live.release();
        alloc.close();
        assertEquals(43, view.getLong(0));
    }

    /** Whole segments released go back after the idle delay and not before, and a live one keeps its bytes. */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void releasedMemoryGoesBackAfterTheIdleDelayAndNotBefore(Memory kind) {
        int segment = kind.config().segmentSize;
        assumePooled(segment);
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, kind);
        ByteBuf live = allocate(alloc, kind, segment);
        live.setLong(0, 1).setLong(segment - 8, -1);
        List<ByteBuf> idle = new ArrayList<ByteBuf>();
        try {
            for (int i = 0; i < 4; i++) {
                idle.add(allocate(alloc, kind, segment));
            }
            long full = used(alloc, kind);
            releaseAll(idle);
            Runnable use = pooledBuffers(alloc, kind.direct);
            for (int i = 0; i < 4; i++) {
                use.run();
            }
            assertEquals(full, used(alloc, kind), "memory was given back before the idle delay");
            useUntilQuiet(alloc, ticker, use);
            long after = used(alloc, kind);
            assertTrue(after < full, "the released memory was never given back");
            assertTrue(after >= segment, "the live buffer's memory was given back");
            assertEquals(1, live.getLong(0));
            assertEquals(-1, live.getLong(segment - 8));
        } finally {
            releaseAll(idle);
            live.release();
        }
    }

    /** What stays committed once many size classes emptied does not grow with the buffers released. */
    @ParameterizedTest(name = "thread-local heap {0}")
    @ValueSource(booleans = {true, false})
    void memoryLeftCommittedAfterManyClassesEmptiedDoesNotGrowWithTheBuffersReleased(boolean threadLocal)
            throws Exception {
        if (threadLocal) {
            assumeThreadLocalHeaps();
        }
        long few = leftCommittedAfterReleasing(threadLocal, 2 * 1024 * 1024);
        long many = leftCommittedAfterReleasing(threadLocal, 8 * 1024 * 1024);
        assertTrue(many <= few, many + " bytes are left after the larger batches, " + few + " after the smaller");
    }

    private long leftCommittedAfterReleasing(boolean threadLocal, int bytes) throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, Memory.DIRECT_MAPPED);
        long[] left = new long[1];
        runOnThread(threadLocal, () -> {
            List<ByteBuf> pinned = new ArrayList<ByteBuf>();
            List<ByteBuf> churned = new ArrayList<ByteBuf>();
            for (int size : new int[] {1024, 4096, 16_896}) {
                for (int i = 0; i < bytes / size; i++) {
                    churned.add(alloc.directBuffer(size));
                }
                pinned.add(churned.remove(churned.size() - 1));
            }
            releaseAll(churned);
            useUntilQuiet(alloc, ticker, pooledBuffers(alloc, true));
            left[0] = alloc.usedDirectMemory();
            releaseAll(pinned);
        });
        alloc.close();
        return left[0];
    }

    /** Memory falls once one size's buffers are released and the clock moves while another size allocates. */
    @ParameterizedTest
    @CsvSource({"DIRECT_MALLOC,true", "DIRECT_MALLOC,false", "HEAP,true", "HEAP,false"})
    void releasingOneSizeAndAllocatingAnotherGivesTheIdleMemoryBack(Memory kind, boolean threadLocal) throws Exception {
        if (threadLocal) {
            assumeThreadLocalHeaps();
        }
        int segment = kind.config().segmentSize;
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, kind);
        runOnThread(threadLocal, () -> {
            List<ByteBuf> idle = new ArrayList<ByteBuf>();
            List<ByteBuf> kept = new ArrayList<ByteBuf>();
            try {
                for (int i = 0; i < 2 * segment / 1024; i++) {
                    idle.add(allocate(alloc, kind, 1024));
                }
                for (int i = 0; i < 2 * segment / POOLED_BUFFER_SIZE; i++) {
                    ByteBuf buf = allocate(alloc, kind, POOLED_BUFFER_SIZE);
                    buf.setLong(0, i + 1).setLong(buf.capacity() - 8, ~(i + 1));
                    kept.add(buf);
                }
                long peak = used(alloc, kind);
                releaseAll(idle);
                Runnable use = pooledBuffers(alloc, kind.direct);
                long after = peak;
                // allocation and clock progress go on until the memory falls; the step ceiling only ends a failure
                for (int steps = 0; after >= peak && steps < 1000; steps++) {
                    ticker.advance(2, TimeUnit.HOURS);
                    use.run();
                    after = used(alloc, kind);
                }
                assertTrue(after < peak, "the idle size's memory was not given back: " + after + " of " + peak);
                for (int i = 0; i < kept.size(); i++) {
                    assertEquals(i + 1, kept.get(i).getLong(0));
                    assertEquals(~(i + 1), kept.get(i).getLong(kept.get(i).capacity() - 8));
                }
            } finally {
                releaseAll(idle);
                releaseAll(kept);
            }
        });
    }

    static Stream<Arguments> kindsAndHeaps() {
        return Stream.of(Memory.values())
                .flatMap(kind -> Stream.of(true, false).map(threadLocal -> Arguments.of(kind, threadLocal)));
    }

    /**
     * A buffer of a size that allocated nothing more while its heap went on allocating another size keeps its
     * contents; released then by its owner, it gives its memory back with the purge, though its heap allocates nothing
     * more.
     */
    @ParameterizedTest(name = "{0}, thread-local heap {1}")
    @MethodSource("kindsAndHeaps")
    void aBufferOfAnIdleSizeGivesItsMemoryBackWhenReleasedLater(Memory kind, boolean threadLocal) throws Exception {
        if (threadLocal) {
            assumeThreadLocalHeaps();
        }
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, kind);
        runOnThread(threadLocal, () -> {
            Runnable batches = batches(alloc, kind.direct);
            // first: the other size's chunk is in place, and stays, before the buffer below takes memory of its own
            batches.run();
            ByteBuf live = bufferInNewMemory(alloc, kind);
            try {
                live.setLong(0, 1).setLong(live.capacity() - 8, -1);
                useUntilQuiet(alloc, ticker, batches);
                Runnable purge = buffersAboveASegment(alloc, kind);
                // a step as those below, so the reference counts what each of them leaves
                ticker.advance(2, TimeUnit.HOURS);
                purge.run();
                long held = used(alloc, kind);
                assertEquals(1, live.getLong(0));
                assertEquals(-1, live.getLong(live.capacity() - 8));
                live.release();
                live = null;
                useUntilQuiet(alloc, ticker, purge);
                assertThat(used(alloc, kind))
                        .as("memory used once the idle size's buffer was released")
                        .isLessThan(held);
            } finally {
                if (live != null) {
                    live.release();
                }
            }
        });
    }

    /**
     * A size that goes on allocating keeps the memory its released buffers took while its heap looks for idle sizes:
     * the memory used with its buffers out stays used.
     */
    @ParameterizedTest(name = "thread-local heap {0}")
    @ValueSource(booleans = {true, false})
    void anActiveSizeKeepsReleasedMemory(boolean threadLocal) throws Exception {
        if (threadLocal) {
            assumeThreadLocalHeaps();
        }
        // mapped regions purge slice by slice, so one size's chunks are what used memory loses
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, Memory.DIRECT_MAPPED);
        runOnThread(threadLocal, () -> {
            Runnable batches = batches(alloc, true);
            batches.run();
            long withBuffersOut = emptyChunksOf1KiB(alloc);
            useUntilQuiet(alloc, ticker, () -> {
                alloc.directBuffer(1024).release();
                batches.run();
            });
            assertThat(alloc.usedDirectMemory())
                    .as("memory used once the size in use went quiet, of %d with its buffers out", withBuffersOut)
                    .isGreaterThanOrEqualTo(withBuffersOut);
        });
    }

    /**
     * A size that allocates nothing more once its buffers are released gives back the memory they took, while its heap
     * allocates another size.
     */
    @ParameterizedTest(name = "thread-local heap {0}")
    @ValueSource(booleans = {true, false})
    void anIdleSizeReturnsReleasedMemory(boolean threadLocal) throws Exception {
        if (threadLocal) {
            assumeThreadLocalHeaps();
        }
        // mapped regions purge slice by slice, so one size's chunks are what used memory loses
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, Memory.DIRECT_MAPPED);
        runOnThread(threadLocal, () -> {
            Runnable batches = batches(alloc, true);
            batches.run();
            long before = alloc.usedDirectMemory();
            long withBuffersOut = emptyChunksOf1KiB(alloc);
            useUntilQuiet(alloc, ticker, batches);
            assertThat(alloc.usedDirectMemory())
                    .as("memory used once the idle size went quiet, at most the %d before its buffers (%d with them"
                            + " out)", before, withBuffersOut)
                    .isLessThanOrEqualTo(before);
        });
    }

    /**
     * Another thread releases every buffer of a size gone idle on a thread-local heap; the heap then allocates only
     * another size, which applies those releases while no idle check is due. The purge returns all the memory the
     * buffers took, though the idle size allocates nothing more and its heap checks it no more.
     */
    @Test
    void idleMemoryReturnsAfterRemoteRelease() throws Exception {
        assumeThreadLocalHeaps();
        // mapped regions purge slice by slice, so one size's chunks are what used memory loses
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, Memory.DIRECT_MAPPED);
        runOnThread(true, () -> {
            Runnable batches = batches(alloc, true);
            batches.run();
            List<ByteBuf> buffers = new ArrayList<ByteBuf>();
            try {
                long before = alloc.usedDirectMemory();
                // a quarter MiB: several chunks, each with buffers out
                for (int i = 0; i < 256; i++) {
                    buffers.add(alloc.directBuffer(1024));
                }
                long took = alloc.usedDirectMemory() - before;
                assertThat(took).as("memory the buffers took").isPositive();
                useUntilQuiet(alloc, ticker, batches);
                Runnable purge = buffersAboveASegment(alloc, Memory.DIRECT_MAPPED);
                // a step as those of useUntilQuiet, and its idle check: none is due when the releases apply
                ticker.advance(2, TimeUnit.HOURS);
                purge.run();
                batches.run();
                long withBuffersOut = alloc.usedDirectMemory();
                runOnThread(false, () -> releaseAll(buffers));
                batches.run();
                useUntilQuiet(alloc, ticker, purge);
                assertThat(alloc.usedDirectMemory())
                        .as("memory used once another thread released the idle size's buffers: the %d with them out,"
                                + " less the %d they took", withBuffersOut, took)
                        .isLessThanOrEqualTo(withBuffersOut - took);
            } finally {
                releaseAll(buffers);
            }
        });
    }

    /**
     * Another thread released every buffer of a size gone idle on a thread-local heap; then the size allocates again
     * on its owner thread. The memory its buffers took stays used for it. Guards against applying the other thread's
     * releases before the size is active again. Which allocation of a size applies them is not observable, so the size
     * first allocates and releases none to seven chunks' worth of buffers, one at a time, which moves where its next
     * allocation falls among them. Two chunks' worth less one are then out; a chunk's buffers are taken from the memory
     * the first 1 KiB buffer took. The eight cases cover an interval of up to nine chunks between two applications; the
     * default is four.
     */
    @ParameterizedTest(name = "after {0} chunks of buffers one at a time")
    @ValueSource(ints = {0, 1, 2, 3, 4, 5, 6, 7})
    void aReactivatedSizeKeepsRemotelyReleasedMemory(int earlierChunks) throws Exception {
        assumeThreadLocalHeaps();
        // mapped regions purge slice by slice, so one size's chunks are what used memory loses
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, Memory.DIRECT_MAPPED);
        runOnThread(true, () -> {
            Runnable batches = batches(alloc, true);
            batches.run();
            List<ByteBuf> buffers = new ArrayList<ByteBuf>();
            try {
                long before = alloc.usedDirectMemory();
                buffers.add(alloc.directBuffer(1024));
                long perChunk = (alloc.usedDirectMemory() - before) / 1024;
                assertThat(perChunk).as("buffers per chunk, from the memory the first one took").isPositive();
                for (long i = 0; i < earlierChunks * perChunk; i++) {
                    alloc.directBuffer(1024).release();
                }
                while (buffers.size() < 2 * perChunk - 1) {
                    buffers.add(alloc.directBuffer(1024));
                }
                useUntilQuiet(alloc, ticker, batches);
                Runnable purge = buffersAboveASegment(alloc, Memory.DIRECT_MAPPED);
                // a step as those below, so the reference counts what each of them leaves
                ticker.advance(2, TimeUnit.HOURS);
                purge.run();
                long withBuffersOut = alloc.usedDirectMemory();
                runOnThread(false, () -> releaseAll(buffers));
                alloc.directBuffer(1024).release();
                useUntilQuiet(alloc, ticker, purge);
                assertThat(alloc.usedDirectMemory())
                        .as("memory used once the size allocated again, of %d with its buffers out", withBuffersOut)
                        .isGreaterThanOrEqualTo(withBuffersOut);
            } finally {
                releaseAll(buffers);
            }
        });
    }

    /**
     * A quarter MiB of buffers of 1 KiB, allocated, then released: chunks of that size, emptied. Returns the
     * memory used while the buffers were out.
     */
    private static long emptyChunksOf1KiB(AdaptiveByteBufAllocator alloc) {
        List<ByteBuf> buffers = new ArrayList<ByteBuf>();
        try {
            for (int i = 0; i < 256; i++) {
                buffers.add(alloc.directBuffer(1024));
            }
            return alloc.usedDirectMemory();
        } finally {
            releaseAll(buffers);
        }
    }

    /**
     * A 1 KiB buffer whose chunk took memory no chunk held before: the first of a run of such buffers that
     * made the used memory grow (a slice in mapped memory, a segment otherwise). The others are released.
     */
    private static ByteBuf bufferInNewMemory(AdaptiveByteBufAllocator alloc, Memory kind) {
        long before = used(alloc, kind);
        List<ByteBuf> earlier = new ArrayList<ByteBuf>();
        try {
            for (int i = 0; i <= kind.config().segmentSize / 1024; i++) {
                ByteBuf buf = allocate(alloc, kind, 1024);
                if (used(alloc, kind) > before) {
                    return buf;
                }
                earlier.add(buf);
            }
            throw new AssertionError("a segment's worth of buffers took no memory");
        } finally {
            releaseAll(earlier);
        }
    }

    /**
     * {@link #BATCH} buffers of {@link PageStoreAllocators#POOLED_BUFFER_SIZE}, each released before the next: they
     * keep one chunk of that size, and their allocations advance their heap's maintenance, idle check included at every
     * step that moved the clock.
     */
    private static Runnable batches(AdaptiveByteBufAllocator alloc, boolean direct) {
        return () -> {
            for (int i = 0; i < BATCH; i++) {
                (direct ? alloc.directBuffer(POOLED_BUFFER_SIZE) : alloc.heapBuffer(POOLED_BUFFER_SIZE)).release();
            }
        };
    }

    /**
     * A buffer above a segment, allocated and released: it passes through no heap and runs the store's purge. In
     * mapped memory its segments stay committed until the next one purges them, so they count after every step.
     */
    private static Runnable buffersAboveASegment(AdaptiveByteBufAllocator alloc, Memory kind) {
        int size = kind.config().segmentSize + 1;
        return () -> allocate(alloc, kind, size).release();
    }

    /** A purge that fails at a release does not throw: the memory stays counted and is not charged twice. */
    @Test
    void aFailedPurgeAtReleaseIsNotThrownAndKeepsTheMemoryCounted() {
        assumeTrue(directRegionsAreMapped(), "mmap regions are not linked in this execution");
        HookedRegionSource[] source = new HookedRegionSource[1];
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, Geometry.TWO_MIB_SEGMENTS, a -> {
            source[0] = new HookedRegionSource(a);
            return source[0];
        });
        int size = Geometry.TWO_MIB_SEGMENTS.direct.regionSize;
        ByteBuf buf = alloc.directBuffer(size);
        long held = alloc.usedDirectMemory();
        source[0].failNextPurge();
        buf.release();
        assertEquals(held, alloc.usedDirectMemory(), "memory that was not given back is still in use");
        ByteBuf again = alloc.directBuffer(size);
        try {
            assertEquals(held, alloc.usedDirectMemory(), "charged twice");
            again.setLong(0, 3).setLong(size - 8, -3);
            assertEquals(3, again.getLong(0));
            assertEquals(-3, again.getLong(size - 8));
        } finally {
            again.release();
        }
        assertEquals(0, alloc.usedDirectMemory());
    }

    /**
     * Buffers of three chunk sizes outlive the thread of their heap: they read, write and release from another thread,
     * and one more free later their memory is back. Eight such rounds before a sweep stay within eight segments. So do
     * eight that each leave a buffer out, and the chunks of later rounds still come back.
     */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void buffersOutliveTheThreadOfTheirHeap(Memory kind) throws Exception {
        assumeThreadLocalHeaps();
        int segment = kind.config().segmentSize;
        assumePooled(segment);
        AdaptiveByteBufAllocator alloc = newAllocatorToMaintain(kind);
        for (int round = 0; round < 8; round++) {
            List<ByteBuf> buffers = buffersOfAnEndedThread(alloc, kind);
            runOnThread(false, () -> {
                try {
                    for (ByteBuf buf : buffers) {
                        assertEquals(1, buf.getLong(0));
                        assertEquals(2, buf.setLong(0, 2).getLong(0));
                    }
                } finally {
                    for (ByteBuf buf : buffers) {
                        assertTrue(buf.release());
                    }
                }
            });
        }
        assertTrue(used(alloc, kind) <= 8L * segment, "the ended threads' chunks held more than eight segments");
        giveBackAfterOneMoreFree(alloc, kind);
        assertEquals(0, used(alloc, kind));

        List<ByteBuf> kept = new ArrayList<ByteBuf>();
        try {
            for (int round = 0; round < 8; round++) {
                List<ByteBuf> buffers = buffersOfAnEndedThread(alloc, kind);
                kept.add(buffers.remove(0));
                releaseAll(buffers);
            }
            long before = used(alloc, kind);
            giveBackAfterOneMoreFree(alloc, kind);
            long level = used(alloc, kind);
            assertTrue(level < before, "a buffer left out kept the other chunks of its heap");
            // the sweep has met the chunks left out: those of heaps closed from here on come after them
            for (int round = 0; round < 8; round++) {
                releaseAll(buffersOfAnEndedThread(alloc, kind));
            }
            giveBackAfterOneMoreFree(alloc, kind);
            assertEquals(level, used(alloc, kind), "a buffer left out kept later chunks from coming back");
        } finally {
            releaseAll(kept);
        }
        giveBackAfterOneMoreFree(alloc, kind);
        assertEquals(0, used(alloc, kind));
    }

    /** A buffer of each of three sizes, on the heap of a thread that ended. */
    private static List<ByteBuf> buffersOfAnEndedThread(AdaptiveByteBufAllocator alloc, Memory kind) throws Exception {
        List<ByteBuf> buffers = new ArrayList<ByteBuf>();
        runOnThread(true, () -> {
            for (int size : new int[] {1024, 16 * 1024, 128 * 1024}) {
                buffers.add(allocate(alloc, kind, size).setLong(0, 1));
            }
        });
        return buffers;
    }

    /** A free arms the purge, and two idle delays pass: enough for a sweep to meet what closed heaps left. */
    private void giveBackAfterOneMoreFree(AdaptiveByteBufAllocator alloc, Memory kind) {
        int segment = kind.config().segmentSize;
        allocate(alloc, kind, segment).release();
        passIdleDelay(alloc, kind);
        passIdleDelay(alloc, kind);
    }

    private void passIdleDelay(AdaptiveByteBufAllocator alloc, Memory kind) {
        ticker.advance(PageStoreAllocators.IDLE_DELAY_NANOS, TimeUnit.NANOSECONDS);
        finishSweep(alloc, kind);
    }

    /** More allocations, with no wait between them, than a test here has segments: a due sweep gets to its end. */
    private static void finishSweep(AdaptiveByteBufAllocator alloc, Memory kind) {
        for (int i = 0; i < 16; i++) {
            maintain(alloc, kind);
        }
    }

    /**
     * One allocation of memory of its own, released at once: if a purge is due, it gives back memory of one segment at
     * most. It leaves the store as it was.
     */
    private static void maintain(AdaptiveByteBufAllocator alloc, Memory kind) {
        int size = aboveTheStore(kind);
        allocate(alloc, kind, size).release();
    }

    /** Above what the store serves: a region where regions are mapped, else a segment. */
    private static int aboveTheStore(Memory kind) {
        return (kind.mapped ? Geometry.FOUR_SEGMENT_REGIONS.direct.regionSize : kind.config().segmentSize) + 1;
    }

    /** An allocator for {@code memory}, with mapped regions small enough that {@link #maintain} stays cheap. */
    private AdaptiveByteBufAllocator newAllocatorToMaintain(Memory memory) {
        if (!memory.mapped) {
            return newAllocator(closer, ticker, memory);
        }
        assumeTrue(directRegionsAreMapped(), "mmap regions are not linked in this execution");
        return newAllocator(closer, ticker, Geometry.FOUR_SEGMENT_REGIONS, mmapWhereLinked());
    }

    /**
     * A freed burst of more than one allocation gives back goes over several, with no wait between them; a segment
     * freed meanwhile, behind them, goes after one more idle delay.
     */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void allocationsGiveALargeBurstBackOverSeveralCalls(Memory kind) {
        int segment = kind.config().segmentSize;
        assumePooled(segment);
        AdaptiveByteBufAllocator alloc = newAllocatorToMaintain(kind);
        List<ByteBuf> burst = wholeSegments(alloc, kind, 8);
        ByteBuf held = burst.remove(0);
        releaseAll(burst);
        ticker.advance(PageStoreAllocators.IDLE_DELAY_NANOS, TimeUnit.NANOSECONDS);
        maintain(alloc, kind);
        long afterOne = used(alloc, kind);
        held.release();
        assertEquals(7L * segment, afterOne, "one allocation gives one of the seven idle segments back");
        finishSweep(alloc, kind);
        assertEquals(segment, used(alloc, kind));
        passIdleDelay(alloc, kind);
        assertEquals(0, used(alloc, kind), "the segment freed during the sweep was forgotten");
    }

    /**
     * A burst allocated again before the idle delay takes the memory it left. Freed once more, it is still young when
     * the purge comes due, and goes an idle delay after that free.
     */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void aBurstThatComesBackBeforeTheIdleDelayReusesItsMemory(Memory kind) {
        assumePooled(kind.config().segmentSize);
        AdaptiveByteBufAllocator alloc = newAllocatorToMaintain(kind);
        List<ByteBuf> burst = wholeSegments(alloc, kind, 4);
        long full = used(alloc, kind);
        releaseAll(burst);
        ticker.advance(PageStoreAllocators.IDLE_DELAY_NANOS / 2, TimeUnit.NANOSECONDS);
        maintain(alloc, kind);
        assertEquals(full, used(alloc, kind), "given back before the idle delay");
        burst = wholeSegments(alloc, kind, 4);
        long again = used(alloc, kind);
        releaseAll(burst);
        assertEquals(full, again);
        ticker.advance(PageStoreAllocators.IDLE_DELAY_NANOS / 2, TimeUnit.NANOSECONDS);
        maintain(alloc, kind);
        assertEquals(full, used(alloc, kind), "given back before its own idle delay");
        ticker.advance(PageStoreAllocators.IDLE_DELAY_NANOS / 2, TimeUnit.NANOSECONDS);
        finishSweep(alloc, kind);
        assertEquals(0, used(alloc, kind), "memory found too young was forgotten");
    }

    /** Small holes between buffers in use: each one goes back, but not those of two segments with one allocation. */
    @Test
    void everySmallHoleOfASegmentGoesBack() {
        int size = Memory.DIRECT_MAPPED.config().segmentSize / 16;
        assumePooled(size);
        AdaptiveByteBufAllocator alloc = newAllocatorToMaintain(Memory.DIRECT_MAPPED);
        List<ByteBuf> held = new ArrayList<ByteBuf>();
        List<ByteBuf> holes = new ArrayList<ByteBuf>();
        try {
            for (int i = 0; i < 16; i++) {
                holes.add(alloc.directBuffer(size));
                held.add(alloc.directBuffer(size));
            }
            long level = alloc.usedDirectMemory() - 16L * size;
            releaseAll(holes);
            ticker.advance(PageStoreAllocators.IDLE_DELAY_NANOS, TimeUnit.NANOSECONDS);
            maintain(alloc, Memory.DIRECT_MAPPED);
            assertTrue(alloc.usedDirectMemory() > level, "one allocation gave every hole back");
            finishSweep(alloc, Memory.DIRECT_MAPPED);
            assertEquals(level, alloc.usedDirectMemory());
        } finally {
            releaseAll(holes);
            releaseAll(held);
        }
    }

    /** The sweep goes on past a purge call that failed, and does not try it again before something is freed. */
    @Test
    void aFailedPurgeCallIsNotRetriedAndTheSweepGoesOn() {
        assumeTrue(directRegionsAreMapped(), "mmap regions are not linked in this execution");
        int segment = Memory.DIRECT_MAPPED.config().segmentSize;
        assumePooled(segment);
        HookedRegionSource[] source = new HookedRegionSource[1];
        AdaptiveByteBufAllocator alloc = newHookedAllocator(source);
        AtomicInteger calls = new AtomicInteger();
        source[0].onPurge(calls::incrementAndGet);
        releaseAll(wholeSegments(alloc, Memory.DIRECT_MAPPED, 2));
        source[0].failNextPurge();
        for (int i = 0; i < 3; i++) {
            passIdleDelay(alloc, Memory.DIRECT_MAPPED);
            assertEquals(segment, alloc.usedDirectMemory(), "not the failed segment alone");
            assertEquals(2, calls.get(), "a purge call with nothing freed since the last");
        }
        alloc.directBuffer(segment).release();
        passIdleDelay(alloc, Memory.DIRECT_MAPPED);
        assertEquals(0, alloc.usedDirectMemory());
    }

    /**
     * An {@link Error} from a purge call ends the sweep: the rest waits for one more free. It reaches the allocation
     * that made the call, a growing buffer's included, unless a stripe made the call after its unlock.
     */
    @ParameterizedTest(name = "growing a buffer {0}")
    @ValueSource(booleans = {false, true})
    void aPurgeThatThrowsEndsTheSweepAndLosesNothing(boolean growing) {
        assumeTrue(directRegionsAreMapped(), "mmap regions are not linked in this execution");
        int segment = Memory.DIRECT_MAPPED.config().segmentSize;
        assumePooled(segment);
        HookedRegionSource[] source = new HookedRegionSource[1];
        AdaptiveByteBufAllocator alloc = newHookedAllocator(source);
        ByteBuf small = alloc.directBuffer(1024).setLong(0, 7);
        try {
            long level = alloc.usedDirectMemory();
            releaseAll(wholeSegments(alloc, Memory.DIRECT_MAPPED, 2));
            Error failure = new Error("purge failed on purpose");
            source[0].failNextPurge(failure);
            ticker.advance(2 * PageStoreAllocators.IDLE_DELAY_NANOS, TimeUnit.NANOSECONDS);
            assertSame(failure, assertThrows(Error.class, () -> {
                if (growing) {
                    small.capacity(aboveTheStore(Memory.DIRECT_MAPPED));
                } else {
                    maintain(alloc, Memory.DIRECT_MAPPED);
                }
            }));
            assertEquals(1024, small.capacity());
            assertEquals(7, small.getLong(0));
            for (int i = 0; i < 3; i++) {
                passIdleDelay(alloc, Memory.DIRECT_MAPPED);
            }
            assertEquals(level + 2L * segment, alloc.usedDirectMemory(), "the sweep went on");
            alloc.directBuffer(segment).release();
            passIdleDelay(alloc, Memory.DIRECT_MAPPED);
            assertEquals(level, alloc.usedDirectMemory());
        } finally {
            assertTrue(small.release());
        }
    }

    private AdaptiveByteBufAllocator newHookedAllocator(HookedRegionSource[] source) {
        return newAllocator(closer, ticker, Geometry.FOUR_SEGMENT_REGIONS, a -> {
            source[0] = new HookedRegionSource(a);
            return source[0];
        });
    }

    static Stream<Arguments> roundsWithOneMoreOrNot() {
        return rounds().flatMap(round -> Stream.of(false, true)
                .map(oneMore -> Arguments.of(round.get()[0], round.get()[1], round.get()[2], oneMore)));
    }

    /**
     * A segment of one size's buffers, allocated chunk after chunk; two of the last chunk's come back, one more buffer
     * is allocated or not, then the rest of the last chunk's come back, by the owner or by another thread. A buffer of
     * another size with chunks as long then takes no new memory: a heap keeps an emptied chunk only beside few others
     * of its size, and the segment's other seven or eight chunks are in use. Buffers another thread returns to a
     * thread's own heap wait there until that allocation processes them, before it takes memory. Guards against keeping
     * the emptied chunk current, and against dropping its ran-out mark once it serves again.
     */
    @ParameterizedTest(name = "{0}, thread-local heap {1}, released by another thread {2}, one more allocated {3}")
    @MethodSource("roundsWithOneMoreOrNot")
    void releasedBuffersAllowAnotherSizeWithoutAdditionalMemory(final Memory kind, boolean threadLocal,
            final boolean remote, final boolean oneMore) throws Exception {
        FilledChunks.checkConfiguration(kind);
        if (threadLocal) {
            assumeThreadLocalHeaps();
        }
        final AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, kind);
        runOnThread(threadLocal, () -> {
            try (FilledChunks chunks = new FilledChunks(alloc, kind)) {
                chunks.fillSegment();
                assertEquals(kind.config().segmentSize, used(alloc, kind), "memory used by a segment of buffers");
                chunks.releaseTheLastChunk(oneMore, remote);
                assertEquals(0, chunks.memoryTakenByAnotherSize(), "new memory of a buffer of another size");
            }
        });
    }

    /**
     * Buffers of one size on the calling thread's heap, as many as fill a default segment, allocated chunk after chunk:
     * 4 direct buffers of 128 KiB fill a 512 KiB chunk and 8 chunks a 4 MiB segment; 7 heap buffers of 64 KiB fill a
     * 448 KiB chunk and 9 chunks a 4032 KiB segment (as in {@link #exactFits}). 96 KiB direct and 48 KiB heap buffers
     * are of another size class whose chunks are as long. A buffer stays here until its release returned; the close
     * releases those still out.
     */
    private static final class FilledChunks implements AutoCloseable {
        private final AdaptiveByteBufAllocator alloc;
        private final Memory memory;
        private final int size;
        private final int perChunk;
        private final int chunksPerSegment;
        /** A size of another class whose chunks are as long. */
        private final int sameLength;
        /** The last chunk's buffers still out. */
        private final List<ByteBuf> last = new ArrayList<ByteBuf>();
        /** Every other buffer still out. */
        private final List<ByteBuf> others = new ArrayList<ByteBuf>();

        FilledChunks(AdaptiveByteBufAllocator alloc, Memory memory) {
            this.alloc = alloc;
            this.memory = memory;
            size = size(memory);
            perChunk = memory.direct ? 4 : 7;
            chunksPerSegment = memory.direct ? 8 : 9;
            sameLength = memory.direct ? 96 * 1024 : 48 * 1024;
        }

        private static int size(Memory memory) {
            return memory.direct ? 128 * 1024 : 64 * 1024;
        }

        /**
         * Fails where the counts above do not hold: a size the heaps do not pool, or segments not the default. Only an
         * execution that runs in low-memory mode on purpose skips instead, as neither holds there.
         */
        static void checkConfiguration(Memory memory) {
            int segment = memory.config().segmentSize;
            if (pooled(size(memory)) && segment == (memory.direct ? 4096 : 4032) * 1024) {
                return;
            }
            String why = "sized for the default segments, 4 MiB direct and 4032 KiB heap, with buffers of "
                    + size(memory) + " bytes pooled; here segments are of " + segment + " bytes, low-memory mode is "
                    + AdaptivePoolingAllocator.IS_LOW_MEM + ", the max heap " + Runtime.getRuntime().maxMemory()
                    + " bytes";
            assumeFalse(Boolean.getBoolean("pagestore.test.lowMemoryExecution"), why);
            fail(why + ": only an execution with -Dpagestore.test.lowMemoryExecution=true may skip it");
        }

        /** Fills the segment, chunk after chunk: the last chunk filled has no slot left. */
        void fillSegment() {
            for (int i = 0; i < (chunksPerSegment - 1) * perChunk; i++) {
                others.add(allocate(alloc, memory, size));
            }
            for (int i = 0; i < perChunk; i++) {
                last.add(allocate(alloc, memory, size));
            }
        }

        /**
         * Two of the last chunk's buffers come back, one buffer more is allocated if {@code oneMore}, then the rest of
         * the last chunk's come back; each release on another thread if {@code remote}.
         */
        void releaseTheLastChunk(boolean oneMore, boolean remote) throws Exception {
            release(2, remote);
            if (oneMore) {
                last.add(allocate(alloc, memory, size));
            }
            release(last.size(), remote);
        }

        /** Releases the first {@code count} of {@link #last}; each leaves the list once its release returned. */
        private void release(final int count, boolean remote) throws Exception {
            TestThreads.Body releases = () -> {
                for (int i = 0; i < count; i++) {
                    last.get(0).release();
                    last.remove(0);
                }
            };
            if (remote) {
                runOnThread(false, releases);
            } else {
                releases.run();
            }
        }

        /** The new memory one buffer of {@link #sameLength} takes, which stays out until the close. */
        long memoryTakenByAnotherSize() {
            long before = used(alloc, memory);
            others.add(allocate(alloc, memory, sameLength));
            return used(alloc, memory) - before;
        }

        /** Releases every buffer still out, each tried even if another throws; the first failure is rethrown. */
        @Override
        public void close() {
            List<ByteBuf> out = new ArrayList<ByteBuf>(others);
            out.addAll(last);
            others.clear();
            last.clear();
            Throwable failure = null;
            for (ByteBuf buf : out) {
                try {
                    buf.release();
                } catch (Throwable t) {
                    if (failure == null) {
                        failure = t;
                    } else {
                        failure.addSuppressed(t);
                    }
                }
            }
            if (failure != null) {
                PlatformDependent.throwException(failure);
            }
        }
    }
}
