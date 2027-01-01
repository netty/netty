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
import io.netty.util.internal.PlatformDependent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

final class PageStoreMmapCounterOffTest {
    private static final int REQUEST = 32 * 1024 * 1024;

    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();

    @BeforeEach
    void mappedWithTheCounterOffAndTheJdkLimitBelowTheRequest() {
        assumeTrue(Boolean.getBoolean("pagestore.test.mmapCounterOff"), "not a counter-off mmap execution");
        assertEquals(-1L, PlatformDependent.usedDirectMemory(), "Netty's direct memory counter is on");
        assertTrue(PageStoreConfig.MMAP, "mmap regions are off in this execution");
        assertTrue(LinuxMmapLinker.isAvailable(), "the execution does not link mmap(2)");
        assertTrue(PlatformDependent.maxDirectMemory() < REQUEST, "the JDK's limit does not refuse the request");
    }

    @Test
    void thePublicAllocatorMapsAndCountsItsMemory() {
        AdaptiveByteBufAllocator alloc = closer.add(new AdaptiveByteBufAllocator(true, false));
        ByteBuf run;
        try {
            run = alloc.directBuffer(REQUEST);
        } catch (OutOfMemoryError e) {
            // an OutOfMemoryError would end the whole JUnit run
            throw new AssertionError("a direct memory limit refused the request", e);
        }
        for (int at : new int[] {0, REQUEST / 2, REQUEST - 8}) {
            run.setLong(at, at + 1);
        }
        for (int at : new int[] {0, REQUEST / 2, REQUEST - 8}) {
            assertEquals(at + 1, run.getLong(at));
        }
        assertTrue(alloc.usedDirectMemory() >= REQUEST, "the mapped memory is not counted");
        run.release();
        assertEquals(0, alloc.usedDirectMemory(), "the release did not give the run back");
        alloc.close();
        assertEquals(0, alloc.usedDirectMemory());
    }
}
