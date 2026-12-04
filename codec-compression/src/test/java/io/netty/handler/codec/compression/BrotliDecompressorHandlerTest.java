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

import com.aayushatharva.brotli4j.encoder.Encoder;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class BrotliDecompressorHandlerTest extends BrotliDecoderTest {
    @Override
    protected ChannelHandler createDecoder() {
        return BackpressureDecompressionHandler.create(BrotliDecompressor.builder());
    }

    @Test
    @Override
    public void testDecompressionOfTruncatedHighlyCompressibleData() throws Exception {
        byte[] compressed = Encoder.compress(new byte[1048576], new Encoder.Parameters().setWindow(10));

        EmbeddedChannel channel = new EmbeddedChannel(createDecoder());
        channel.writeInbound(Unpooled.wrappedBuffer(compressed, 0, compressed.length - 1));
        assertTrue(readZeros(channel) < 1048576);
        // Unlike BrotliDecoder, the handler reports the truncated stream when the channel becomes inactive
        assertThrows(DecompressionException.class, channel::finishAndReleaseAll);
    }
}
