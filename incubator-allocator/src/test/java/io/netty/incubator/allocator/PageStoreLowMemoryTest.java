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
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.netty.incubator.allocator.BufferChecks.releaseAll;
import static io.netty.incubator.allocator.PageStoreAllocators.directRegionsAreMapped;
import static io.netty.incubator.allocator.PageStoreAllocators.mmapWhereLinked;
import static io.netty.incubator.allocator.PageStoreAllocators.newAllocator;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Low-memory mode is read when the class loads: these run in the test-low-memory executions only. */
class PageStoreLowMemoryTest {
    private static final int SEGMENT = PageStoreConfig.directDefaults().segmentSize;
    /** The sizes for low-memory mode: the largest pooled size class, and the span threshold. */
    private static final int LARGEST_SIZE_CLASS = 16896;
    private static final int SPAN_THRESHOLD = 256 * 1024;

    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();
    private final MockTicker ticker = Ticker.newMockTicker();

    @BeforeEach
    void onlyInALowMemoryExecution() {
        assumeTrue(Boolean.getBoolean("pagestore.test.lowMemoryExecution"),
                "runs in the test-low-memory executions only");
        assertTrue(AdaptivePoolingAllocator.IS_LOW_MEM, "the execution sets io.netty.allocator.pagestore.lowMemory");
    }

    /** Above the size classes, up to the largest a heap pools, a buffer is its own, freed with its release. */
    @Test
    void onlyTheSizeClassesArePooledAndTheSizesAboveThemUpToTheThresholdAreFreedWithTheirRelease() {
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, Geometry.DEFAULTS, mmapWhereLinked());
        for (int size : new int[] {LARGEST_SIZE_CLASS + 1, SPAN_THRESHOLD}) {
            ByteBuf own = alloc.directBuffer(size);
            try {
                assertTrue(alloc.usedDirectMemory() >= size);
            } finally {
                own.release();
            }
            assertEquals(0, alloc.usedDirectMemory(), "a buffer of " + size + " bytes outlived its release");
        }
        alloc.directBuffer(LARGEST_SIZE_CLASS).release();
        assertTrue(alloc.usedDirectMemory() > 0, "the largest size class is not pooled");
    }

    /** Above the threshold, or a segment, mapped regions serve the buffer, and its slices go back with the purge. */
    @Test
    void aBufferAboveTheThresholdOrASegmentIsFreedWithItsReleaseOrWithThePurgeWhenRegionsAreMapped() {
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, Geometry.DEFAULTS, mmapWhereLinked());
        for (int size : new int[] {SPAN_THRESHOLD + 1, SEGMENT + 1}) {
            ByteBuf buf = alloc.directBuffer(size);
            long held = alloc.usedDirectMemory();
            assertTrue(held >= size);
            buf.release();
            if (directRegionsAreMapped()) {
                assertEquals(held, alloc.usedDirectMemory(), "given back before the idle delay");
                purgeWithOneShots(alloc, held);
            } else {
                assertEquals(0, alloc.usedDirectMemory(), "a buffer of " + size + " bytes outlived its release");
            }
        }
    }

    /** Buffers above the size classes pass through no heap, and run the store's purge themselves. */
    @Test
    void buffersAboveTheSizeClassesAloneGiveIdleSegmentsBack() {
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, Geometry.DEFAULTS, null);
        List<ByteBuf> live = new ArrayList<ByteBuf>();
        while (alloc.usedDirectMemory() < 3L * SEGMENT) {
            assertTrue(live.size() < 3 * SEGMENT / 1024, "used memory is below the bytes of the live buffers");
            live.add(alloc.directBuffer(1024));
        }
        releaseAll(live);
        purgeWithOneShots(alloc, alloc.usedDirectMemory());
    }

    /** One-shot allocations with the clock moving, until memory falls below {@code held}; the ceiling is a failure. */
    private void purgeWithOneShots(AdaptiveByteBufAllocator alloc, long held) {
        for (int steps = 0; alloc.usedDirectMemory() >= held && steps < 1000; steps++) {
            ticker.advance(2, TimeUnit.HOURS);
            alloc.directBuffer(LARGEST_SIZE_CLASS + 1).release();
        }
        assertTrue(alloc.usedDirectMemory() < held, "no idle memory was given back: " + held);
    }
}
