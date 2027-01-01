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
import io.netty.util.concurrent.DefaultEventExecutor;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.FastThreadLocalThread;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.SingleThreadEventExecutor;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.ThreadExecutorMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static io.netty.incubator.allocator.BufferChecks.releaseAll;
import static io.netty.incubator.allocator.PageStoreAllocators.allocate;
import static io.netty.incubator.allocator.PageStoreAllocators.assumeThreadLocalHeaps;
import static io.netty.incubator.allocator.PageStoreAllocators.used;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What the purge task does for the heaps of event loops: it asks each loop to clean up its own. The test thread runs
 * the task by hand on a manual clock.
 */
// every wait is for a latch or a task: the timeout ends a test whose loop never runs one
@Timeout(60)
class PageStoreLoopCleanupTest {
    /** Task runs, a quarter of the idle delay each: enough for a heap to go idle and the store to purge. */
    private static final int IDLE_RUNS = 40;
    private static final int[] SIZES = {1024, 16 * 1024, 128 * 1024};

    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();

    private final MockTicker ticker = Ticker.newMockTicker();
    private final PageStorePurgeTaskTest.ManualExecutor executor = new PageStorePurgeTaskTest.ManualExecutor(ticker);
    private final List<EventExecutor> loops = new ArrayList<EventExecutor>();
    /** Buffers out across steps that can fail. */
    private final List<ByteBuf> held = new ArrayList<ByteBuf>();

    @BeforeEach
    void needsHeapsOfTheirOwn() {
        assumeThreadLocalHeaps();
    }

    @AfterEach
    void shutDown() {
        try {
            releaseAll(held);
        } finally {
            for (EventExecutor loop : loops) {
                shutDown(loop);
            }
        }
    }

    /** Counts the tasks given to it; refuses the next one once {@link #refuseNext} is set. */
    private static final class ObservedLoop extends SingleThreadEventExecutor {
        final AtomicBoolean refuseNext = new AtomicBoolean();
        final AtomicInteger given = new AtomicInteger();

        ObservedLoop() {
            super(null, new DefaultThreadFactory(ObservedLoop.class), true);
        }

        @Override
        protected void run() {
            do {
                Runnable task = takeTask();
                if (task != null) {
                    runTask(task);
                    updateLastExecutionTime();
                }
            } while (!confirmShutdown());
        }

        @Override
        public void execute(Runnable task) {
            given.incrementAndGet();
            if (refuseNext.getAndSet(false)) {
                throw new RejectedExecutionException("refused on purpose");
            }
            super.execute(task);
        }
    }

    @ParameterizedTest
    @EnumSource(Memory.class)
    void silentLoopsGiveBackWhatAnotherThreadReleases(Memory memory) throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        EventExecutor first = newLoop();
        EventExecutor second = newLoop();

        // released while the loops are still due a cleanup
        allocateOn(first, alloc, memory, 64, SIZES);
        allocateOn(second, alloc, memory, 64, SIZES);
        releaseAll(held);
        idle();
        assertThat(used(alloc)).isZero();

