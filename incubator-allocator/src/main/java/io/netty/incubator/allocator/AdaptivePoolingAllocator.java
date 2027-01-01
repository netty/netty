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
import io.netty.buffer.ByteBuf;
import io.netty.incubator.allocator.SizeClassMagazine.SizeClassedChunk;
import io.netty.util.NettyRuntime;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.FastThreadLocal;
import io.netty.util.concurrent.FastThreadLocalThread;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.MathUtil;
import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.SystemPropertyUtil;
import io.netty.util.internal.ThreadExecutorMap;
import io.netty.util.internal.UnstableApi;

import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.StampedLock;

/**
 * A pooling allocator over one {@link PageStore}. A buffer of a size class ({@link SizeClassTable#SIZES}) is a slot of
 * a {@link SizeClassedChunk}; above them, up to a segment, it has a span of slices of its own ({@link
 * Heap#allocateLarge}); any other, and one no heap can serve, has a {@link OneShotChunk}.
 * <p>
 * Chunks belong to a {@link Heap}. Each thread that runs an event executor has its own, without a lock, except,
 * by default, in low-memory mode; the others share stripes, each under a lock, picked by thread id and added when
 * threads collide.
 * <p>
 * The owner thread, or a thread that gets the stripe's lock, returns a slot to its chunk directly. Any other pushes it
 * on the chunk's lock-free list and leaves a note for the owner.
 */
@UnstableApi
final class AdaptivePoolingAllocator {
    private static final int LOW_MEM_THRESHOLD = 512 * 1024 * 1024;
    static final boolean IS_LOW_MEM = SystemPropertyUtil.getBoolean(
            "io.netty.allocator.pagestore.lowMemory",
            Runtime.getRuntime().maxMemory() <= LOW_MEM_THRESHOLD);

    private static final boolean DISABLE_THREAD_LOCAL_MAGAZINES_ON_LOW_MEM = SystemPropertyUtil.getBoolean(
            "io.netty.allocator.pagestore.disableThreadLocalMagazinesOnLowMemory", true);
    private static final boolean THREAD_LOCAL_HEAPS = !IS_LOW_MEM || !DISABLE_THREAD_LOCAL_MAGAZINES_ON_LOW_MEM;

    private static final AtomicReferenceFieldUpdater<AdaptivePoolingAllocator, Heap[]> STRIPES =
            AtomicReferenceFieldUpdater.newUpdater(AdaptivePoolingAllocator.class, Heap[].class, "stripes");
    private static final AtomicReferenceFieldUpdater<AdaptivePoolingAllocator, SizeClassedChunk> ABANDONED =
            AtomicReferenceFieldUpdater.newUpdater(AdaptivePoolingAllocator.class, SizeClassedChunk.class, "abandoned");
    private static final int EXPANSION_ATTEMPTS = 3;
    private static final int MAX_STRIPES = IS_LOW_MEM ? 1 :
            MathUtil.safeFindNextPositivePowerOfTwo(NettyRuntime.availableProcessors() * 2);
    /** Above this size low-memory mode uses spans of mapped regions, if any; elsewhere both sides end the same. */
    private static final int MAX_POOLED_BUF_SIZE = IS_LOW_MEM ? 256 * 1024 : 1024 * 1024;

    /**
     * {@code io.netty.allocator.pagestore.chunkPurgeInterval}: every this many chunks' worth of allocations, a
     * size-class magazine applies the notes of other threads and runs the checks of its heap and of the store.
     */
    static final int CHUNK_PURGE_INTERVAL = (int) Math.max(1, Math.min(Integer.MAX_VALUE,
            SystemPropertyUtil.getLong("io.netty.allocator.pagestore.chunkPurgeInterval", 4L)));

    /**
     * {@code io.netty.allocator.pagestore.magazineBufferQueueCapacity}: {@link AdaptiveByteBuf} objects a heap keeps
     * for reuse, and as many again that other threads returned (the objects only, not their memory).
     */
    static final int MAGAZINE_BUFFER_QUEUE_CAPACITY = SystemPropertyUtil.getInt(
            "io.netty.allocator.pagestore.magazineBufferQueueCapacity", 1024);

    static {
        if (MAGAZINE_BUFFER_QUEUE_CAPACITY < 2) {
            throw new IllegalArgumentException("MAGAZINE_BUFFER_QUEUE_CAPACITY: " + MAGAZINE_BUFFER_QUEUE_CAPACITY
                    + " (expected: >= " + 2 + ')');
        }
    }

