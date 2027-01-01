/*
 * Copyright 2012 The Netty Project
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tests duplicated channel buffers
 */
public class DuplicatedByteBufTest extends AbstractByteBufTest {

    @Override
    protected ByteBuf newBuffer(int length, int maxCapacity) {
        ByteBuf wrapped = Unpooled.buffer(length, maxCapacity);
        ByteBuf buffer = new DuplicatedByteBuf(wrapped);
        assertEquals(wrapped.writerIndex(), buffer.writerIndex());
        assertEquals(wrapped.readerIndex(), buffer.readerIndex());
        return buffer;
    }

    @Test
    public void testIsContiguous() {
        ByteBuf buf = newBuffer(4);
        assertEquals(buf.unwrap().isContiguous(), buf.isContiguous());
        buf.release();
    }

    @Test
    public void shouldNotAllowNullInConstructor() {
        assertThrows(NullPointerException.class, new Executable() {
            @Override
            public void execute() {
                new DuplicatedByteBuf(null);
            }
        });
    }

    // See https://github.com/netty/netty/issues/1800
    @Test
    public void testIncreaseCapacityWrapped() {
        ByteBuf buffer = newBuffer(8);
        ByteBuf wrapped = buffer.unwrap();
        wrapped.writeByte(0);
        wrapped.readerIndex(wrapped.readerIndex() + 1);
        buffer.writerIndex(buffer.writerIndex() + 1);
        wrapped.capacity(wrapped.capacity() * 2);

        assertEquals((byte) 0, buffer.readByte());
    }

    @Test
    public void testMarksInitialized() {
        ByteBuf wrapped = Unpooled.buffer(8);
        try {
            wrapped.writerIndex(6);
            wrapped.readerIndex(1);
            ByteBuf duplicate = new DuplicatedByteBuf(wrapped);

            // Test writer mark
            duplicate.writerIndex(duplicate.writerIndex() + 1);
            duplicate.resetWriterIndex();
            assertEquals(wrapped.writerIndex(), duplicate.writerIndex());

            // Test reader mark
            duplicate.readerIndex(duplicate.readerIndex() + 1);
            duplicate.resetReaderIndex();
            assertEquals(wrapped.readerIndex(), duplicate.readerIndex());
        } finally {
            wrapped.release();
        }
    }

    @Test
    public void testDuplicateOfPooledSliceIsBoundedBySlice() {
        ByteBuf buf = PooledByteBufAllocator.DEFAULT.heapBuffer(64, 64);
        ByteBuf root = unwrapLeakAware(buf);
        for (int i = 0; i < 64; i++) {
            root.writeByte(i);
        }
        final ByteBuf slice = root.retainedSlice(32, 8);
        try {
            assertThat(slice).isInstanceOf(PooledSlicedByteBuf.class);
            final ByteBuf duplicate = new DuplicatedByteBuf(slice);
            assertThat(duplicate.unwrap()).isSameAs(slice);
            assertThat(duplicate.capacity()).isEqualTo(slice.capacity());
            assertThat(duplicate.readerIndex()).isEqualTo(slice.readerIndex());
            assertThat(duplicate.writerIndex()).isEqualTo(slice.writerIndex());
            for (int i = 0; i < 8; i++) {
                assertThat(duplicate.getByte(i)).isEqualTo((byte) (32 + i));
            }
            assertThrows(IndexOutOfBoundsException.class, new Executable() {
                @Override
                public void execute() {
                    duplicate.getByte(8);
                }
            });

            duplicate.setByte(0, 100);
            assertThat(root.getByte(32)).isEqualTo((byte) 100);
            assertThat(root.getByte(0)).isEqualTo((byte) 0);
        } finally {
            slice.release();
            buf.release();
        }
    }

    @Test
    public void testDuplicateOfPooledDuplicateUnwraps() {
        ByteBuf buf = PooledByteBufAllocator.DEFAULT.heapBuffer(16, 16);
        ByteBuf root = unwrapLeakAware(buf);
        root.writerIndex(8);
        ByteBuf pooledDuplicate = root.retainedDuplicate();
        try {
            assertThat(pooledDuplicate).isInstanceOf(PooledDuplicatedByteBuf.class);
            ByteBuf duplicate = new DuplicatedByteBuf(pooledDuplicate);
            assertThat(duplicate.unwrap()).isSameAs(root);
            assertThat(duplicate.capacity()).isEqualTo(root.capacity());
            assertThat(duplicate.writerIndex()).isEqualTo(8);
        } finally {
            pooledDuplicate.release();
            buf.release();
        }
    }

    /**
     * The allocator may wrap the buffer for leak detection, return the {@link PooledByteBuf} itself so that
     * slicing or duplicating it creates a {@link PooledSlicedByteBuf} or {@link PooledDuplicatedByteBuf}.
     */
    private static ByteBuf unwrapLeakAware(ByteBuf buf) {
        ByteBuf root = buf instanceof SimpleLeakAwareByteBuf ? buf.unwrap() : buf;
        assertThat(root).isInstanceOf(PooledByteBuf.class);
        return root;
    }
}
