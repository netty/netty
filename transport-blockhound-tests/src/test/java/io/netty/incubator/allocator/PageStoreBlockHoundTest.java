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

import io.netty.buffer.AbstractByteBuf;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.util.concurrent.FastThreadLocalThread;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.PlatformDependent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import reactor.blockhound.BlockHound;
import reactor.blockhound.BlockingOperationError;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Operations of the public allocator wait on a non-blocking thread inside gated callbacks. */
@Timeout(value = 30, unit = TimeUnit.SECONDS)
class PageStoreBlockHoundTest {
    private static final int SEGMENT_SIZE = 4 * 1024 * 1024;
    private static final boolean NATIVE_ACCESS = Boolean.getBoolean("pagestore.test.nativeAccess")
            && "linux".equals(PlatformDependent.normalizedOs())
            && ("x86_64".equals(PlatformDependent.normalizedArch())
            || "aarch_64".equals(PlatformDependent.normalizedArch()));
    /** Mapped regions that hold more than a segment. */
    private static final PageStoreConfig CONFIG = new PageStoreConfig(SEGMENT_SIZE,
            TimeUnit.SECONDS.toNanos(10), 2 * SEGMENT_SIZE);

    private final MockTicker ticker = Ticker.newMockTicker();

    @BeforeAll
    static void installBlockHound() {
        BlockHound.install();
    }

    @Test
    void mappingARegionMayBlock() throws Exception {
        GatedRegionSource source = new GatedRegionSource();
        AdaptiveByteBufAllocator alloc = mappedAllocator(source);
        source.beforeMap.set(() -> {
            source.entered.countDown();
            source.gate.acquireUninterruptibly();
        });
        try {
            blockedInTheCallback(source, () -> {
                alloc.directBuffer(32).release();
                return null;
            });
        } finally {
            alloc.close();
        }
        assertFalse(source.mapped.isEmpty(), "nothing was mapped");
        assertEquals(source.mapped, source.unmapped);
        assertEquals(0, alloc.usedDirectMemory());
    }

    @Test
    void closeMayBlockUnmappingARegion() throws Exception {
        GatedRegionSource source = new GatedRegionSource();
        AdaptiveByteBufAllocator alloc = mappedAllocator(source);
        alloc.directBuffer(32).release();
        source.beforeUnmap.set(() -> {
            source.entered.countDown();
            source.gate.acquireUninterruptibly();
        });
        try {
            blockedInTheCallback(source, () -> {
                alloc.close();
                return null;
            });
        } finally {
            alloc.close();
        }
        assertFalse(source.mapped.isEmpty(), "nothing was mapped");
        assertEquals(source.mapped, source.unmapped);
        assertEquals(0, alloc.usedDirectMemory());
    }

    /** BlockHound reports a contended lock that no integration allows: the tests above would prove nothing else. */
    @Test
    void aContendedLockOutsideTheAllowListIsReported() throws Exception {
        ReentrantLock lock = new ReentrantLock();
        lock.lock();
        FutureTask<Void> task = new FutureTask<>(() -> {
            lock.lock();
            lock.unlock();
            return null;
        });
        Thread thread = new FastThreadLocalThread(task);
        try {
            thread.start();
            ExecutionException e = assertThrows(ExecutionException.class, () -> task.get());
            assertInstanceOf(BlockingOperationError.class, e.getCause());
        } finally {
            lock.unlock();
            joinUninterruptibly(thread);
        }
    }

    private AdaptiveByteBufAllocator mappedAllocator(GatedRegionSource source) {
        if (NATIVE_ACCESS) {
            assertTrue(LinuxMmapLinker.isAvailable(), "this execution has native access: mmap(2) must link");
        }
        assumeTrue(LinuxMmapLinker.isAvailable(), "mmap(2) regions are not linked in this execution");
        return new AdaptiveByteBufAllocator(true, true, CONFIG, PageStoreConfig.heapDefaults(), a -> source, ticker,
                null);
    }

    /** Runs the operation on a non-blocking thread and opens the gate once it waits after entering the callback. */
    private static void blockedInTheCallback(GatedRegionSource source, Callable<Void> operation) throws Exception {
        FutureTask<Void> task = new FutureTask<Void>(operation);
        Thread runner = new FastThreadLocalThread(task);
        runner.start();
        boolean waiting = false;
        InterruptedException timedOut = null;
        try {
            // Bounded by the class's @Timeout, which interrupts this thread: the poll must check for it.
            while (!task.isDone() && !waiting) {
                if (Thread.interrupted()) {
                    throw new InterruptedException();
                }
                waiting = source.entered.getCount() == 0 && runner.getState() == Thread.State.WAITING;
                Thread.yield();
            }
        } catch (InterruptedException e) {
            timedOut = e;
        } finally {
            source.gate.release();
            joinUninterruptibly(runner);
        }
        task.get(); // also after the timeout: the operation's own failure, e.g. a BlockingOperationError, is the cause
        if (timedOut != null) {
            throw timedOut;
        }
        assertTrue(waiting, "the operation was never seen waiting in the callback");
    }

    /** Joins {@code thread} whatever interrupts, and restores the interrupt once it ended, as TestThreads does. */
    private static void joinUninterruptibly(Thread thread) {
        boolean interrupted = false;
        for (boolean joined = false; !joined;) {
            try {
                thread.join();
                joined = true;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** A real {@link MmapRegionSource}; its next mapping, and its next unmapping, first run the hook set, if any. */
    private static final class GatedRegionSource extends MmapRegionSource {
        final AtomicReference<Runnable> beforeMap = new AtomicReference<Runnable>();
        final AtomicReference<Runnable> beforeUnmap = new AtomicReference<Runnable>();
        final CountDownLatch entered = new CountDownLatch(1);
        final Semaphore gate = new Semaphore(0);
        /** Each mapped and unmapped range with how many times: a duplicate event is not hidden. */
        final Map<List<Long>, Integer> mapped = new ConcurrentHashMap<List<Long>, Integer>();
        final Map<List<Long>, Integer> unmapped = new ConcurrentHashMap<List<Long>, Integer>();

        GatedRegionSource() {
            super(UnpooledByteBufAllocator.DEFAULT);
        }

        private static void runOnce(AtomicReference<Runnable> hook) {
            Runnable run = hook.getAndSet(null);
            if (run != null) {
                run.run();
            }
        }

        @Override
        AbstractByteBuf allocateRegion(int size, boolean huge) {
            runOnce(beforeMap);
            AbstractByteBuf region = super.allocateRegion(size, huge);
            mapped.merge(Arrays.asList(Roots.address(region), (long) size), 1, Integer::sum);
            return region;
        }

        @Override
        void unmap(long address, int length) {
            try {
                runOnce(beforeUnmap);
            } finally {
                // also when BlockHound reports the hook: the region must not stay mapped
                super.unmap(address, length);
                unmapped.merge(Arrays.asList(address, (long) length), 1, Integer::sum);
            }
        }
    }
}
