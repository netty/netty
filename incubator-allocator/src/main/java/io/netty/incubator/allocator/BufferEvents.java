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

/** Fires the buffer events of the page-store allocator's buffers. */
final class BufferEvents {
    private BufferEvents() {
    }

    // from the values the buffer is about to have: it is not set yet
    static void allocated(AbstractByteBuf unwrapped, Chunk chunk, int startIndex, int size, int capacity,
                          int maxCapacity) {
        if (PlatformDependent.isJfrEnabled() && AllocateBufferEvent.isEventEnabled()) {
            AllocateBufferEvent event = new AllocateBufferEvent();
            if (event.shouldCommit()) {
                event.fill(size, Math.min(capacity, maxCapacity), maxCapacity, unwrapped.isDirect(),
                        chunk.delegateAddress != 0 ? chunk.delegateAddress + startIndex : 0L);
                event.chunkPooled = chunk.pooled;
                event.chunkThreadLocal = chunk.isThreadLocal();
                event.commit();
            }
        }
    }

    static void freed(AdaptiveByteBuf buf) {
        if (PlatformDependent.isJfrEnabled() && FreeBufferEvent.isEventEnabled()) {
            FreeBufferEvent event = new FreeBufferEvent();
            if (event.shouldCommit()) {
                event.fill(buf);
                event.commit();
            }
        }
    }

    static void reallocated(AdaptiveByteBuf buf, int newCapacity) {
        if (PlatformDependent.isJfrEnabled() && ReallocateBufferEvent.isEventEnabled()) {
            ReallocateBufferEvent event = new ReallocateBufferEvent();
            if (event.shouldCommit()) {
                event.fill(buf);
                event.newCapacity = newCapacity;
                event.commit();
            }
        }
    }
}
