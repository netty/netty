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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.Random;
import java.util.concurrent.TimeUnit;

import static io.netty.incubator.allocator.BufferChecks.stamp;
import static io.netty.incubator.allocator.BufferChecks.verify;
import static io.netty.incubator.allocator.PageStoreAllocators.IDLE_DELAY_NANOS;
import static io.netty.incubator.allocator.PageStoreAllocators.mmapWhereLinked;
import static io.netty.incubator.allocator.PageStoreAllocators.newAllocator;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A seeded workload of direct buffers (allocate, grow, release, time passes): every live buffer keeps its bytes. */
class PageStoreBufferIntegrityTest {
    private static final int OPERATIONS = 512;
    private static final int ROUNDS = 4;
    private static final int MAX_LIVE = 32;
    private static final long MAX_LIVE_BYTES = 8 * 1024 * 1024;

    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();
    private final MockTicker ticker = Ticker.newMockTicker();

    @Test
    void randomWorkloadKeepsEveryBuffersBytes() throws Exception {
        AdaptiveByteBufAllocator alloc = newAllocator(closer, ticker, Geometry.SMALL_REGIONS, mmapWhereLinked());
        int segment = Geometry.SMALL_REGIONS.direct.segmentSize;
        int[] sizes = {1, 100, 1024, 5000, 20_000, 135_168, 300_000, 1_500_000, segment + 1};
        TestThreads.runOnThread(true, () -> {
            Random random = new Random(20261116L);
            ByteBuf[] live = new ByteBuf[MAX_LIVE];
            long[] seeds = new long[MAX_LIVE];
            int[] stamped = new int[MAX_LIVE];
            int count = 0;
            long liveBytes = 0;
            long seed = 1;
            try {
                for (int op = 0; op < OPERATIONS; op++) {
                    if (op > 0 && op % (OPERATIONS / ROUNDS) == 0) {
                        for (int i = 0; i < count; i++) {
                            verify(live[i], seeds[i], stamped[i]);
                        }
                        ticker.advance(IDLE_DELAY_NANOS + 1, TimeUnit.NANOSECONDS);
                    }
                    int action = random.nextInt(10);
                    int size = random.nextInt(8) == 0 ? sizes[random.nextInt(sizes.length)] : sizes[random.nextInt(5)];
                    if (action < 5 && count < MAX_LIVE && liveBytes + size <= MAX_LIVE_BYTES) {
                        ByteBuf buf = alloc.directBuffer(size);
                        stamp(buf, seed);
                        live[count] = buf;
                        seeds[count] = seed++;
                        stamped[count++] = size;
                        liveBytes += size;
                    } else if (action < 8 && count > 0) {
                        int i = random.nextInt(count);
                        verify(live[i], seeds[i], stamped[i]);
                        live[i].release();
                        liveBytes -= stamped[i];
                        count--;
                        live[i] = live[count];
                        seeds[i] = seeds[count];
                        stamped[i] = stamped[count];
                        live[count] = null;
                    } else if (count > 0) {
                        int i = random.nextInt(count);
                        int old = stamped[i];
                        int grown = (int) Math.min(Math.min(2L * segment, MAX_LIVE_BYTES - liveBytes + old),
                                old + 1 + random.nextInt(old));
                        if (grown > old) {
                            live[i].capacity(grown);
                            verify(live[i], seeds[i], old);
                            stamp(live[i], seeds[i], old, grown);
                            stamped[i] = grown;
                            liveBytes += grown - old;
                        }
                    }
                }
                for (int i = 0; i < count; i++) {
                    verify(live[i], seeds[i], stamped[i]);
                }
            } finally {
                for (int i = 0; i < count; i++) {
                    live[i].release();
                }
            }
        });
        alloc.close();
        assertEquals(0, alloc.usedDirectMemory());
    }
}
