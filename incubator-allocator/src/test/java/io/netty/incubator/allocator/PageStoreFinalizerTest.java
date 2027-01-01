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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.ref.PhantomReference;
import java.lang.ref.ReferenceQueue;
import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The finalizer of an allocator nothing refers to any more, with a buffer of it never released: its own execution
 * and JVM, as the buffer's memory is left allocated and a failure is a crash.
 */
class PageStoreFinalizerTest {
    /** The cap on collections, a failure only: the test ends when the finalized allocator has been collected. */
    private static final int MAX_COLLECTIONS = 1000;

    private final ReferenceQueue<Object> finalized = new ReferenceQueue<Object>();
    private PhantomReference<Object> allocatorRef;
    private final MockTicker ticker = Ticker.newMockTicker();
    /** Held by the test, as the product's is by a static: only a task that stopped lets its store go. */
    private final PageStorePurgeTaskTest.ManualExecutor executor = new PageStorePurgeTaskTest.ManualExecutor(ticker);

    /** The finalizer must not give back memory a live buffer's view still uses. */
    @ParameterizedTest(name = "purge task {0}")
    @ValueSource(booleans = {false, true})
    void theFinalizerLeavesTheMemoryOfAnUnreleasedBufferMapped(boolean purgeWhenIdle) throws Exception {
        // the allocator's cleanup must not unmap memory a live buffer still uses
        assumeTrue(Boolean.getBoolean("pagestore.test.finalizerExecution"), "not the finalizer execution");
        ByteBuffer view = viewOfAnUnreleasedBuffer(purgeWhenIdle);
        boolean collected = false;
        for (int i = 0; i < MAX_COLLECTIONS && !collected; i++) {
            // the finalizer's own releases can queue the task once more: it holds the store until it ran
            executor.runUntilStopped();
            System.gc();
            System.runFinalization();
            collected = finalized.poll() != null;
        }
        assertTrue(collected, "the allocator was never collected");
        assertEquals(42, view.getLong(0));
        view.putLong(0, 43);
        assertEquals(43, view.getLong(0));
    }

    private ByteBuffer viewOfAnUnreleasedBuffer(boolean purgeWhenIdle) throws Exception {
        AdaptiveByteBufAllocator alloc = new AdaptiveByteBufAllocator(true, false, PageStoreConfig.directDefaults(),
                PageStoreConfig.heapDefaults(), PageStoreAllocators.mmapWhereLinked(), ticker,
                purgeWhenIdle ? executor : null);
        AdaptivePoolingAllocator direct = PageStoreAllocators.directAllocator(alloc);
        allocatorRef = new PhantomReference<Object>(direct, finalized);
        // untracked: a leak detector would report the buffer this test leaves on purpose
        ByteBuf buf = direct.allocate(1024, Integer.MAX_VALUE);
        buf.setLong(0, 42);
        assertEquals(purgeWhenIdle, executor.isScheduled());
        executor.runUntilStopped();
        return buf.nioBuffer(0, 8);
    }
}
