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
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class FastLzDecompressorTest extends AbstractDecompressorTest {

    public FastLzDecompressorTest() throws Exception {
    }

    @Override
    protected ChannelHandler createCompressor() {
        return new FastLzFrameEncoder();
    }

    @Override
    protected Decompressor.AbstractDecompressorBuilder createDecompressor() {
        return FastLzFrameDecompressor.builder();
    }

    @Test
    public void endOfInputFailsInsideBlockHeader() throws Exception {
        EmbeddedChannel encoder = new EmbeddedChannel(createCompressor());
        encoder.writeOutbound(Unpooled.wrappedBuffer(new byte[] { 1, 2, 3 }));
        encoder.finish();
        ByteBuf compressed = Unpooled.buffer();
        ByteBuf encoded;
        while ((encoded = encoder.readOutbound()) != null) {
            compressed.writeBytes(encoded);
            encoded.release();
        }
        // the first bytes of another block header
        compressed.writeByte('F').writeByte('L');

        try (Decompressor decompressor = createDecompressor().build(ByteBufAllocator.DEFAULT)) {
            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            decompressor.addInput(compressed);
            while (decompressor.status() == Decompressor.Status.NEED_OUTPUT) {
                decompressor.takeOutput().release();
            }
            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            assertThrows(DecompressionException.class, decompressor::endOfInput);
        }
    }
}