    /** Largest size served by a size class in low-memory mode: the size classes above it are not pooled there. */
    private static final int LOW_MEM_MAX_SIZE_CLASS = 16896;

    private static final int POOLED_SIZE_CLASSES_COUNT =
            IS_LOW_MEM ? SizeClassTable.sizeClassIndex(LOW_MEM_MAX_SIZE_CLASS) + 1 : SizeClassTable.SIZES_COUNT;

    private final LongAdder usedMemory = new LongAdder();
    /**
     * The stripes, a power of two: replaced by one twice as long, up to {@link #MAX_STRIPES}, when threads that found
     * every stripe busy ask for it.
     */
    private volatile Heap[] stripes;

    private final FastThreadLocal<Heap> threadLocalHeap;
    /** Open event loop heaps: added and removed by their threads; the purge task removes a shutting down loop's. */
    private final Queue<Heap> loopHeaps = new ConcurrentLinkedQueue<Heap>();

    final SizeClassTable table;
    final PageStore pageStore;
    /**
     * The largest buffer that is a span of slices, a whole segment; above it, consecutive whole segments ({@link
     * PageStore#claimSegments}). In low-memory mode only while {@link #storeServes}.
     */
    private final int largeSpanLimit;
    /** Chunks abandoned since the last drain, a stack linked through {@code nextAbandoned}: see {@link #abandon}. */
    private volatile SizeClassedChunk abandoned;
    /**
     * Its holder owns the abandoned chunks. A reclaim, which may hold a stripe's lock, and the close wait for it, also
     * as the purger; a sweep, which may run inside an allocation, only tries it. So its holder must not wait for the
     * lock of a heap or of the store, nor for {@code PageStore.purging}.
     */
    private final ReentrantLock abandonedLock = new ReentrantLock();
    /** Under {@link #abandonedLock}: abandoned chunks with buffers out, via {@code nextAbandoned}. */
    private SizeClassedChunk waiting;

    /** {@code mmap}, {@code ticker} and {@code purgeExecutor}: see {@link PageStore#PageStore}. */
    AdaptivePoolingAllocator(MemorySource memory, boolean direct, boolean useCacheForNonEventLoopThreads,
                             MmapRegionSource mmap, PageStoreConfig config, Ticker ticker,
                             Executor purgeExecutor) {
        // heap memory is not coloured
        table = new SizeClassTable(config, direct);
        pageStore = new PageStore(this, config, memory, mmap, ticker, purgeExecutor);
        largeSpanLimit = config.segmentSize;
        stripes = new Heap[] {new Heap(this, new StampedLock(), null, null)};

        threadLocalHeap = THREAD_LOCAL_HEAPS ? new FastThreadLocal<Heap>() {
            @Override
            protected Heap initialValue() {
                EventExecutor executor = ThreadExecutorMap.currentExecutor();
                if (executor == null && !useCacheForNonEventLoopThreads) {
                    return null;
                }
                EventExecutor cleanupExecutor = purgeExecutor != null ? executor : null;
                Heap heap = new Heap(AdaptivePoolingAllocator.this, null, Thread.currentThread(), cleanupExecutor);
                if (cleanupExecutor != null) {
                    loopHeaps.add(heap);
                    // after the add: see where the task stops
                    pageStore.requestHeapVisit();
                }
                return heap;
            }

            @Override
            protected void onRemoval(final Heap heap) throws Exception {
                if (heap != null) {
                    try {
                        heap.close();
                    } finally {
                        loopHeaps.remove(heap);
                    }
                }
            }
        } : null;
        if (PlatformDependent.isJfrEnabled()) {
            PageStoreJfr.allocatorCreated();
        }
    }

    ByteBuf allocate(int size, int maxCapacity) {
        return allocate(size, maxCapacity, Thread.currentThread(), null);
    }

    private AdaptiveByteBuf allocate(int size, int maxCapacity, Thread currentThread, AdaptiveByteBuf buf) {
        AdaptiveByteBuf allocated = null;
        if (size <= MAX_POOLED_BUF_SIZE) {
            final int index = SizeClassTable.sizeClassIndex(size);
            // Above the size classes: a thread with its own heap never takes a stripe lock for these either.
            if (index < POOLED_SIZE_CLASSES_COUNT || !IS_LOW_MEM) {
                Heap heap = null;
                if (THREAD_LOCAL_HEAPS && FastThreadLocalThread.currentThreadWillCleanupFastThreadLocals()) {
                    heap = threadLocalHeap.get();
                }
                allocated = heap != null ? heap.allocateOwned(index, size, maxCapacity, buf)
                        : allocateShared(index, size, maxCapacity, currentThread, buf);
            }
        }
        if (allocated == null) {
            allocated = allocateFallback(size, maxCapacity, buf);
        }
        return allocated;
    }

