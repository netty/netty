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

import java.util.concurrent.atomic.AtomicLongFieldUpdater;

/**
 * The free slots of a {@link SizeClassMagazine.SizeClassedChunk}'s span, in side arrays: a free slot's own
 * memory is never touched. The owner (its thread, the stripe lock holder or, once the chunk is abandoned, the holder
 * of the allocator's {@code abandonedLock}) takes released slots first, then untouched ones, then the whole remote
 * list. Any thread may call {@link #pushRemote}, nothing else.
 * <p>
 * A remote push that races a take and a rebuild to the same word is harmless: its link is to that list's first
 * slot, and the count is that list's.
 */
final class SlotFreeList {
    /** Ends the remote list in {@link #remoteNext}; fits a {@code short} like every slot index. */
    private static final short END = -1;
    /** {@link #take}'s answer when no slot is free; no slot has a negative offset. */
    static final int NO_SLOT = -1;
    /** No chunk has more slots than a {@code short} indexes ({@link #remoteNext}). */
    private static final int MAX_SLOTS = Short.MAX_VALUE + 1;
    private static final long REMOTE_EMPTY = remoteWord(0, END);
    private static final AtomicLongFieldUpdater<SlotFreeList> REMOTE_FREE_LIST =
            AtomicLongFieldUpdater.newUpdater(SlotFreeList.class, "remoteFreeList");
    private final int slots;
    private final int slotSize;
    /** Stack of the offsets released on the owner's side: the first {@link #freeCount} entries. */
    private final int[] freeOffsets;
    /**
     * Per slot, the next on the remote list or {@link #END}; meaningful for slots on it only. Written by the
     * releaser before its CAS publishes the slot, read by the owner after taking the list.
     */
    private final short[] remoteNext;
    /** {@link #indexReciprocal} of {@link #slotSize}: an offset becomes an index without a division. */
    private final long indexRecip;
    // Per span, set by reset.
    /** Offset of the first slot: the span's start in the segment plus the chunk's colour. */
    private int base;
    private int freeCount;
    /** Index of the first slot never handed out; they are taken in order up to {@link #slots}. */
    private int untouched;
    /**
     * Slots released by other threads: count in the high half, first index in the low ({@link #remoteWord}).
     * Invariant: {@code freeCount + remoteCount + out == untouched}, {@code out} being the slots in use.
     */
    private volatile long remoteFreeList;

    SlotFreeList(int slots, int slotSize) {
        assert slots <= MAX_SLOTS : slots;
        this.slots = slots;
        this.slotSize = slotSize;
        freeOffsets = new int[slots];
        remoteNext = new short[slots];
        indexRecip = indexReciprocal(slotSize);
    }

    /**
     * {@code ceil(2^40 / slotSize)}: for {@code d = i * slotSize}, {@code d * indexReciprocal(slotSize) >>> 40}
     * is {@code i} plus {@code i * e / 2^40}, with {@code e < slotSize}, so exactly {@code i} while
     * {@code d < 2^40}, and the product stays below {@code 2^63} while {@code i < 2^23}.
     */
    private static long indexReciprocal(int slotSize) {
        return ((1L << 40) + slotSize - 1) / slotSize;
    }

    private static int index(int distance, long indexRecip) {
        return (int) ((long) distance * indexRecip >>> 40);
    }

    private int index(int offset) {
        return index(offset - base, indexRecip);
    }

    private int offset(int index) {
        return base + index * slotSize;
    }

    private static int remoteHead(long word) {
        return (int) (word & 0xFFFFFFFFL);
    }

    private static int remoteCount(long word) {
        return (int) (word >>> 32);
    }

    private static long remoteWord(int count, int head) {
        return (long) count << 32 | head & 0xFFFFFFFFL;
    }

    /** Owner: a new span whose first slot is at {@code base}, every slot free and none handed out. */
    void reset(int base) {
        this.base = base;
        untouched = 0;
        freeCount = 0;
        remoteFreeList = REMOTE_EMPTY;
    }

    /** Owner: the stack first, then the untouched slots. */
    int take() {
        int n = freeCount;
        if (n > 0) {
            freeCount = n - 1;
            return freeOffsets[n - 1];
        }
        int i = untouched;
        if (i < slots) {
            untouched = i + 1;
            return offset(i);
        }
        return takeRemote();
    }

    /**
     * Owner, with the stack and the untouched slots run out: takes every slot other threads released, hands out
     * the first and stacks the rest. The walk is bounded by the count in the word, whatever the links say.
     */
    private int takeRemote() {
        if (remoteFreeList == REMOTE_EMPTY) {
            return NO_SLOT;
        }
        assert freeCount == 0 && untouched == slots;
        long taken = REMOTE_FREE_LIST.getAndSet(this, REMOTE_EMPTY);
        int index = remoteHead(taken);
        int left = remoteCount(taken) - 1;
        freeCount = left;
        while (left > 0) {
            index = remoteNext[index];
            freeOffsets[--left] = offset(index);
        }
        assert remoteNext[index] == END : "remote list longer than its count";
        return offset(remoteHead(taken));
    }

    /** Owner, or under the stripe lock. */
    void pushLocal(int offset) {
        int n = freeCount;
        freeOffsets[n] = offset;
        freeCount = n + 1;
    }

    /** Any thread. */
    void pushRemote(int offset) {
        int index = index(offset);
        long current;
        long pushed;
        do {
            current = remoteFreeList;
            remoteNext[index] = (short) remoteHead(current);
            pushed = remoteWord(remoteCount(current) + 1, index);
        } while (!REMOTE_FREE_LIST.compareAndSet(this, current, pushed));
    }

    private int localFree() {
        return freeCount + slots - untouched;
    }

    /** The owner's side first, the remote word only when that side is out. */
    boolean hasFreeSlot() {
        return localFree() > 0 || remoteFreeList != REMOTE_EMPTY;
    }

    /** Exact: a remote slot counts only once its CAS succeeded, its link stored before. */
    boolean allFree() {
        return freeCount + remoteCount(remoteFreeList) == untouched;
    }
}
