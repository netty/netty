/*
 * Copyright 2020 The Netty Project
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
package io.netty.channel.unix.tests;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.buffer.UnpooledDirectByteBuf;
import io.netty.channel.unix.FileDescriptor;
import io.netty.channel.unix.IovArray;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public abstract class IovArrayTest {

    @Test
    public void testNotFailsWihtoutMemoryAddress() {
        ByteBuf buffer = new NoMemoryAddressByteBuf(128);
        IovArray array = new IovArray(buffer);

        ByteBuf buf = Unpooled.directBuffer().writeZero(8);
        ByteBuf buf2 = new NoMemoryAddressByteBuf(8).writeZero(8);
        assertTrue(array.add(buf, 0, buf.readableBytes()));
        assertTrue(array.add(buf, 0, buf2.readableBytes()));
        assertEquals(2, array.count());
        assertEquals(16, array.size());
        assertTrue(buf.release());
        assertTrue(buf2.release());
        assertNotEquals(-1, array.memoryAddress(0));
        array.release();
        assertEquals(0, buffer.refCnt());
    }

    @Test
    public void testCompositeRanges() throws IOException {
        CompositeByteBuf buf = Unpooled.compositeBuffer();
        try {
            ByteBuf first = Unpooled.directBuffer(8).writeBytes(new byte[] { 0, 1, 2 }).readerIndex(1);
            buf.addComponents(true, first, Unpooled.EMPTY_BUFFER, Unpooled.directBuffer(2).writeShort(0x0304));
            checkWrite(buf, 0, 4, 2, 1);
            checkWrite(buf, 1, 2, 2, 2);
            assertEquals(1, first.readerIndex());
            assertEquals(3, first.writerIndex());
            assertEquals(1, first.refCnt());
            assertEquals(0, buf.readerIndex());
            assertEquals(4, buf.writerIndex());
        } finally {
            buf.release();
        }
    }

    @Test
    public void testCompositeWithNestedAndNonAddressableComponents() throws IOException {
        CompositeByteBuf buf = Unpooled.compositeBuffer();
        try {
            CompositeByteBuf nested = Unpooled.compositeBuffer().addComponents(true,
                    Unpooled.directBuffer(1).writeByte(2), Unpooled.directBuffer(1).writeByte(3));
            buf.addComponents(true, Unpooled.directBuffer(1).writeByte(1), nested,
                    new NoMemoryAddressByteBuf(1).writeByte(4));
            checkWrite(buf, 0, 4, 4, 1);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testCompositeSubclassUsesNioBuffers() throws IOException {
        class CustomComposite extends CompositeByteBuf {
            boolean called;

            CustomComposite() {
                super(UnpooledByteBufAllocator.DEFAULT, true, 2);
            }

            @Override
            public ByteBuffer[] nioBuffers(int index, int length) {
                called = true;
                return super.nioBuffers(index, length);
            }
        }
        CustomComposite buf = new CustomComposite();
        try {
            buf.addComponents(true, Unpooled.directBuffer(1).writeByte(1), Unpooled.directBuffer(1).writeByte(2));
            checkWrite(buf, 0, 2, 2, 1);
            assertTrue(buf.called);
        } finally {
            buf.release();
        }
    }

    private static void checkWrite(ByteBuf buf, int offset, int length, int count, int first) throws IOException {
        IovArray array = new IovArray(count);
        try {
            assertTrue(array.add(buf, offset, length));
            assertEquals(count, array.count());
            assertEquals(length, array.size());
            FileDescriptor[] pipe = FileDescriptor.pipe();
            try {
                assertEquals(length, pipe[1].writevAddresses(array.memoryAddress(0), count));
                ByteBuffer read = ByteBuffer.allocateDirect(length);
                assertEquals(length, pipe[0].read(read, 0, length));
                for (int i = 0; i < length; i++) {
                    assertEquals(first + i, read.get(i));
                }
            } finally {
                pipe[0].close();
                pipe[1].close();
            }
        } finally {
            array.release();
        }
    }

    @Test
    public void testCompositeStopsAtWriteLimit() {
        CompositeByteBuf buf = Unpooled.compositeBuffer();
        IovArray array = new IovArray(2);
        try {
            buf.addComponents(true, Unpooled.directBuffer(2).writeZero(2), Unpooled.directBuffer(2).writeZero(2));
            array.maxBytes(3);
            assertFalse(array.add(buf, 0, 4));
            assertEquals(1, array.count());
            assertEquals(2, array.size());
            assertFalse(array.add(buf, 2, 2));
            array.clear();
            assertTrue(array.add(buf, 2, 2));
            assertEquals(2, array.size());
        } finally {
            array.release();
            buf.release();
        }
    }

    private static final class NoMemoryAddressByteBuf extends UnpooledDirectByteBuf {

        NoMemoryAddressByteBuf(int capacity) {
            super(UnpooledByteBufAllocator.DEFAULT, capacity, Integer.MAX_VALUE);
        }

        @Override
        public boolean hasMemoryAddress() {
            return false;
        }

        @Override
        public long memoryAddress() {
            throw new UnsupportedOperationException();
        }
    }
}
