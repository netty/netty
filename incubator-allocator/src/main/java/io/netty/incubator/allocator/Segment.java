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

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;

/**
 * A segment of a {@link Region}: at most {@link Long#SIZE} equal slices, one bit each in {@link #free}. No owner: any
 * thread claims a span of consecutive free slices with one CAS ({@link #claimSpan}) and frees it with one
 * ({@link #releaseSpan}); between the two, the claimer alone writes those slices' bits of {@link #committed} and
 * their {@link #freedAt} and {@link #everCommitted}. The purger claims free slices the same way before purging them.
 */
final class Segment {
    private static final AtomicLongFieldUpdater<Segment> FREE =
            AtomicLongFieldUpdater.newUpdater(Segment.class, "free");
    private static final AtomicLongFieldUpdater<Segment> COMMITTED =
            AtomicLongFieldUpdater.newUpdater(Segment.class, "committed");

    final AbstractByteBuf buffer;
    final long rootAddress;
    final int base;
    final int sliceSize;
    private final int sliceShift;
    final int slices;
    final long allFree;
    /** Bit {@code i} set when slice {@code i} is free. Changed only by CAS. */
    volatile long free;
    /** Bit {@code i} set when slice {@code i} has memory behind it. A holder changes only its own bits, by CAS. */
    volatile long committed;
    final Region region;
    private final PageStore store;
    private final int indexInRegion;
    /** This segment's bit in the store's maps, see {@link PageStore#idShift}. */
    final int id;
    /** Per slice: when it was freed. Its holder writes; the purger also reads it unheld, and again once it holds it. */
    private final long[] freedAt;
    /** Per slice: whether it ever had memory. Its holder writes; the JFR state event reads it unheld. */
    private final boolean[] everCommitted;
    /** One stateless chunk per segment for every span above the size classes: such a buffer costs no chunk object. */
    final LargeSpanChunk sharedSpans;
    /** As {@link #sharedSpans} for thread-local heaps, so the JFR events tell them apart. */
    final LargeSpanChunk threadLocalSpans;

    Segment(AbstractByteBuf buffer, int base, int size, int sliceSize, Region region, int indexInRegion,
            boolean committed, long committedAt) {
        this.region = region;
        store = region.store;
        this.indexInRegion = indexInRegion;
        this.id = region.index << store.idShift | indexInRegion;
        this.base = base;
        int slices = size / sliceSize;
        assert slices > 0 && slices <= Long.SIZE && size == slices * sliceSize;
        this.buffer = buffer;
        rootAddress = Roots.address(buffer);
        this.sliceSize = sliceSize;
        sliceShift = Integer.numberOfTrailingZeros(sliceSize);
        this.slices = slices;
        allFree = slices == Long.SIZE ? -1L : (1L << slices) - 1;
        free = allFree;
        freedAt = new long[slices];
        everCommitted = new boolean[slices];
        if (committed) {
            this.committed = allFree;
            Arrays.fill(freedAt, committedAt);
            Arrays.fill(everCommitted, true);
        }
        sharedSpans = new LargeSpanChunk(false);
        threadLocalSpans = new LargeSpanChunk(true);
    }

    private static long mask(int start, int n) {
        assert n > 0 && n < Long.SIZE && start >= 0 && start + n <= Long.SIZE;
        return (1L << n) - 1 << start;
    }

    private long bits(int start, int n) {
        return n == slices ? allFree : mask(start, n);
    }

    /**
     * Any thread: claims {@code n} consecutive free slices where {@link PageStore#findSpanStart} puts them, with one
     * CAS; its negative results are returned as they are. With {@code committedOnly}, only free slices that have
     * memory behind them count.
     */
    int claimSpan(int n, boolean committedOnly, int map) {
        PageStore store = this.store;
        for (;;) {
            long current = free;
            // c may be stale by the CAS: a slice purged since is charged by the claimer, as any fresh one
            long c = committed;
            long view = committedOnly ? current & c : current;
            int start = store.findSpanStart(view, n, map, committedOnly);
            if (start < 0) {
                return start;
            }
            long next = current & ~bits(start, n);
            if (FREE.compareAndSet(this, current, next)) {
                store.updateMaps(this, current, next);
                return start;
            }
        }
    }

    /**
     * Of a region not yet published, so the CAS cannot fail: claims the first {@code n} slices of its empty segment;
     * publishing marks maps.
     */
    void claimFirstUnpublished(int n) {
        FREE.compareAndSet(this, allFree, allFree & ~bits(0, n));
    }

