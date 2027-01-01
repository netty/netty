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

import io.netty.util.internal.SystemPropertyUtil;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.util.concurrent.TimeUnit;

/** Immutable geometry of one {@link PageStore}: slice, segment, region, idle delay. */
final class PageStoreConfig {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(PageStoreConfig.class);
    /** A power of two. */
    static final int SLICE_SIZE_BYTES = 64 * 1024;
    /** One bit per slice in a segment's bitmap. */
    private static final int MAX_SEGMENT_SIZE_BYTES = Long.SIZE * SLICE_SIZE_BYTES;
    /** {@code io.netty.allocator.pagestore.segmentSize}: the segment size, a multiple of 2 MiB. */
    private static final int SEGMENT_SIZE_BYTES = clampSegmentSize(SystemPropertyUtil.getInt(
            "io.netty.allocator.pagestore.segmentSize",
            AdaptivePoolingAllocator.IS_LOW_MEM ? 2 * 1024 * 1024 : MAX_SEGMENT_SIZE_BYTES));
    private static final int SEGMENT_SIZE_UNIT_BYTES = 2 * 1024 * 1024;
    /** {@code io.netty.allocator.pagestore.mmap}: direct memory from {@code mmap(2)} where it works; default true. */
    static final boolean MMAP = SystemPropertyUtil.getBoolean("io.netty.allocator.pagestore.mmap", true);
    /** {@code io.netty.allocator.pagestore.segmentRegionSize}: size of the {@code mmap} regions; 0: {@code malloc}. */
    static final int SEGMENT_REGION_SIZE_BYTES = clampRegionSize(SystemPropertyUtil.getInt(
            "io.netty.allocator.pagestore.segmentRegionSize", defaultRegionSize(SEGMENT_SIZE_BYTES)));

    /** {@code io.netty.allocator.pagestore.purgeDelay}: unused memory goes back in about this many ms. */
    private static final long PURGE_DELAY_MILLIS = clamp(
            SystemPropertyUtil.getLong("io.netty.allocator.pagestore.purgeDelay", 16000), 1000, 600000);
    /**
     * A quarter of the property: releasing an idle size class's chunks can take three of these, four or more in an
     * event loop's heap, and purging them one more.
     */
    private static final long IDLE_DELAY_NANOS = TimeUnit.MILLISECONDS.toNanos(PURGE_DELAY_MILLIS) / 4;

    /** {@code io.netty.allocator.pagestore.purgeWhenIdle}: a task per store on {@link PurgeThread}; default true. */
    static final boolean PURGE_WHEN_IDLE =
            SystemPropertyUtil.getBoolean("io.netty.allocator.pagestore.purgeWhenIdle", true);

    /** The fewest slices of a heap allocator's segment: one buffer of the largest size class takes 3. */
    private static final int MIN_HEAP_SEGMENT_SLICES = 3;

    /** {@code io.netty.allocator.pagestore.heapSegmentSize}: by default one slice less than the direct segment. */
    private static final int HEAP_SEGMENT_SIZE_BYTES = clampHeapSegmentSize(SystemPropertyUtil.getInt(
            "io.netty.allocator.pagestore.heapSegmentSize", SEGMENT_SIZE_BYTES - SLICE_SIZE_BYTES));

    static {
        logEffective("segmentSize", SEGMENT_SIZE_BYTES);
        logEffective("segmentRegionSize", SEGMENT_REGION_SIZE_BYTES);
        logEffective("heapSegmentSize", HEAP_SEGMENT_SIZE_BYTES);
        logEffective("purgeDelay", PURGE_DELAY_MILLIS);
        logger.debug("-Dio.netty.allocator.pagestore.purgeWhenIdle: {}", PURGE_WHEN_IDLE);
    }

    // logs the value in use, and warns if the property was set and then rounded or clamped
    private static void logEffective(String name, long effective) {
        String property = "io.netty.allocator.pagestore." + name;
        logger.debug("-D{}: {}", property, effective);
        String set = SystemPropertyUtil.get(property);
        if (set == null) {
            return;
        }
        long asked;
        try {
            asked = Long.parseLong(set.trim());
        } catch (NumberFormatException e) {
            return;
        }
        if (asked != effective) {
            logger.warn("-D{}={} was changed to {}", property, set, effective);
        }
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static long round(long value, long unit) {
        return Math.round((double) value / unit) * unit;
    }

    private static int defaultRegionSize(int segmentSize) {
        return Long.SIZE * segmentSize;
    }

    private static int clampRegionSize(int size) {
        if (size == 0) {
            return 0;
        }
        return (int) clamp(round(size, SEGMENT_SIZE_BYTES), 2L * SEGMENT_SIZE_BYTES,
                (long) Long.SIZE * SEGMENT_SIZE_BYTES);
    }

    private static int clampSegmentSize(int size) {
        return (int) clamp(round(size, SEGMENT_SIZE_UNIT_BYTES), SEGMENT_SIZE_UNIT_BYTES, MAX_SEGMENT_SIZE_BYTES);
    }

    private static int clampHeapSegmentSize(int size) {
        return (int) clamp(size / SLICE_SIZE_BYTES, MIN_HEAP_SEGMENT_SLICES, Long.SIZE) * SLICE_SIZE_BYTES;
    }

    final int segmentSize;
    final int sliceSize;
    final int sliceShift;
    /** How long memory lies unused before a step gives it back: a quarter of the {@code purgeDelay} property. */
    final long idleDelayNanos;
    /** The purge task's period, and the least time between the starts of two sweeps. */
    final long purgeCheckNanos;
    /**
     * 1 to {@link Long#SIZE} segments if mapped, at least 2 from the property; one segment after {@link
     * #withMallocRegions}; 0: none mapped.
     */
    final int regionSize;

    PageStoreConfig(int segmentSize, long idleDelayNanos, int regionSize) {
        this.segmentSize = segmentSize;
        sliceSize = SLICE_SIZE_BYTES;
        sliceShift = Integer.numberOfTrailingZeros(SLICE_SIZE_BYTES);
        this.idleDelayNanos = idleDelayNanos;
        purgeCheckNanos = idleDelayNanos >>> 2;
        assert regionSize >= 0 && regionSize % segmentSize == 0 && regionSize / segmentSize <= Long.SIZE : regionSize;
        this.regionSize = regionSize;
    }

    /** For a store without {@code mmap}: regions of one segment from the memory source. */
    PageStoreConfig withMallocRegions() {
        return new PageStoreConfig(segmentSize, idleDelayNanos, segmentSize);
    }

    static PageStoreConfig heapDefaults() {
        return new PageStoreConfig(HEAP_SEGMENT_SIZE_BYTES, IDLE_DELAY_NANOS, 0);
    }

    static PageStoreConfig directDefaults() {
        return new PageStoreConfig(SEGMENT_SIZE_BYTES, IDLE_DELAY_NANOS, SEGMENT_REGION_SIZE_BYTES);
    }

    int segmentsPerRegion() {
        return regionSize / segmentSize;
    }

    int slicesPerSegment() {
        return segmentSize / sliceSize;
    }
}
