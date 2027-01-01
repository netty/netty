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

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.incubator.allocator.PageStoreAllocators.Geometry;
import io.netty.incubator.allocator.PageStoreAllocators.Memory;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.CleanableDirectBuffer;
import io.netty.util.internal.PlatformDependent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.netty.incubator.allocator.BufferChecks.releaseAll;
import static io.netty.incubator.allocator.PageStoreAllocators.IDLE_DELAY_NANOS;
import static io.netty.incubator.allocator.PageStoreAllocators.assumePooled;
import static io.netty.incubator.allocator.PageStoreAllocators.directRegionsAreMapped;
import static io.netty.incubator.allocator.PageStoreAllocators.wholeSegments;
import static io.netty.incubator.allocator.PageStoreConfig.SLICE_SIZE_BYTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The store's purge check that a stripe runs after its unlock, and log appenders that allocate from the allocator that
 * logs. The threads here have no heap of their own.
 */
class PageStoreAfterUnlockTest {
    /** Above the size classes: a span, or with segments of three slices a buffer of its own. */
    private static final int LARGE = 256 * 1024;
    /** Written into a buffer before its release: the next buffer of the same slot reads it. */
    private static final long MARK = 0x5EEDF00DCAFEBABEL;

    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();
    private final MockTicker ticker = Ticker.newMockTicker();
    private final AtomicReference<Error> failNextFree = new AtomicReference<Error>();
    private final AtomicReference<RuntimeException> refuse = new AtomicReference<RuntimeException>();

    /** The appender allocates from the allocator that logs: it gets the stripe of its caller, so no lock is held. */
    @Test
    void anAppenderThatAllocatesIsToldOfAFailedPurgeAfterAnAllocation() {
        PageStoreConfig config = config(false);
        AdaptivePoolingAllocator alloc = newMallocAllocator(config);
        long[] readByAppender = new long[1];
        Hook hook = new Hook("The purge check of the page store", () -> {
            ByteBuf again = alloc.allocate(1024, 1024);
            readByAppender[0] = again.getLong(0);
            again.release();
        });
        try {
            ByteBuf first = alloc.allocate(1024, 1024);
            first.setLong(0, MARK);
            first.release();
            twoIdleSegments(alloc, config);
            failNextFree.set(new Error("purge failed on purpose"));
            hook.attach(AdaptivePoolingAllocator.class);
            alloc.allocate(LARGE, LARGE).release();
            assertThat(hook.ran).as("nothing was reported").isTrue();
            // the same slot: the appender got the stripe of this thread, which a locked stripe does not give it
            assertThat(readByAppender[0]).as("the stripe was locked").isEqualTo(MARK);
        } finally {
            hook.detach(AdaptivePoolingAllocator.class);
            failNextFree.set(null);
            alloc.close();
        }
    }

    /**
     * The executor refuses the task from inside an allocation, and again a check interval later; the appender, which
     * allocates from the same allocator, is told while its thread can take the stripe it allocates from.
     */
    @Test
    void anAppenderThatAllocatesIsToldThatThePurgeTaskCannotBeScheduled() {
        assumePooled(LARGE);
        PageStorePurgeTaskTest.ManualExecutor executor = new PageStorePurgeTaskTest.ManualExecutor(ticker);
        AdaptiveByteBufAllocator alloc = closer.add(new AdaptiveByteBufAllocator(true, true,
                Geometry.DEFAULTS.direct, Geometry.DEFAULTS.heap, null, ticker, executor));
        long[] readByAppender = new long[1];
        Hook hook = new Hook("Cannot start the purge thread", () -> {
            ByteBuf again = alloc.directBuffer(1024);
            readByAppender[0] = again.getLong(0);
            again.release();
        });
        // held: its chunk, with the free slot taken below, stays the stripe's
        ByteBuf kept = alloc.directBuffer(1024);
        try {
            ByteBuf first = alloc.directBuffer(1024);
            first.setLong(0, MARK);
            first.release();
            // no task queued, and nothing that waits for one: the next large buffer schedules it under the lock
            executor.runUntilStopped();
            hook.attach(PageStore.class);
            executor.refuses = true;
            alloc.directBuffer(LARGE).release();
            ticker.advance(PageStorePurgeTaskTest.CHECK_NANOS, TimeUnit.NANOSECONDS);
            alloc.directBuffer(LARGE).release();
            assertThat(hook.ran).as("nothing was reported").isTrue();
            // the same slot: the appender got the stripe of this thread, which a locked stripe does not give it
            assertThat(readByAppender[0]).as("the stripe was locked").isEqualTo(MARK);
            int refused = executor.refused.get();
            ticker.advance(PageStorePurgeTaskTest.CHECK_NANOS, TimeUnit.NANOSECONDS);
            alloc.directBuffer(LARGE).release();
            assertThat(executor.refused.get()).isGreaterThan(refused);
            assertThat(hook.events).as("warnings").isOne();
            executor.refuses = false;
            ticker.advance(PageStorePurgeTaskTest.CHECK_NANOS, TimeUnit.NANOSECONDS);
            alloc.directBuffer(LARGE).release();
            assertThat(executor.isScheduled()).isTrue();
        } finally {
            hook.detach(PageStore.class);
            kept.release();
        }
    }

