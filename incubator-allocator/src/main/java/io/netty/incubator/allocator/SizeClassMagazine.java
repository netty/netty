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

/**
 * One size class of a heap: allocates from {@link #current}; its other chunks are on {@link #reusable} (a free
 * slot), {@link #full} (none when filed) or {@link #spare} (no span). Only the owner thread or the stripe's lock holder
 * calls it.
 */
final class SizeClassMagazine {
    private static final int MAX_FULL_PROBE = 8;
    private static final int KEPT_EMPTY_MAX_CHUNKS = 4;
    private static final int MAX_CHUNK_COLOURS = 16;
    final Heap heap;

    private final int slotSize;
    private final int chunkSize;
    private final int slices;
    private final int slots;
    /** The unused tail of the chunk, where {@code colourOffset} rotates a chunk's start; 0 in heap memory. */
    private final int room;
    private int nextColour;

    private SizeClassedChunk current;
    private final ChunkQueue reusable = new ChunkQueue();
    private final ChunkQueue full = new ChunkQueue();
    private final ChunkQueue spare = new ChunkQueue();

    private final int tickThreshold;
    private int allocCount;
    /** Ticks so far; with {@link #allocCount} it tells whether the class allocated since the last idle check. */
    private int ticks;
    private int ticksAtIdleCheck;
    private int allocCountAtIdleCheck;
    /**
     * Nothing allocated between the last two idle checks, or ever: no current chunk, and no chunk is kept empty.
     * Ends before an allocation applies the notes, so a chunk they empty can be kept for it.
     */
    private boolean dormant = true;

    SizeClassMagazine(Heap heap, int sizeClassIndex) {
        this.heap = heap;
        SizeClassTable table = heap.allocator.table;
        slotSize = SizeClassTable.SIZES[sizeClassIndex];
        slices = table.chunkSlices[sizeClassIndex];
        chunkSize = slices * heap.store.config.sliceSize;
        slots = table.slots[sizeClassIndex];
        room = table.room[sizeClassIndex];
        tickThreshold = (int) Math.min(Integer.MAX_VALUE, (long) AdaptivePoolingAllocator.CHUNK_PURGE_INTERVAL * slots);
    }

    /**
     * Once per allocation, before it. Every {@link #tickThreshold} of them does the heap's maintenance, also for a
     * class its current chunk always serves. Returns whether this one did.
     */
    boolean tick() {
        if (++allocCount >= tickThreshold) {
            allocCount = 0;
            ticks++;
            dormant = false;
            heap.applyNotes();
            heap.recordAllocationsAndMaintain(tickThreshold);
            return true;
        }
        return false;
    }

    /**
     * A size class with no allocation since the previous idle check goes dormant: its current chunk retires,
     * buffers out or not, then every empty chunk gives its span back; chunks with buffers out stay filed.
     */
    boolean releaseChunksIfIdle() {
        int t = ticks;
        int allocs = allocCount;
        boolean idle = t == ticksAtIdleCheck && allocs == allocCountAtIdleCheck;
        ticksAtIdleCheck = t;
        allocCountAtIdleCheck = allocs;
        if (!idle) {
            return !dormant;
        }
        // first, so that no chunk the retirement or the notes empty is kept
        dormant = true;
        if (current != null) {
            retireCurrent();
        }
        releaseEmptyChunks();
        return false;
    }

    /** The current chunk, if empty, and every empty chunk kept give their spans back. */
    void releaseEmptyChunks() {
        if (current != null && current.allFree()) {
            retireCurrent();
        }
        heap.applyNotes();
        releaseFreeSpans();
    }

    boolean allocate(int size, int maxCapacity, AdaptiveByteBuf buf) {
        int startingCapacity = Math.min(slotSize, maxCapacity);
        SizeClassedChunk curr = current;
        if (curr != null) {
            if (curr.takeSlot(buf, size, startingCapacity, maxCapacity)) {
                if (!curr.ranOut && !curr.hasFreeSlot()) {
                    curr.ranOut = true;
                }
                return true;
            }
            retireCurrent();
        }
        return allocateSlow(size, maxCapacity, buf, startingCapacity);
    }

