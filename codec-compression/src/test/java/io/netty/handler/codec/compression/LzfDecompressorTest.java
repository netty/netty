/*
 * Copyright 2025 The Netty Project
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
package io.netty.handler.codec.compression;

import io.netty.buffer.ByteBuf;
import com.ning.compress.lzf.LZFChunk;
import com.ning.compress.lzf.LZFEncoder;
import io.netty.buffer.AbstractByteBufAllocator;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static com.ning.compress.lzf.LZFChunk.BLOCK_TYPE_NON_COMPRESSED;
import static com.ning.compress.lzf.LZFChunk.BYTE_V;
import static com.ning.compress.lzf.LZFChunk.BYTE_Z;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class LzfDecompressorTest extends AbstractDecompressorTest {
    @Override
    protected ChannelHandler createCompressor() {
        return new LzfEncoder();
    }

    @Override
    protected Decompressor.AbstractDecompressorBuilder createDecompressor() {
        return LzfDecompressor.builder();
    }

    @Test
    public void testUnexpectedBlockIdentifier() throws DecompressionException {
        ByteBuf in = Unpooled.buffer();
        in.writeShort(0x1234);  // random value
        in.writeByte(BLOCK_TYPE_NON_COMPRESSED);
        in.writeShort(0);

        try (Decompressor decompressor = createDecompressor().build(ByteBufAllocator.DEFAULT)) {
            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            assertThrows(DecompressionException.class, () -> decompressor.addInput(in));
        }
    }

    @Test
    public void testUnknownTypeOfChunk() throws DecompressionException {
        ByteBuf in = Unpooled.buffer();
        in.writeByte(BYTE_Z);
        in.writeByte(BYTE_V);
        in.writeByte(0xFF);   // random value
        in.writeInt(0);

        try (Decompressor decompressor = createDecompressor().build(ByteBufAllocator.DEFAULT)) {
            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            assertThrows(DecompressionException.class, () -> decompressor.addInput(in));
        }
    }

    @Test
    public void testIncompleteHeader() throws DecompressionException {
        ByteBuf in = Unpooled.buffer();
        in.writeByte(BYTE_Z);
        in.writeByte(BYTE_V);

        try (Decompressor decompressor = createDecompressor().build(ByteBufAllocator.DEFAULT)) {
            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            decompressor.addInput(in);
            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            assertThrows(DecompressionException.class, decompressor::endOfInput);
        }
    }

    @Test
    public void testStagingBufferReleasedWhenArrayAccessFails() throws Exception {
        byte[] compressed = LZFEncoder.encode(new byte[1024]);
        assertThat((int) compressed[2]).isEqualTo(LZFChunk.BLOCK_TYPE_COMPRESSED);

        // An allocator whose "heap" buffers have no backing array, so that staging the direct input fails.
        final List<ByteBuf> stagingBuffers = new ArrayList<ByteBuf>();
        ByteBufAllocator allocator = new AbstractByteBufAllocator() {
            @Override
            protected ByteBuf newHeapBuffer(int initialCapacity, int maxCapacity) {
                ByteBuf buf = Unpooled.directBuffer(initialCapacity, maxCapacity);
                stagingBuffers.add(buf);
                return buf;
            }

            @Override
            protected ByteBuf newDirectBuffer(int initialCapacity, int maxCapacity) {
                return Unpooled.directBuffer(initialCapacity, maxCapacity);
            }

            @Override
            public boolean isDirectBufferPooled() {
                return false;
            }
        };

        try (Decompressor decompressor = createDecompressor().build(allocator)) {
            assertThat(decompressor.status()).isEqualTo(Decompressor.Status.NEED_INPUT);
            decompressor.addInput(Unpooled.directBuffer(compressed.length).writeBytes(compressed));
            assertThat(decompressor.status()).isEqualTo(Decompressor.Status.NEED_OUTPUT);
            assertThatThrownBy(() -> {
                // Release the output if decompression unexpectedly succeeds, so it isn't reported as a leak.
                decompressor.takeOutput().release();
            }).isInstanceOf(UnsupportedOperationException.class);
        }
        assertThat(stagingBuffers).isNotEmpty();
        for (ByteBuf buf : stagingBuffers) {
            assertThat(buf.refCnt()).isZero();
        }
    }
}
