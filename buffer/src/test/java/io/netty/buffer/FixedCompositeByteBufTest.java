/*
 * Copyright 2013 The Netty Project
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

import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ReadOnlyBufferException;
import java.nio.channels.ScatteringByteChannel;
import java.nio.charset.Charset;
import java.util.Arrays;

import static io.netty.buffer.Unpooled.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class FixedCompositeByteBufTest {

    private static ByteBuf newBuffer(ByteBuf... buffers) {
        return new FixedCompositeByteBuf(UnpooledByteBufAllocator.DEFAULT, buffers);
    }

    @Test
    public void testSetBoolean() {
        final ByteBuf buf = newBuffer(wrappedBuffer(new byte[8]));
        try {
            assertThrows(ReadOnlyBufferException.class, new Executable() {
                @Override
                public void execute() {
                    buf.setBoolean(0, true);
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testSetByte() {
        final ByteBuf buf = newBuffer(wrappedBuffer(new byte[8]));
        try {
            assertThrows(ReadOnlyBufferException.class, new Executable() {
                @Override
                public void execute() {
                    buf.setByte(0, 1);
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testSetBytesWithByteBuf() {
        final ByteBuf buf = newBuffer(wrappedBuffer(new byte[8]));
        final ByteBuf src = wrappedBuffer(new byte[4]);
        try {
            assertThrows(ReadOnlyBufferException.class, new Executable() {
                @Override
                public void execute() {
                    buf.setBytes(0, src);
                }
            });
        } finally {
            buf.release();
            src.release();
        }
    }

    @Test
    public void testSetBytesWithByteBuffer() {
        final ByteBuf buf = newBuffer(wrappedBuffer(new byte[8]));
        try {
            assertThrows(ReadOnlyBufferException.class, new Executable() {
                @Override
                public void execute() {
                    buf.setBytes(0, ByteBuffer.wrap(new byte[4]));
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testSetBytesWithInputStream() {
        final ByteBuf buf = newBuffer(wrappedBuffer(new byte[8]));
        try {
            assertThrows(ReadOnlyBufferException.class, new Executable() {
                @Override
                public void execute() throws IOException {
                    buf.setBytes(0, new ByteArrayInputStream(new byte[4]), 4);
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testSetBytesWithChannel() {
        final ByteBuf buf = newBuffer(wrappedBuffer(new byte[8]));
        try {
            assertThrows(ReadOnlyBufferException.class, new Executable() {
                @Override
                public void execute() throws IOException {
                    buf.setBytes(0, new ScatteringByteChannel() {
                        @Override
                        public long read(ByteBuffer[] dsts, int offset, int length) {
                            return 0;
                        }

                        @Override
                        public long read(ByteBuffer[] dsts) {
                            return 0;
                        }

                        @Override
                        public int read(ByteBuffer dst) {
                            return 0;
                        }

                        @Override
                        public boolean isOpen() {
                            return true;
                        }

                        @Override
                        public void close() {
                        }
                    }, 4);
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testSetChar() {
        final ByteBuf buf = newBuffer(wrappedBuffer(new byte[8]));
        try {
            assertThrows(ReadOnlyBufferException.class, new Executable() {
                @Override
                public void execute() {
                    buf.setChar(0, 'b');
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testSetDouble() {
        final ByteBuf buf = newBuffer(wrappedBuffer(new byte[8]));
        try {
            assertThrows(ReadOnlyBufferException.class, new Executable() {
                @Override
                public void execute() {
                    buf.setDouble(0, 1);
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testSetFloat() {
        final ByteBuf buf = newBuffer(wrappedBuffer(new byte[8]));
        try {
            assertThrows(ReadOnlyBufferException.class, new Executable() {
                @Override
                public void execute() {
                    buf.setFloat(0, 1);
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testSetInt() throws IOException {
        final ByteBuf buf = newBuffer(wrappedBuffer(new byte[8]));
        try {
            assertThrows(ReadOnlyBufferException.class, new Executable() {
                @Override
                public void execute() {
                    buf.setInt(0, 1);
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testSetLong() {
        final ByteBuf buf = newBuffer(wrappedBuffer(new byte[8]));
        try {
            assertThrows(ReadOnlyBufferException.class, new Executable() {
                @Override
                public void execute() {
                    buf.setLong(0, 1);
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testSetMedium() {
        final ByteBuf buf = newBuffer(wrappedBuffer(new byte[8]));
        try {
            assertThrows(ReadOnlyBufferException.class, new Executable() {
                @Override
                public void execute() {
                    buf.setMedium(0, 1);
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testGatheringWritesHeap() throws Exception {
        testGatheringWrites(buffer(), buffer());
    }

    @Test
    public void testGatheringWritesDirect() throws Exception {
        testGatheringWrites(directBuffer(), directBuffer());
    }

    @Test
    public void testGatheringWritesMixes() throws Exception {
        testGatheringWrites(buffer(), directBuffer());
    }

    @Test
    public void testGatheringWritesHeapPooled() throws Exception {
        testGatheringWrites(PooledByteBufAllocator.DEFAULT.heapBuffer(),
                PooledByteBufAllocator.DEFAULT.heapBuffer());
    }

    @Test
    public void testGatheringWritesDirectPooled() throws Exception {
        testGatheringWrites(PooledByteBufAllocator.DEFAULT.directBuffer(),
                PooledByteBufAllocator.DEFAULT.directBuffer());
    }

    @Test
    public void testGatheringWritesMixesPooled() throws Exception {
        testGatheringWrites(PooledByteBufAllocator.DEFAULT.heapBuffer(),
                PooledByteBufAllocator.DEFAULT.directBuffer());
    }

    private static void testGatheringWrites(ByteBuf buf1, ByteBuf buf2) throws Exception {
        CompositeByteBuf buf = compositeBuffer();
        buf.addComponent(buf1.writeBytes(new byte[]{1, 2}));
        buf.addComponent(buf2.writeBytes(new byte[]{1, 2}));
        buf.writerIndex(3);
        buf.readerIndex(1);

        AbstractByteBufTest.TestGatheringByteChannel channel = new AbstractByteBufTest.TestGatheringByteChannel();
        buf.readBytes(channel, 2);

        byte[] data = new byte[2];
        buf.getBytes(1, data);
        buf.release();

        assertArrayEquals(data, channel.writtenBytes());
    }

    @Test
    public void testGatheringWritesPartialHeap() throws Exception {
        testGatheringWritesPartial(buffer(), buffer());
    }

    @Test
    public void testGatheringWritesPartialDirect() throws Exception {
        testGatheringWritesPartial(directBuffer(), directBuffer());
    }

    @Test
    public void testGatheringWritesPartialMixes() throws Exception {
        testGatheringWritesPartial(buffer(), directBuffer());
    }

    @Test
    public void testGatheringWritesPartialHeapPooled() throws Exception {
        testGatheringWritesPartial(PooledByteBufAllocator.DEFAULT.heapBuffer(),
                PooledByteBufAllocator.DEFAULT.heapBuffer());
    }

    @Test
    public void testGatheringWritesPartialDirectPooled() throws Exception {
        testGatheringWritesPartial(PooledByteBufAllocator.DEFAULT.directBuffer(),
                PooledByteBufAllocator.DEFAULT.directBuffer());
    }

    @Test
    public void testGatheringWritesPartialMixesPooled() throws Exception {
        testGatheringWritesPartial(PooledByteBufAllocator.DEFAULT.heapBuffer(),
                PooledByteBufAllocator.DEFAULT.directBuffer());
    }

    private static void testGatheringWritesPartial(ByteBuf buf1, ByteBuf buf2) throws Exception {
        buf1.writeBytes(new byte[]{1, 2, 3, 4});
        buf2.writeBytes(new byte[]{1, 2, 3, 4});
        ByteBuf buf = newBuffer(buf1, buf2);
        AbstractByteBufTest.TestGatheringByteChannel channel = new AbstractByteBufTest.TestGatheringByteChannel(1);

        while (buf.isReadable()) {
            buf.readBytes(channel, buf.readableBytes());
        }

        byte[] data = new byte[8];
        buf.getBytes(0, data);
        assertArrayEquals(data, channel.writtenBytes());
        buf.release();
    }

    @Test
    public void testGatheringWritesSingleHeap() throws Exception {
        testGatheringWritesSingleBuf(buffer());
    }

    @Test
    public void testGatheringWritesSingleDirect() throws Exception {
        testGatheringWritesSingleBuf(directBuffer());
    }

    private static void testGatheringWritesSingleBuf(ByteBuf buf1) throws Exception {
        ByteBuf buf = newBuffer(buf1.writeBytes(new byte[]{1, 2, 3, 4}));
        buf.readerIndex(1);

        AbstractByteBufTest.TestGatheringByteChannel channel = new AbstractByteBufTest.TestGatheringByteChannel();
        buf.readBytes(channel, 2);

        byte[] data = new byte[2];
        buf.getBytes(1, data);
        assertArrayEquals(data, channel.writtenBytes());

        buf.release();
    }

    @Test
    public void testCopyingToOtherBuffer() {
        ByteBuf buf1 = directBuffer(10);
        ByteBuf buf2 = buffer(10);
        ByteBuf buf3 = directBuffer(10);
        buf1.writeBytes("a".getBytes(Charset.defaultCharset()));
        buf2.writeBytes("b".getBytes(Charset.defaultCharset()));
        buf3.writeBytes("c".getBytes(Charset.defaultCharset()));
        ByteBuf composite = unmodifiableBuffer(buf1, buf2, buf3);
        ByteBuf copy = directBuffer(3);
        ByteBuf copy2 = buffer(3);
        copy.setBytes(0, composite, 0, 3);
        copy2.setBytes(0, composite, 0, 3);
        copy.writerIndex(3);
        copy2.writerIndex(3);
        assertEquals(0, ByteBufUtil.compare(copy, composite));
        assertEquals(0, ByteBufUtil.compare(copy2, composite));
        assertEquals(0, ByteBufUtil.compare(copy, copy2));
        copy.release();
        copy2.release();
        composite.release();
    }

    @Test
    public void testCopyingToOutputStream() throws IOException {
        ByteBuf buf1 = directBuffer(10);
        ByteBuf buf2 = buffer(10);
        ByteBuf buf3 = directBuffer(10);
        buf1.writeBytes("a".getBytes(Charset.defaultCharset()));
        buf2.writeBytes("b".getBytes(Charset.defaultCharset()));
        buf3.writeBytes("c".getBytes(Charset.defaultCharset()));
        ByteBuf composite = unmodifiableBuffer(buf1, buf2, buf3);
        ByteBuf copy = directBuffer(3);
        ByteBuf copy2 = buffer(3);
        OutputStream copyStream = new ByteBufOutputStream(copy);
        OutputStream copy2Stream = new ByteBufOutputStream(copy2);
        try {
            composite.getBytes(0, copyStream, 3);
            composite.getBytes(0, copy2Stream, 3);
            assertEquals(0, ByteBufUtil.compare(copy, composite));
            assertEquals(0, ByteBufUtil.compare(copy2, composite));
            assertEquals(0, ByteBufUtil.compare(copy, copy2));
        } finally {
            copy.release();
            copy2.release();
            copyStream.close();
            copy2Stream.close();
            composite.release();
        }
    }

    @Test
    public void testExtractNioBuffers() {
        ByteBuf buf1 = directBuffer(10);
        ByteBuf buf2 = buffer(10);
        ByteBuf buf3 = directBuffer(10);
        buf1.writeBytes("a".getBytes(Charset.defaultCharset()));
        buf2.writeBytes("b".getBytes(Charset.defaultCharset()));
        buf3.writeBytes("c".getBytes(Charset.defaultCharset()));
        ByteBuf composite = unmodifiableBuffer(buf1, buf2, buf3);
        ByteBuffer[] byteBuffers = composite.nioBuffers(0, 3);
        assertEquals(3, byteBuffers.length);
        assertEquals(1, byteBuffers[0].limit());
        assertEquals(1, byteBuffers[1].limit());
        assertEquals(1, byteBuffers[2].limit());
        composite.release();
    }

    @Test
    public void testEmptyArray() {
        ByteBuf buf = newBuffer(new ByteBuf[0]);
        buf.release();
    }

    @Test
    public void testHasMemoryAddressWithSingleBuffer() {
        ByteBuf buf1 = directBuffer(10);
        if (!buf1.hasMemoryAddress()) {
            buf1.release();
            return;
        }
        ByteBuf buf = newBuffer(buf1);
        assertTrue(buf.hasMemoryAddress());
        assertEquals(buf1.memoryAddress(), buf.memoryAddress());
        buf.release();
    }

    @Test
    public void testHasMemoryAddressWhenEmpty() {
        Assumptions.assumeTrue(EMPTY_BUFFER.hasMemoryAddress());
        ByteBuf buf = newBuffer(new ByteBuf[0]);
        assertTrue(buf.hasMemoryAddress());
        assertEquals(EMPTY_BUFFER.memoryAddress(), buf.memoryAddress());
        buf.release();
    }

    @Test
    public void testHasNoMemoryAddressWhenMultipleBuffers() {
        ByteBuf buf1 = directBuffer(10);
        if (!buf1.hasMemoryAddress()) {
            buf1.release();
            return;
        }

        ByteBuf buf2 = directBuffer(10);
        ByteBuf buf = newBuffer(buf1, buf2);
        assertFalse(buf.hasMemoryAddress());
        try {
            assertThrows(UnsupportedOperationException.class, () -> buf.memoryAddress());
        } finally {
            buf.release();
        }
    }

    @Test
    public void testHasArrayWithSingleBuffer() {
        ByteBuf buf1 = buffer(10);
        ByteBuf buf = newBuffer(buf1);
        assertTrue(buf.hasArray());
        assertArrayEquals(buf1.array(), buf.array());
        buf.release();
    }

    @Test
    public void testHasArrayWhenEmptyAndIsDirect() {
        ByteBuf buf = newBuffer(new ByteBuf[0]);
        assertTrue(buf.hasArray());
        assertArrayEquals(EMPTY_BUFFER.array(), buf.array());
        assertEquals(EMPTY_BUFFER.isDirect(), buf.isDirect());
        assertEquals(EMPTY_BUFFER.hasMemoryAddress(), buf.hasMemoryAddress());
        if (buf.hasMemoryAddress()) {
            assertEquals(EMPTY_BUFFER.memoryAddress(), buf.memoryAddress());
        }
        buf.release();
    }

    @Test
    public void testHasNoArrayWhenMultipleBuffers() {
        ByteBuf buf1 = buffer(10);
        ByteBuf buf2 = buffer(10);
        final ByteBuf buf = newBuffer(buf1, buf2);
        assertFalse(buf.hasArray());
        try {
            assertThrows(UnsupportedOperationException.class, new Executable() {
                @Override
                public void execute() {
                    buf.array();
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testRespectsReaderIndexOfComponents() throws IOException {
        // Bytes before the readerIndex are already consumed and must not be visible.
        ByteBuf buf1 = buffer(8).writeBytes(new byte[] { 'x', 'x', 'x', 'x', 1, 2, 3, 4 });
        buf1.readerIndex(4);
        ByteBuf buf2 = buffer(8).writeBytes(new byte[] { 'y', 'y', 5, 6, 7, 8 });
        buf2.readerIndex(2);
        ByteBuf buf = newBuffer(buf1, buf2);
        byte[] expected = { 1, 2, 3, 4, 5, 6, 7, 8 };
        try {
            assertThat(buf.capacity()).isEqualTo(expected.length);
            assertThat(buf.readableBytes()).isEqualTo(expected.length);
            for (int i = 0; i < expected.length; i++) {
                assertThat(buf.getByte(i)).isEqualTo(expected[i]);
            }
            assertThat(buf.getShort(0)).isEqualTo((short) 0x0102);
            assertThat(buf.getShortLE(0)).isEqualTo((short) 0x0201);
            assertThat(buf.getUnsignedMedium(0)).isEqualTo(0x010203);
            assertThat(buf.getUnsignedMediumLE(0)).isEqualTo(0x030201);
            assertThat(buf.getInt(0)).isEqualTo(0x01020304);
            assertThat(buf.getIntLE(0)).isEqualTo(0x04030201);
            // Spans both components.
            assertThat(buf.getInt(2)).isEqualTo(0x03040506);
            assertThat(buf.getLong(0)).isEqualTo(0x0102030405060708L);
            assertThat(buf.getLongLE(0)).isEqualTo(0x0807060504030201L);

            byte[] array = new byte[expected.length];
            buf.getBytes(0, array);
            assertThat(array).containsExactly(expected);

            ByteBuffer nioBuffer = ByteBuffer.allocate(expected.length);
            buf.getBytes(0, nioBuffer);
            assertThat(nioBuffer.array()).containsExactly(expected);

            ByteBuf dst = buffer(expected.length);
            try {
                buf.getBytes(0, dst, expected.length);
                assertThat(ByteBufUtil.getBytes(dst)).containsExactly(expected);
            } finally {
                dst.release();
            }

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            buf.getBytes(0, out, expected.length);
            assertThat(out.toByteArray()).containsExactly(expected);

            ByteBuffer merged = ByteBuffer.allocate(expected.length);
            for (ByteBuffer b : buf.nioBuffers(0, expected.length)) {
                merged.put(b);
            }
            assertThat(merged.array()).containsExactly(expected);

            byte[] nioBufferBytes = new byte[expected.length];
            buf.nioBuffer(0, expected.length).get(nioBufferBytes);
            assertThat(nioBufferBytes).containsExactly(expected);

            ByteBuf copy = buf.copy();
            try {
                assertThat(ByteBufUtil.getBytes(copy)).containsExactly(expected);
            } finally {
                copy.release();
            }
        } finally {
            buf.release();
        }
    }

    @Test
    public void testRespectsReaderIndexOfSingleComponent() {
        ByteBuf buf1 = buffer(8).writeBytes(new byte[] { 'x', 'x', 1, 2, 3, 4 });
        buf1.readerIndex(2);
        ByteBuf buf = newBuffer(buf1);
        try {
            assertThat(buf.capacity()).isEqualTo(4);
            assertThat(buf.getInt(0)).isEqualTo(0x01020304);
            assertThat(buf.array()[buf.arrayOffset()]).isEqualTo((byte) 1);

            ByteBuffer nioBuffer = buf.nioBuffer(1, 3);
            assertThat(nioBuffer.remaining()).isEqualTo(3);
            assertThat(nioBuffer.get()).isEqualTo((byte) 2);

            ByteBuffer internal = buf.internalNioBuffer(1, 3);
            assertThat(internal.remaining()).isEqualTo(3);
            assertThat(internal.get()).isEqualTo((byte) 2);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testRespectsReaderIndexOfSingleDirectComponent() {
        ByteBuf buf1 = directBuffer(8).writeBytes(new byte[] { 'x', 'x', 1, 2, 3, 4 });
        buf1.readerIndex(2);
        ByteBuf buf = newBuffer(buf1);
        try {
            Assumptions.assumeTrue(buf.hasMemoryAddress());
            assertThat(buf.memoryAddress()).isEqualTo(buf1.memoryAddress() + 2);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testWrappedUnmodifiableBufferRespectsReaderIndex() {
        ByteBuf buf1 = buffer(8).writeBytes(new byte[] { 'x', 'x', 'x', 'x', 'A', 'A', 'A', 'A' });
        buf1.readerIndex(4);
        ByteBuf buf2 = buffer(4).writeBytes(new byte[] { 'B', 'B', 'B', 'B' });
        ByteBuf buf = wrappedUnmodifiableBuffer(buf1, buf2);
        try {
            assertThat(buf.toString(CharsetUtil.US_ASCII)).isEqualTo("AAAABBBB");
        } finally {
            buf.release();
        }
    }

    @Test
    public void testRespectsReaderIndexOfComponentsForAllRanges() {
        ByteBuf buf1 = buffer(6).writeBytes(new byte[] { 'x', 'x', 1, 2, 3, 4 });
        buf1.readerIndex(2);
        // A component that itself consists of more than one NIO buffer.
        CompositeByteBuf buf2 = compositeBuffer();
        buf2.addComponents(true,
                buffer(3).writeBytes(new byte[] { 'y', 5, 6 }),
                directBuffer(2).writeBytes(new byte[] { 7, 8 }));
        buf2.readerIndex(1);
        // Has more than 8 readable bytes so that the multi-byte getters also read from within a single component.
        ByteBuf buf3 = directBuffer(12).writeBytes(new byte[] { 'z', 'z', 'z', 9, 10, 11, 12, 13, 14, 15, 16, 17 });
        buf3.readerIndex(3);
        ByteBuf buf = newBuffer(buf1, buf2, buf3);
        byte[] expected = { 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17 };
        ByteBuf expectedBuf = wrappedBuffer(expected);
        try {
            assertThat(buf2.nioBufferCount()).isGreaterThan(1);
            assertThat(buf.capacity()).isEqualTo(expected.length);
            for (int index = 0; index < expected.length; index++) {
                assertThat(buf.getByte(index)).isEqualTo(expected[index]);
                if (index + 2 <= expected.length) {
                    assertThat(buf.getShort(index)).isEqualTo(expectedBuf.getShort(index));
                    assertThat(buf.getShortLE(index)).isEqualTo(expectedBuf.getShortLE(index));
                }
                if (index + 3 <= expected.length) {
                    assertThat(buf.getUnsignedMedium(index)).isEqualTo(expectedBuf.getUnsignedMedium(index));
                    assertThat(buf.getUnsignedMediumLE(index)).isEqualTo(expectedBuf.getUnsignedMediumLE(index));
                }
                if (index + 4 <= expected.length) {
                    assertThat(buf.getInt(index)).isEqualTo(expectedBuf.getInt(index));
                    assertThat(buf.getIntLE(index)).isEqualTo(expectedBuf.getIntLE(index));
                }
                if (index + 8 <= expected.length) {
                    assertThat(buf.getLong(index)).isEqualTo(expectedBuf.getLong(index));
                    assertThat(buf.getLongLE(index)).isEqualTo(expectedBuf.getLongLE(index));
                }
            }

            for (int index = 0; index < expected.length; index++) {
                for (int length = 0; length <= expected.length - index; length++) {
                    byte[] expectedRange = Arrays.copyOfRange(expected, index, index + length);

                    byte[] array = new byte[length];
                    buf.getBytes(index, array);
                    assertThat(array).containsExactly(expectedRange);

                    ByteBuffer nioBuffer = ByteBuffer.allocate(length);
                    buf.getBytes(index, nioBuffer);
                    assertThat(nioBuffer.array()).containsExactly(expectedRange);

                    ByteBuf dst = buffer(length);
                    try {
                        buf.getBytes(index, dst, length);
                        assertThat(ByteBufUtil.getBytes(dst)).containsExactly(expectedRange);
                    } finally {
                        dst.release();
                    }

                    ByteBuffer merged = ByteBuffer.allocate(length);
                    for (ByteBuffer b : buf.nioBuffers(index, length)) {
                        merged.put(b);
                    }
                    assertThat(merged.array()).containsExactly(expectedRange);
                }
            }
        } finally {
            buf.release();
            expectedBuf.release();
        }
    }
}
