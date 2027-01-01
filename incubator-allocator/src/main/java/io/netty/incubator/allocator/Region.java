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
import io.netty.util.internal.PlatformDependent;

/**
 * A piece of a {@link PageStore}'s memory cut into {@link #segmentCount} segments: mapped by {@link #source}, or, with
 * {@link #source} {@code null}, one segment from the {@link MemorySource}, given back whole once every slice is idle.
 * Segments are claimed and freed by CAS from any thread; {@link #releaseMemory} holds them all.
 */
final class Region {
    final PageStore store;
    final AbstractByteBuf buffer;
    private final MmapRegionSource source;
    final boolean mapped;
    /** Asks for huge pages and holds only runs of {@code PageStore.HUGE_RUN_BYTES} or more. */
    final boolean huge;
    final int segmentCount;
    private final int length;
    final Segment[] segments;
    /** Place in the store's regions; the high half of its segments' ids. */
    final int index;
    /**
     * Set holding every segment, under the store's lock or by {@link PageStore#close} once that closed the store:
     * nothing claims in it after.
     */
    volatile boolean released;

    Region(PageStore store, AbstractByteBuf buffer, MmapRegionSource source, int segmentCount, long committedAt,
           int index, boolean huge) {
        assert segmentCount > 0 && segmentCount <= Long.SIZE;
        this.store = store;
        this.buffer = buffer;
        this.source = source;
        mapped = source != null;
        this.huge = huge;
        this.segmentCount = segmentCount;
        this.index = index;
        PageStoreConfig config = store.config;
        int size = config.segmentSize;
        length = segmentCount * size;
        segments = new Segment[segmentCount];
        for (int segmentIndex = 0; segmentIndex < segmentCount; segmentIndex++) {
            segments[segmentIndex] = new Segment(buffer, segmentIndex * size, size, config.sliceSize, this,
                    segmentIndex, source == null, committedAt);
        }
    }

    /** Any thread: claims {@code n} consecutive empty segments whole, each by CAS; the first's index, or -1. */
    int claimSegments(int n) {
        Segment[] segments = this.segments;
        int first = 0;
        while (first + n <= segments.length) {
            int end = first;
            while (end < first + n && segments[end].isEmpty()) {
                end++;
            }
            if (end < first + n) {
                first = end + 1;
                continue;
            }
            int claimed = 0;
            while (claimed < n && segments[first + claimed].claimWhole()) {
                claimed++;
            }
            if (claimed == n) {
                return first;
            }
            unclaimSegments(first, claimed);
            store.armPurge(store.nanoTime());
            first += claimed + 1;
        }
        return -1;
    }

    void unclaimSegments(int first, int n) {
        for (int i = first; i < first + n; i++) {
            Segment segment = segments[i];
            segment.unclaim(segment.allFree);
        }
    }

    /** {@link PageStore#close}: claims segments from the first until one is not empty; how many. */
    int claimEmptyPrefix() {
        int claimed = 0;
        while (claimed < segmentCount && segments[claimed].claimWhole()) {
            claimed++;
        }
        return claimed;
    }

    /** Any thread, holding segments claimed by {@link #claimSegments}: commits them; if one throws, all go back. */
    void commitSegments(int first, int n) {
        int committed = 0;
        try {
            for (; committed < n; committed++) {
                Segment segment = segments[first + committed];
                segment.commitSpan(0, segment.slices, false);
            }
        } finally {
            if (committed < n) {
                // commitSpan gave back the one it failed on; those before go back here, those after were not committed
                unclaimSegments(first + committed + 1, n - committed - 1);
                store.armPurge(store.nanoTime());
                if (committed != 0) {
                    releaseSegments(first, committed);
                }
            }
        }
    }

    /**
     * Any thread: {@code n} segments from {@code first}, claimed by {@link #claimSegments}, are free again. A run in a
     * {@link #huge} region is purged first, on this thread (an event loop's too), while it still holds the run. If that
     * fails the segments are freed committed, for the purger to take once idle.
     */
    void releaseSegments(int first, int n) {
        assert source != null : "a run of segments is of a mapped region";
        try {
            if (huge) {
                purgeHeld(first, n, segments[first].allFree);
            }
        } finally {
            long now = store.nanoTime();
            for (int segmentIndex = first; segmentIndex < first + n; segmentIndex++) {
                segments[segmentIndex].releaseWhole(now);
            }
        }
    }

    /**
     * Holding slices {@code bits} of each of {@code n} segments from {@code first}, all committed and consecutive in
     * memory: purges them with one call, then uncommits and credits them; the caller frees them after, so that no claim
     * charges them again. A failed call leaves them committed: an exception is logged, an {@link Error} thrown.
     */
    void purgeHeld(int first, int n, long bits) {
        Segment segment = segments[first];
        assert n == 1 || bits == segment.allFree;
        int sliceSize = segment.sliceSize;
        long address = segment.address() + Long.numberOfTrailingZeros(bits) * sliceSize;
        int length = n * Long.bitCount(bits) * sliceSize;
        boolean purged = false;
        try {
            AbstractPageStoreEvent event = PageStoreEvents.beginPurge();
            RuntimeException failure = null;
            try {
                source.purge(address, length);
                purged = true;
            } catch (RuntimeException e) {
                failure = e;
            }
            PageStoreEvents.end(event, address, length, index, failure);
            if (failure != null) {
                store.purgeFailed(failure);
            }
        } finally {
            if (purged) {
                for (int segmentIndex = first; segmentIndex < first + n; segmentIndex++) {
                    segments[segmentIndex].uncommit(bits);
                }
                PlatformDependent.decrementMemoryCounter(length);
                store.allocator.memoryReleased(address, length, buffer.isDirect(), true);
            }
        }
    }

    void reportInitialCommit(boolean threadLocal) {
        if (source == null) {
            store.allocator.memoryCommitted(Roots.address(buffer), length, buffer.isDirect(), true, threadLocal);
        }
    }

    /**
     * Holding every segment: ends the accounting of its memory, then unmaps or frees it. The caller set {@link
     * #released} and does not hold the store's lock; {@link PageStore}'s publish does, for a region it never published.
     */
    void releaseMemory() {
        AdaptivePoolingAllocator allocator = store.allocator;
        if (source != null) {
            for (Segment segment : segments) {
                segment.closeCommitted();
            }
        } else {
            allocator.memoryReleased(Roots.address(buffer), length, buffer.isDirect(), true);
        }
        long address = Roots.address(buffer);
        AbstractPageStoreEvent event = PageStoreEvents.beginUnmap();
        Throwable failure = null;
        try {
            buffer.release();
        } catch (RuntimeException | Error e) {
            failure = e;
            throw e;
        } finally {
            PageStoreEvents.end(event, address, length, index, failure);
        }
    }
}
