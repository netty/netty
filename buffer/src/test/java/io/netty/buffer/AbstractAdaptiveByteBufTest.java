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

import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public abstract class AbstractAdaptiveByteBufTest extends AbstractPooledByteBufTest {
    private final AdaptiveByteBufAllocator allocator = new AdaptiveByteBufAllocator();

    @Override
    protected final ByteBuf alloc(int length, int maxCapacity) {
        return alloc(allocator, length, maxCapacity);
    }

    protected abstract ByteBuf alloc(AdaptiveByteBufAllocator allocator, int length, int maxCapacity);

    @Disabled("Assumes the ByteBuf can be cast to PooledByteBuf")
    @Test
    @Override
    public void testMaxFastWritableBytes() {
    }

    @Disabled("Assumes the ByteBuf can be cast to PooledByteBuf")
    @Test
    @Override
    public void testEnsureWritableDoesntGrowTooMuch() {
    }

    @Test
    public void testSetBytesFromBuffersOfOtherKinds() {
        final byte[] bytes = new byte[64];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i + 1);
        }
        ByteBuf pooledDirect = PooledByteBufAllocator.DEFAULT.directBuffer(72).writeZero(8).writeBytes(bytes);
        ByteBuf unpooledHeap = Unpooled.buffer(72).writeZero(8).writeBytes(bytes);
        ByteBuf adaptive = alloc(72, 72).writeZero(8).writeBytes(bytes);
        CompositeByteBuf composite = Unpooled.compositeBuffer().addComponents(true,
                Unpooled.directBuffer(32).writeBytes(bytes, 0, 32),
                Unpooled.buffer(32).writeBytes(bytes, 32, 32));
        ByteBuf wrappedHeap = Unpooled.wrappedBuffer(bytes);
        final ByteBuf[] sources = {
                pooledDirect.slice(8, 64),
                unpooledHeap.slice(8, 64),
                adaptive.slice(8, 64),
                composite,
                wrappedHeap.asReadOnly(),
        };
        final ByteBuf target = alloc(128, 128);
        try {
            for (ByteBuf src : sources) {
                target.clear().writeZero(128);
                target.setBytes(16, src, 4, 40);
                for (int i = 0; i < 128; i++) {
                    byte expected = i >= 16 && i < 56 ? bytes[i - 16 + 4] : 0;
                    assertEquals(expected, target.getByte(i), "index " + i + " from " + src);
                }
                assertEquals(0, src.readerIndex());
                assertEquals(64, src.writerIndex());
            }
            assertThrows(IndexOutOfBoundsException.class, () -> target.setBytes(0, sources[0], 40, 40));
            assertThrows(IndexOutOfBoundsException.class, () -> target.setBytes(100, sources[0], 0, 40));
        } finally {
            target.release();
            pooledDirect.release();
            unpooledHeap.release();
            adaptive.release();
            composite.release();
            wrappedHeap.release();
        }
    }

    @Test
    public void testReadBytesToChannelThenGetBytesToChannel() throws IOException {
        final byte[] bytes = new byte[64];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (i + 1);
        }
        ByteBuf buf = alloc(64, 64).writeBytes(bytes);
        try {
            // A partial write: readBytes(...) must only advance the readerIndex by what the channel took.
            TestGatheringByteChannel channel = new TestGatheringByteChannel(8);
            assertEquals(8, buf.readBytes(channel, 16));
            assertEquals(8, buf.readerIndex());
            assertArrayEquals(Arrays.copyOfRange(bytes, 0, 8), channel.writtenBytes());

            // getBytes(...) beyond the range readBytes(...) used must not depend on the state it left behind.
            channel = new TestGatheringByteChannel();
            assertEquals(32, buf.getBytes(24, channel, 32));
            assertArrayEquals(Arrays.copyOfRange(bytes, 24, 56), channel.writtenBytes());
            assertEquals(8, buf.readerIndex());

            channel = new TestGatheringByteChannel();
            assertEquals(56, buf.readBytes(channel, 56));
            assertArrayEquals(Arrays.copyOfRange(bytes, 8, 64), channel.writtenBytes());
            assertEquals(64, buf.readerIndex());
        } finally {
            buf.release();
        }
    }
}