    /**
     * The current chunk had no room: take one from {@link #reusable}, probe {@link #full} for one that regained a
     * slot, or claim a fresh span. The chunk that serves becomes {@link #current}, on no list.
     */
    private boolean allocateSlow(int size, int maxCapacity, AdaptiveByteBuf buf, int startingCapacity) {
        assert current == null;
        if (dormant && heap.owner == null) {
            heap.store.requestHeapVisit();
        }
        dormant = false;
        heap.markActive();
        heap.applyNotes();
        SizeClassedChunk curr = reusable.pollFront();
        if (curr != null) {
            cancelKeptEmptyReservation(curr);
        } else {
            SizeClassedChunk probed = full.head;
            for (int visited = 0; curr == null && probed != null && visited < MAX_FULL_PROBE; visited++) {
                SizeClassedChunk next = probed.nextInQueue;
                if (probed.hasFreeSlot()) {
                    full.remove(probed);
                    curr = probed;
                }
                probed = next;
            }
        }
        if (curr == null) {
            // a spare chunk object keeps its colour, a new one takes the next
            PageStore store = heap.store;
            long location = store.claimSpan(slices, heap);
            Segment segment = store.segment(location);
            int start = store.startSlice(location);
            try {
                curr = spare.pollFront();
                if (curr == null) {
                    int colour = SizeClassTable.colourOffset(nextColour++, room, MAX_CHUNK_COLOURS);
                    curr = new SizeClassedChunk(this, colour);
                }
                curr.takeSpan(segment, start);
            } catch (Throwable t) {
                segment.releaseSpan(start, slices);
                throw t;
            }
        }

        current = curr;
        boolean success;
        try {
            assert curr.hasFreeSlot() : "the chunk handed out has no free slot";
            success = curr.takeSlot(buf, size, startingCapacity, maxCapacity);
        } catch (Throwable t) {
            retireCurrent();
            throw t;
        }
        if (!curr.hasFreeSlot()) {
            curr.ranOut = true;
        }
        return success;
    }

    /**
     * The current chunk failed an allocation, ran out of slots and got them all back ({@code ranOut}), or the
     * magazine gives up its chunks: file it by capacity as a release would ({@link #slotReturned}).
     */
    private void retireCurrent() {
        SizeClassedChunk chunk = current;
        current = null;
        chunk.ranOut = false;
        boolean hasCapacity = chunk.hasFreeSlot();
        if (hasCapacity) {
            reusable.pushFront(chunk);
        } else {
            full.pushFront(chunk);
        }
        if (hasCapacity && chunk.allFree() && !keepEmpty(chunk)) {
            releaseSpan(chunk);
        }
    }

    /**
     * A release or an applied note gave {@code chunk} a slot: FULL → REUSABLE, or its span back if all free
     * beyond the heap's kept bytes; a current chunk that ran out retires once every slot is back. Caller holds the
     * stripe lock or is the owner thread.
     */
    void slotReturned(SizeClassedChunk chunk) {
        ChunkQueue queue = chunk.queue;
        if (queue == full) {
            // A note may be stale; a return by the owner or under the lock has just pushed the slot.
            if (!chunk.hasFreeSlot()) {
                return;
            }
            full.remove(chunk);
            reusable.pushBack(chunk);
        } else if (queue != reusable) {
            // spare, or current: that one is filed when it retires, once every slot is back if it ran out
            if (chunk.ranOut && chunk.allFree()) {
                assert chunk == current;
                retireCurrent();
            }
            return;
        }
        // its note may come after an owner release or a retire counted it
        if (chunk.allFree() && !chunk.keptEmpty && !keepEmpty(chunk)) {
            releaseSpan(chunk);
        }
    }

    private boolean keepEmpty(SizeClassedChunk chunk) {
        assert chunk.queue == reusable && chunk.allFree() && !chunk.keptEmpty;
        if (dormant) {
            return false;
        }
        int filed = full.size + reusable.size;
        SizeClassedChunk curr = current;
        if (curr != null && curr.ranOut) {
            // counted as on full: it stays current in place of being filed there
            filed++;
        }
        if (filed > KEPT_EMPTY_MAX_CHUNKS || !heap.tryReserveKeptEmpty(chunkSize)) {
            return false;
        }
        chunk.keptEmpty = true;
        return true;
    }

    private void cancelKeptEmptyReservation(SizeClassedChunk chunk) {
        if (chunk.keptEmpty) {
            chunk.keptEmpty = false;
            heap.cancelKeptEmptyReservation(chunkSize);
        }
    }

