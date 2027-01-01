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

import io.netty.incubator.allocator.SizeClassMagazine.SizeClassedChunk;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;
import java.util.concurrent.locks.StampedLock;

/**
 * One thread's heap ({@code owner} set, no lock) or one stripe ({@code lock} set, no owner): a magazine per size
 * class in use, and the buffer objects. It owns chunks and spans, never their segments. Run as a task, it cleans
 * up the heap of the event loop it runs on ({@link #submitCleanupIfNeeded}).
 * <p>
 * Unless a method says otherwise, only the owner thread or the stripe's lock holder calls it.
 */
final class Heap implements Runnable {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(AdaptivePoolingAllocator.class);
    /**
     * Allocations between two checks of whether idle size classes are due; the store's purge check, which reads the
     * clock, runs on every count.
     */
    private static final long IDLE_CHECK_MIN_ALLOCATIONS = 10000;
    /** A span counts as its size in units of the smallest size class. */
    private static final int COUNT_SHIFT = 5;
    private static final int KEPT_EMPTY_BYTES = 4 * 1024 * 1024;

    private final StampedLock lock;
    final Thread owner;
    final AdaptivePoolingAllocator allocator;
    final PageStore store;
    private final int segmentSlices;
    private final int sliceShift;

    private SizeClassMagazine[] magazines;
    private final PendingChunks notes = new PendingChunks();
    final BufferPool pool;
    /** Round robin over the spans' colours; single writer, the heap's owner or lock holder. */
    private int nextSpanColour;
    private long allocationsSinceCheck;
    private long lastIdleCheckNanos;
    /** Of every magazine's kept empty chunks; owner thread or stripe lock holder only. */
    private long keptEmptyBytes;
    /** Of the owner, if the purge task asks it to clean up this heap; else {@code null}. */
    private final EventExecutor executor;
    /** A size class may hold memory to release once idle. Written by the owner only. */
    private volatile boolean active;
    /** Submitted and not run yet: set by the purge task, cleared by the run, or by the task if refused. */
    private volatile boolean submitted;

    Heap(AdaptivePoolingAllocator allocator, StampedLock lock, Thread owner, EventExecutor executor) {
        this.executor = executor;
        this.allocator = allocator;
        this.store = allocator.pageStore;
        lastIdleCheckNanos = store.nanoTime();
        this.lock = lock;
        this.owner = owner;
        segmentSlices = store.config.slicesPerSegment();
        sliceShift = store.config.sliceShift;
        pool = new BufferPool(owner);
    }

    boolean tryReserveKeptEmpty(long bytes) {
        if (keptEmptyBytes + bytes > KEPT_EMPTY_BYTES) {
            return false;
        }
        keptEmptyBytes += bytes;
        return true;
    }

    void cancelKeptEmptyReservation(long bytes) {
        keptEmptyBytes -= bytes;
        assert keptEmptyBytes >= 0;
    }

    private SizeClassMagazine magazine(int sizeClassIndex) {
        SizeClassMagazine[] mags = magazines;
        SizeClassMagazine mag;
        if (mags == null || (mag = mags[sizeClassIndex]) == null) {
            mag = newMagazine(sizeClassIndex);
        }
        return mag;
    }

    // out of line: the allocation fast path must not carry the magazine's construction
    private SizeClassMagazine newMagazine(int sizeClassIndex) {
        SizeClassMagazine[] mags = magazines;
        if (mags == null) {
            mags = new SizeClassMagazine[SizeClassTable.SIZES_COUNT];
            magazines = mags;
        }
        SizeClassMagazine mag = new SizeClassMagazine(this, sizeClassIndex);
        mags[sizeClassIndex] = mag;
        return mag;
    }

    /** Owner thread, or under the stripe's lock. */
    private AdaptiveByteBuf allocateSizeClass(SizeClassMagazine mag, int size, int maxCapacity,
                                              AdaptiveByteBuf buf) {
        boolean reallocate = buf != null;
        if (!reallocate) {
            buf = pool.take();
        }
        if (mag.allocate(size, maxCapacity, buf)) {
            if (reallocate) {
                // The slot is this heap's, so the object goes back to this heap's pool with it.
                buf.pool = pool;
            }
            return buf;
        }
        if (!reallocate) {
            // Never initialised: no AllocateBuffer event, so no FreeBuffer event.
            pool.keep(buf);
        }
        return null;
    }

