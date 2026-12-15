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
package io.netty.handler.codec.http3;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.codec.quic.QuicStreamType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class Http3ServerConnectionHandlerTest extends AbtractHttp3ConnectionHandlerTest {
    private static final ChannelHandler REQUEST_HANDLER = new ChannelInboundHandlerAdapter() {
        @Override
        public boolean isSharable() {
            return true;
        }
    };

    public Http3ServerConnectionHandlerTest() {
        super(true);
    }

    @Override
    protected Http3ConnectionHandler newConnectionHandler() {
        return new Http3ServerConnectionHandler(REQUEST_HANDLER);
    }

    @Override
    protected void assertBidirectionalStreamHandled(EmbeddedQuicChannel channel, QuicStreamChannel streamChannel) {
        assertNotNull(streamChannel.pipeline().context(REQUEST_HANDLER));
    }

    @Test
    public void customSensitivityDetectorIsForwardedToQpackEncoder() {
        Http3ServerConnectionHandler handler = new Http3ServerConnectionHandler(
                REQUEST_HANDLER, null, null, null,
                true, null, QpackSensitivityDetector.ALWAYS_SENSITIVE,
                Http3CodecUtils.DEFAULT_MAX_UNKNOWN_FRAME_PAYLOAD_LENGTH);

        Http3Headers headers = new DefaultHttp3Headers(false);
        headers.add("x-custom", "value");
        ByteBuf out = Unpooled.buffer();
        try {
            handler.qpackEncoder.encodeHeaders(new QpackAttributes(null, true), out,
                    UnpooledByteBufAllocator.DEFAULT, 1L, headers);
            byte first = out.getByte(2);
            assertEquals(1, (first & 0b0001_0000) >>> 4,
                    "N bit must be set when ALWAYS_SENSITIVE is configured");
        } finally {
            out.release();
        }
    }

    @Test
    public void qpackDecoderStreamIsAvailableBeforePeerSettings() {
        DefaultHttp3SettingsFrame settings = new DefaultHttp3SettingsFrame();
        settings.settings().put(Http3SettingIdentifier.HTTP3_SETTINGS_QPACK_MAX_TABLE_CAPACITY.id(), 1024L);
        settings.settings().put(Http3SettingIdentifier.HTTP3_SETTINGS_QPACK_BLOCKED_STREAMS.id(), 1L);
        EmbeddedQuicChannel parent = new EmbeddedQuicChannel(true,
                new Http3ServerConnectionHandler(REQUEST_HANDLER, null, null, settings, false));
        QpackAttributes attributes = Http3.getQpackAttributes(parent);
        assertNotNull(attributes);

        try {
            assertTrue(attributes.decoderStreamAvailable());
            assertFalse(attributes.encoderStreamAvailable());
            EmbeddedQuicStreamChannel decoderStream = (EmbeddedQuicStreamChannel) attributes.decoderStream();
            ByteBuf streamType = decoderStream.readOutbound();
            assertNotNull(streamType);
            assertEquals(Http3CodecUtils.HTTP3_QPACK_DECODER_STREAM_TYPE, streamType.readUnsignedByte());
            assertFalse(streamType.isReadable());
            streamType.release();

            for (int i = 0; i < 3; i++) {
                EmbeddedQuicStreamChannel stream = new EmbeddedQuicStreamChannel(
                        parent, false, QuicStreamType.BIDIRECTIONAL, 4L * i);
                assertTrue(parent.writeInbound(stream));
                assertSame(stream, parent.readInbound());
                stream.writeInboundFin();
                ByteBuf cancellation = decoderStream.readOutbound();
                assertNotNull(cancellation);
                assertEquals(0x40 | 4 * i, cancellation.readUnsignedByte());
                assertFalse(cancellation.isReadable());
                cancellation.release();
                assertNull(decoderStream.readOutbound());
                stream.close().syncUninterruptibly();
                assertTrue(parent.isActive());
            }

            EmbeddedQuicStreamChannel peerControlStream = new EmbeddedQuicStreamChannel(
                    parent, false, QuicStreamType.UNIDIRECTIONAL, 2);
            try {
                assertTrue(parent.writeInbound(peerControlStream));
                assertSame(peerControlStream, parent.readInbound());
                ByteBuf peerSettings = Unpooled.buffer(3);
                Http3CodecUtils.writeVariableLengthInteger(peerSettings, Http3CodecUtils.HTTP3_CONTROL_STREAM_TYPE);
                Http3CodecUtils.writeVariableLengthInteger(peerSettings, Http3CodecUtils.HTTP3_SETTINGS_FRAME_TYPE);
                Http3CodecUtils.writeVariableLengthInteger(peerSettings, 0);
                assertFalse(peerControlStream.writeInbound(peerSettings));
                assertTrue(attributes.encoderStreamAvailable());
                assertSame(decoderStream, attributes.decoderStream());
                assertTrue(parent.isActive());
            } finally {
                peerControlStream.finishAndReleaseAll();
            }
        } finally {
            if (attributes.decoderStreamAvailable()) {
                ((EmbeddedQuicStreamChannel) attributes.decoderStream()).finishAndReleaseAll();
            }
            if (attributes.encoderStreamAvailable()) {
                ((EmbeddedQuicStreamChannel) attributes.encoderStream()).finishAndReleaseAll();
            }
            parent.localControlStream().finishAndReleaseAll();
            parent.finishAndReleaseAll();
        }
    }
}
