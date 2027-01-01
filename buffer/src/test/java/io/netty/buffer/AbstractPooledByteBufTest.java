/*
 * Copyright 2015 The Netty Project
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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.nio.ByteBuffer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public abstract class AbstractPooledByteBufTest extends AbstractByteBufTest {

    protected abstract ByteBuf alloc(int length, int maxCapacity);

    @Override
    protected ByteBuf newBuffer(int length, int maxCapacity) {
        ByteBuf buffer = alloc(length, maxCapacity);

        // Testing if the writerIndex and readerIndex are correct when allocate and also after we reset the mark.
        assertEquals(0, buffer.writerIndex());
        assertEquals(0, buffer.readerIndex());
        buffer.resetReaderIndex();
        buffer.resetWriterIndex();
        assertEquals(0, buffer.writerIndex());
        assertEquals(0, buffer.readerIndex());
        return buffer;
    }

    @Test
    public void duplicateOfNonRetainedSliceMustBeBoundedBySlice() {
        ByteBuf buf = newBuffer(64, 64);
        for (int i = 0; i < 64; i++) {
            buf.writeByte(i);
        }
        // Holds bytes 16 - 31.
        ByteBuf retainedSlice = buf.retainedSlice(16, 16);
        try {
            // All of these are non-retained derived buffers of a retained slice.
            ByteBuf[] slices = {
                    // Holds bytes 20 - 27.
                    retainedSlice.slice(4, 8),
                    retainedSlice.duplicate(),
                    retainedSlice.duplicate().readSlice(8),
            };
            for (ByteBuf slice : slices) {
                slice.setIndex(1, slice.capacity() - 1);
                assertDuplicateBoundedBy(slice, slice.duplicate());
                assertDuplicateBoundedBy(slice, slice.duplicate().duplicate());
                ByteBuf retainedDuplicate = slice.retainedDuplicate();
                try {
                    assertDuplicateBoundedBy(slice, retainedDuplicate);
                    assertDuplicateBoundedBy(slice, retainedDuplicate.duplicate());
                } finally {
                    retainedDuplicate.release();
                }
            }
        } finally {
            retainedSlice.release();
            buf.release();
        }
    }

    private static void assertDuplicateBoundedBy(ByteBuf slice, final ByteBuf duplicate) {
        assertEquals(slice.capacity(), duplicate.capacity());
        assertEquals(slice.readerIndex(), duplicate.readerIndex());
        assertEquals(slice.writerIndex(), duplicate.writerIndex());
        for (int i = 0; i < slice.capacity(); i++) {
            assertEquals(slice.getByte(i), duplicate.getByte(i));
        }
        final int capacity = slice.capacity();
        assertThrows(IndexOutOfBoundsException.class, new Executable() {
            @Override
            public void execute() {
                duplicate.getByte(capacity);
            }
        });
        assertThrows(IndexOutOfBoundsException.class, new Executable() {
            @Override
            public void execute() {
                duplicate.setByte(capacity, 1);
            }
        });
        assertThrows(IndexOutOfBoundsException.class, new Executable() {
            @Override
            public void execute() {
                duplicate.writerIndex(capacity + 1);
            }
        });
    }

    @Test
    public void ensureWritableWithEnoughSpaceShouldNotThrow() {
        ByteBuf buf = newBuffer(1, 10);
        buf.ensureWritable(3);
        assertThat(buf.writableBytes()).isGreaterThanOrEqualTo(3);
        buf.release();
    }

    @Test
    public void ensureWritableWithNotEnoughSpaceShouldThrow() {
        final ByteBuf buf = newBuffer(1, 10);
        try {
            assertThrows(IndexOutOfBoundsException.class, new Executable() {
                @Override
                public void execute() {
                    buf.ensureWritable(11);
                }
            });
        } finally {
            buf.release();
        }
    }

    @Override
    @Test
    public void testMaxFastWritableBytes() {
        ByteBuf buffer = newBuffer(150, 500).writerIndex(100);
        assertEquals(50, buffer.writableBytes());
        assertEquals(150, buffer.capacity());
        assertEquals(500, buffer.maxCapacity());
        assertEquals(400, buffer.maxWritableBytes());

        int chunkSize = pooledByteBuf(buffer).maxLength;
        assertTrue(chunkSize >= 150);
        int remainingInAlloc = Math.min(chunkSize - 100, 400);
        assertEquals(remainingInAlloc, buffer.maxFastWritableBytes());

        // write up to max, chunk alloc should not change (same handle)
        long handleBefore = pooledByteBuf(buffer).handle;
        buffer.writeBytes(new byte[remainingInAlloc]);
        assertEquals(handleBefore, pooledByteBuf(buffer).handle);

        assertEquals(0, buffer.maxFastWritableBytes());
        // writing one more should trigger a reallocation (new handle)
        buffer.writeByte(7);
        assertNotEquals(handleBefore, pooledByteBuf(buffer).handle);

        // should not exceed maxCapacity even if chunk alloc does
        buffer.capacity(500);
        assertEquals(500 - buffer.writerIndex(), buffer.maxFastWritableBytes());
        buffer.release();
    }

    private static PooledByteBuf<?> pooledByteBuf(ByteBuf buffer) {
        // might need to unwrap if swapped (LE) and/or leak-aware-wrapped
        while (!(buffer instanceof PooledByteBuf)) {
            buffer = buffer.unwrap();
        }
        return (PooledByteBuf<?>) buffer;
    }

    @Test
    public void testEnsureWritableDoesntGrowTooMuch() {
        ByteBuf buffer = newBuffer(150, 500).writerIndex(100);

        assertEquals(50, buffer.writableBytes());
        int fastWritable = buffer.maxFastWritableBytes();
        assertTrue(fastWritable > 50);

        long handleBefore = pooledByteBuf(buffer).handle;

        // capacity expansion should not cause reallocation
        // (should grow precisely the specified amount)
        buffer.ensureWritable(fastWritable);
        assertEquals(handleBefore, pooledByteBuf(buffer).handle);
        assertEquals(100 + fastWritable, buffer.capacity());
        assertEquals(buffer.writableBytes(), buffer.maxFastWritableBytes());
        buffer.release();
    }

    @Test
    public void testIsContiguous() {
        ByteBuf buf = newBuffer(4);
        assertTrue(buf.isContiguous());
        buf.release();
    }

    @Test
    public void distinctBuffersMustNotOverlap() {
        ByteBuf a = newBuffer(16384);
        ByteBuf b = newBuffer(65536);
        a.setByte(a.capacity() - 1, 1);
        b.setByte(0, 2);
        try {
            assertEquals(1, a.getByte(a.capacity() - 1));
        } finally {
            a.release();
            b.release();
        }
    }

    @Test
    public void retainedSliceOfNonRetainedSliceMustBeBoundedBySlice() {
        ByteBuf buf = newBuffer(64);
        for (int i = 0; i < 64; i++) {
            buf.writeByte(i);
        }
        ByteBuf retainedSlice = buf.retainedSlice(32, 8);
        try {
            // A slice of a retained slice of a pooled buffer.
            ByteBuf slice = retainedSlice.slice(1, 4);
            if (unwrapWrappers(buf) instanceof PooledByteBuf) {
                // Make sure we test the slice of a retained slice of a PooledByteBuf.
                assertEquals("PooledNonRetainedSlicedByteBuf", unwrapWrappers(slice).getClass().getSimpleName());
            }

            // Fits into buf but not into slice.
            assertRetainedSliceOutOfBounds(slice, 0, 20);
            assertRetainedSliceOutOfBounds(slice, -1, 4);
            assertRetainedSliceOutOfBounds(slice, 1, 4);

            ByteBuf retained = slice.retainedSlice(1, 3);
            try {
                assertEquals(3, retained.capacity());
                assertEquals(34, retained.getByte(0));
                assertEquals(36, retained.getByte(2));
            } finally {
                retained.release();
            }
        } finally {
            retainedSlice.release();
            buf.release();
        }
    }

    @Test
    public void testNioBufferOnlySharesItsRegion() {
        // Small buffers of the same size are usually allocated next to each other in the same memory.
        ByteBuf buf = newBuffer(16, 16);
        ByteBuf neighbour = newBuffer(16, 16);
        try {
            for (int i = 0; i < 16; i++) {
                buf.writeByte(i);
                neighbour.writeByte(100 + i);
            }
            ByteBuffer internal = buf.internalNioBuffer(0, 16);
            int internalPosition = internal.position();
            int internalLimit = internal.limit();

            ByteBuffer nioBuffer = buf.nioBuffer(4, 8);
            assertEquals(0, nioBuffer.position());
            assertEquals(8, nioBuffer.limit());
            assertEquals(8, nioBuffer.capacity());
            assertEquals(buf.order(), nioBuffer.order());
            assertEquals(buf.isDirect(), nioBuffer.isDirect());
            for (int i = 0; i < 8; i++) {
                assertEquals(4 + i, nioBuffer.get(i));
            }

            // Changes are visible in both directions.
            nioBuffer.put(0, (byte) 42);
            assertEquals(42, buf.getByte(4));
            buf.setByte(11, 43);
            assertEquals(43, nioBuffer.get(7));

            // The position and limit are independent of other NIO buffers of the same buffer.
            ByteBuffer other = buf.nioBuffer(4, 8);
            nioBuffer.position(5).limit(6);
            assertEquals(0, other.position());
            assertEquals(8, other.limit());
            assertEquals(internalPosition, internal.position());
            assertEquals(internalLimit, internal.limit());

            // Nothing outside the requested region can be reached.
            nioBuffer.clear();
            assertThrows(IndexOutOfBoundsException.class, () -> nioBuffer.get(8));
            for (int i = 0; i < 16; i++) {
                assertEquals(100 + i, neighbour.getByte(i));
            }
        } finally {
            buf.release();
            neighbour.release();
        }
    }

    /**
     * Look through the wrappers added for leak detection or for the byte order.
     */
    private static ByteBuf unwrapWrappers(ByteBuf buf) {
        while (buf instanceof SimpleLeakAwareByteBuf || buf instanceof SwappedByteBuf) {
            buf = buf.unwrap();
        }
        return buf;
    }

    private static void assertRetainedSliceOutOfBounds(ByteBuf buf, int index, int length) {
        ByteBuf retained;
        try {
            retained = buf.retainedSlice(index, length);
        } catch (IndexOutOfBoundsException expected) {
            return;
        }
        String message = "retainedSlice(" + index + ", " + length + ") must fail for a buffer with capacity " +
                buf.capacity() + " but returned " + retained;
        // Release the slice so that the failure is not hidden behind a leak report.
        retained.release();
        fail(message);
    }
}
