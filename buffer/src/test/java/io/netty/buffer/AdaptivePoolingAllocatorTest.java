/*
 * Copyright 2024 The Netty Project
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
package io.netty.buffer;

import io.netty.buffer.AdaptivePoolingAllocator.AdaptiveByteBuf;
import io.netty.buffer.AdaptivePoolingAllocator.Chunk;
import io.netty.buffer.AdaptivePoolingAllocator.SizeClassedChunk;
import io.netty.util.Recycler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AdaptivePoolingAllocatorTest {

    private static final Recycler<AdaptiveByteBuf> RECYCLER = new Recycler<AdaptiveByteBuf>() {
        @Override
        protected AdaptiveByteBuf newObject(Handle<AdaptiveByteBuf> handle) {
            return new AdaptiveByteBuf((EnhancedHandle<AdaptiveByteBuf>) handle);
        }
    };

    @Test
    void sizeClassComputations() throws Exception {
        final int[] sizeClasses = AdaptivePoolingAllocator.getSizeClasses();
        for (int sizeClassIndex = 0; sizeClassIndex < sizeClasses.length; sizeClassIndex++) {
            final int previousSizeIncluded = sizeClassIndex == 0? 0 : sizeClasses[sizeClassIndex - 1] + 1;
            assertSizeClassOf(sizeClassIndex, previousSizeIncluded, sizeClasses[sizeClassIndex]);
        }
        // beyond the last size class, we return the size class array's length
        assertSizeClassOf(sizeClasses.length, sizeClasses[sizeClasses.length - 1] + 1,
                          sizeClasses[sizeClasses.length - 1] + 1);
    }

    @Test
    void sizeClassedBufferCannotGrowInPlaceBeyondItsSegment() {
        final int segmentSize = 16384;
        AdaptiveByteBufAllocator allocator = new AdaptiveByteBufAllocator(false, false);
        ByteBuf first = allocator.heapBuffer(segmentSize);
        ByteBuf unwrapped = first instanceof SimpleLeakAwareByteBuf ? first.unwrap() : first;
        Chunk chunk = ((AdaptiveByteBuf) unwrapped).chunk;
        assertInstanceOf(SizeClassedChunk.class, chunk);
        // The chunk has many free segments left, and Magazine.allocate() can pass its remaining capacity on as the
        // starting capacity. The buffer still owns only one segment, so it must not be able to grow past it in place.
        int remainingCapacity = chunk.remainingCapacity();
        assertTrue(remainingCapacity > segmentSize, "remainingCapacity = " + remainingCapacity);

        AdaptiveByteBuf buf = RECYCLER.get();
        try {
            assertTrue(chunk.readInitInto(buf, segmentSize, remainingCapacity, Integer.MAX_VALUE));
            assertEquals(segmentSize, buf.capacity());
            assertEquals(segmentSize, buf.maxFastWritableBytes());
        } finally {
            buf.release();
            first.release();
        }
    }

    @Test
    @Timeout(30)
    void onlyTheHolderOfASizeClassedChunkUpdatesItsAllocatedBytes() throws Exception {
        final int segmentSize = 16384;
        GatedHeapChunkAllocator chunkAllocator = new GatedHeapChunkAllocator();
        AdaptivePoolingAllocator allocator = new AdaptivePoolingAllocator(chunkAllocator, false);
        List<ByteBuf> buffers = new ArrayList<ByteBuf>();
        AllocatingThread l = new AllocatingThread(allocator, segmentSize, chunkAllocator.gate());
        AllocatingThread a = new AllocatingThread(allocator, segmentSize, chunkAllocator.gate());
        try {
            // Fill two chunks, then make a third the magazine's current chunk.
            buffers.add(allocator.allocate(segmentSize, Integer.MAX_VALUE));
            Chunk chunk1 = chunkOf(buffers.get(0));
            int segments = chunk1.capacity() / segmentSize;
            for (int i = 1; i <= 2 * segments; i++) {
                buffers.add(allocator.allocate(segmentSize, Integer.MAX_VALUE));
            }
            Chunk chunk2 = chunkOf(buffers.get(segments));
            assertNotSame(chunk1, chunk2);
            assertNotSame(chunk2, chunkOf(buffers.get(2 * segments)));
            // Free two segments of each full chunk. Both chunks are in the shared chunk cache.
            release(buffers, 0, 1, segments, segments + 1);

            // L allocates from the current chunk and stops inside the allocation, holding the magazine's lock, so
            // the allocations below take chunks from the shared cache without the lock.
            l.start();
            l.gate.awaitReached();

            // A takes one of the cached chunks and stops inside its allocation.
            a.start();
            a.gate.awaitReached();

            // This thread takes the other cached chunk, allocates from it and leaves it next-in-line.
            buffers.add(allocator.allocate(segmentSize, Integer.MAX_VALUE));
            Chunk next = chunkOf(buffers.get(buffers.size() - 1));
            assertTrue(next == chunk1 || next == chunk2);
            // Two more of its segments come back, so its free lists hold more than allocatedBytes says.
            int first = next == chunk1 ? 0 : segments;
            release(buffers, first + 2, first + 3);
            int allocatedBytes = next.allocatedBytes;
            assertEquals((segments - 1) * segmentSize, allocatedBytes);

            // A finishes its allocation and compares its chunk with the next-in-line chunk, which it does not hold.
            // That comparison must not update the next-in-line chunk.
            a.gate.open();
            a.join();
            assertNotSame(next, chunkOf(a.buf));
            assertEquals(allocatedBytes, next.allocatedBytes);
        } finally {
            a.gate.open();
            l.gate.open();
            a.join();
            l.join();
            buffers.add(a.buf);
            buffers.add(l.buf);
            for (ByteBuf buf : buffers) {
                if (buf != null) {
                    buf.release();
                }
            }
        }
    }

    private static Chunk chunkOf(ByteBuf buf) {
        return ((AdaptiveByteBuf) buf).chunk;
    }

    private static void release(List<ByteBuf> buffers, int... indexes) {
        for (int index : indexes) {
            assertTrue(buffers.set(index, null).release());
        }
    }

    private static final class AllocatingThread extends Thread {
        private final AdaptivePoolingAllocator allocator;
        private final int size;
        final Gate gate;
        volatile ByteBuf buf;

        AllocatingThread(AdaptivePoolingAllocator allocator, int size, Gate gate) {
            this.allocator = allocator;
            this.size = size;
            this.gate = gate;
        }

        @Override
        public void run() {
            gate.arm();
            buf = allocator.allocate(size, Integer.MAX_VALUE);
        }
    }

    /**
     * Stops the thread that armed it in {@link AbstractByteBuf#hasArray()} of a chunk's root buffer, which
     * {@link AdaptiveByteBuf} calls while it is initialised, after its segment has been taken from the chunk.
     */
    private static final class Gate {
        private final CountDownLatch reached = new CountDownLatch(1);
        private final CountDownLatch open = new CountDownLatch(1);
        private volatile Thread thread;

        void arm() {
            thread = Thread.currentThread();
        }

        void stopIfArmed() {
            if (thread == Thread.currentThread()) {
                thread = null;
                reached.countDown();
                try {
                    open.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        void awaitReached() throws InterruptedException {
            reached.await();
        }

        void open() {
            open.countDown();
        }
    }

    private static final class GatedHeapChunkAllocator implements AdaptivePoolingAllocator.ChunkAllocator {
        private final List<Gate> gates = new CopyOnWriteArrayList<Gate>();

        Gate gate() {
            Gate gate = new Gate();
            gates.add(gate);
            return gate;
        }

        @Override
        public AbstractByteBuf allocate(int initialCapacity, int maxCapacity) {
            return new UnpooledHeapByteBuf(UnpooledByteBufAllocator.DEFAULT, initialCapacity, maxCapacity) {
                @Override
                public boolean hasArray() {
                    for (Gate gate : gates) {
                        gate.stopIfArmed();
                    }
                    return super.hasArray();
                }
            };
        }
    }

    private static void assertSizeClassOf(int expectedSizeClass, int previousSizeIncluded, int maxSizeIncluded) {
        for (int size = previousSizeIncluded; size <= maxSizeIncluded; size++) {
            int sizeToTest = size;
            assertEquals(expectedSizeClass, AdaptivePoolingAllocator.sizeClassIndexOf(size),
                         () -> "size = " + sizeToTest);
        }
    }
}