    /**
     * Above the size classes, up to a segment: a span of {@link PageStore#claimSpan}. No chunk object, nothing
     * kept for reuse: a release from any thread gives the span back at once ({@link Segment.LargeSpanChunk}).
     */
    AdaptiveByteBuf allocateLarge(int size, int maxCapacity, AdaptiveByteBuf buf, boolean reallocate) {
        if (buf == null) {
            buf = pool.take();
        }
        boolean allocated = false;
        try {
            allocateSpan(size, maxCapacity, buf);
            allocated = true;
            // The object follows its memory: moved to this heap's pool once it has the span.
            buf.pool = pool;
            return buf;
        } finally {
            if (!allocated && !reallocate) {
                // Never initialised: no AllocateBuffer event, so no FreeBuffer event.
                pool.keep(buf);
            }
        }
    }

    private void allocateSpan(int size, int maxCapacity, AdaptiveByteBuf buf) {
        int slices = (int) ((size + (1L << sliceShift) - 1) >>> sliceShift);
        if (slices > segmentSlices) {
            // The segment is smaller than the buffer (a small configured segment size): a buffer of its own.
            allocator.allocateOneShot(size, maxCapacity, buf, this);
            return;
        }
        // before the claim: what this throws reaches an allocation that holds nothing yet
        recordAllocationsAndMaintain(size >>> COUNT_SHIFT);
        long location = store.claimSpan(slices, this);
        Segment segment = store.segment(location);
        int start = store.startSlice(location);
        // A segment has one chunk object for the spans of every thread-local heap, and one for every stripe's.
        Segment.LargeSpanChunk chunk = owner != null ? segment.threadLocalSpans : segment.sharedSpans;
        chunk.initBuffer(buf, start, slices, nextSpanColour++, size, maxCapacity);
    }

    /** Owner thread or stripe lock holder. */
    void markActive() {
        if (executor != null && !active) {
            active = true;
        }
    }

    /** Purge task. Returns false only if the event loop is shutting down. */
    boolean submitCleanupIfNeeded() {
        try {
            // not asked while it shuts down: a cleanup would prolong a graceful shutdown
            if (executor.isShuttingDown()) {
                return false;
            }
            if (!submitted && (active || !notes.isEmpty())) {
                // before the submission: the run clears it
                submitted = true;
                executor.execute(this);
            }
        } catch (Throwable t) {
            submitted = false;
            logger.debug("Cannot submit the cleanup of an idle heap; the purge task tries again.", t);
        }
        return true;
    }

    @Override
    public void run() {
        try {
            // a resumed event loop runs it on another thread
            if (Thread.currentThread() == owner) {
                // releaseIdleClassesIfDue reaches the notes only through a size class that is idle
                applyNotes();
                if (!releaseIdleClassesIfDue(store.nanoTime())) {
                    active = false;
                }
            }
        } finally {
            submitted = false;
        }
    }

    void recordAllocationsAndMaintain(long allocations) {
        allocationsSinceCheck += allocations;
        if (allocationsSinceCheck >= IDLE_CHECK_MIN_ALLOCATIONS) {
            allocationsSinceCheck = 0;
            releaseIdleClassesIfDue(store.nanoTime());
        }
        if (lock != null) {
            store.requestHeapVisit();
        } else {
            store.purgeIfDue(store.nanoTime());
        }
    }

    /** Caller holds the stripe lock, or is the owner thread. */
    void applyNotes() {
        Chunk cur = notes.takeAll();
        while (cur != null) {
            Chunk next = PendingChunks.unlink(cur);
            SizeClassedChunk chunk = (SizeClassedChunk) cur;
            chunk.magazine.slotReturned(chunk);
            cur = next;
        }
    }

    /**
     * Owner thread or stripe lock holder: once {@link PageStoreConfig#idleDelayNanos} passed since the last check,
     * the size classes that allocated nothing since go dormant ({@link SizeClassMagazine#releaseChunksIfIdle}).
     * Returns whether it was not due or a size class is still active.
     */
    private boolean releaseIdleClassesIfDue(long now) {
        if (now - lastIdleCheckNanos < store.config.idleDelayNanos) {
            return true;
        }
        lastIdleCheckNanos = now;
        boolean anyActive = false;
        SizeClassMagazine[] mags = magazines;
        if (mags != null) {
            for (SizeClassMagazine mag : mags) {
                if (mag != null) {
                    anyActive |= mag.releaseChunksIfIdle();
                }
            }
        }
        return anyActive;
    }

