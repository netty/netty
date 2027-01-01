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
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.RejectedExecutionHandlers;
import io.netty.util.concurrent.SingleThreadEventExecutor;
import io.netty.util.concurrent.Ticker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.netty.incubator.allocator.BufferChecks.releaseAll;
import static io.netty.incubator.allocator.BufferChecks.stamp;
import static io.netty.incubator.allocator.BufferChecks.verify;
import static io.netty.incubator.allocator.PageStoreAllocators.IDLE_DELAY_NANOS;
import static io.netty.incubator.allocator.PageStoreAllocators.allocate;
import static io.netty.incubator.allocator.PageStoreAllocators.assumeThreadLocalHeaps;
import static io.netty.incubator.allocator.PageStoreAllocators.used;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Event loops that suspend and resume, as under auto-scaling: suspending ends the loop's thread and closes the heap it
 * had, resuming starts a new thread with a new heap. The test thread is not a loop and allocates from the stripes.
 */
@Timeout(60) // the join of a loop that does not suspend has no end of its own
class PageStoreEventLoopSuspensionTest {
    private static final int[] SIZES = {1024, 16 * 1024, 128 * 1024};

    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();

    private final MockTicker ticker = Ticker.newMockTicker();
    private final SuspendableLoop loop = new SuspendableLoop();
    /** Buffers out across steps that can fail. */
    private final List<ByteBuf> held = new ArrayList<ByteBuf>();

    @AfterEach
    void shutDown() {
        try {
            releaseAll(held);
        } finally {
            loop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    /**
     * An event executor that can be suspended, as an event loop with no channel registered can: the thread ends once
     * no task is left.
     */
    private static final class SuspendableLoop extends SingleThreadEventExecutor {
        SuspendableLoop() {
            // adding a task wakes the loop, so none queues a wake-up after it: a late one would undo a suspension
            super(null, new DefaultThreadFactory(SuspendableLoop.class), true, true, Integer.MAX_VALUE,
                    RejectedExecutionHandlers.reject());
        }

        @Override
        protected void run() {
            while (!confirmShutdown() && !canSuspend()) {
                Runnable task = takeTask();
                if (task != null) {
                    runTask(task);
                    updateLastExecutionTime();
                }
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Memory.class)
    void loopsSuspendedWithBuffersOutLeaveNothingOnceTheseAreReleased(Memory memory) throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(memory, null);
        // every round ends with nothing held and no memory used, so what one round loses fails that round: a buffer
        // held across rounds would keep its segment used, which hides a smaller loss in it when mmap is off
        for (int round = 1; round <= 3; round++) {
            Thread first = runAndSuspend(() -> allocateKeepingOne(alloc, memory, 1));
            // the purge that the close asked for runs while the buffer is out
            waitTwoIdleDelays(alloc, memory);
            ByteBuf kept = held.get(0);
            verify(kept, 1);
            stamp(kept, 2);

            Thread second = runAndSuspend(() -> {
                // the same sizes again, written while the first thread's buffer is out
                allocateKeepingOne(alloc, memory, 3);
                verify(held.get(1), 3);
                verify(held.get(0), 2);
            });
            assertThat(second).isNotSameAs(first);
            waitTwoIdleDelays(alloc, memory);
            verify(kept, 2);
            verify(held.get(1), 3);

            releaseAll(held);
            waitTwoIdleDelays(alloc, memory);
            assertThat(used(alloc)).as("memory used after round %d", round).isZero();
        }
    }

    /** The loop releases all before it suspends; then the purge task gives the memory back, with no allocation. */
    @ParameterizedTest
    @EnumSource(Memory.class)
    void thePurgeTaskGivesBackASuspendedLoopsMemory(Memory memory) throws Exception {
        PageStorePurgeTaskTest.ManualExecutor executor = new PageStorePurgeTaskTest.ManualExecutor(ticker);
        AdaptiveByteBufAllocator alloc = newAllocator(memory, executor);
        runAndSuspend(() -> {
            allocateKeepingOne(alloc, memory, 1);
            releaseAll(held);
        });
        assertThat(used(alloc)).isPositive();

        executor.runUntilStopped();
        assertThat(used(alloc)).isZero();
    }

    /** Buffers of every size in {@link #SIZES} on the calling thread: the first is added to {@link #held}. */
    private void allocateKeepingOne(AdaptiveByteBufAllocator alloc, Memory memory, long seed) {
        List<ByteBuf> buffers = new ArrayList<ByteBuf>();
        try {
            for (int size : SIZES) {
                ByteBuf buf = allocate(alloc, memory, size);
                buffers.add(buf);
                stamp(buf, seed);
            }
            held.add(buffers.remove(0));
        } finally {
            releaseAll(buffers);
        }
    }

    /**
     * Runs {@code task} on the loop, then suspends it. Returns the thread that ran it, once that thread has ended, its
     * fast thread locals with it.
     */
    private Thread runAndSuspend(Runnable task) throws InterruptedException {
        Thread thread = loop.submit(() -> {
            task.run();
            // on the loop, as its last step: this queues no wake-up
            assertThat(loop.trySuspend()).isTrue();
            return Thread.currentThread();
        }).syncUninterruptibly().getNow();
        thread.join();
        assertThat(loop.isSuspended()).isTrue();
        return thread;
    }

    /**
     * Each delay is followed by allocations of memory of their own, which run a due purge and arm none: more than there
     * are segments here, as each gives back memory of one at most.
     */
    private void waitTwoIdleDelays(AdaptiveByteBufAllocator alloc, Memory memory) {
        int aboveTheStore = memory.mapped ? Geometry.FOUR_SEGMENT_REGIONS.direct.regionSize
                : memory.config().segmentSize;
        for (int i = 0; i < 2; i++) {
            ticker.advance(IDLE_DELAY_NANOS, TimeUnit.NANOSECONDS);
            for (int j = 0; j < 8; j++) {
                allocate(alloc, memory, aboveTheStore + 1).release();
            }
        }
    }

    /** An allocator that gives only event loops heaps of their own; {@code executor} runs its purge task, or null. */
    private AdaptiveByteBufAllocator newAllocator(Memory memory, PageStorePurgeTaskTest.ManualExecutor executor) {
        assumeThreadLocalHeaps();
        assumeTrue(!memory.mapped || PageStoreAllocators.directRegionsAreMapped(),
                "mmap regions are not linked in this execution");
        Geometry geometry = memory.mapped ? Geometry.FOUR_SEGMENT_REGIONS : Geometry.DEFAULTS;
        return closer.add(new AdaptiveByteBufAllocator(true, false, geometry.direct, geometry.heap,
                memory.mapped ? PageStoreAllocators.mmapWhereLinked() : null, ticker, executor));
    }
}