    /**
     * A slot or span of the first stripe whose lock is free, each tried twice a scan. {@code null} when all stayed
     * busy after {@link #EXPANSION_ATTEMPTS} expansions, or sooner if none can be added.
     */
    private AdaptiveByteBuf allocateShared(int sizeClassIndex, int size, int maxCapacity,
                                             Thread currentThread, AdaptiveByteBuf buf) {
        int threadIdx = threadIndex(currentThread);
        int expansions = 0;
        Heap[] current;
        do {
            current = stripes;
            int scanLength = current.length;
            int mask = scanLength - 1;
            int start = threadIdx & mask;
            for (int i = 0, m = scanLength << 1; i < m; i++) {
                AdaptiveByteBuf result = current[(start + i) & mask]
                        .tryAllocate(sizeClassIndex, size, maxCapacity, buf);
                if (result != null) {
                    return result;
                }
            }
            expansions++;
        } while (expansions <= EXPANSION_ATTEMPTS && tryExpandStripes(current));

        return null;
    }

    /**
     * Replaces the stripes a scan found busy by a copy twice as long; whether the scan should go again. A thread that
     * loses the race drops its new stripes.
     */
    private boolean tryExpandStripes(Heap[] observed) {
        Heap[] current = stripes;
        if (current != observed) {
            return true;
        }
        if (current.length >= MAX_STRIPES) {
            return false;
        }
        Heap[] grown = Arrays.copyOf(current, current.length << 1);
        for (int i = current.length; i < grown.length; i++) {
            grown[i] = new Heap(this, new StampedLock(), null, null);
        }
        STRIPES.compareAndSet(this, current, grown);
        return true;
    }

    /**
     * For {@link PageStore#reclaim}: {@code held}, else the calling thread's own heap, and every stripe whose lock is
     * free give back their empty chunks; other threads' heaps stay as they are.
     */
    void releaseEmptyChunks(Heap held) {
        Heap own = held != null ? held : ownHeapOfCurrentThread();
        if (own != null) {
            own.releaseEmptyChunks();
        }
        for (Heap stripe : stripes) {
            if (stripe == own) {
                continue;
            }
            stripe.tryReleaseEmptyChunks();
        }
    }

    /**
     * The purge task: releases the chunks of the stripes' idle size classes; whether a stripe is to be visited again
     * ({@link Heap#tryReleaseIdleClasses}).
     */
    boolean releaseIdleStripeClasses(long now) {
        boolean active = false;
        for (Heap stripe : stripes) {
            active |= stripe.tryReleaseIdleClasses(now);
        }
        return active;
    }

    /** The purge task: whether a heap of an event loop is open. */
    boolean hasLoopHeaps() {
        return !loopHeaps.isEmpty();
    }

    /** The purge task: asks the event loops whose heap has something to clean up to do it. */
    void submitLoopCleanups() {
        for (Heap heap : loopHeaps) {
            if (!heap.submitCleanupIfNeeded()) {
                // the loop shuts down: in the list, its heap would keep the purge task running for as long as the
                // loop's thread goes on; the heap closes with that thread
                loopHeaps.remove(heap);
            }
        }
    }

    /** The calling thread's own heap if it has one, never made here. */
    private Heap ownHeapOfCurrentThread() {
        return THREAD_LOCAL_HEAPS && FastThreadLocalThread.currentThreadWillCleanupFastThreadLocals()
                ? threadLocalHeap.getIfExists() : null;
    }

    /**
     * Whether the store serves a buffer above {@link #MAX_POOLED_BUF_SIZE}, rather than the OS allocator: always,
     * except in low-memory mode, where only while the store has mapped regions.
     */
    private boolean storeServes() {
        return !IS_LOW_MEM || pageStore.mapsNewRegions();
    }

    private AdaptiveByteBuf allocateFallback(int size, int maxCapacity, AdaptiveByteBuf buf) {
        if (size > MAX_POOLED_BUF_SIZE && size <= largeSpanLimit && storeServes()) {
            AdaptiveByteBuf spanned = allocateLargeSpan(size, maxCapacity, buf);
            if (spanned != null) {
                return spanned;
            }
        }
        return allocateOneShot(size, maxCapacity, buf, null);
    }