    /** Any thread: claims the first {@code n} slices if the segment is empty, and tells the store's maps. */
    boolean claimSpanIfEmpty(int n) {
        long next = allFree & ~bits(0, n);
        if (!FREE.compareAndSet(this, allFree, next)) {
            return false;
        }
        store.updateMaps(this, allFree, next);
        return true;
    }

    /** Any thread: does not tell the store's maps, on purpose; a claim that finds a bit stale clears it. */
    boolean claimWhole() {
        return FREE.compareAndSet(this, allFree, 0);
    }

    /**
     * Purger, or a reclaim next to it, in a mapped region: purges the free slices idle for {@code delay}, one {@link
     * MmapRegionSource#purge} call per run of consecutive slices; returns the slices a call was made for. They are
     * claimed by CAS before the call and freed after, a throw included, so a concurrent claim never waits for the
     * purger.
     */
    long purgeIdle(long now, long delay) {
        long tried = 0;
        long candidates = idleSlices(free, now, delay);
        while (candidates != 0) {
            long run = lowestRun(candidates);
            candidates &= ~run;
            long held = claimIdle(run, now, delay);
            try {
                while (held != 0) {
                    long bits = lowestRun(held);
                    held &= ~bits;
                    purgeSliceRun(bits);
                    tried |= bits;
                }
            } finally {
                if (held != 0) {
                    unclaim(held);
                }
            }
        }
        return tried;
    }

    /**
     * Purger, or a reclaim next to it, holding the consecutive slices {@code bits}: purges them ({@link
     * Region#purgeHeld}), then frees them. A failed call arms no new sweep.
     */
    private void purgeSliceRun(long bits) {
        try {
            region.purgeHeld(indexInRegion, 1, bits);
        } finally {
            unclaim(bits);
        }
    }

    /** One purge call's slices: the lowest run of set bits of {@code bits}, which is not 0. */
    private static long lowestRun(long bits) {
        int start = Long.numberOfTrailingZeros(bits);
        int length = Long.numberOfTrailingZeros(~(bits >>> start));
        return length == Long.SIZE ? -1L : mask(start, length);
    }

    /** Purger or a reclaim: claims the free slices of {@code bits} and keeps those {@link #idleSlices} returns. */
    private long claimIdle(long bits, long now, long delay) {
        long claimed = claimFree(bits);
        long exact = idleSlices(claimed, now, delay);
        if (exact != claimed) {
            unclaim(claimed & ~exact);
        }
        return exact;
    }

    private long claimFree(long bits) {
        for (;;) {
            long current = free;
            long claimed = current & bits;
            if (claimed == 0) {
                return 0;
            }
            if (FREE.compareAndSet(this, current, current & ~claimed)) {
                store.updateMaps(this, current, current & ~claimed);
                return claimed;
            }
        }
    }

    /** The holder of the span: stamps it freed now, frees it with one CAS, arms the purge. */
    void releaseSpan(int start, int n) {
        long now = store.nanoTime();
        long[] freedAt = this.freedAt;
        for (int i = start; i < start + n; i++) {
            freedAt[i] = now;
        }
        unclaim(bits(start, n));
        store.armPurge(now);
    }

    /** The holder of every slice: stamps them freed at {@code now}, frees them with one CAS, arms the purge. */
    void releaseWhole(long now) {
        Arrays.fill(freedAt, now);
        unclaim(allFree);
        store.armPurge(now);
    }

    void unclaim(long bits) {
        for (;;) {
            long current = free;
            if ((current & bits) != 0) {
                throw new IllegalStateException("slices " + Long.toHexString(current & bits) + " are already free");
            }
            if (FREE.compareAndSet(this, current, current | bits)) {
                store.updateMaps(this, current, current | bits);
                return;
            }
        }
    }

    /** The claimer: charges the uncommitted slices at once; on a throw the span goes back, the purger credits them. */
    void commitSpan(int start, int n, boolean threadLocal) {
        long fresh = bits(start, n) & ~committed;
        int freshCount = Long.bitCount(fresh);
        boolean done = false;
        try {
            if (freshCount != 0) {
                // mapped regions only: a malloc'd region is charged whole by its allocation
                PlatformDependent.incrementMemoryCounter(freshCount * sliceSize);
                commit(fresh);
                long address = address() + (long) start * sliceSize;
                store.allocator.memoryCommitted(address, freshCount * sliceSize, buffer.isDirect(), true, threadLocal);
            }
            done = true;
        } finally {
            if (!done) {
                releaseSpan(start, n);
            }
        }
    }

