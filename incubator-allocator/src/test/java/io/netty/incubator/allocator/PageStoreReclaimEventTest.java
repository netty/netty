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
import io.netty.util.internal.PlatformDependent;
import jdk.jfr.consumer.RecordedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static io.netty.incubator.allocator.BufferChecks.releaseAll;
import static io.netty.incubator.allocator.PageStoreAllocators.allocateOrFail;
import static io.netty.incubator.allocator.PageStoreAllocators.assumeDirectMemoryCounted;
import static io.netty.incubator.allocator.PageStoreAllocators.credit;
import static io.netty.incubator.allocator.PageStoreAllocators.fillAllButOneByte;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** A refused charge is reported as a Reclaim event. */
@EnabledForJreRange(min = JRE.JAVA_11)
@Isolated("Fills the direct memory counter up to its limit, and a recording takes every thread's events")
class PageStoreReclaimEventTest {
    private static final int SEGMENT = PageStoreConfig.directDefaults().segmentSize;

    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();
    private final MockTicker ticker = Ticker.newMockTicker();

    @TempDir
    Path dir;

    /** A charge the limit refuses is a Reclaim event for what the store gave back, and the allocation is served. */
    @Test
    void aRefusedChargeIsReportedAsAReclaim() throws Exception {
        assumeTrue(PlatformDependent.isJfrEnabled(), "JFR is not available");
        assumeDirectMemoryCounted();
        long base = PlatformDependent.usedDirectMemory();
        try (JfrEvents jfr = new JfrEvents(dir, false)) {
            final AdaptiveByteBufAllocator alloc = jfr.allocator(closer, ticker, Geometry.DEFAULTS, null);
            jfr.runOnThread(false, () -> {
                List<ByteBuf> held = new ArrayList<ByteBuf>();
                try {
                    while (alloc.usedDirectMemory() < 3L * SEGMENT) {
                        assertTrue(held.size() < 3 * SEGMENT / 1024, "used memory is below the live buffers' bytes");
                        held.add(alloc.directBuffer(1024));
                    }
                } finally {
                    releaseAll(held);
                }
                long filler = fillAllButOneByte();
                List<ByteBuf> served = new ArrayList<ByteBuf>();
                try {
                    for (int i = 0; i < 3; i++) {
                        served.add(allocateOrFail(alloc, SEGMENT));
                    }
                } finally {
                    releaseAll(served);
                    credit(filler);
                }
            });
            jfr.stop();
            alloc.close();
            assertEquals(base, PlatformDependent.usedDirectMemory(), "not credited");

            long gaveBack = 0;
            for (RecordedEvent reclaim : jfr.events(PageStoreReclaimEvent.NAME)) {
                gaveBack += reclaim.getLong("length");
            }
            assertTrue(gaveBack > 0, "no reclaim gave memory back");
        }
    }
}