    /**
     * The purge that a stripe runs after its unlock throws an {@link Error}, and so does the appender that is told:
     * the buffer is delivered.
     */
    @ParameterizedTest(name = "growing a buffer {0}, segments of three slices {1}")
    @CsvSource({"false,false", "true,true"})
    void whatThePurgeThrowsAfterAnAllocationDoesNotReachTheCaller(boolean growing, boolean smallSegments) {
        PageStoreConfig config = config(smallSegments);
        AdaptivePoolingAllocator alloc = newMallocAllocator(config);
        Hook hook = new Hook("The purge check of the page store", () -> {
            throw new AssertionError("the appender fails on purpose");
        });
        try {
            ByteBuf buf = growing ? alloc.allocate(1024, LARGE) : null;
            if (growing) {
                buf.writeLong(7).writeLong(8).readLong();
            }
            twoIdleSegments(alloc, config);
            failNextFree.set(new Error("purge failed on purpose"));
            hook.attach(AdaptivePoolingAllocator.class);
            if (growing) {
                buf.capacity(LARGE);
                assertThat(buf.readerIndex()).isEqualTo(8);
                assertThat(buf.writerIndex()).isEqualTo(16);
                assertThat(buf.getLong(0)).isEqualTo(7);
                assertThat(buf.getLong(8)).isEqualTo(8);
            } else {
                buf = alloc.allocate(LARGE, LARGE);
            }
            assertThat(failNextFree.get()).as("the purge did not run").isNull();
            assertThat(hook.ran).as("nothing was reported").isTrue();
            assertThat(buf.capacity()).isEqualTo(LARGE);
            assertThat(buf.refCnt()).isOne();
            assertThat(buf.setLong(LARGE - 8, 9).getLong(LARGE - 8)).isEqualTo(9);
            assertThat(buf.release()).isTrue();
        } finally {
            hook.detach(AdaptivePoolingAllocator.class);
            failNextFree.set(null);
            alloc.close();
        }
    }

    /** Growing a buffer, its new memory is refused under the stripe's lock, and then the purge throws. */
    @Test
    void anAllocationThatFailsThrowsItsOwnError() {
        PageStoreConfig config = config(true);
        AdaptivePoolingAllocator alloc = newMallocAllocator(config);
        try {
            ByteBuf buf = alloc.allocate(1024, LARGE).writeLong(7);
            twoIdleSegments(alloc, config);
            failNextFree.set(new Error("purge failed on purpose"));
            RuntimeException noMemory = new RuntimeException("no memory on purpose");
            refuse.set(noMemory);
            assertThatThrownBy(() -> buf.capacity(LARGE)).isSameAs(noMemory);
            refuse.set(null);
            assertThat(failNextFree.get()).as("the purge did not run").isNull();
            assertThat(buf.capacity()).isEqualTo(1024);
            assertThat(buf.writerIndex()).isEqualTo(8);
            assertThat(buf.getLong(0)).isEqualTo(7);
            assertThat(buf.release()).isTrue();
        } finally {
            failNextFree.set(null);
            alloc.close();
        }
    }