    private void commit(long bits) {
        long current;
        do {
            current = committed;
        } while (!COMMITTED.compareAndSet(this, current, current | bits));
        for (long b = bits; b != 0; b &= b - 1) {
            everCommitted[Long.numberOfTrailingZeros(b)] = true;
        }
    }

    void uncommit(long bits) {
        for (;;) {
            long current = committed;
            if (COMMITTED.compareAndSet(this, current, current & ~bits)) {
                return;
            }
        }
    }

    /** For the region's release, once nothing else touches the segment: credits and reports what is committed. */
    void closeCommitted() {
        int bytes = Long.bitCount(committed) * sliceSize;
        committed = 0;
        if (bytes != 0) {
            PlatformDependent.decrementMemoryCounter(bytes);
            store.allocator.memoryReleased(address(), bytes, buffer.isDirect(), true);
        }
    }

    /**
     * Purger: of {@code bits}, those committed and freed {@code delay} or more before {@code now}; the rest are
     * reported to {@link PageStore#recordSkipped}. With {@code Long.MIN_VALUE} (a reclaim) every committed slice
     * is idle and nothing is reported.
     */
    private long idleSlices(long bits, long now, long delay) {
        long idle = 0;
        for (long b = bits & committed; b != 0; b &= b - 1) {
            int slice = Long.numberOfTrailingZeros(b);
            long waited = now - freedAt[slice];
            if (waited >= delay) {
                idle |= 1L << slice;
            } else {
                store.recordSkipped(now - waited);
            }
        }
        return idle;
    }

    /** Racy unless the caller holds every slice. */
    long shortestWait(long now) {
        long shortest = Long.MAX_VALUE;
        for (long freedAt : this.freedAt) {
            shortest = Math.min(shortest, now - freedAt);
        }
        return shortest;
    }

    long address() {
        return rootAddress + base;
    }

    static final int SLICE_OUT = 0;
    static final int SLICE_COMMITTED = 1;
    static final int SLICE_PURGED = 2;
    private static final int SLICE_UNTOUCHED = 3;

    // for the JFR state event
    int sliceState(int i) {
        long bit = 1L << i;
        if ((free & bit) == 0) {
            return SLICE_OUT;
        }
        if ((committed & bit) != 0) {
            return SLICE_COMMITTED;
        }
        return everCommitted[i] ? SLICE_PURGED : SLICE_UNTOUCHED;
    }

    boolean isEmpty() {
        return free == allFree;
    }

    /** Chunk of {@link #sharedSpans} and {@link #threadLocalSpans}: any thread's release frees the span at once. */
    final class LargeSpanChunk extends Chunk {
        /** Steps of one cache line a span's buffer may start into the span. */
        private static final int MAX_SPAN_COLOURS = 64;
        private final boolean threadLocal;
        /** {@link #MAX_SPAN_COLOURS} in direct memory; 1, offset 0, in heap memory, which is not coloured. */
        private final int maxColours;

        /** {@code threadLocal}: for the JFR events. */
        LargeSpanChunk(boolean threadLocal) {
            super(buffer, store.allocator, true, store.config.segmentSize);
            this.threadLocal = threadLocal;
            maxColours = buffer.isDirect() ? MAX_SPAN_COLOURS : 1;
        }

        void initBuffer(AdaptiveByteBuf buf, int start, int slices, int colourIndex, int size, int maxCapacity) {
            int spanBytes = slices << sliceShift;
            // colour as the size classes' chunks: the buffer starts a round-robin number of cache lines into the tail
            // the span leaves unused, so it costs no memory; a release rounds its capacity up to whole slices again
            int colour = SizeClassTable.colourOffset(colourIndex, spanBytes - size, maxColours);
            boolean initialized = false;
            try {
                buf.init(buffer, this, base + (start << sliceShift) + colour, size, spanBytes - colour, maxCapacity);
                initialized = true;
            } finally {
                if (!initialized) {
                    releaseSpan(start, slices);
                }
            }
        }

        /** Any thread: the span of {@code length} bytes at {@code offset}, colour included, returns to the segment. */
        @Override
        void releaseBytes(int offset, int length) {
            releaseSpan((offset - base) >>> sliceShift, (length + (1 << sliceShift) - 1) >>> sliceShift);
        }

        @Override
        boolean isThreadLocal() {
            return threadLocal;
        }
    }
}
