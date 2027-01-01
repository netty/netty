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

import io.netty.util.internal.PlatformDependent;

import java.util.Queue;

/**
 * The buffer objects a heap keeps for reuse: a stack its owner (the owner thread, or a stripe's lock holder)
 * pushes and pops, and a queue other threads return into, which only the owner takes from.
 */
final class BufferPool {
    /** The heap's owner thread; {@code null} for a stripe, whose owner is its lock holder. */
    private final Thread owner;
    private final AdaptiveByteBuf[] stack;
    private int top;
    private final Queue<AdaptiveByteBuf> returned;

    BufferPool(Thread owner) {
        this.owner = owner;
        stack = new AdaptiveByteBuf[AdaptivePoolingAllocator.MAGAZINE_BUFFER_QUEUE_CAPACITY];
        returned = PlatformDependent.newFixedMpscQueue(AdaptivePoolingAllocator.MAGAZINE_BUFFER_QUEUE_CAPACITY);
    }

    AdaptiveByteBuf take() {
        AdaptiveByteBuf buf;
        int t = top;
        if (t != 0) {
            top = --t;
            buf = stack[t];
            stack[t] = null;
        } else {
            buf = takeReturnedOrNew();
        }
        buf.reset();
        return buf;
    }

    private AdaptiveByteBuf takeReturnedOrNew() {
        AdaptiveByteBuf buf = returned.poll();
        return buf != null ? buf : new AdaptiveByteBuf(this);
    }

    void keep(AdaptiveByteBuf buf) {
        int t = top;
        if (buf != null && t < stack.length) {
            stack[t] = buf;
            top = t + 1;
        }
    }

    void returnRemotely(AdaptiveByteBuf buf) {
        if (buf != null) {
            returned.offer(buf);
        }
    }

    /** Any thread: the owner thread keeps {@code buf}, any other queues it. */
    void recycle(AdaptiveByteBuf buf) {
        if (Thread.currentThread() == owner) {
            keep(buf);
        } else {
            returnRemotely(buf);
        }
    }
}
