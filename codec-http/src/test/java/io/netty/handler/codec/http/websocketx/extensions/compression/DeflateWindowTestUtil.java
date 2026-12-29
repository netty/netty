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
package io.netty.handler.codec.http.websocketx.extensions.compression;

import com.jcraft.jzlib.Inflater;
import com.jcraft.jzlib.JZlib;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.extensions.WebSocketExtension;

import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

final class DeflateWindowTestUtil {
    private DeflateWindowTestUtil() { }

    static void assertCanCompress(WebSocketExtension extension, int windowSize) throws Exception {
        // Repeat a block beyond the 256-byte history available to an 8-bit peer.
        byte[] payload = new byte[600];
        new Random(8702).nextBytes(payload);
        System.arraycopy(payload, 0, payload, 300, 300);
        EmbeddedChannel encoder = new EmbeddedChannel(extension.newExtensionEncoder());
        try {
            assertThat(encoder.writeOutbound(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(payload)))).isTrue();
            WebSocketFrame compressed = encoder.readOutbound();
            try {
                assertThat(compressed.rsv() & WebSocketExtension.RSV1).isNotZero();
                assertThat(encoder.pipeline().first()).extracting("windowSize")
                        .isEqualTo(windowSize == 8 ? 9 : windowSize);
                assertInflates(compressed.content(), windowSize, payload);
            } finally {
                compressed.release();
            }
        } finally {
            encoder.finishAndReleaseAll();
        }
    }

    private static void assertInflates(ByteBuf content, int windowSize, byte[] expected) throws Exception {
        // Netty's WebSocket decoder always uses 15 bits. Use the actual peer window here.
        int length = content.readableBytes();
        ByteBuf tail = DeflateDecoder.FRAME_TAIL;
        byte[] input = new byte[length + tail.readableBytes()];
        content.getBytes(content.readerIndex(), input, 0, length);
        tail.getBytes(tail.readerIndex(), input, length, tail.readableBytes());
        Inflater inflater = new Inflater(windowSize, true);
        try {
            byte[] output = new byte[expected.length + 1];
            inflater.setInput(input);
            inflater.setOutput(output);
            assertThat(inflater.inflate(JZlib.Z_SYNC_FLUSH)).isEqualTo(JZlib.Z_OK);
            assertThat(inflater.avail_in).isZero();
            assertThat(inflater.next_out_index).isEqualTo(expected.length);
            assertThat(output).startsWith(expected);
        } finally {
            inflater.end();
        }
    }
}
