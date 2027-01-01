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

/**
 * What a buffer's memory belongs to and goes back to: a size-class chunk, a segment's large spans, or memory of that
 * buffer alone.
 */
abstract class Chunk {
    /**
     * Link in its heap's {@link Heap.PendingChunks}; {@code null}: not queued (see there).
     * Written by that list: with the link in the chunk, a release creates no object.
     */
    volatile Chunk pendingNext;
    /** Final but for a size-class chunk, which changes it with its span ({@code SizeClassedChunk#takeSpan}). */
    AbstractByteBuf delegate;
    /** The address of {@link #delegate}'s first byte, 0 when it has none (a heap root); kept with it. */
    long delegateAddress;
    final AdaptivePoolingAllocator allocator;
    final int capacity;
    /** For the JFR events. */
    final boolean pooled;

    /** {@code capacity}: the bytes of {@code delegate} handed out; all of them unless it is a span. */
    Chunk(AbstractByteBuf delegate, AdaptivePoolingAllocator allocator, boolean pooled, int capacity) {
        this.delegate = delegate;
        delegateAddress = delegate != null ? Roots.address(delegate) : 0L;
        this.pooled = pooled;
        this.capacity = capacity;
        this.allocator = allocator;
    }

    abstract void releaseBytes(int offset, int length);

    /** {@link #releaseBytes}, and {@code buf} goes back to its pool. */
    void release(int startIndex, int size, AdaptiveByteBuf buf) {
        releaseBytes(startIndex, size);
        BufferPool pool = buf.pool;
        if (pool != null) {
            pool.recycle(buf);
        }
    }

    /** For the JFR events, and {@link Heap#releaseFromNonOwner}. */
    boolean isThreadLocal() {
        return false;
    }
}