        // released long after the loops had nothing left to clean up: only the release can bring the cleanup back
        allocateOn(first, alloc, memory, 64, SIZES);
        allocateOn(second, alloc, memory, 64, SIZES);
        idle();
        assertThat(used(alloc)).isPositive();
        releaseAll(held);
        idle();
        assertThat(used(alloc)).isZero();
    }

    @ParameterizedTest
    @EnumSource(Memory.class)
    void aLoopThatAllocatesAgainAfterIdlingIsCleanedUpAgain(Memory memory) throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        EventExecutor loop = newLoop();
        for (int round = 1; round <= 2; round++) {
            allocateAndReleaseOn(loop, alloc, memory);
            assertThat(used(alloc)).isPositive();
            idle();
            assertThat(used(alloc)).as("memory used after round %d", round).isZero();
        }
    }

    @ParameterizedTest
    @EnumSource(Memory.class)
    void aCleanupTheLoopRefusesIsSubmittedAgain(Memory memory) throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        ObservedLoop loop = new ObservedLoop();
        loops.add(loop);
        allocateAndReleaseOn(loop, alloc, memory);

        loop.refuseNext.set(true);
        // nothing but the task may give the loop a task here
        for (int runs = 0; loop.refuseNext.get(); runs++) {
            assertThat(runs).isLessThan(IDLE_RUNS);
            executor.runOnce();
        }
        assertThat(used(alloc)).isPositive();
        idle();
        assertThat(used(alloc)).isZero();
    }

    /** The loop allocates too little to check its released buffers itself, and only one size, which is never idle. */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void aLoopThatAllocatesALittleGivesBackWhatAnotherThreadReleases(Memory memory) throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        EventExecutor loop = newLoop();
        allocateOn(loop, alloc, memory, 896, 16 * 1024);
        long before = used(alloc);
        releaseAll(held);
        for (int i = 0; i < 4; i++) {
            allocateOn(loop, alloc, memory, 1, 16 * 1024);
            idle(4);
        }
        assertThat(used(alloc)).isLessThan(before);
    }

    /** One cleanup at a time while the loop is busy, and none once there is nothing to clean up. */
    @Test
    void aLoopIsNotAskedForNothing() throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(Memory.HEAP);
        DefaultEventExecutor loop = new DefaultEventExecutor();
        loops.add(loop);
        allocateAndReleaseOn(loop, alloc, Memory.HEAP);
        assertThat(cleanupsWaitingIn(loop)).isEqualTo(1);
        idle();
        assertThat(used(alloc)).isZero();
        assertThat(cleanupsWaitingIn(loop)).isZero();
    }

    /** A cleanup would restart the quiet period; the heap closes when the loop ends. */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void aLoopThatIsShuttingDownIsNotAsked(Memory memory) throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        ObservedLoop loop = new ObservedLoop();
        loops.add(loop);
        allocateAndReleaseOn(loop, alloc, memory);
        CountDownLatch done = new CountDownLatch(1);
        loop.submit(() -> {
            done.await();
            return null;
        });
        try {
            loop.shutdownGracefully(0, 1, TimeUnit.HOURS);
            int given = loop.given.get();
            for (int i = 0; i < IDLE_RUNS; i++) {
                executor.runOnce();
            }
            assertThat(loop.given.get()).isEqualTo(given);
        } finally {
            done.countDown();
        }
        loop.terminationFuture().sync();
        idle();
        assertThat(used(alloc)).isZero();
    }

    /**
     * The executor refuses the task while only a loop's heap keeps it running: the loop's allocations schedule it
     * again.
     */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void aTaskRefusedWhileOnlyALoopNeedsItIsScheduledByALaterAllocation(Memory memory) throws Exception {
        // past the first visit of the heaps, which the new heap asked for
        refusedTaskIsScheduledByALaterAllocation(memory, 4);
    }

    /** As above, and the refused run is one that visits the heaps. */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void aTaskRefusedAsItVisitsTheHeapsIsScheduledByALaterAllocation(Memory memory) throws Exception {
        refusedTaskIsScheduledByALaterAllocation(memory, 3);
    }

    private void refusedTaskIsScheduledByALaterAllocation(Memory memory, int runsBefore) throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        EventExecutor loop = newLoop();
        allocateAndReleaseOn(loop, alloc, memory);
        idle(runsBefore);
        executor.refuses = true;
        idle(1);
        assertThat(executor.isScheduled()).isFalse();

        executor.refuses = false;
        ticker.advance(PageStorePurgeTaskTest.CHECK_NANOS, TimeUnit.NANOSECONDS);
        loop.submit(() -> {
            for (int i = 0; i < 20000; i++) {
                allocate(alloc, memory, 1024).release();
            }
        }).sync();
        executor.runNow();
        assertThat(executor.isScheduled()).isTrue();
        idle();
        assertThat(used(alloc)).isZero();
    }

    /** The heap closed and the executor goes on, as a loop that suspends. */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void theTaskDoesNotStayForAClosedHeap(Memory memory) throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        openHeapOf(newLoop(), alloc, memory).close();
        executor.runUntilStopped();
    }

    /** A loop that terminated while its thread, which holds the heap, goes on. */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void theTaskDoesNotStayForTheHeapOfATerminatedLoop(Memory memory) throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        EventExecutor terminated = newLoop();
        shutDown(terminated);
        AutoCloseable heap = openHeapOf(terminated, alloc, memory);
        try {
            executor.runUntilStopped();
        } finally {
            heap.close();
        }
    }

    /** The task stops once no loop has a heap, and a heap made after the last one closed is looked after. */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void theTaskRunsWhileALoopHasAHeap(Memory memory) throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(memory);
        for (int runsBetween = 0; runsBetween <= 1; runsBetween++) {
            EventExecutor first = newLoop();
            allocateAndReleaseOn(first, alloc, memory);
            executor.runOnce();
            shutDown(first);
            for (int i = 0; i < runsBetween; i++) {
                executor.runOnce();
            }
            EventExecutor second = newLoop();
            allocateAndReleaseOn(second, alloc, memory);
            idle();
            assertThat(used(alloc)).as("runs between the heaps: %d", runsBetween).isZero();
            assertThat(executor.isScheduled()).as("runs between the heaps: %d", runsBetween).isTrue();

            shutDown(second);
            executor.runUntilStopped();
        }
    }

    /**
     * A heap of {@code loop}, made by a new thread standing in for the loop's: the test thread is the task's. Closing
     * it ends that thread.
     */
    private static AutoCloseable openHeapOf(EventExecutor loop, AdaptiveByteBufAllocator alloc, Memory memory)
            throws Exception {
        CountDownLatch made = new CountDownLatch(1);
        CountDownLatch end = new CountDownLatch(1);
        FutureTask<Void> task = new FutureTask<Void>(() -> {
            ThreadExecutorMap.setCurrentExecutor(loop);
            try {
                allocate(alloc, memory, 1024).release();
            } finally {
                made.countDown();
            }
            end.await();
            return null;
        });
        Thread thread = new FastThreadLocalThread(task);
        thread.start();
        made.await();
        return () -> {
            end.countDown();
            thread.join();
            task.get();
        };
    }

    private EventExecutor newLoop() {
        EventExecutor loop = new DefaultEventExecutor();
        loops.add(loop);
        return loop;
    }

    private static void shutDown(EventExecutor loop) {
        // the thread closes its heaps before the termination future completes
        loop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
    }

    private void idle() {
        idle(IDLE_RUNS);
    }

    /** Runs the task {@code runs} times; each loop runs what the task gave it before the task runs again. */
    private void idle(int runs) {
        for (int i = 0; i < runs; i++) {
            executor.runOnce();
            for (EventExecutor loop : loops) {
                if (!loop.isShuttingDown()) {
                    loop.submit(() -> { }).syncUninterruptibly();
                }
            }
        }
    }

    /** What the task gives {@code loop} while another task keeps it busy. */
    private int cleanupsWaitingIn(DefaultEventExecutor loop) throws Exception {
        CountDownLatch busy = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        loop.submit(() -> {
            busy.countDown();
            done.await();
            return null;
        });
        busy.await();
        try {
            for (int i = 0; i < IDLE_RUNS; i++) {
                executor.runOnce();
            }
            return loop.pendingTasks();
        } finally {
            done.countDown();
        }
    }

    /** Adds to {@link #held} {@code count} buffers of each of {@code sizes}, allocated on {@code loop}. */
    private void allocateOn(EventExecutor loop, AdaptiveByteBufAllocator alloc, Memory memory, int count,
                            int... sizes) throws Exception {
        loop.submit(() -> {
            for (int size : sizes) {
                for (int i = 0; i < count; i++) {
                    held.add(allocate(alloc, memory, size));
                }
            }
        }).sync();
    }

    private void allocateAndReleaseOn(EventExecutor loop, AdaptiveByteBufAllocator alloc, Memory memory)
            throws Exception {
        loop.submit(() -> {
            for (int i = 0; i < 100; i++) {
                allocate(alloc, memory, 1024).release();
            }
        }).sync();
    }

    private AdaptiveByteBufAllocator newAllocator(Memory memory) {
        assumeTrue(!memory.mapped || PageStoreAllocators.directRegionsAreMapped(),
                "mmap regions are not linked in this execution");
        return closer.add(new AdaptiveByteBufAllocator(true, false, Geometry.DEFAULTS.direct,
                Geometry.DEFAULTS.heap, memory.mapped ? PageStoreAllocators.mmapWhereLinked() : null,
                ticker, executor));
    }
}
