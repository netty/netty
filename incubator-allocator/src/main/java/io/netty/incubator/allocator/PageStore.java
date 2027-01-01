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
import io.netty.incubator.allocator.SizeClassMagazine.SizeClassedChunk;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.OutOfDirectMemoryError;
import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.util.Arrays;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicLongFieldUpdater;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The memory shared by every heap of one {@link AdaptivePoolingAllocator}. The units, largest first, by code name:
 * <pre>
 * region    {@link Region}             memory mapped or allocated whole, cut into segments
 *  segment  {@link Segment}            up to 64 slices, one bit per slice in {@link Segment#free}
 *   slice                              what is claimed and freed; {@link PageStoreConfig#sliceSize} bytes
 *    span                              consecutive slices within one segment, claimed and freed together
 *   size-class chunk                   a span cut into slots of one size class ({@link SizeClassedChunk})
 *    slot                              a buffer position in a size-class chunk
 * chunk     {@link Chunk}              a size-class chunk, a segment's large spans, or one buffer's memory
 * heap      {@link Heap}               a thread-local heap, or a stripe under a lock: the chunks and
 *                                      spans one thread, or one lock holder, allocates from
 * run       consecutive units or bits: of segments, or of the set bits of a bitmap
 * location  a segment id and a slice index in that segment in one long: where a span or run of segments starts
 * </pre>
 * No heap owns a segment: any thread takes a span with one CAS on its bitmap ({@link #claimSpan}) and gives it back
 * with one ({@link Segment#releaseSpan}); a segment's free spans need not have equal lengths.
 * <p>
 * A freed span arms the purge. Once the idle delay passed, allocating threads sweep every segment, one thread at a
 * time and one bounded batch each ({@link #purgeIfDue}); given an executor, {@link PurgeTask} runs batches until the
 * sweep ends, so memory also goes back when nothing allocates. The task also runs while an event loop's heap is open,
 * to have the loop release the chunks of its idle size classes. Mapped runs of {@link #HUGE_RUN_BYTES} or more share
 * regions that hold nothing else ({@link Region#huge}); their release purges them at once ({@link
 * Region#releaseSegments}). Everything free is purged when the direct memory limit refuses a charge ({@link #reclaim}).
 */
final class PageStore {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(PageStore.class);
    private static final AtomicIntegerFieldUpdater<PageStore> PURGING =
            AtomicIntegerFieldUpdater.newUpdater(PageStore.class, "purging");
    private static final AtomicIntegerFieldUpdater<PageStore> PURGE_STATE =
            AtomicIntegerFieldUpdater.newUpdater(PageStore.class, "purgeState");
    private static final AtomicLongFieldUpdater<PageStore> PURGE_FAILURES =
            AtomicLongFieldUpdater.newUpdater(PageStore.class, "purgeFailures");
    private static final Region[] NO_REGIONS = new Region[0];
    private static final int NO_GROUP = -2;
    /**
     * {@link #purgeState}: a sweep is owed, for a span freed or a release into an abandoned chunk since the last one
     * began, or for memory it found too young or abandoned chunks it could not look at.
     */
    private static final int MEMORY_WAITING = 1;
    /** {@link #purgeState}: a sweep started and has not ended; only the purger writes it. */
    private static final int SWEEPING = 2;
    /** {@link #purgeState}: the task has a heap to visit. Set by any thread, cleared by the task before it visits. */
    private static final int HEAPS_TO_VISIT = 4;
    /** {@link #purgeState}: the task is queued and has not stopped. Never set without a task. */
    private static final int TASK_SCHEDULED = 8;
    /** {@link #purgeState}: the store is closed or closing; set by {@link #close}, never cleared. */
    private static final int CLOSED = 16;
    /** The bits that keep the task running. */
    private static final int WORK = MEMORY_WAITING | SWEEPING | HEAPS_TO_VISIT;
    /** The segments a batch visits at most. */
    private static final int BATCH_SEGMENTS = 64;
    private static final int HUGE_RUN_BYTES = 32 << 20;

    final AdaptivePoolingAllocator allocator;
    final PageStoreConfig config;
    /** The kinds ({@link SizeClassTable#chunkLengths}), smallest first; a kind's span starts at a multiple of it. */
    private final int[] kinds;
    /** The kinds shorter than the segment: a partly used segment can have a free group of these, and no other. */
    private final int holeKinds;
    private final long allFree;
    private final int segmentSlices;
    /** Per kind, a bit at every multiple of its length that starts a group of it inside the segment. */
    private final long[] kindBase;
    private final int[] ratio;
    /**
     * Per span length, where a span of it may start: at multiples of its kind; of the second kind when it is longer
     * than that and no kind; anywhere ({@code -1}) when it is shorter.
     */
    private final long[] startsOf;
    /**
     * Per span length, the first map a claim reads; {@link #holeKinds} for a whole segment, which only an empty one
     * serves.
     */
    private final byte[] firstMap;
    /** Per span length, the first kind longer than it. */
    private final byte[] longerFrom;
    private final byte[] kindOf;
    private final int kind1;
    private final int kind2;
    private final long groupBase1;
    private final long groupMask1;
    private final long groupBase2;
    private final long groupMask2;
    /** Index of the empty segments' bitmap in {@link #maps}, after one per kind shorter than the segment. */
    private final int emptyMap;
    /**
     * With mapped regions, the index of the first of {@link #holeKinds} + 1 bitmaps in {@link #maps} that mirror the
     * kinds' bitmaps over the view {@code free & committed} (see {@link #viewBits}); -1 otherwise. Maintained from
     * the view read after each CAS of a segment's free slices, the purger's too ({@link #updateView}).
     */
    private final int committedBase;
    private final int mapCount;
    /** A segment's id, its bit in each {@link #maps}: the region's index shifted by this, or'ed with its own index. */
    final int idShift;
    /**
     * Per kind shorter than the segment, a bitmap over segment ids: bit {@code id} set when the segment is partly used
     * and has a free group of exactly that kind (see {@link #mapBits}); then the empty segments' bitmap, then the
     * {@link #committedBase} ones. Hints only, the truth is {@link Segment#free}: a CAS updates the bits it changed
     * (the view's are set to the level {@link #updateView} reads), and a claim that finds a bit wrong clears it ({@link
     * #unmark}). Replaced by a longer copy under {@link #lock} ({@link #growMaps}); read without it.
     */
    private volatile AtomicLongArray maps;
    private final MemorySource memory;
    /** {@code null} if mapping is off, unavailable or given up: a region is then one segment from {@link #memory}. */
    private volatile MmapRegionSource mmap;
    /** The segments of the next region: 1 once {@link #mmap} failed and was given up. */
    private volatile int regionSegments;
    /** Replaced under {@link #lock} (longer, or a given-back place retaken); read without it by every claim. */
    volatile Region[] regions = NO_REGIONS;
    /**
     * Taken only to add a region ({@link #addRegion}), mark one released that is given back whole ({@link
     * #releaseIdleRegion}) and {@link #close}; those two free the memory after unlocking. Claims that found no room
     * wait on it: the first maps a region, the others find {@link #regions} changed.
     */
    private final ReentrantLock lock = new ReentrantLock();
    /** 1 while one thread, the purger, runs a batch, a reclaim or the close; taken by CAS. */
    private volatile int purging;
    /** When the last sweep started: written by the purger, read by every {@link #isDue}. */
    private volatile long lastPurgeNanos;
    private final Ticker ticker;
    /** The bits {@link #MEMORY_WAITING} to {@link #CLOSED}, changed by CAS. */
    private volatile int purgeState;
    /** The idle delay counts from here: when it was armed, or when the oldest memory the last sweep left was freed. */
    private volatile long armedAt;
    private volatile long purgeFailures;
    /** {@code null}: no task, the purge runs from allocations only. */
    private final PurgeTask purgeTask;
    /** Purger only: whether this sweep left slices or a region short of the delay, and when the oldest was freed. */
    private boolean skipped;
    private long oldestSkipped;
    /** Where the next batch of a sweep starts: a region's index in {@link #regions}, and a segment in it. */
    private int nextRegion;
    private int nextSegment;

    /**
     * {@code mmap} {@code null}: one-segment regions from {@code memory}. {@code purgeExecutor}, {@code null} for none,
     * runs the purge task once, on one thread at a time, about a check interval after it was given, or later if it runs
     * other tasks first; it throws only if it did not take it.
     */
    PageStore(AdaptivePoolingAllocator allocator, PageStoreConfig config, MemorySource memory,
              MmapRegionSource mmap, Ticker ticker, Executor purgeExecutor) {
        if (mmap != null && config.regionSize == 0) {
            throw new IllegalArgumentException("a page store needs regions: " + config.regionSize + ", " + mmap);
        }
        if (mmap == null) {
            config = config.withMallocRegions();
        }
        this.allocator = allocator;
        this.config = config;
        this.memory = memory;
        this.ticker = ticker;
        lastPurgeNanos = nanoTime();
        purgeTask = purgeExecutor != null ? new PurgeTask(purgeExecutor) : null;
        int perSegment = config.slicesPerSegment();
        int[] kinds = allocator.table.chunkLengths;
        this.kinds = kinds;
        segmentSlices = perSegment;
        allFree = perSegment == Long.SIZE ? -1L : (1L << perSegment) - 1;
        int shorter = 0;
        while (shorter < kinds.length && kinds[shorter] < perSegment) {
            shorter++;
        }
        holeKinds = shorter;
        emptyMap = holeKinds;
        committedBase = mmap != null ? emptyMap + 1 : -1;
        mapCount = emptyMap + 1 + (mmap != null ? holeKinds + 1 : 0);
        kindBase = new long[kinds.length];
        ratio = new int[kinds.length];
        for (int k = 0; k < kinds.length; k++) {
            for (int s = 0; s + kinds[k] <= perSegment; s += kinds[k]) {
                kindBase[k] |= 1L << s;
            }
            ratio[k] = k == 0 ? 1 : kinds[k] / kinds[k - 1];
        }
        startsOf = new long[perSegment + 1];
        firstMap = new byte[perSegment + 1];
        longerFrom = new byte[perSegment + 1];
        kindOf = new byte[perSegment + 1];
        Arrays.fill(kindOf, (byte) -1);
        for (int k = 0; k < kinds.length; k++) {
            kindOf[kinds[k]] = (byte) k;
        }
        long b1 = 0;
        long m1 = 0;
        long b2 = 0;
        long m2 = 0;
        if (holeKinds >= 2) {
            b1 = kindBase[1];
            m1 = (1L << kinds[1]) - 1;
        }
        if (holeKinds >= 3) {
            b2 = kindBase[2];
            m2 = (1L << kinds[2]) - 1;
        }
        kind1 = holeKinds >= 2 ? kinds[1] : 1;
        kind2 = holeKinds >= 3 ? kinds[2] : 1;
        groupBase1 = b1;
        groupMask1 = m1;
        groupBase2 = b2;
        groupMask2 = m2;
        for (int n = 1; n <= perSegment; n++) {
            int own = Arrays.binarySearch(kinds, n);
            int map = own >= 0 ? own : n > kinds[1] ? 1 : 0;
            startsOf[n] = map == 0 && own < 0 ? -1L : kindBase[map];
            firstMap[n] = (byte) (n == perSegment ? holeKinds : map);
            longerFrom[n] = (byte) (own >= 0 ? own + 1 : -own - 1);
        }
        idShift = Integer.SIZE - Integer.numberOfLeadingZeros(config.segmentsPerRegion() - 1);
        maps = new AtomicLongArray(mapCount);
        this.mmap = mmap;
        regionSegments = config.segmentsPerRegion();
        if (PlatformDependent.isJfrEnabled()) {
            PageStoreJfr.add(this);
        }
    }

    boolean mapsNewRegions() {
        return mmap != null;
    }

    long nanoTime() {
        return ticker.nanoTime();
    }

    private boolean isHuge(int segmentCount) {
        return segmentCount * config.segmentSize >= HUGE_RUN_BYTES;
    }

    /**
     * Under {@link #lock}: adds a region unless one was added since {@code seen} was read (then -1: claim in that
     * one), and claims the caller's span or segments in it before publishing it, else the purger could give it back
     * first. -1 also when the run no longer fits a region.
     */
    private long addRegion(Region[] seen, boolean threadLocal, int slices, int segmentCount) {
        if (PlatformDependent.isJfrEnabled()) {
            PageStoreJfr.poll();
        }
        lock.lock();
        try {
            if ((purgeState & CLOSED) != 0) {
                throw new IllegalStateException("closed");
            }
            if (regions != seen || segmentCount > regionSegments) {
                return -1;
            }
            MmapRegionSource mmap = this.mmap;
            int regionSegmentCount = regionSegments;
            int size = regionSegmentCount * config.segmentSize;
            int index = freePlace(seen);
            AbstractByteBuf buffer;
            AbstractPageStoreEvent event = PageStoreEvents.beginMap();
            try {
                buffer = mmap != null ? mmap.allocateRegion(size, isHuge(segmentCount))
                        : memory.allocate(size, size);
            } catch (Error | RuntimeException e) {
                PageStoreEvents.end(event, 0, size, index, e);
                if (!(e instanceof NativeCallException) || mmap == null) {
                    // not mmap(2) refusing: fail, keep the regions
                    throw e;
                }
                this.mmap = null;
                regionSegments = 1;
                return -1;
            }
            assert buffer.capacity() == size;
            PageStoreEvents.end(event, Roots.address(buffer), size, index, null);
            return publish(seen, index, threadLocal, slices, segmentCount, buffer, mmap, regionSegmentCount);
        } finally {
            lock.unlock();
        }
    }

    /** Under {@link #lock}: the lowest place given back, else the end. */
    private static int freePlace(Region[] seen) {
        int index = 0;
        while (index < seen.length && !seen[index].released) {
            index++;
        }
        return index;
    }

    /**
     * Under {@link #lock}: makes {@code buffer} a region, claims the caller's span or segments in it and publishes it
     * at {@code index}; gives {@code buffer} back if any step throws.
     */
    private long publish(Region[] seen, int index, boolean threadLocal, int slices, int segmentCount,
                         AbstractByteBuf buffer, MmapRegionSource mmap, int regionSegmentCount) {
        Region region = null;
        boolean published = false;
        try {
            // a one-segment region has memory behind all of it, free since now; counted now, a later throw un-counts it
            region = new Region(this, buffer, mmap, regionSegmentCount, nanoTime(), index, isHuge(segmentCount));
            region.reportInitialCommit(threadLocal);
            // a given-back place is retaken: nothing claims in a released region
            Region[] grown = index < seen.length ? seen.clone() : Arrays.copyOf(seen, seen.length + 1);
            growMaps(index);
            if (segmentCount != 0) {
                region.claimSegments(segmentCount);
            } else {
                Segment segment = region.segments[0];
                segment.claimFirstUnpublished(slices);
            }
            grown[index] = region;
            regions = grown;
            published = true;
            for (Segment segment : region.segments) {
                updateMaps(segment, 0, segment.free);
            }
            return encodeLocation(index << idShift, 0);
        } finally {
            if (!published) {
                if (region != null) {
                    region.releaseMemory();
                } else {
                    buffer.release();
                }
            }
        }
    }

    /**
     * Any thread, no lock: claims {@code slices} consecutive free slices of one segment: the smallest free group that
     * fits, in the lowest segment that has one, before a longer group is cut (a length not in {@link #kinds} may cut
     * one sooner); then an empty segment; then a new region. So the highest segments drain; without {@code mmap} their
     * regions go back. With mapped regions that order is tried first over the committed slices. Returns its location
     * ({@link #encodeLocation}); give it back with {@link Segment#releaseSpan}.
     * If the direct memory limit refuses the charge, {@link #reclaim} gives back the empty chunks of {@code heap},
     * whose lock the caller holds or which it owns.
     */
    long claimSpan(int slices, Heap heap) {
        boolean threadLocal = heap.owner != null;
        try {
            return claimSpanOnce(slices, threadLocal);
        } catch (OutOfMemoryError e) {
            if (!reclaimCanServe(e)) {
                throw e;
            }
            reclaim(heap);
            return claimSpanOnce(slices, threadLocal);
        }
    }

    private long claimSpanOnce(int slices, boolean threadLocal) {
        int first = firstMap[slices];
        for (;;) {
            Region[] regions = this.regions;
            long location = -1;
            if (committedBase >= 0) {
                // the same order over the committed slices only, which cost nothing now
                int last = slices == segmentSlices ? holeKinds : holeKinds - 1;
                for (int map = first; map <= last && location < 0; map++) {
                    location = claimFit(regions, map, slices, true);
                }
            }
            for (int map = first; map < holeKinds && location < 0; map++) {
                location = claimFit(regions, map, slices, false);
            }
            if (location < 0) {
                location = claimEmpty(regions, slices);
            }
            if (location < 0) {
                location = addRegion(regions, threadLocal, slices, 0);
            }
            if (location >= 0) {
                segment(location).commitSpan(startSlice(location), slices, threadLocal);
                return location;
            }
        }
    }

    /**
     * A span of {@code n} slices in the lowest segment whose bit in {@code map} is set and which still has a free group
     * of that kind, or -1. A segment whose bit is wrong loses it; one that has the group but no room for this span (a
     * span of no kind) keeps it. With {@code committedOnly} the bitmaps of the view {@code free & committed} are read,
     * and {@code map} may be {@link #holeKinds} (the empty committed segments, for a span of the whole segment).
     */
    private long claimFit(Region[] regions, int map, int n, boolean committedOnly) {
        AtomicLongArray maps = this.maps;
        int words = wordsPerMap(maps);
        int index = committedOnly ? committedBase + map : map;
        int base = index * words;
        for (int w = 0; w < words; w++) {
            for (long bits = maps.get(base + w); bits != 0; bits &= bits - 1) {
                int id = w << 6 | Long.numberOfTrailingZeros(bits);
                Segment segment = segmentWithId(regions, id);
                if (segment == null) {
                    // published in the maps but not yet in the regions this claim read
                    continue;
                }
                int start = segment.claimSpan(n, committedOnly, map);
                if (start >= 0) {
                    return encodeLocation(segment.id, start);
                }
                if (start == NO_GROUP) {
                    if (committedOnly) {
                        unmarkView(map, id);
                    } else {
                        unmark(map, id);
                    }
                }
            }
        }
        return -1;
    }

    private long claimEmpty(Region[] regions, int n) {
        AtomicLongArray maps = this.maps;
        int words = wordsPerMap(maps);
        int base = emptyMap * words;
        for (int w = 0; w < words; w++) {
            for (long bits = maps.get(base + w); bits != 0; bits &= bits - 1) {
                int id = w << 6 | Long.numberOfTrailingZeros(bits);
                Segment segment = segmentWithId(regions, id);
                if (segment == null) {
                    continue;
                }
                if (segment.claimSpanIfEmpty(n)) {
                    return encodeLocation(segment.id, 0);
                }
                unmark(emptyMap, id);
            }
        }
        return -1;
    }

    /**
     * Bit {@code k} set when a segment with {@code free} free slices has a free group of exactly kind {@code k}: a
     * wholly free aligned group of kind {@code k} that no wholly free group of the next kind contains (for kind 0, a
     * free slice outside the wholly free groups of the second kind); for the last kind, a wholly free group. Bit
     * {@link #emptyMap} when the segment is empty, and then no other.
     */
    private int mapBits(long free) {
        if (free == allFree) {
            return 1 << emptyMap;
        }
        long in1 = in1Of(free);
        int bits = bitsOf(free, in1, in2Of(in1));
        assert bits == kindBits(free) : "bits " + bits + " of " + Long.toHexString(free);
        return bits;
    }

    /**
     * As {@link #mapBits} for the view {@code free & committed}: no empty bit, and bit {@link #holeKinds} when the
     * view is the whole segment.
     */
    private int viewBits(long view) {
        long in1 = in1Of(view);
        int bits = bitsOf(view, in1, in2Of(in1)) | (view == allFree ? 1 << holeKinds : 0);
        assert bits == (kindBits(view) | (view == allFree ? 1 << holeKinds : 0));
        return bits;
    }

    /** The slices inside wholly free aligned groups of the second kind in {@code free}. */
    private long in1Of(long free) {
        return (runsOf(free, kind1) & groupBase1) * groupMask1;
    }

    /** The slices inside wholly free aligned groups of the third kind, from {@code in1}. */
    private long in2Of(long in1) {
        return (runsOf(in1, kind2) & groupBase2) * groupMask2;
    }

    /** Bit {@code i} set when slices {@code i} to {@code i + n - 1} are all free: {@code log n} rounds of shift-and. */
    private static long runsOf(long free, int n) {
        long m = free;
        for (int have = 1; have < n;) {
            int step = Math.min(have, n - have);
            m &= m >>> step;
            have += step;
        }
        return m;
    }

    /**
     * Kind bits of a word: bit 0 a slice outside the second kind's groups, bit 1 a group of the second kind outside
     * the third's, bit 2 a group of the third kind.
     */
    private static int bitsOf(long word, long in1, long in2) {
        return ((word & ~in1) != 0 ? 1 : 0) | ((in1 & ~in2) != 0 ? 2 : 0) | (in2 != 0 ? 4 : 0);
    }

    /** Reference computation of {@link #bitsOf}, for assertions. */
    private int kindBits(long free) {
        int bits = 0;
        // The groups of kind m-1, by their first slice; slices of the groups of kind m, once known.
        long lower = free;
        for (int m = 1; m <= holeKinds; m++) {
            long upper = m < holeKinds ? groups(lower, m) : 0;
            if ((lower & ~inGroups(upper, m)) != 0) {
                bits |= 1 << m - 1;
            }
            lower = upper;
        }
        return bits;
    }

    /**
     * From {@code lower}, the first slices of the wholly free groups of kind {@code m - 1}, those of kind {@code m}:
     * a group is whole when the {@code ratio} groups of the kind below that make it are.
     */
    private long groups(long lower, int m) {
        long groups = lower;
        int unit = kinds[m - 1];
        int r = ratio[m];
        for (int have = 1; have < r;) {
            int step = Math.min(have, r - have);
            groups &= groups >>> step * unit;
            have += step;
        }
        return groups & kindBase[m];
    }

    private long inGroups(long starts, int m) {
        return starts == 0 ? 0 : starts * ((1L << kinds[m]) - 1);
    }

    /**
     * Where a span of {@code n} slices goes in {@code view}: a view of {@code free & committed} if
     * {@code committedOnly}, else a partly used segment's {@code free}. {@link #NO_GROUP} when it has no group for
     * {@code map} (a stale bit), -1 when none has room; else the lowest start that cuts no wholly free group of a
     * kind longer than the span, or when every start does, the lowest of the shortest such kind.
     */
    int findSpanStart(long view, int n, int map, boolean committedOnly) {
        long in1 = in1Of(view);
        long in2 = in2Of(in1);
        if (map == holeKinds ? view != allFree
                : (!committedOnly && view == allFree) || (bitsOf(view, in1, in2) >>> map & 1) == 0) {
            return NO_GROUP;
        }
        int k = kindOf[n];
        long starts;
        if (k < 0) {
            starts = runsOf(view, n) & startsOf[n];
        } else if (k == 0) {
            starts = view;
        } else if (k == 1) {
            starts = in1 & kindBase[1];
        } else {
            starts = in2 & kindBase[2];
        }
        if (starts == 0) {
            return -1;
        }
        int up = longerFrom[n];
        if (up <= 1) {
            long tight = starts & ~in1;
            if (tight != 0) {
                return Long.numberOfTrailingZeros(tight);
            }
        }
        if (up <= 2) {
            long tight = starts & ~in2;
            if (tight != 0) {
                return Long.numberOfTrailingZeros(tight);
            }
        }
        return Long.numberOfTrailingZeros(starts);
    }

    /**
     * After a CAS of the segment's free slices, and with {@code before} 0 once its region is published: first the free
     * maps, then the committed view. Every change of a bit is seen by the CAS that made it and a set is unconditional,
     * so a bit is never left false for a segment that earns it; a clear re-reads the segment ({@link #unmark}).
     * Segments of a {@link Region#huge} region have no bits, so no span is claimed there.
     */
    void updateMaps(Segment segment, long before, long after) {
        if (segment.region.huge) {
            return;
        }
        applyBits(segment, mapBits(before), mapBits(after));
        updateView(segment, after);
    }

    /** {@code committed} is read after the CAS; the last CAS of a segment reads its final view. */
    private void updateView(Segment segment, long free) {
        if (committedBase < 0) {
            return;
        }
        long committed = segment.committed;
        int now = viewBits(free & committed);
        int id = segment.id;
        AtomicLongArray maps = this.maps;
        int words = wordsPerMap(maps);
        for (int map = 0; map <= holeKinds; map++) {
            boolean set = (maps.get((committedBase + map) * words + (id >>> 6)) >>> id & 1) != 0;
            boolean earned = (now >>> map & 1) != 0;
            if (earned && !set) {
                mark(committedBase + map, id);
            } else if (set && !earned) {
                unmarkView(map, id, free, committed);
            }
        }
    }

    /** Clears bit {@code id} of the view's map, found wrong; sets it again if the segment changed and earns it. */
    private void unmarkView(int map, int id, long seen, long seenCommitted) {
        if (clear(committedBase + map, id)) {
            Segment segment = segmentWithId(regions, id);
            if (segment != null && (segment.free != seen || segment.committed != seenCommitted)) {
                unmarkViewRecheck(map, segment);
            }
        }
    }

    private void unmarkViewRecheck(int map, Segment segment) {
        long view = segment.free & segment.committed;
        if (map == holeKinds ? view == allFree : kindBit(map, view)) {
            mark(committedBase + map, segment.id);
        }
    }

    private void unmarkView(int map, int id) {
        if (clear(committedBase + map, id)) {
            Segment segment = segmentWithId(regions, id);
            long view = segment == null ? 0 : segment.free & segment.committed;
            boolean has = map == holeKinds ? view == allFree : kindBit(map, view);
            assert segment == null || has == ((viewBits(view) >>> map & 1) != 0);
            if (segment != null && has) {
                mark(committedBase + map, id);
            }
        }
    }

    private void applyBits(Segment segment, int was, int now) {
        if (was == now) {
            return;
        }
        int id = segment.id;
        for (int changed = was ^ now; changed != 0; changed &= changed - 1) {
            int map = Integer.numberOfTrailingZeros(changed);
            if ((now >>> map & 1) != 0) {
                mark(map, id);
            } else {
                unmark(map, id);
            }
        }
    }

    private boolean kindBit(int map, long w) {
        if (map == 0) {
            return (w & ~in1Of(w)) != 0;
        }
        long in1 = in1Of(w);
        return map == 1 ? (in1 & ~in2Of(in1)) != 0 : in2Of(in1) != 0;
    }

    private Segment segmentWithId(Region[] regions, int id) {
        int index = id >>> idShift;
        if (index >= regions.length) {
            return null;
        }
        Region region = regions[index];
        int segmentIndex = id & (1 << idShift) - 1;
        return segmentIndex < region.segmentCount ? region.segments[segmentIndex] : null;
    }

    /** Sets the bit; again in the longer copy if {@link #growMaps} replaced the array meanwhile. */
    private void mark(int map, int id) {
        AtomicLongArray maps = this.maps;
        long bit = 1L << id;
        for (;;) {
            int i = word(maps, map, id);
            long word = maps.get(i);
            if ((word & bit) != 0 || maps.compareAndSet(i, word, word | bit)) {
                AtomicLongArray now = this.maps;
                if (now == maps) {
                    return;
                }
                maps = now;
            }
        }
    }

    /**
     * Returns whether it was set. Not retried in a copy that replaced the array meanwhile: a lost clear leaves a stale
     * bit, which the next claim corrects.
     */
    private boolean clear(int map, int id) {
        AtomicLongArray maps = this.maps;
        int i = word(maps, map, id);
        long bit = 1L << id;
        for (;;) {
            long word = maps.get(i);
            if ((word & bit) == 0) {
                return false;
            }
            if (maps.compareAndSet(i, word, word & ~bit)) {
                return true;
            }
        }
    }

    /** Clears the bit, found wrong by a claim; sets it again if a racy read of free says a release earned it. */
    private void unmark(int map, int id) {
        if (clear(map, id)) {
            Segment segment = segmentWithId(regions, id);
            if (segment != null && (mapBits(segment.free) >>> map & 1) != 0) {
                mark(map, id);
            }
        }
    }

    /**
     * Under {@link #lock}: replaces {@link #maps} by a longer copy before region {@code index} is published. Copied
     * before and after the switch, so a {@link #mark} that landed in the old array meanwhile is carried over.
     */
    private void growMaps(int index) {
        AtomicLongArray old = maps;
        int count = mapCount;
        int words = wordsPerMap(old);
        int needed = ((index + 1 << idShift) + Long.SIZE - 1) >>> 6;
        if (needed <= words) {
            return;
        }
        int grownWords = Math.max(needed, 2 * words);
        AtomicLongArray grown = new AtomicLongArray(grownWords * count);
        copyMaps(old, words, grown, grownWords);
        maps = grown;
        copyMaps(old, words, grown, grownWords);
    }

    private int wordsPerMap(AtomicLongArray maps) {
        return maps.length() / mapCount;
    }

    private int word(AtomicLongArray maps, int map, int id) {
        return map * wordsPerMap(maps) + (id >>> 6);
    }

    private static void copyMaps(AtomicLongArray from, int words, AtomicLongArray to, int toWords) {
        for (int map = 0; map < from.length() / words; map++) {
            for (int w = 0; w < words; w++) {
                long bits = from.get(map * words + w);
                int i = map * toWords + w;
                for (;;) {
                    long word = to.get(i);
                    if ((word | bits) == word || to.compareAndSet(i, word, word | bits)) {
                        break;
                    }
                }
            }
        }
    }

    /** Any thread: memory of its own for one buffer, a mapping if no mapped region is large enough for it. */
    AbstractByteBuf allocateOwn(int size, int maxCapacity) {
        MmapRegionSource mmap = this.mmap;
        if (mmap != null && size > config.regionSize) {
            try {
                return mmap.allocateOwn(size, maxCapacity);
            } catch (NativeCallException | IllegalStateException e) {
                // refused by mmap(2), or too large for the JDK to wrap: from malloc, whose error the caller gets
            }
        }
        return memory.allocate(size, maxCapacity);
    }

    /**
     * Any thread, no lock: claims {@code segmentCount} consecutive empty segments of one region, a {@link Region#huge}
     * one for {@link #HUGE_RUN_BYTES} or more, mapping one when none has them; -1 when a region cannot hold that many.
     * Every slice is committed; give them back with {@link Region#releaseSegments}. {@code heap} is as for {@link
     * #reclaim}.
     */
    long claimSegments(int segmentCount, Heap heap) {
        try {
            return claimSegmentsOnce(segmentCount);
        } catch (OutOfMemoryError e) {
            if (!reclaimCanServe(e)) {
                throw e;
            }
            reclaim(heap);
            return claimSegmentsOnce(segmentCount);
        }
    }

    private long claimSegmentsOnce(int segmentCount) {
        boolean huge = isHuge(segmentCount);
        for (;;) {
            Region[] regions = this.regions;
            for (int i = 0; i < regions.length; i++) {
                Region region = regions[i];
                if (region.huge != huge) {
                    continue;
                }
                int first = region.claimSegments(segmentCount);
                if (first >= 0) {
                    region.commitSegments(first, segmentCount);
                    return encodeLocation(i << idShift | first, 0);
                }
            }
            if (segmentCount > regionSegments) {
                // regions are one segment each now, or too small
                return -1;
            }
            long location = addRegion(regions, false, 0, segmentCount);
            if (location >= 0) {
                region(location).commitSegments(firstSegment(location), segmentCount);
                return location;
            }
        }
    }

    /** The location a claim returns ({@link #claimSpan}, {@link #claimSegments}): {@code segmentId << 32 | slice}. */
    private static long encodeLocation(int segmentId, int startSlice) {
        return (long) segmentId << 32 | (startSlice & 0xffffffffL);
    }

    Region region(long location) {
        return regions[(int) (location >>> 32) >>> idShift];
    }

    Segment segment(long location) {
        return region(location).segments[firstSegment(location)];
    }

    int startSlice(long location) {
        return (int) (location & 0xFFFFFFFFL);
    }

    int firstSegment(long location) {
        return (int) (location >>> 32) & (1 << idShift) - 1;
    }

    /**
     * Sets {@link #CLOSED}, after which no batch starts and a queued run of the task returns, and takes purge
     * ownership, yielding until a running batch or reclaim gave it back. Drains the abandoned chunks and takes the
     * regions under {@link #lock}, so no region is added or marked released by another thread after; then, without the
     * lock, releases each region whose segments it can claim whole. A region with a claim outstanding is never released
     * by this store.
     */
    void close() {
        updatePurgeState(0, CLOSED);
        while (!PURGING.compareAndSet(this, 0, 1)) {
            Thread.yield();
        }
        try {
            if (PlatformDependent.isJfrEnabled()) {
                PageStoreJfr.remove(this);
            }
            Throwable failure = null;
            try {
                allocator.drainAbandonedChunks(true);
            } catch (Throwable t) {
                failure = t;
            }
            Region[] regions;
            lock.lock();
            try {
                regions = this.regions;
                this.regions = NO_REGIONS;
            } finally {
                lock.unlock();
            }
            for (Region region : regions) {
                if (region.released) {
                    continue;
                }
                int claimed = region.claimEmptyPrefix();
                if (claimed != region.segmentCount) {
                    region.unclaimSegments(0, claimed);
                    continue;
                }
                region.released = true;
                try {
                    region.releaseMemory();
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
        } finally {
            purging = 0;
        }
    }

    /**
     * Whether a reclaim can serve a charge that failed with {@code e}: Netty's error always; the JDK's ("Cannot reserve
     * N bytes of direct buffer memory", "Direct buffer memory" before JDK 17) only when new regions are not mapped, as
     * the JDK does not count mapped memory; the Java heap's never.
     */
    boolean reclaimCanServe(OutOfMemoryError e) {
        if (e instanceof OutOfDirectMemoryError) {
            return true;
        }
        String message = e.getMessage();
        return mmap == null && message != null && message.contains("irect buffer memory");
    }

    /** Not 0: a slice stamped after a reclaim read the clock has a negative wait and must count as idle too. */
    private static final long RECLAIM_DELAY = Long.MIN_VALUE;

    /**
     * Any thread, after the direct memory limit refused a charge: gives back everything free, whatever the delay and
     * the batch limits. First the empty chunks of {@code heap} (owned or locked by the caller; {@code null}: the
     * calling thread's own) and of every stripe whose lock is free, then the chunks of closed heaps, after any other
     * thread that is at them, then every segment, as the purger or next to it without waiting. The retry can still
     * fail: the purger holds slices, others can take the credited bytes.
     */
    void reclaim(Heap heap) {
        PageStoreReclaimEvent event = PageStoreEvents.beginReclaim();
        allocator.releaseEmptyChunks(heap);
        long now = nanoTime();
        // before the drain, which can wait: a sweep that starts meanwhile would hold slices the retry needs
        boolean purger = PURGING.compareAndSet(this, 0, 1);
        long gaveBack;
        try {
            allocator.drainAbandonedChunks(true);
            gaveBack = purgeAll(now);
            if (purger) {
                // every segment was visited: no sweep stays in progress; after a throw one that was, goes on
                endSweep(false);
            }
        } finally {
            if (purger) {
                purging = 0;
            }
        }
        PageStoreEvents.endReclaim(event, gaveBack, !purger);
    }

    /**
     * Any thread that freed slices, or released into an abandoned chunk, at {@code now}, and a sweep that could not
     * look at those chunks; writes only if none owed.
     */
    void armPurge(long now) {
        int before = setWork(MEMORY_WAITING);
        if (before >= 0) {
            armedAt = now;
            scheduleIfTaken(before);
        }
    }

    /**
     * A stripe's lock holder that maintained or woke a size class, a release that left a stripe a note, or an event
     * loop whose heap was added: the task has a heap to visit.
     */
    void requestHeapVisit() {
        if (purgeTask != null) {
            int before = setWork(HEAPS_TO_VISIT);
            if (before >= 0) {
                scheduleIfTaken(before);
            }
        }
    }

    /**
     * Any thread: sets {@code bit} and, where the store has a task, {@link #TASK_SCHEDULED} in the same CAS. Returns
     * the word before, or -1 when {@code bit} was set already or the store closed.
     */
    private int setWork(int bit) {
        int scheduled = purgeTask != null ? TASK_SCHEDULED : 0;
        for (;;) {
            int state = purgeState;
            if ((state & (bit | CLOSED)) != 0) {
                return -1;
            }
            if (PURGE_STATE.compareAndSet(this, state, state | bit | scheduled)) {
                return state;
            }
        }
    }

    /** After {@link #setWork} returned {@code before}: the thread that set {@link #TASK_SCHEDULED} schedules. */
    private void scheduleIfTaken(int before) {
        if (purgeTask != null && (before & TASK_SCHEDULED) == 0) {
            purgeTask.schedule();
        }
    }

    /**
     * Any thread, from the allocation paths and the task: runs one batch of a sweep if due, as the only purger (CAS on
     * {@link #purging}; a loser goes on), then queues the task if the executor refused it before. Due: the store is
     * open, and a sweep is in progress; or one is owed, was armed {@link PageStoreConfig#idleDelayNanos} ago, and the
     * last one started {@link PageStoreConfig#purgeCheckNanos} ago. The caller holds no lock of a heap or of the store.
     * Returns whether it ran a batch that stopped before the end of the sweep.
     */
    boolean purgeIfDue(long now) {
        if (PlatformDependent.isJfrEnabled()) {
            PageStoreJfr.poll();
        }
        boolean stopped = false;
        // read before the CAS: while a sweep is in progress every check finds it due
        if (isDue(now) && purging == 0 && PURGING.compareAndSet(this, 0, 1)) {
            try {
                if (isDue(now)) {
                    stopped = purgeBatch(now);
                }
            } finally {
                purging = 0;
            }
        }
        if (purgeTask != null) {
            scheduleIfRefused(now);
        }
        return stopped;
    }

    /** Any thread: work waits with no task queued only if the executor refused it. Tried once a check interval. */
    private void scheduleIfRefused(long now) {
        int state = purgeState;
        if ((state & (TASK_SCHEDULED | CLOSED)) == 0 && (state & WORK) != 0
                && now - purgeTask.refusedAt >= config.purgeCheckNanos
                && PURGE_STATE.compareAndSet(this, state, state | TASK_SCHEDULED)) {
            Throwable refusal = purgeTask.schedule();
            if (refusal != null && !purgeTask.refusalLogged) {
                purgeTask.refusalLogged = true;
                logger.warn("Cannot start the purge thread of the page store: until it starts, unused memory is freed "
                        + "only while buffers are allocated. Further failures are not logged.", refusal);
            }
        }
    }

    private boolean isDue(long now) {
        int state = purgeState;
        return (state & CLOSED) == 0 && ((state & SWEEPING) != 0 || (state & MEMORY_WAITING) != 0
                && now - lastPurgeNanos >= config.purgeCheckNanos && now - armedAt >= config.idleDelayNanos);
    }

    /**
     * Purger: starts a sweep unless one is in progress, then visits segments from the saved position until the last
     * region or a limit, checked between segments. A sweep that starts unsets {@link #MEMORY_WAITING}, so a free
     * during it owes another, and drains the abandoned chunks unless another thread is at them, without waiting for it.
     * A limit keeps the sweep in progress; the last region and a throw end it. Returns whether a limit stopped it.
     */
    private boolean purgeBatch(long now) {
        boolean starts = (purgeState & SWEEPING) == 0;
        if (starts) {
            lastPurgeNanos = now;
            nextRegion = 0;
            nextSegment = 0;
            skipped = false;
            updatePurgeState(MEMORY_WAITING, SWEEPING);
        }
        boolean stopped = false;
        boolean tooYoung = false;
        try {
            if (starts && !allocator.drainAbandonedChunks(false)) {
                // a reclaim is at them, maybe past a chunk whose last buffer came back since: the next sweep looks
                armPurge(now);
            }
            stopped = purgeUpToLimits(now);
            tooYoung = !stopped && skipped;
        } finally {
            if (!stopped) {
                endSweep(tooYoung);
            }
        }
        return stopped;
    }

    /**
     * Purger: stops after the first segment it gave memory back from, or tried to, and after {@link #BATCH_SEGMENTS}.
     * Returns true if that was before the end, with the position saved.
     */
    private boolean purgeUpToLimits(long now) {
        Region[] regions = this.regions;
        int visits = 0;
        long tried = 0;
        for (int index = nextRegion, from = nextSegment; index < regions.length; index++, from = 0) {
            Region region = regions[index];
            for (int segmentIndex = from; segmentIndex < region.segmentCount; segmentIndex++) {
                if (tried != 0 || visits == BATCH_SEGMENTS) {
                    nextRegion = index;
                    nextSegment = segmentIndex;
                    return true;
                }
                visits++;
                if (region.released) {
                    // a place given back costs a visit too: the walk is bounded however many there are
                    break;
                }
                tried = purgeVisit(region, segmentIndex, now, config.idleDelayNanos);
            }
        }
        return false;
    }

    /** Any thread, for a reclaim: visits every segment, with no delay and no limit; returns the bytes tried. */
    private long purgeAll(long now) {
        long slices = 0;
        for (Region region : regions) {
            for (int segmentIndex = 0; segmentIndex < region.segmentCount && !region.released; segmentIndex++) {
                slices += Long.bitCount(purgeVisit(region, segmentIndex, now, RECLAIM_DELAY));
            }
        }
        return slices * config.sliceSize;
    }

    /**
     * Purger, or a reclaim next to it: gives back what was idle for {@code delay} of segment {@code segmentIndex}, or,
     * where regions are not mapped and so hold one segment, the whole region. Returns a bit per slice a native call
     * was made for, failed or not.
     */
    private long purgeVisit(Region region, int segmentIndex, long now, long delay) {
        Segment segment = region.segments[segmentIndex];
        if (region.mapped) {
            return segment.purgeIdle(now, delay);
        }
        return releaseIfIdle(region, now, delay) ? segment.allFree : 0;
    }

    /** Any thread: the word before {@code unset} left it and {@code set} joined it, in one CAS. */
    private int updatePurgeState(int unset, int set) {
        for (;;) {
            int state = purgeState;
            if (PURGE_STATE.compareAndSet(this, state, state & ~unset | set)) {
                return state;
            }
        }
    }

    /**
     * Purger: no sweep is in progress any more. If this one left memory {@code tooYoung}, the same CAS owes the next,
     * armed when the oldest of those was freed, unless it is already armed to be due sooner.
     */
    private void endSweep(boolean tooYoung) {
        int before = updatePurgeState(SWEEPING, tooYoung ? MEMORY_WAITING : 0);
        if (tooYoung && ((before & MEMORY_WAITING) == 0 || oldestSkipped - armedAt < 0)) {
            armedAt = oldestSkipped;
        }
    }

    /** Purger: a slice or region freed at {@code freedAt} was left short of the delay, for {@link #endSweep}. */
    void recordSkipped(long freedAt) {
        if (!skipped || freedAt - oldestSkipped < 0) {
            skipped = true;
            oldestSkipped = freedAt;
        }
    }

    /**
     * Purger, for a region of one segment, which cannot be purged in part: gives it back whole if every slice was free
     * for the delay. Its segment is claimed whole first, so a concurrent claim either took its span before, and the
     * region stays, or finds it gone. Returns whether it gave it back.
     */
    private boolean releaseIfIdle(Region region, long now, long delay) {
        Segment segment = region.segments[0];
        if (!segment.isEmpty()) {
            return false;
        }
        long waited = segment.shortestWait(now);
        if (waited < delay) {
            recordSkipped(now - waited);
            return false;
        }
        if (!segment.claimWhole()) {
            return false;
        }
        if (segment.shortestWait(now) >= delay && releaseIdleRegion(region)) {
            return true;
        }
        segment.unclaim(segment.allFree);
        return false;
    }

    /**
     * Purger, or a reclaim next to it, holding every segment: unless the store closed, marks the region released under
     * {@link #lock}, then frees it without the lock.
     */
    private boolean releaseIdleRegion(Region region) {
        lock.lock();
        try {
            if ((purgeState & CLOSED) != 0) {
                return false;
            }
            region.released = true;
        } finally {
            lock.unlock();
        }
        region.releaseMemory();
        return true;
    }

    void purgeFailed(Throwable cause) {
        long before = PURGE_FAILURES.getAndIncrement(this);
        if (before == 0) {
            logger.warn("Cannot purge memory of the page store: it stays committed. Further failures are logged at "
                    + "debug level.", cause);
        } else {
            logger.debug("Cannot purge memory of the page store ({} failures).", before + 1, cause);
        }
    }

    /**
     * The store's one task on its purge executor: once a check interval while {@link #WORK} is set, a stripe was active
     * at the last visit or an event loop's heap is open, it purges if due: batch after batch until the sweep or the
     * store ends, or another thread is purging. Once per {@link PageStoreConfig#idleDelayNanos} it also releases the
     * chunks of idle size classes of the stripes whose lock is free, and asks the event loops to do the same for
     * theirs. It queues its next run before it works. Its fields belong to the executor's thread, but for the refusals.
     */
    private final class PurgeTask implements Runnable {
        private final Executor executor;
        private long visitedAt = nanoTime();
        /** The last visit left a stripe to visit again. */
        private boolean stripesActive;
        /** When the executor last refused the task: written before {@link #TASK_SCHEDULED} is unset. */
        private volatile long refusedAt;
        private volatile boolean refusalLogged;

        PurgeTask(Executor executor) {
            this.executor = executor;
        }

        @Override
        public void run() {
            for (;;) {
                int state = purgeState;
                if ((state & CLOSED) != 0) {
                    return;
                }
                if ((state & WORK) != 0 || stripesActive || allocator.hasLoopHeaps()) {
                    break;
                }
                // Work that arrives before this CAS makes it fail; after it, finds no task and schedules one. A
                // loop's heap is added before its bit is set, so one that hasLoopHeaps() missed is not lost either.
                if (PURGE_STATE.compareAndSet(PageStore.this, state, 0)) {
                    return;
                }
            }
            long now = nanoTime();
            boolean visit = now - visitedAt >= config.idleDelayNanos;
            if (visit) {
                visitedAt = now;
                // before the visit: a stripe that sets it from now on is visited again; before schedule(), which sets
                // it if it fails
                updatePurgeState(HEAPS_TO_VISIT, 0);
                // stays so if the visit throws: the stripes it did not reach are visited again
                stripesActive = true;
            }
            schedule();
            try {
                if (visit) {
                    // first: it throws nothing, a stripe's visit below may
                    allocator.submitLoopCleanups();
                    stripesActive = allocator.releaseIdleStripeClasses(now);
                }
                while (purgeIfDue(nanoTime())) {
                    // each batch gave up the purge ownership: close() waits for one, not for the sweep
                }
            } catch (Throwable t) {
                // caught to be logged: the purge thread drops what a task throws
                logger.warn("The purge task of the page store failed.", t);
            }
        }

        /**
         * Whoever set {@link #TASK_SCHEDULED}, or the running task. Any lock may be held, so nothing is thrown or
         * logged: returns what the executor threw, else {@code null}. A later purge check tries again.
         */
        Throwable schedule() {
            try {
                executor.execute(this);
                return null;
            } catch (Throwable t) {
                refusedAt = nanoTime();
                // a loop's heap may be open: a later purge check schedules again
                updatePurgeState(TASK_SCHEDULED, HEAPS_TO_VISIT);
                return t;
            }
        }
    }
}
