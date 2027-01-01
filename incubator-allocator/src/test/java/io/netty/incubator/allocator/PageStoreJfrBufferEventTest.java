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
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static io.netty.incubator.allocator.BufferChecks.releaseAll;
import static io.netty.incubator.allocator.PageStoreAllocators.directRegionsAreMapped;
import static io.netty.incubator.allocator.PageStoreAllocators.mmapWhereLinked;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** The buffer events of every buffer, where low-memory mode and mapped regions change what serves it. */
@EnabledForJreRange(min = JRE.JAVA_11)
@Isolated("A recording takes the page store events of every thread, and on JDK 11 Flight Recorder loses a recording's "
        + "data when other tests allocate meanwhile")
class PageStoreJfrBufferEventTest {
    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();
    private final MockTicker ticker = Ticker.newMockTicker();

    @TempDir
    Path dir;

    /** One AllocateBuffer per buffer and per growth, a Reallocate for the growth, one FreeBuffer per release. */
    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void bufferEventsFollowEveryBuffer(boolean direct, boolean fastThreadLocal) throws Exception {
        assumeTrue(PlatformDependent.isJfrEnabled(), "JFR is not available");
        final boolean spans = direct && directRegionsAreMapped();
        try (JfrEvents jfr = new JfrEvents(dir, false)) {
            final AdaptiveByteBufAllocator alloc = jfr.allocator(closer, ticker, Geometry.DEFAULTS, mmapWhereLinked());
            jfr.runOnThread(fastThreadLocal, () -> {
                final List<ByteBuf> buffers = new ArrayList<ByteBuf>();
                for (int size : new int[] {100, 5000, 70_000, 300_000}) {
                    buffers.add(direct ? alloc.directBuffer(size) : alloc.heapBuffer(size));
                }
                buffers.get(0).capacity(100_000);
                releaseAll(buffers);
            });
            jfr.stop();

            List<Integer> allocated = new ArrayList<Integer>();
            for (RecordedEvent event : jfr.events(AllocateBufferEvent.NAME)) {
                int size = event.getInt("size");
                allocated.add(size);
                assertEquals(direct, event.getBoolean("direct"));
                // Low-memory mode pools the small size classes only; mapped regions serve the largest sizes as spans.
                boolean pooled = !AdaptivePoolingAllocator.IS_LOW_MEM || size <= 16896 || spans && size > 256 * 1024;
                assertEquals(pooled, event.getBoolean("chunkPooled"), "size " + size);
                assertEquals(pooled && fastThreadLocal && PageStoreAllocators.THREAD_LOCAL_HEAPS,
                        event.getBoolean("chunkThreadLocal"), "size " + size);
            }
            Collections.sort(allocated);
            assertEquals(Arrays.asList(100, 5000, 70_000, 100_000, 300_000), allocated);
            List<RecordedEvent> grown = jfr.events(ReallocateBufferEvent.NAME);
            assertEquals(1, grown.size());
            assertEquals(100, grown.get(0).getInt("size"));
            assertEquals(100_000, grown.get(0).getInt("newCapacity"));
            List<Integer> freed = new ArrayList<Integer>();
            for (RecordedEvent event : jfr.events(FreeBufferEvent.NAME)) {
                freed.add(event.getInt("size"));
                assertEquals(direct, event.getBoolean("direct"));
            }
            Collections.sort(freed);
            assertEquals(Arrays.asList(5000, 70_000, 100_000, 300_000), freed);
        }
    }
}
