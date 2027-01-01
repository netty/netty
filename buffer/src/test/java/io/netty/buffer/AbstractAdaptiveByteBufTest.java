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

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public abstract class AbstractAdaptiveByteBufTest extends AbstractPooledByteBufTest {
    private final AdaptiveByteBufAllocator allocator = new AdaptiveByteBufAllocator();

    @Override
    protected final ByteBuf alloc(int length, int maxCapacity) {
        return alloc(allocator, length, maxCapacity);
    }

    protected abstract ByteBuf alloc(AdaptiveByteBufAllocator allocator, int length, int maxCapacity);

    @Test
    @Override
    public void testMaxFastWritableBytes() {
        ByteBuf buffer = newBuffer(150, 500).writerIndex(100);
        try {
            assertEquals(50, buffer.writableBytes());
            assertEquals(150, buffer.capacity());
            assertEquals(500, buffer.maxCapacity());
            assertEquals(400, buffer.maxWritableBytes());

            // The buffer can grow within the memory that was reserved for it without a reallocation.
            int fastWritable = buffer.maxFastWritableBytes();
            assertThat(fastWritable).isBetween(50, 400);

            // Writing up to the max fast writable bytes must not move the buffer.
            Object locationBefore = location(buffer);
            buffer.writeBytes(new byte[fastWritable]);
            assertEquals(locationBefore, location(buffer));
            assertEquals(0, buffer.maxFastWritableBytes());

            // Writing one more byte must reallocate.
            buffer.writeByte(7);
            assertNotEquals(locationBefore, location(buffer));

            // Should not exceed maxCapacity, even if the reserved memory does.
            buffer.capacity(500);
            assertEquals(500 - buffer.writerIndex(), buffer.maxFastWritableBytes());
        } finally {
            buffer.release();
        }
    }

    @Test
    @Override
    public void testEnsureWritableDoesntGrowTooMuch() {
        ByteBuf buffer = newBuffer(150, 500).writerIndex(100);
        try {
            assertEquals(50, buffer.writableBytes());
            int fastWritable = buffer.maxFastWritableBytes();
            assertThat(fastWritable).isGreaterThan(50);

            Object locationBefore = location(buffer);

            // Growing within the reserved memory must not reallocate, and must grow precisely by the specified
            // amount.
            buffer.ensureWritable(fastWritable);
            assertEquals(locationBefore, location(buffer));
            assertEquals(100 + fastWritable, buffer.capacity());
            assertEquals(buffer.writableBytes(), buffer.maxFastWritableBytes());
        } finally {
            buffer.release();
        }
    }

    /**
     * Returns where the memory of the buffer is located, so we can detect if it was reallocated.
     */
    private static Object location(ByteBuf buffer) {
        // Might need to unwrap if swapped (LE) and/or leak-aware-wrapped.
        while (!(buffer instanceof AdaptivePoolingAllocator.AdaptiveByteBuf)) {
            buffer = buffer.unwrap();
        }
        AdaptivePoolingAllocator.AdaptiveByteBuf adaptive = (AdaptivePoolingAllocator.AdaptiveByteBuf) buffer;
        long offset;
        if (adaptive.hasArray()) {
            offset = adaptive.arrayOffset();
        } else {
            assumeTrue(adaptive.hasMemoryAddress(), "Needs the memory address to detect a reallocation");
            offset = adaptive.memoryAddress();
        }
        return Arrays.asList(adaptive.chunk, offset);
    }
}