    /** Owner thread, no lock: the same size-class/large split a stripe makes under its lock. */
    AdaptiveByteBuf allocateOwned(int sizeClassIndex, int size, int maxCapacity, AdaptiveByteBuf buf) {
        if (sizeClassIndex < SizeClassTable.SIZES_COUNT) {
            SizeClassMagazine mag = magazine(sizeClassIndex);
            // before the slot, so a throw from the notes, idle release or purge leaves nothing held
            mag.tick();
            AdaptiveByteBuf result = allocateSizeClass(mag, size, maxCapacity, buf);
            assert result != null : "owner allocation must always succeed";
            return result;
        }
        return allocateLarge(size, maxCapacity, buf, buf != null);
    }

    /** A stripe: {@code null} if its lock is busy. */
    AdaptiveByteBuf tryAllocate(int sizeClassIndex, int size, int maxCapacity, AdaptiveByteBuf buf) {
        long stamp = lock.tryWriteLock();
        if (stamp == 0) {
            return null;
        }
        // false only after a size-class allocation whose tick did no maintenance
        boolean purgeDue = true;
        try {
            if (sizeClassIndex < SizeClassTable.SIZES_COUNT) {
                SizeClassMagazine mag = magazine(sizeClassIndex);
                // before the slot, as in allocateOwned
                purgeDue = mag.tick();
                return allocateSizeClass(mag, size, maxCapacity, buf);
            }
            return allocateLarge(size, maxCapacity, buf, buf != null);
        } finally {
            lock.unlockWrite(stamp);
            if (purgeDue) {
                purgeAfterUnlock();
            }
        }
    }

    /**
     * No lock held. What the purge check throws is logged, not thrown: the caller may already have its buffer, or
     * an error of its own.
     */
    private void purgeAfterUnlock() {
        try {
            store.purgeIfDue(store.nanoTime());
        } catch (Throwable t) {
            try {
                logger.warn("The purge check of the page store after an allocation failed.", t);
            } catch (Throwable ignored) {
                // the logger itself fails: nothing is left to report to
            }
        }
    }

    /** A stripe, for the purge task: {@link #releaseIdleClassesIfDue} unless the lock is busy, and then true. */
    boolean tryReleaseIdleClasses(long now) {
        long stamp = lock.tryWriteLock();
        if (stamp == 0) {
            return true;
        }
        try {
            return releaseIdleClassesIfDue(now);
        } finally {
            lock.unlockWrite(stamp);
        }
    }

    /** A stripe: nothing if its lock is busy. */
    void tryReleaseEmptyChunks() {
        long stamp = lock.tryWriteLock();
        if (stamp != 0) {
            try {
                releaseEmptyChunks();
            } finally {
                lock.unlockWrite(stamp);
            }
        }
    }

    /** Not the owner: the slot goes back under the stripe's lock, else by the remote list and a note. */
    void releaseFromNonOwner(SizeClassedChunk chunk, int offset, AdaptiveByteBuf buf) {
        StampedLock l = lock;
        long stamp = l == null ? 0 : l.tryWriteLock();
        if (stamp == 0) {
            chunk.pushRemoteFree(offset);
            notes.push(chunk);
            pool.returnRemotely(buf);
            // Both after the push, so that whoever acts on it sees the slot
            if (l != null) {
                // a visit applies the note even if the stripe allocates nothing again
                store.requestHeapVisit();
            } else if (!chunk.isThreadLocal()) {
                // With an owner still there, the close's sweep finds the slot. Without, the heap closed and that
                // sweep may be past.
                store.armPurge(store.nanoTime());
            }
            return;
        }
        try {
            chunk.releaseSlotExclusive(offset);
            pool.keep(buf);
        } finally {
            l.unlockWrite(stamp);
        }
    }