    /** {@code chunk}, empty and on {@link #reusable}, gives its span back to the store and waits spare. */
    private void releaseSpan(SizeClassedChunk chunk) {
        cancelKeptEmptyReservation(chunk);
        reusable.remove(chunk);
        chunk.releaseSpan();
        spare.pushFront(chunk);
    }

    private void releaseFreeSpans() {
        SizeClassedChunk cur = reusable.head;
        while (cur != null) {
            SizeClassedChunk next = cur.nextInQueue;
            if (cur.allFree()) {
                releaseSpan(cur);
            }
            cur = next;
        }
    }

    /**
     * The heap is gone: every queued chunk gives its span back, or is abandoned until its buffers are back ({@link
     * SizeClassedChunk#releaseOrAbandon}).
     */
    void close() {
        if (current != null) {
            retireCurrent();
        }
        releaseAll(full);
        releaseAll(reusable);
    }

    private void releaseAll(ChunkQueue queue) {
        SizeClassedChunk chunk;
        while ((chunk = queue.pollFront()) != null) {
            cancelKeptEmptyReservation(chunk);
            chunk.releaseOrAbandon();
        }
    }

    /**
     * An intrusive doubly linked list: the links live on the chunk, so removal and membership ({@code chunk.queue})
     * are O(1). Not concurrent: only the owning magazine touches it, holding the stripe lock or as the owner thread.
     */
    static final class ChunkQueue {
        SizeClassedChunk head;
        private SizeClassedChunk tail;
        int size;

        SizeClassedChunk pollFront() {
            SizeClassedChunk chunk = head;
            if (chunk != null) {
                remove(chunk);
            }
            return chunk;
        }

        void pushFront(SizeClassedChunk chunk) {
            SizeClassedChunk head = this.head;
            chunk.prevInQueue = null;
            chunk.nextInQueue = head;
            if (head != null) {
                head.prevInQueue = chunk;
            } else {
                tail = chunk;
            }
            this.head = chunk;
            chunk.queue = this;
            size++;
        }

        void pushBack(SizeClassedChunk chunk) {
            SizeClassedChunk tail = this.tail;
            chunk.nextInQueue = null;
            chunk.prevInQueue = tail;
            if (tail != null) {
                tail.nextInQueue = chunk;
            } else {
                head = chunk;
            }
            this.tail = chunk;
            chunk.queue = this;
            size++;
        }

        void remove(SizeClassedChunk chunk) {
            SizeClassedChunk prev = chunk.prevInQueue;
            SizeClassedChunk next = chunk.nextInQueue;
            if (prev != null) {
                prev.nextInQueue = next;
            } else {
                head = next;
            }
            if (next != null) {
                next.prevInQueue = prev;
            } else {
                tail = prev;
            }
            chunk.prevInQueue = null;
            chunk.nextInQueue = null;
            chunk.queue = null;
            size--;
        }
    }

    /**
     * A span cut into slots of one size class. The object outlives its span: {@link #takeSpan} serves it again. Only
     * the owner changes it: the heap's thread, the stripe lock holder or, once abandoned, the holder of the allocator's
     * {@code abandonedLock}. Other threads write {@code pendingNext} and the remote list, and read {@link #ownerThread}
     * and, through a live buffer, {@code delegateAddress}.
     * <pre>
     * CURRENT    on no queue   retires to FULL or REUSABLE when an allocation finds no slot, when every slot is back
     *                          after it ran out, when a reclaim finds it empty, or when its class goes dormant
     * FULL       on full       a slot comes back: REUSABLE; an allocation finds a slot in it: CURRENT
     * REUSABLE   on reusable   an allocation takes it: CURRENT; empty and not kept, or released with the rest: SPARE
     * SPARE      on spare      has no span; takeSpan: CURRENT
     * ABANDONED  on no queue   its heap closed with buffers out; once all are back a drain frees the span
     * </pre>
     */
    static final class SizeClassedChunk extends Chunk {
        /** The {@link ChunkQueue} this chunk is filed on, or {@code null}: the current chunk, or one just polled. */
        private ChunkQueue queue;
        private SizeClassedChunk prevInQueue;
        private SizeClassedChunk nextInQueue;
        /** How far into each span the slots start: 64-byte steps, one per chunk object. */
        private final int colour;
        private final SlotFreeList freeList;
        /** {@code null} on a stripe and once abandoned. Plain: only the owner writes it, no other thread equals it. */
        private Thread ownerThread;
        /** Counted in the heap's kept empty bytes; implies REUSABLE and empty. Written by the magazine only. */
        private boolean keptEmpty;
        /**
         * An allocation took the last free slot since it became current. Slots that come back do not clear it, {@link
         * SizeClassMagazine#retireCurrent} does. It counts as a full chunk for the kept empty ones, and retires once
         * every slot is back. Written by the magazine only.
         */
        private boolean ranOut;
        /**
         * Link of the allocator's abandoned-chunk stack: written by {@link AdaptivePoolingAllocator#abandon} and {@link
         * AdaptivePoolingAllocator#drainAbandonedChunks}.
         */
        SizeClassedChunk nextAbandoned;
        final SizeClassMagazine magazine;
        /** The segment this chunk is a span of, from slice {@link #spanStart}; {@code null} before its first span. */
        private Segment segment;
        private int spanStart;