    /** A buffer with a chunk of its own; {@code heap} is as for {@link PageStore#reclaim}. */
    AdaptiveByteBuf allocateOneShot(int size, int maxCapacity, AdaptiveByteBuf buf, Heap heap) {
        // the purge check runs from the heaps' tick and span paths, which these buffers skip: run it here, except
        // under a stripe's lock, where the stripe runs it after its unlock
        PageStore store = pageStore;
        if (heap == null || heap.owner != null) {
            store.purgeIfDue(store.nanoTime());
        }
        if (buf == null) {
            buf = newFallbackBuffer();
        }
        OneShotChunk chunk = size > largeSpanLimit && storeServes() ? newStoreOneShot(size, heap) : null;
        if (chunk == null) {
            chunk = new OneShotChunk(allocateOwn(size, maxCapacity, heap), this, null, 0, 0);
            memoryCommitted(chunk.delegateAddress, chunk.capacity, chunk.delegate.isDirect(), false, false);
        }
        boolean initialized = false;
        try {
            buf.init(chunk.delegate, chunk, chunk.base, size, size, maxCapacity);
            initialized = true;
        } finally {
            if (!initialized) {
                chunk.releaseBytes(0, size);
            }
        }
        return buf;
    }

    /** If the direct memory limit refuses it, tries once more after a {@link PageStore#reclaim}. */
    private AbstractByteBuf allocateOwn(int size, int maxCapacity, Heap heap) {
        try {
            return pageStore.allocateOwn(size, maxCapacity);
        } catch (OutOfMemoryError e) {
            if (!pageStore.reclaimCanServe(e)) {
                throw e;
            }
            pageStore.reclaim(heap);
            return pageStore.allocateOwn(size, maxCapacity);
        }
    }

    /** A span of the calling thread's heap, or of a stripe; {@code null} when every stripe is busy. */
    private AdaptiveByteBuf allocateLargeSpan(int size, int maxCapacity, AdaptiveByteBuf buf) {
        Thread current = Thread.currentThread();
        if (THREAD_LOCAL_HEAPS && FastThreadLocalThread.currentThreadWillCleanupFastThreadLocals()) {
            Heap heap = threadLocalHeap.get();
            if (heap != null) {
                return heap.allocateLarge(size, maxCapacity, buf, buf != null);
            }
        }
        return allocateShared(SizeClassTable.SIZES_COUNT, size, maxCapacity, current, buf);
    }

    /** A one-shot chunk of consecutive whole segments of the page store; {@code null} when no region can hold them. */
    private OneShotChunk newStoreOneShot(int size, Heap heap) {
        PageStore store = pageStore;
        int segmentSize = store.config.segmentSize;
        int segmentCount = (int) ((size + (long) segmentSize - 1) / segmentSize);
        long location = store.claimSegments(segmentCount, heap);
        if (location < 0) {
            return null;
        }
        Region region = store.region(location);
        int firstSegment = store.firstSegment(location);
        boolean made = false;
        try {
            OneShotChunk chunk = new OneShotChunk(region.buffer, this, region, firstSegment, segmentCount);
            made = true;
            return chunk;
        } finally {
            if (!made) {
                region.releaseSegments(firstSegment, segmentCount);
            }
        }
    }

    private static AdaptiveByteBuf newFallbackBuffer() {
        return new AdaptiveByteBuf(null);
    }

    void reallocate(int size, int maxCapacity, AdaptiveByteBuf into) {
        AdaptiveByteBuf result = allocate(size, maxCapacity, Thread.currentThread(), into);
        assert result == into : "Re-allocation created separate buffer instance";
    }

    /** Bytes of committed slices, of regions allocated whole, and of one-shot allocations of their own. */
    long usedMemory() {
        return usedMemory.sum();
    }

    /** Just committed: a one-shot allocation, slices of a mapped region, or a region allocated whole. */
    void memoryCommitted(long address, int bytes, boolean direct, boolean pooled, boolean threadLocal) {
        usedMemory.add(bytes);
        MemoryEvents.allocated(address, bytes, direct, pooled, threadLocal);
    }

    /** Given back to the OS or the JVM, or about to be. */
    void memoryReleased(long address, int bytes, boolean direct, boolean pooled) {
        usedMemory.add(-bytes);
        MemoryEvents.freed(address, bytes, direct, pooled);
    }