    /** Allocator's {@code abandonedLock} holder: the chunk's span back if every slot is back, under the heap's lock. */
    boolean tryReleaseAbandonedSpan(SizeClassedChunk chunk) {
        StampedLock l = lock;
        long stamp = l == null ? 0 : l.tryWriteLock();
        if (stamp == 0 && l != null) {
            return false;
        }
        try {
            if (!chunk.allFree()) {
                return false;
            }
            chunk.releaseSpan();
            return true;
        } finally {
            if (stamp != 0) {
                l.unlockWrite(stamp);
            }
        }
    }

    /** Every size class gives back its current chunk if empty, and every empty chunk it keeps. */
    void releaseEmptyChunks() {
        SizeClassMagazine[] mags = magazines;
        if (mags != null) {
            for (SizeClassMagazine mag : mags) {
                if (mag != null) {
                    mag.releaseEmptyChunks();
                }
            }
        }
    }

    /**
     * The heap is gone: every magazine's chunks give their spans back, or are abandoned. The owner thread as it ends;
     * a stripe's lock is taken here.
     */
    void close() {
        final StampedLock l = lock;
        long stamp = l != null ? l.writeLock() : 0;
        Throwable failure = null;
        try {
            if (magazines != null) {
                for (int i = 0; i < SizeClassTable.SIZES_COUNT; i++) {
                    SizeClassMagazine mag = magazines[i];
                    if (mag != null) {
                        magazines[i] = null;
                        try {
                            mag.close();
                        } catch (Throwable t) {
                            if (failure == null) {
                                failure = t;
                            } else {
                                failure.addSuppressed(t);
                            }
                        }
                    }
                }
            }
            // Nothing needs them from here on: a chunk with buffers out is abandoned.
            notes.clear();
            assert failure != null || keptEmptyBytes == 0 : "kept empty bytes after close: " + keptEmptyBytes;
        } finally {
            if (l != null) {
                l.unlockWrite(stamp);
            }
        }
        if (failure != null) {
            PlatformDependent.throwException(failure);
        }
    }

    /**
     * The notes: chunks a releasing thread asked their owner to look at because it freed memory in a chunk whose queues
     * it may not touch. One per heap. A lock-free (Treiber) stack any thread pushes to and the owner takes whole; a
     * chunk's {@code pendingNext} is both its link and the claim that it is queued, so a push on a queued chunk costs
     * one volatile read.
     */
    static final class PendingChunks {
        private static final AtomicReferenceFieldUpdater<PendingChunks, Chunk> HEAD =
                AtomicReferenceFieldUpdater.newUpdater(PendingChunks.class, Chunk.class, "head");
        private static final AtomicReferenceFieldUpdater<Chunk, Chunk> NEXT =
                AtomicReferenceFieldUpdater.newUpdater(Chunk.class, Chunk.class, "pendingNext");
        /** Ends the stack, so a {@code null} link still means "not queued". */
        private static final Chunk END = new Chunk(null, null, false, 0) {
            @Override
            void releaseBytes(int offset, int length) {
                throw new IllegalStateException();
            }
        };

        private volatile Chunk head;

        void push(Chunk chunk) {
            if (chunk.pendingNext != null) {
                return;
            }
            // Claim: only the thread that moves the link off null owns the push.
            if (!NEXT.compareAndSet(chunk, null, END)) {
                return;
            }
            Chunk head;
            do {
                head = this.head;
                NEXT.lazySet(chunk, head == null ? END : head);
            } while (!HEAD.compareAndSet(this, head, chunk));
        }

        /** The first queued chunk, whose successors {@link #unlink} returns, or {@code null}. Owner only. */
        Chunk takeAll() {
            if (head == null) {
                return null;
            }
            return HEAD.getAndSet(this, null);
        }

        /**
         * Unlinks {@code chunk}, taken by {@link #takeAll}, and makes it queueable again; returns the next taken
         * chunk. Call it BEFORE processing the chunk, so a return landing mid-process queues it again. A full volatile
         * store, not a lazySet: the store half of a Dekker pair with the releaser's CAS-then-read of {@code
         * pendingNext}, or both sides could miss each other.
         */
        static Chunk unlink(Chunk chunk) {
            Chunk next = chunk.pendingNext;
            NEXT.set(chunk, null);
            return next == END ? null : next;
        }

        /** Any thread. */
        boolean isEmpty() {
            return head == null;
        }

        private void clear() {
            HEAD.lazySet(this, null);
        }
    }
}
