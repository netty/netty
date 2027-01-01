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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import static io.netty.incubator.allocator.PageStoreAllocators.directRegionsAreMapped;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The public constructor by default, with the mmap property false, and with no regions, in separate executions.
 */
public class PageStoreMmapTest {
    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();

    private static final boolean NATIVE_ACCESS = Boolean.getBoolean("pagestore.test.nativeAccess")
            && "linux".equals(PlatformDependent.normalizedOs())
            && ("x86_64".equals(PlatformDependent.normalizedArch())
            || "aarch_64".equals(PlatformDependent.normalizedArch()));

    /** A region is then one segment, so a direct buffer above one has no run to take: freed with its release. */
    @Test
    void withoutMappedRegionsABufferAboveASegmentIsFreedWithItsRelease() {
        boolean turnedOff = "false".equals(System.getProperty("io.netty.allocator.pagestore.mmap"))
                || "0".equals(System.getProperty("io.netty.allocator.pagestore.segmentRegionSize"));
        assumeTrue(turnedOff || !directRegionsAreMapped(), "this execution has mapped regions");
        if (turnedOff && NATIVE_ACCESS) {
            assertTrue(LinuxMmapLinker.isAvailable(), "this execution has native access: mmap(2) would link");
        }
        AdaptiveByteBufAllocator allocator = closer.add(new AdaptiveByteBufAllocator(true, false));
        int size = PageStoreConfig.directDefaults().segmentSize + 1;
        ByteBuf buf = allocator.directBuffer(size);
        assertTrue(allocator.usedDirectMemory() >= size);
        buf.release();
        assertEquals(0, allocator.usedDirectMemory());
    }

    /** It takes consecutive segments of a region, and they go back with the purge, not with the release. */
    @Test
    void withMappedRegionsABufferAboveASegmentStaysHeldUntilThePurge() {
        assumeTrue(PageStoreConfig.MMAP && PageStoreConfig.SEGMENT_REGION_SIZE_BYTES > 0,
                "this execution has no mapped regions");
        if (NATIVE_ACCESS) {
            assertTrue(LinuxMmapLinker.isAvailable(), "this execution has native access: mmap(2) must link");
        }
        assumeTrue(LinuxMmapLinker.isAvailable(), "mmap(2) regions are not available here");
        AdaptiveByteBufAllocator allocator = closer.add(new AdaptiveByteBufAllocator(true, false));
        int size = PageStoreConfig.directDefaults().segmentSize + 1;
        ByteBuf buf = allocator.directBuffer(size);
        long held = allocator.usedDirectMemory();
        assertTrue(held >= size);
        buf.release();
        assertEquals(held, allocator.usedDirectMemory());
    }
}