    /**
     * A warning about a refused mapping, logged under the store's lock, hung both threads of an appender that waits for
     * a thread that needs a region too. Nothing is logged there now, so the appender does not run: the test guards
     * against a new message. The timeout only ends a run where the other thread cannot get its region.
     */
    @Test
    @Timeout(60)
    void anAppenderThatWaitsForAnotherThreadDoesNotStopAnAllocationWhoseMappingIsRefused() {
        assumeTrue(directRegionsAreMapped(), "mmap regions are not linked in this execution");
        int segment = Geometry.FOUR_SEGMENT_REGIONS.direct.segmentSize;
        assumePooled(segment);
        HookedRegionSource[] source = new HookedRegionSource[1];
        AdaptiveByteBufAllocator alloc = PageStoreAllocators.newAllocator(closer, ticker,
                Geometry.FOUR_SEGMENT_REGIONS, a -> {
                    source[0] = new HookedRegionSource(a);
                    return source[0];
                });
        // the first region, full: the next segment, on any thread, needs another
        List<ByteBuf> held = wholeSegments(alloc, Memory.DIRECT_MAPPED, 4);
        Hook hook = new Hook("", () -> {
            TestThreads.Started other = TestThreads.start(false, () -> alloc.directBuffer(segment).release());
            try {
                // interruptible, for the timeout; the second join rethrows what the thread threw
                other.thread().join();
                other.join();
            } catch (Exception e) {
                PlatformDependent.throwException(e);
            }
        });
        try {
            hook.attach(PageStore.class);
            source[0].failNextMap();
            held.add(alloc.directBuffer(segment));
            assertThat(source[0].mapFailed()).as("no mapping was refused").isTrue();
            for (ByteBuf buf : held) {
                assertThat(buf.setLong(segment - 8, 9).getLong(segment - 8)).isEqualTo(9);
            }
        } finally {
            hook.detach(PageStore.class);
            releaseAll(held);
        }
    }

    private static PageStoreConfig config(boolean smallSegments) {
        assumePooled(LARGE);
        return smallSegments ? new PageStoreConfig(3 * SLICE_SIZE_BYTES, IDLE_DELAY_NANOS, 0)
                : Geometry.DEFAULTS.direct;
    }

    /** Two one-segment regions with nothing in them, idle for longer than the delay. */
    private void twoIdleSegments(AdaptivePoolingAllocator alloc, PageStoreConfig config) {
        ByteBuf one = alloc.allocate(config.segmentSize, config.segmentSize);
        ByteBuf two = alloc.allocate(config.segmentSize, config.segmentSize);
        one.release();
        two.release();
        ticker.advance(2 * IDLE_DELAY_NANOS, TimeUnit.NANOSECONDS);
    }

    /** {@code malloc}'d memory that {@link #refuse} refuses, and whose free {@link #failNextFree} fails once. */
    private AdaptivePoolingAllocator newMallocAllocator(PageStoreConfig config) {
        MemorySource memory = (initialCapacity, maxCapacity) -> {
            RuntimeException refusal = refuse.get();
            if (refusal != null) {
                throw refusal;
            }
            CleanableDirectBuffer direct = PlatformDependent.allocateDirect(initialCapacity, true);
            return Roots.direct(UnpooledByteBufAllocator.DEFAULT, new CleanableDirectBuffer() {
                @Override
                public ByteBuffer buffer() {
                    return direct.buffer();
                }

                @Override
                public void clean() {
                    direct.clean();
                    Error failure = failNextFree.getAndSet(null);
                    if (failure != null) {
                        throw failure;
                    }
                }
            }, maxCapacity);
        };
        return new AdaptivePoolingAllocator(memory, true, false, null, config, ticker, null);
    }

    /**
     * Runs {@code action} inside the first log call of the thread that made it whose message starts with
     * {@code prefix}: tests run concurrently and share the loggers.
     */
    private static final class Hook extends AppenderBase<ILoggingEvent> {
        private final String prefix;
        private final Runnable action;
        private final Thread thread = Thread.currentThread();
        boolean ran;
        int events;

        Hook(String prefix, Runnable action) {
            this.prefix = prefix;
            this.action = action;
        }

        void attach(Class<?> source) {
            start();
            ((Logger) LoggerFactory.getLogger(source)).addAppender(this);
        }

        void detach(Class<?> source) {
            ((Logger) LoggerFactory.getLogger(source)).detachAppender(this);
        }

        // not append: AppenderBase catches what that throws and drops reentrant calls
        @Override
        public void doAppend(ILoggingEvent event) {
            if (Thread.currentThread() == thread && event.getFormattedMessage().startsWith(prefix)) {
                events++;
                if (!ran) {
                    ran = true;
                    action.run();
                }
            }
        }

        @Override
        protected void append(ILoggingEvent event) {
            throw new AssertionError("doAppend does not call it");
        }
    }
}