        SizeClassedChunk(SizeClassMagazine magazine, int colour) {
            super(null, magazine.heap.allocator, true, magazine.chunkSize - colour);
            this.colour = colour;
            freeList = new SlotFreeList(magazine.slots, magazine.slotSize);
            ownerThread = magazine.heap.owner;
            this.magazine = magazine;
        }

        /**
         * Owner: this object becomes the chunk of the span of {@code segment} from slice {@code spanStart}, every slot
         * free.
         */
        void takeSpan(Segment segment, int spanStart) {
            this.segment = segment;
            this.spanStart = spanStart;
            // the region's own buffer: no buffer object per chunk
            delegate = segment.buffer;
            delegateAddress = segment.rootAddress;
            freeList.reset(segment.base + spanStart * segment.sliceSize + colour);
        }

        /** Whether this chunk has an owner thread: false once its heap closed. */
        @Override
        boolean isThreadLocal() {
            return ownerThread != null;
        }

        boolean takeSlot(AdaptiveByteBuf buf, int size, int startingCapacity, int maxCapacity) {
            final int offset = freeList.take();
            if (offset == SlotFreeList.NO_SLOT) {
                return false;
            }
            try {
                buf.init(delegate, this, offset, size, startingCapacity, maxCapacity);
            } catch (Throwable t) {
                rollbackSlot(offset);
                throw t;
            }
            return true;
        }

        void pushRemoteFree(int offset) {
            freeList.pushRemote(offset);
        }

        boolean hasFreeSlot() {
            return freeList.hasFreeSlot();
        }

        boolean allFree() {
            return freeList.allFree();
        }

        private void rollbackSlot(int startIndex) {
            if (ownerThread != null && Thread.currentThread() == ownerThread) {
                freeList.pushLocal(startIndex);
            } else {
                pushRemoteFree(startIndex);
            }
        }

        @Override
        void releaseBytes(int offset, int length) {
            release(offset, length, null);
        }

        /** {@code buf} is {@code null} when a reallocation gives up the slot and keeps the object. */
        @Override
        void release(int offset, int size, AdaptiveByteBuf buf) {
            assert buf == null || buf.pool == magazine.heap.pool;
            if (ownerThread != null && Thread.currentThread() == ownerThread) {
                releaseSlotExclusive(offset);
                if (buf != null) {
                    buf.pool.keep(buf);
                }
                return;
            }
            magazine.heap.releaseFromNonOwner(this, offset, buf);
        }

        /** Owner-side slot return; notify the magazine when queued or {@link #ranOut}. */
        void releaseSlotExclusive(int offset) {
            freeList.pushLocal(offset);
            if (queue != null || ranOut) {
                magazine.slotReturned(this);
            }
        }

        /** Owner, with every slot back: the span goes back to its segment, by CAS. */
        void releaseSpan() {
            assert allFree();
            segment.releaseSpan(spanStart, magazine.slices);
        }

        /**
         * Owner, as its heap dies: the span goes back now if every slot is back; else the chunk is abandoned, for
         * {@link AdaptivePoolingAllocator#drainAbandonedChunks} to free; every release takes the CAS path.
         */
        private void releaseOrAbandon() {
            if (allFree()) {
                releaseSpan();
                return;
            }
            ownerThread = null;
            allocator.abandon(this);
        }
    }
}
