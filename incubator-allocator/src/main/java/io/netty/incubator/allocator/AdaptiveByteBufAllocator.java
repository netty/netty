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
import io.netty.buffer.AbstractByteBufAllocator;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufAllocatorMetric;
import io.netty.buffer.ByteBufAllocatorMetricProvider;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.SystemPropertyUtil;
import io.netty.util.internal.UnstableApi;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.util.concurrent.Executor;
import java.util.function.Function;

/**
 * An experimental pooling {@link ByteBufAllocator} on a shared page store: roll it out slowly and monitor application
 * performance. See {@code AdaptivePoolingAllocator}.
 */
@UnstableApi
public final class AdaptiveByteBufAllocator extends AbstractByteBufAllocator
        implements ByteBufAllocatorMetricProvider, ByteBufAllocatorMetric {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(AdaptiveByteBufAllocator.class);
    private static final boolean DEFAULT_USE_CACHED_MAGAZINES_FOR_NON_EVENT_LOOP_THREADS;

    static {
        DEFAULT_USE_CACHED_MAGAZINES_FOR_NON_EVENT_LOOP_THREADS = SystemPropertyUtil.getBoolean(
                "io.netty.allocator.pagestore.useCachedMagazinesForNonEventLoopThreads", false);
        logger.debug("-Dio.netty.allocator.pagestore.useCachedMagazinesForNonEventLoopThreads: {}",
                DEFAULT_USE_CACHED_MAGAZINES_FOR_NON_EVENT_LOOP_THREADS);
    }

    private final AdaptivePoolingAllocator direct;
    private final AdaptivePoolingAllocator heap;

    /** Prefers direct buffers unless {@code -Dio.netty.noPreferDirect=true}. */
    public AdaptiveByteBufAllocator() {
        this(!PlatformDependent.isExplicitNoPreferDirect());
    }

    /** Buffers are direct if {@code preferDirect}. */
    public AdaptiveByteBufAllocator(boolean preferDirect) {
        this(preferDirect, DEFAULT_USE_CACHED_MAGAZINES_FOR_NON_EVENT_LOOP_THREADS);
    }

    /**
     * {@code useCacheForNonEventLoopThreads}: a heap per FastThreadLocalThread, not only per event loop thread; the
     * purge task does not clean these up.
     */
    public AdaptiveByteBufAllocator(boolean preferDirect, boolean useCacheForNonEventLoopThreads) {
        this(preferDirect, useCacheForNonEventLoopThreads, PageStoreConfig.directDefaults(),
                PageStoreConfig.heapDefaults(), defaultMmapSource(),
                Ticker.systemTicker(), PageStoreConfig.PURGE_WHEN_IDLE ? PurgeThread.INSTANCE : null);
    }

    /**
     * {@code mmap} {@code null}, or returning {@code null}: one-segment regions from the memory source.
     * {@code purgeExecutor}, {@code null} for none: see {@link PageStore#PageStore}.
     */
    AdaptiveByteBufAllocator(boolean preferDirect, boolean useCacheForNonEventLoopThreads,
                             PageStoreConfig directConfig, PageStoreConfig heapConfig,
                             Function<? super AdaptiveByteBufAllocator, ? extends MmapRegionSource> mmap,
                             Ticker ticker, Executor purgeExecutor) {
        super(preferDirect);
        direct = new AdaptivePoolingAllocator(new DirectChunkAllocator(this), true, useCacheForNonEventLoopThreads,
                mmap == null ? null : mmap.apply(this), directConfig, ticker, purgeExecutor);
        heap = new AdaptivePoolingAllocator(new HeapChunkAllocator(this), false, useCacheForNonEventLoopThreads, null,
                heapConfig, ticker, purgeExecutor);
    }

    /** mmap regions unless turned off, where {@link LinuxMmapLinker} is available; else {@code null}. */
    private static Function<AdaptiveByteBufAllocator, MmapRegionSource> defaultMmapSource() {
        if (!PageStoreConfig.MMAP) {
            logger.debug("Direct regions: one segment each from malloc, "
                    + "-Dio.netty.allocator.pagestore.mmap is false");
        } else if (PageStoreConfig.SEGMENT_REGION_SIZE_BYTES <= 0) {
            logger.debug("Direct regions: one segment each from malloc, "
                    + "-Dio.netty.allocator.pagestore.segmentRegionSize is 0");
        } else if (!LinuxMmapLinker.isAvailable()) {
            logger.debug("Direct regions: one segment each from malloc, mmap(2) is not available: {}",
                    LinuxMmapLinker.unavailabilityCause().toString());
        } else {
            logger.debug("Direct regions: {} bytes each, mmap(2)", PageStoreConfig.SEGMENT_REGION_SIZE_BYTES);
            MmapRegionSource.warnIfKernelPredates617();
            return new Function<AdaptiveByteBufAllocator, MmapRegionSource>() {
                @Override
                public MmapRegionSource apply(AdaptiveByteBufAllocator allocator) {
                    return new MmapRegionSource(allocator);
                }
            };
        }
        return null;
    }

    @Override
    protected ByteBuf newHeapBuffer(int initialCapacity, int maxCapacity) {
        return toLeakAwareBuffer(heap.allocate(initialCapacity, maxCapacity));
    }

    @Override
    protected ByteBuf newDirectBuffer(int initialCapacity, int maxCapacity) {
        return toLeakAwareBuffer(direct.allocate(initialCapacity, maxCapacity));
    }

    @Override
    public boolean isDirectBufferPooled() {
        return true;
    }

    @Override
    public long usedHeapMemory() {
        return heap.usedMemory();
    }

    @Override
    public long usedDirectMemory() {
        return direct.usedMemory();
    }

    @Override
    public ByteBufAllocatorMetric metric() {
        return this;
    }

    /** For tests: otherwise the finalizer frees the memory. No live buffer of either half. */
    void close() {
        try {
            direct.close();
        } finally {
            heap.close();
        }
    }

    private static final class HeapChunkAllocator implements MemorySource {
        private final ByteBufAllocator allocator;

        private HeapChunkAllocator(ByteBufAllocator allocator) {
            this.allocator = allocator;
        }

        @Override
        public AbstractByteBuf allocate(int initialCapacity, int maxCapacity) {
            return Roots.heap(allocator, initialCapacity, maxCapacity);
        }
    }

    private static final class DirectChunkAllocator implements MemorySource {
        private final ByteBufAllocator allocator;

        private DirectChunkAllocator(ByteBufAllocator allocator) {
            this.allocator = allocator;
        }

        @Override
        public AbstractByteBuf allocate(int initialCapacity, int maxCapacity) {
            return Roots.direct(allocator, initialCapacity, maxCapacity);
        }
    }
}
