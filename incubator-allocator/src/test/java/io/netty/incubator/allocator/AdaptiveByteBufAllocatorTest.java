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

import io.netty.buffer.ByteBuf;
import io.netty.util.IllegalReferenceCountException;
import io.netty.util.internal.PlatformDependent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class AdaptiveByteBufAllocatorTest {
    @Test
    void memoryAddressOfReleasedBufferIsGone() {
        AdaptiveByteBufAllocator alloc = new AdaptiveByteBufAllocator(true, false);
        try {
            ByteBuf buf = alloc.directBuffer(128);
            if (buf.hasMemoryAddress()) {
                assertTrue(buf.memoryAddress() != 0);
            }
            buf.release();
            assertThrows(IllegalReferenceCountException.class, buf::memoryAddress);
        } finally {
            alloc.close();
        }
    }

    /**
     * The address is the chunk's plus the buffer's offset, and the buffer's own accessors never read it (they go
     * through the root), so only a comparison with the NIO buffer's address can see a wrong one: size class (16 B,
     * 1000 B), span (above the largest pooled size), and one-shot (above a segment), then growth across kinds.
     */
    @Test
    void memoryAddressIsTheAddressOfTheNioBuffer() {
        AdaptiveByteBufAllocator alloc = new AdaptiveByteBufAllocator(true, false);
        int segment = PageStoreConfig.directDefaults().segmentSize;
        try {
            for (int size : new int[] {16, 1000, 1024 * 1024 + 1, segment / 2, segment, segment + 1, 2 * segment + 5}) {
                // two buffers: the second is likely at an offset above its chunk's start
                ByteBuf first = alloc.directBuffer(size, Integer.MAX_VALUE);
                ByteBuf second = alloc.directBuffer(size, Integer.MAX_VALUE);
                try {
                    assumeTrue(first.hasMemoryAddress());
                    assumeTrue(PlatformDependent.hasDirectByteBufferAddress(first.nioBuffer(0, first.capacity())));
                    assertAddress(first);
                    assertAddress(second);
                    // growth moves the buffer to a chunk of another kind
                    second.ensureWritable(size + 128 * 1024);
                    assertAddress(second);
                    second.capacity(16);
                    assertAddress(second);
                } finally {
                    first.release();
                    second.release();
                }
            }
        } finally {
            alloc.close();
        }
    }

    private static void assertAddress(ByteBuf buf) {
        assertEquals(PlatformDependent.directBufferAddress(buf.nioBuffer(0, buf.capacity())), buf.memoryAddress(),
                buf.toString());
    }

    /** A copy from a buffer of this allocator takes a path of its own: only the range moves, no index does. */
    @ParameterizedTest(name = "source direct: {0}, destination direct: {1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void setBytesFromABufferOfTheSameAllocator(boolean srcDirect, boolean dstDirect) {
        AdaptiveByteBufAllocator alloc = new AdaptiveByteBufAllocator(true, false);
        byte[] bytes = bytes(64);
        List<ByteBuf> held = new ArrayList<ByteBuf>();
        try {
            // the second buffer of a size is likely at an offset above its chunk's start
            held.add(srcDirect ? alloc.directBuffer(64) : alloc.heapBuffer(64));
            held.add(dstDirect ? alloc.directBuffer(128) : alloc.heapBuffer(128));
            ByteBuf src = srcDirect ? alloc.directBuffer(64) : alloc.heapBuffer(64);
            held.add(src);
            ByteBuf dst = dstDirect ? alloc.directBuffer(128) : alloc.heapBuffer(128);
            held.add(dst);
            src.writeBytes(bytes);
            dst.writeZero(128);
            // the tests' leak detector wraps every buffer: only the allocator's own buffer takes its copy path
            ByteBuf own = src.unwrap() == null ? src : src.unwrap();
            dst.setBytes(16, own, 4, 40);
            assertThrows(IndexOutOfBoundsException.class, () -> dst.setBytes(16, own, 40, 40));
            byte[] expected = new byte[128];
            System.arraycopy(bytes, 4, expected, 16, 40);
            byte[] actual = new byte[128];
            dst.getBytes(0, actual);
            assertArrayEquals(expected, actual);
            assertEquals(0, src.readerIndex());
            assertEquals(64, src.writerIndex());
            assertEquals(0, dst.readerIndex());
            assertEquals(128, dst.writerIndex());
        } finally {
            for (ByteBuf buf : held) {
                buf.release();
            }
            alloc.close();
        }
    }

    /** As above once both buffers grew out of their slots, and from an array. */
    @ParameterizedTest(name = "source direct: {0}, destination direct: {1}")
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void setBytesAfterBothBuffersGrew(boolean srcDirect, boolean dstDirect) {
        AdaptiveByteBufAllocator alloc = new AdaptiveByteBufAllocator(true, false);
        byte[] bytes = bytes(300);
        ByteBuf src = srcDirect ? alloc.directBuffer(16) : alloc.heapBuffer(16);
        ByteBuf dst = dstDirect ? alloc.directBuffer(16) : alloc.heapBuffer(16);
        try {
            src.writeBytes(bytes, 0, 8).capacity(300).writerIndex(0).writeBytes(bytes);
            dst.writeZero(16).capacity(400).writerIndex(0).writeZero(400);
            dst.setBytes(10, src.unwrap() == null ? src : src.unwrap(), 5, 290);
            dst.setBytes(300, bytes, 20, 50);
            byte[] expected = new byte[400];
            System.arraycopy(bytes, 5, expected, 10, 290);
            System.arraycopy(bytes, 20, expected, 300, 50);
            byte[] actual = new byte[400];
            dst.getBytes(0, actual);
            assertArrayEquals(expected, actual);
        } finally {
            src.release();
            dst.release();
            alloc.close();
        }
    }

    private static byte[] bytes(int length) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[i] = (byte) (i * 7 + 1);
        }
        return bytes;
    }
}
