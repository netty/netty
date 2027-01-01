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
import io.netty.incubator.allocator.PageStoreAllocators.Memory;
import io.netty.util.concurrent.FastThreadLocal;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.CleanableDirectBuffer;
import io.netty.util.internal.PlatformDependent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static io.netty.incubator.allocator.BufferChecks.assertDisjoint;
import static io.netty.incubator.allocator.PageStoreAllocators.allocate;
import static io.netty.incubator.allocator.PageStoreAllocators.assumePooled;
import static io.netty.incubator.allocator.PageStoreAllocators.assumeThreadLocalHeaps;
import static io.netty.incubator.allocator.PageStoreAllocators.newAllocator;
import static io.netty.incubator.allocator.PageStoreAllocators.pooled;
import static io.netty.incubator.allocator.PageStoreAllocators.useUntilQuiet;
import static io.netty.incubator.allocator.PageStoreAllocators.used;
import static io.netty.incubator.allocator.TestThreads.runOnThread;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Buffers released by another thread than the allocating one, and heaps that die with buffers out. */
class PageStoreCrossThreadTest {
    private static final String[] KINDS = {"size class", "span", "segment run"};

    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();
    private final MockTicker ticker = Ticker.newMockTicker();

    /** What a test allocates and from where. */
    static final class Case {
        final Memory memory;
        final boolean threadLocal;
        final int kind;

        Case(Memory memory, boolean threadLocal, int kind) {
            this.memory = memory;
            this.threadLocal = threadLocal;
            this.kind = kind;
        }

        @Override
        public String toString() {
            return memory + ", " + (threadLocal ? "thread-local heap" : "stripe") + ", " + KINDS[kind];
        }
    }

    static Stream<Case> kinds() {
        List<Case> cases = new ArrayList<Case>();
        for (Memory memory : Memory.values()) {
            for (boolean threadLocal : new boolean[] {true, false}) {
                for (int kind = 0; kind < KINDS.length; kind++) {
                    cases.add(new Case(memory, threadLocal, kind));
                }
            }
        }
        return cases.stream();
    }

    static Stream<Case> kindsOnThreadLocalHeaps() {
        return kinds().filter(c -> c.threadLocal);
    }

    /** The buffers of a test that are live, each with a sentinel at both ends. */
    private static final class Live {
        final List<ByteBuf> buffers = new ArrayList<ByteBuf>();
        final List<Long> seeds = new ArrayList<Long>();
        private long next = 1;

        void add(ByteBuf buf) {
            long seed = next++;
            buf.setLong(0, seed).setLong(buf.capacity() - 8, ~seed);
            buffers.add(buf);
            seeds.add(seed);
        }

        void verifyAll() {
            assertDisjoint(buffers);
            for (int i = 0; i < buffers.size(); i++) {
                assertEquals(seeds.get(i).longValue(), buffers.get(i).getLong(0));
                assertEquals(~seeds.get(i), buffers.get(i).getLong(buffers.get(i).capacity() - 8));
            }
        }

        /** Releases the buffers at {@code indices} on the calling thread and forgets them. */
        void release(List<Integer> indices) {
            for (int i = indices.size() - 1; i >= 0; i--) {
                int index = indices.get(i);
                seeds.remove(index);
                buffers.remove(index).release();
            }
        }

        void releaseAll() {
            List<Integer> all = new ArrayList<Integer>();
            for (int i = 0; i < buffers.size(); i++) {
                all.add(i);
            }
            release(all);
        }
    }

    private static int sizeOf(Case c) {
        PageStoreConfig config = c.memory.config();
        return c.kind == 0 ? 1024 : c.kind == 1 ? 3 * config.sliceSize + config.sliceSize / 2 : config.segmentSize + 1;
    }