    @SuppressWarnings({"FinalizeDeclaration", "deprecation"})
    @Override
    protected void finalize() throws Throwable {
        try {
            free();
        } finally {
            super.finalize();
        }
    }

    /** Frees the calling thread's heap, the striped heaps and the store's regions. Only with no live buffer. */
    void close() {
        if (threadLocalHeap != null) {
            threadLocalHeap.remove();
        }
        free();
    }

    private void free() {
        Throwable failure = null;
        try {
            for (Heap stripe : stripes) {
                try {
                    stripe.close();
                } catch (Throwable t) {
                    if (failure == null) {
                        failure = t;
                    } else {
                        failure.addSuppressed(t);
                    }
                }
            }
        } finally {
            try {
                pageStore.close();
            } catch (Throwable t) {
                if (failure == null) {
                    failure = t;
                } else {
                    failure.addSuppressed(t);
                }
            }
        }
        if (failure != null) {
            PlatformDependent.throwException(failure);
        }
    }

    /** Any thread, for a chunk whose heap closed with buffers out: {@link #abandonedLock} guards it from now on. */
    void abandon(SizeClassedChunk chunk) {
        SizeClassedChunk head;
        do {
            head = abandoned;
            chunk.nextAbandoned = head;
        } while (!ABANDONED.compareAndSet(this, head, chunk));
        PageStore store = pageStore;
        store.armPurge(store.nanoTime());
    }

    /**
     * Any thread: of the abandoned chunks, those with all buffers back give their spans back; the rest wait for the
     * next sweep, reclaim or close, and ask for none. Returns false, having done nothing, if another thread is at it
     * and this one is not to {@code wait}.
     */
    boolean drainAbandonedChunks(boolean wait) {
        if (wait) {
            abandonedLock.lock();
        } else if (!abandonedLock.tryLock()) {
            return false;
        }
        try {
            SizeClassedChunk taken = abandoned == null ? null : ABANDONED.getAndSet(this, null);
            SizeClassedChunk busy = waiting;
            // a throw leaks the chunks: kept, one that already gave its span back would free it twice
            waiting = null;
            SizeClassedChunk kept = retainBusyAbandonedChunks(busy, null);
            waiting = retainBusyAbandonedChunks(taken, kept);
        } finally {
            abandonedLock.unlock();
        }
        return true;
    }

    /** Under the lock: gives back the spans it can of the chain from {@code chunk}; the rest on {@code kept}. */
    private static SizeClassedChunk retainBusyAbandonedChunks(SizeClassedChunk chunk, SizeClassedChunk kept) {
        while (chunk != null) {
            SizeClassedChunk next = chunk.nextAbandoned;
            if (chunk.magazine.heap.tryReleaseAbandonedSpan(chunk)) {
                chunk.nextAbandoned = null;
            } else {
                chunk.nextAbandoned = kept;
                kept = chunk;
            }
            chunk = next;
        }
        return kept;
    }

    private static int threadIndex(Thread t) {
        int id = (int) t.getId();
        return id ^ (id >>> 16);
    }

    /**
     * One buffer that owns its memory, freed with it: whole segments of a region for a buffer above a segment ({@link
     * PageStore#claimSegments}), else memory of its own ({@link PageStore#allocateOwn}).
     */
    private static final class OneShotChunk extends Chunk {
        /** The region of the {@link #segmentCount} segments from {@link #firstSegment} this buffer holds, or null. */
        private final Region region;
        private final int firstSegment;
        private final int segmentCount;
        /** Where those segments start in {@code delegate}, the region's buffer; 0 for an allocation of its own. */
        private final int base;

        OneShotChunk(AbstractByteBuf delegate, AdaptivePoolingAllocator allocator, Region region, int firstSegment,
                     int segmentCount) {
            super(delegate, allocator, false,
                    region != null ? segmentCount * region.store.config.segmentSize : delegate.capacity());
            this.region = region;
            this.firstSegment = firstSegment;
            this.segmentCount = segmentCount;
            base = region != null ? firstSegment * region.store.config.segmentSize : 0;
        }

        /**
         * Any thread, once: the region frees the segments (and may purge them first), or the allocation is freed.
         */
        @Override
        void releaseBytes(int offset, int length) {
            if (region != null) {
                region.releaseSegments(firstSegment, segmentCount);
            } else {
                allocator.memoryReleased(delegateAddress, capacity, delegate.isDirect(), false);
                delegate.release();
            }
        }
    }
}
