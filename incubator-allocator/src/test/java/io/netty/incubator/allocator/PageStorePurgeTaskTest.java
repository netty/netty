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
import io.netty.incubator.allocator.PageStoreAllocators.Geometry;
import io.netty.incubator.allocator.PageStoreAllocators.Memory;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.netty.incubator.allocator.PageStoreAllocators.IDLE_DELAY_NANOS;
import static io.netty.incubator.allocator.PageStoreAllocators.allocate;
import static io.netty.incubator.allocator.PageStoreAllocators.assumePooled;
import static io.netty.incubator.allocator.PageStoreAllocators.assumeThreadLocalHeaps;
import static io.netty.incubator.allocator.PageStoreAllocators.used;
import static io.netty.incubator.allocator.PageStoreAllocators.wholeSegments;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The purge task, on an executor the test runs by hand with the store's clock. The test thread is not a
 * {@code FastThreadLocalThread}: it allocates from the stripes.
 */
class PageStorePurgeTaskTest {
    /** The task's period: the store's check interval, a quarter of the idle delay. */
    static final long CHECK_NANOS = IDLE_DELAY_NANOS / 4;
    /** More runs than any of these needs: a task that does not stop fails instead of hanging. */
    private static final int MAX_RUNS = 1000;

    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();

    private final MockTicker ticker = Ticker.newMockTicker();
    private final ManualExecutor executor = new ManualExecutor(ticker);
    /** Buffers out across steps that can fail. */
    private final List<ByteBuf> held = new ArrayList<ByteBuf>();

    @AfterEach
    void releaseHeld() {
        release(held);
    }

    /** Runs what it was given only when the test says so, and each task once a round; can refuse a task. */
    static final class ManualExecutor implements Executor {
        private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<Runnable>();
        private final MockTicker ticker;
        volatile boolean refuses;
        /** How many tasks it refused. */
        final AtomicInteger refused = new AtomicInteger();

        ManualExecutor(MockTicker ticker) {
            this.ticker = ticker;
        }

        @Override
        public void execute(Runnable task) {
            if (refuses) {
                refused.incrementAndGet();
                throw new RejectedExecutionException("refused on purpose");
            }
            tasks.add(task);
        }

        boolean isScheduled() {
            return !tasks.isEmpty();
        }

        /** Nothing may escape a task. */
        void runNow() {
            for (int left = tasks.size(); left > 0; left--) {
                tasks.poll().run();
            }
        }

        /** One check interval later. */
        void runOnce() {
            runOnce(CHECK_NANOS);
        }

        /** {@code checkNanos} later: for a store with an idle delay of its own. */
        void runOnce(long checkNanos) {
            ticker.advance(checkNanos, TimeUnit.NANOSECONDS);
            runNow();
        }