    /** Buffers another thread released are reused without overlap, and the second batch takes no memory. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kinds")
    void buffersReleasedByAnotherThreadAreReusedWithoutOverlap(Case c) throws Exception {
        if (c.threadLocal) {
            assumeThreadLocalHeaps();
        }
        assumeTrue(c.kind != 1 || pooled(sizeOf(c)), "low-memory mode has no spans");
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, c.memory);
        int size = sizeOf(c);
        int count = Math.max(2, 2 * c.memory.config().segmentSize / size);
        runOnThread(c.threadLocal, () -> {
            Live live = new Live();
            for (int i = 0; i < count; i++) {
                live.add(allocate(alloc, c.memory, size));
            }
            live.verifyAll();
            long used = used(alloc, c.memory);
            List<Integer> everyOther = new ArrayList<Integer>();
            for (int i = 0; i < count; i += 2) {
                everyOther.add(i);
            }
            runOnThread(false, () -> live.release(everyOther));
            for (int i = 0; i < everyOther.size(); i++) {
                live.add(allocate(alloc, c.memory, size));
            }
            live.verifyAll();
            assertEquals(used, used(alloc, c.memory), "the second allocation took memory");
            live.releaseAll();
        });
    }

    /** A heap that dies with buffers out loses nothing: bytes kept, memory reused, the close returns all. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("kindsOnThreadLocalHeaps")
    void aHeapThatDiesWithBuffersOutLosesNothing(Case c) throws Exception {
        assumeThreadLocalHeaps();
        assumeTrue(c.kind != 1 || pooled(sizeOf(c)), "low-memory mode has no spans");
        int size = sizeOf(c);
        int count = Math.max(2, 2 * c.memory.config().segmentSize / size);
        for (boolean afterRemoveAll : new boolean[] {false, true}) {
            AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, c.memory);
            Live live = new Live();
            long[] used = new long[2];
            runOnThread(true, () -> {
                for (int i = 0; i < count; i++) {
                    live.add(allocate(alloc, c.memory, size));
                }
                live.verifyAll();
                used[0] = used(alloc, c.memory);
                if (afterRemoveAll) {
                    FastThreadLocal.removeAll();
                    live.releaseAll();
                }
            });
            live.verifyAll();
            runOnThread(false, live::releaseAll);
            int above = c.memory.config().segmentSize + 1;
            runOnThread(false, () -> useUntilQuiet(alloc, ticker, () -> allocate(alloc, c.memory, above).release()));
            runOnThread(true, () -> {
                Live second = new Live();
                for (int i = 0; i < count; i++) {
                    second.add(allocate(alloc, c.memory, size));
                }
                second.verifyAll();
                used[1] = used(alloc, c.memory);
                second.releaseAll();
            });
            assertEquals(used[0], used[1], "the next heap's round took memory the first one's did not");
            alloc.close();
            assertEquals(0, used(alloc, c.memory), "the close returns everything");
        }
    }

    /** A purge gives an idle region back and is held inside its native free: a new region can still be added. */
    @Test
    @Timeout(60)
    void anotherThreadAllocatesWhileAPurgeIsFreeingARegion() throws Exception {
        int segment = Memory.DIRECT_MALLOC.config().segmentSize;
        assumePooled(segment);
        final CountDownLatch freeing = new CountDownLatch(1);
        final CompletableFuture<Void> mayFree = new CompletableFuture<Void>();
        AdaptivePoolingAllocator alloc = new AdaptivePoolingAllocator(hookingFirstFree(() -> {
            freeing.countDown();
            mayFree.join();
        }), true, true, null, Memory.DIRECT_MALLOC.config(), ticker, null);
        alloc.allocate(segment, segment).release();
        ticker.advance(2 * PageStoreAllocators.IDLE_DELAY_NANOS, TimeUnit.NANOSECONDS);
        // above a segment: an allocation of its own, which runs the due purge
        TestThreads.Started purger = TestThreads.start(false,
                () -> alloc.allocate(segment + 1, segment + 1).release());
        TestThreads.Started other = null;
        try {
            freeing.await();
            other = TestThreads.start(false, () -> alloc.allocate(segment, segment).release());
            // interruptible, for the timeout, unlike Started.join()
            other.thread().join();
        } finally {
            mayFree.complete(null);
            try {
                purger.join();
                if (other != null) {
                    other.join();
                }
            } finally {
                alloc.close();
            }
        }
    }

    /** {@code malloc}'d memory; the native free of the first buffer runs {@code onFree} first. */
    static MemorySource hookingFirstFree(Runnable onFree) {
        AtomicBoolean first = new AtomicBoolean(true);
        return (initialCapacity, maxCapacity) -> {
            CleanableDirectBuffer memory = PlatformDependent.allocateDirect(initialCapacity, true);
            boolean hooked = first.getAndSet(false);
            return Roots.direct(UnpooledByteBufAllocator.DEFAULT, new CleanableDirectBuffer() {
                @Override
                public ByteBuffer buffer() {
                    return memory.buffer();
                }

                @Override
                public void clean() {
                    if (hooked) {
                        onFree.run();
                    }
                    memory.clean();
                }
            }, maxCapacity);
        };
    }
}