        void runUntilStopped() {
            for (int runs = 0; isScheduled(); runs++) {
                assertThat(runs).isLessThan(MAX_RUNS);
                runOnce();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Memory.class)
    void oneRunOfTheTaskGivesBackAllThatIsDueAndAFreedSpanStartsItAgain(Memory memory) {
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        assumePooled(memory.config().segmentSize);
        held.addAll(wholeSegments(alloc, memory, 1));
        // the task gives back one segment a step: enough of them that a run of only a few steps fails
        release(wholeSegments(alloc, memory, 24));
        assertThat(executor.isScheduled()).isTrue();

        int shrinkingRuns = 0;
        for (int runs = 0; executor.isScheduled(); runs++) {
            assertThat(runs).isLessThan(MAX_RUNS);
            long before = used(alloc);
            executor.runOnce();
            if (used(alloc) < before) {
                shrinkingRuns++;
            }
        }
        assertThat(used(alloc)).isEqualTo(memory.config().segmentSize);
        assertThat(shrinkingRuns).as("runs of the task that gave memory back").isEqualTo(1);

        release(held);
        assertThat(executor.isScheduled()).isTrue();
        executor.runUntilStopped();
        assertThat(used(alloc)).isZero();
    }

    /**
     * A burst of small buffers, few enough for the stripe to keep their chunks, leaves nothing freed in the store:
     * only the task, releasing the chunks of the stripe's idle size class, frees them. All is back once the whole purge
     * delay a user sets, four times the store's, passed with no allocation, and the task stops. With the default
     * configuration: under the hour of the other tests' delay, a fixed wait of 10 seconds would pass.
     */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void aBurstOnAStripeComesBackWithinThePurgeDelayWithNoAllocation(Memory memory) {
        PageStoreConfig direct = PageStoreConfig.directDefaults();
        AdaptiveByteBufAllocator alloc = newAllocator(memory, direct, PageStoreConfig.heapDefaults());
        for (int i = 0; i < 100; i++) {
            held.add(allocate(alloc, memory, 1024));
        }
        release(held);
        assertThat(used(alloc)).isPositive();
        assertThat(executor.isScheduled()).isTrue();

        long end = ticker.nanoTime() + 4 * direct.idleDelayNanos;
        while (ticker.nanoTime() < end) {
            executor.runOnce(direct.purgeCheckNanos);
        }

        assertThat(used(alloc)).isZero();
        executor.runUntilStopped();
    }

    /** The buffer outlives the sweep that the end of its thread armed: then its release alone arms another. */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void aBufferReleasedLongAfterItsThreadEndedComesBack(Memory memory) throws Exception {
        assumeThreadLocalHeaps();
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        TestThreads.runOnThread(true, () -> held.add(allocate(alloc, memory, 1024)));

        executor.runUntilStopped();
        assertThat(used(alloc)).isPositive();

        release(held);
        executor.runUntilStopped();
        assertThat(used(alloc)).isZero();
    }

    @ParameterizedTest
    @EnumSource(Memory.class)
    void closeWithATaskQueuedStopsIt(Memory memory) {
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        assumePooled(memory.config().segmentSize);
        // left out across the close: its segment is never given back
        held.addAll(wholeSegments(alloc, memory, 1));
        release(wholeSegments(alloc, memory, 1));
        assertThat(executor.isScheduled()).isTrue();

        // on the executor's own thread
        alloc.close();
        executor.runOnce();
        assertThat(executor.isScheduled()).isFalse();

        release(held);
        assertThat(executor.isScheduled()).isFalse();
        alloc.close();
    }

    /**
     * The task's batch is stopped inside the native free of a region: a close on another thread refuses new regions at
     * once but returns only after the batch.
     */
    @Test
    void closeWaitsForARunningBatch() throws Exception {
        AtomicReference<Runnable> onFree = new AtomicReference<Runnable>();
        RuntimeException noMemory = new RuntimeException("no memory on purpose");
        boolean[] refuse = new boolean[1];
        MemorySource hooked = PageStoreCrossThreadTest.hookingFirstFree(() -> onFree.get().run());
        MemorySource memory = (initialCapacity, maxCapacity) -> {
            if (refuse[0]) {
                throw noMemory;
            }
            return hooked.allocate(initialCapacity, maxCapacity);
        };
        PageStoreConfig config = Geometry.DEFAULTS.direct;
        assumePooled(config.segmentSize);
        AdaptivePoolingAllocator alloc =
                new AdaptivePoolingAllocator(memory, true, true, null, config, ticker, executor);
        alloc.allocate(config.segmentSize, config.segmentSize).release();
        // true until the close is seen to wait: a throw in the hook is caught by the task
        boolean[] closedEarly = {true};
        AtomicReference<TestThreads.Started> closing = new AtomicReference<TestThreads.Started>();
        onFree.set(() -> {
            refuse[0] = true;
            TestThreads.Started close = TestThreads.start(false, alloc::close);
            closing.set(close);
            // until the close refuses a new region, or ends
            while (close.thread().isAlive()) {
                try {
                    alloc.allocate(config.segmentSize, config.segmentSize);
                } catch (IllegalStateException closed) {
                    break;
                } catch (RuntimeException e) {
                    assertThat(e).isSameAs(noMemory);
                    Thread.yield();
                }
            }
            closedEarly[0] = !close.thread().isAlive();
        });

        try {
            ticker.advance(IDLE_DELAY_NANOS, TimeUnit.NANOSECONDS);
            executor.runNow();

            assertThat(closing.get()).as("the task freed no region").isNotNull();
            closing.get().join();
            assertThat(closedEarly[0]).isFalse();
            assertThat(alloc.usedMemory()).isZero();
        } finally {
            alloc.close();
        }
    }

    /**
     * The task reads the clock between two steps of a sweep: a close there, with one of two idle segments given back,
     * ends the run.
     */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void closeInTheMiddleOfASweepEndsTheRun(Memory memory) {
        assumeMapped(memory);
        int segment = memory.config().segmentSize;
        assumePooled(segment);
        AtomicReference<AdaptiveByteBufAllocator> toClose = new AtomicReference<AdaptiveByteBufAllocator>();
        int[] readsAfterClose = {-1};
        AdaptiveByteBufAllocator alloc = closer.add(new AdaptiveByteBufAllocator(true, true, Geometry.DEFAULTS.direct,
                Geometry.DEFAULTS.heap, memory.mapped ? PageStoreAllocators.mmapWhereLinked() : null, clockWith(() -> {
                    if (readsAfterClose[0] >= 0) {
                        // ends a run that would not end: the task catches what this throws
                        assertThat(++readsAfterClose[0]).isLessThan(MAX_RUNS);
                    } else if (toClose.get() != null && used(toClose.get()) == segment) {
                        readsAfterClose[0] = 0;
                        toClose.get().close();
                    }
                }), executor));
        release(wholeSegments(alloc, memory, 2));
        toClose.set(alloc);

        ticker.advance(IDLE_DELAY_NANOS, TimeUnit.NANOSECONDS);
        executor.runNow();

        assertThat(readsAfterClose[0]).as("clock reads after the close, -1 if it was not closed")
                .isBetween(0, MAX_RUNS - 1);
        assertThat(used(alloc)).isZero();
    }

    /** The clock of the test, which runs {@code onRead} before each reading. */
    private Ticker clockWith(Runnable onRead) {
        return new Ticker() {
            @Override
            public long initialNanoTime() {
                return ticker.initialNanoTime();
            }

            @Override
            public long nanoTime() {
                onRead.run();
                return ticker.nanoTime();
            }

            @Override
            public void sleep(long delay, TimeUnit unit) throws InterruptedException {
                ticker.sleep(delay, unit);
            }
        };
    }

    /** As while no thread can be started: nothing escapes, and allocations try again, but not each of them. */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void aRefusedTaskIsTriedAgainOnceACheckIntervalHoweverManyAllocationsThereAre(Memory memory) {
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        int segment = memory.config().segmentSize;
        assumePooled(segment);
        executor.refuses = true;
        release(wholeSegments(alloc, memory, 2));
        assertThat(executor.isScheduled()).isFalse();
        // allocations alone, as without a task
        ticker.advance(2 * IDLE_DELAY_NANOS, TimeUnit.NANOSECONDS);
        allocate(alloc, memory, segment).release();
        assertThat(used(alloc)).isEqualTo(segment);
        int refused = executor.refused.get();
        for (int i = 0; i < 100; i++) {
            allocate(alloc, memory, segment).release();
        }
        assertThat(executor.refused.get()).isEqualTo(refused);

        executor.refuses = false;
        ticker.advance(CHECK_NANOS, TimeUnit.NANOSECONDS);
        allocate(alloc, memory, segment).release();
        assertThat(executor.isScheduled()).isTrue();
        executor.runUntilStopped();
        assertThat(used(alloc)).isZero();
    }

    @Test
    void aPurgeThatThrowsInTheTaskEndsTheSweepAndNotTheTask() {
        assumeMapped(Memory.DIRECT_MAPPED);
        HookedRegionSource[] source = new HookedRegionSource[1];
        AdaptiveByteBufAllocator alloc = closer.add(new AdaptiveByteBufAllocator(true, true,
                Geometry.FOUR_SEGMENT_REGIONS.direct, Geometry.FOUR_SEGMENT_REGIONS.heap, a -> {
                    source[0] = new HookedRegionSource(a);
                    return source[0];
                }, ticker, executor));
        int segment = Geometry.FOUR_SEGMENT_REGIONS.direct.segmentSize;
        assumePooled(segment);
        release(wholeSegments(alloc, Memory.DIRECT_MAPPED, 2));
        source[0].failNextPurge(new Error("purge failed on purpose"));

        executor.runUntilStopped();
        assertThat(used(alloc)).isEqualTo(2L * segment);

        allocate(alloc, Memory.DIRECT_MAPPED, segment).release();
        executor.runUntilStopped();
        assertThat(used(alloc)).isZero();
    }

    /** The thread is a daemon with no class loader of its creator, ends by itself, and a later task starts another. */
    @Test
    @Timeout(60)
    void theProductsThreadOutlivesAnErrorAndEndsWithItsLastTask() throws Exception {
        PurgeThread purgeThread = new PurgeThread(1);
        for (int round = 1; round <= 2; round++) {
            CompletableFuture<Thread> ran = new CompletableFuture<Thread>();
            // not from a daemon, as JUnit's threads are: a thread is one if its creator is
            Thread creator = new Thread(() -> purgeThread.execute(() -> {
                purgeThread.execute(() -> ran.complete(Thread.currentThread()));
                throw new Error("thrown on purpose");
            }));
            creator.setDaemon(false);
            creator.start();
            Thread thread = ran.get();
            assertThat(thread.isDaemon()).isTrue();
            assertThat(thread.getContextClassLoader()).isNull();
            thread.join();
        }
    }

    private static void assumeMapped(Memory memory) {
        assumeTrue(!memory.mapped || PageStoreAllocators.directRegionsAreMapped(),
                "mmap regions are not linked in this execution");
    }

    private AdaptiveByteBufAllocator newAllocator(Memory memory) {
        return newAllocator(memory, Geometry.DEFAULTS.direct, Geometry.DEFAULTS.heap);
    }

    private AdaptiveByteBufAllocator newAllocator(Memory memory, PageStoreConfig direct, PageStoreConfig heap) {
        assumeMapped(memory);
        return closer.add(new AdaptiveByteBufAllocator(true, true, direct, heap,
                memory.mapped ? PageStoreAllocators.mmapWhereLinked() : null, ticker, executor));
    }

    private static void release(List<ByteBuf> buffers) {
        for (ByteBuf buf : buffers) {
            assertThat(buf.release()).isTrue();
        }
        buffers.clear();
    }
}
