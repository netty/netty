/*
 * Copyright 2013 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License, version 2.0 (the "License");
 * you may not use this file except in compliance with the License. You may obtain a copy of the License at:
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is
 * distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */
package io.netty.handler.codec.http.websocketx;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

public class WebSocket08FrameDecoderTest {

    @Test
    public void channelInactive() throws Exception {
        final WebSocket08FrameDecoder decoder = new WebSocket08FrameDecoder(true, true, 65535, false);
        final ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        decoder.channelInactive(ctx);
        verify(ctx).fireChannelInactive();
    }

    @Test
    public void supportIanaStatusCodes() throws Exception {
        Set<Integer> forbiddenIanaCodes = new HashSet<Integer>();
        forbiddenIanaCodes.add(1004);
        forbiddenIanaCodes.add(1005);
        forbiddenIanaCodes.add(1006);
        Set<Integer> validIanaCodes = new HashSet<Integer>();
        for (int i = 1000; i < 1015; i++) {
            validIanaCodes.add(i);
        }
        validIanaCodes.removeAll(forbiddenIanaCodes);

        for (int statusCode: validIanaCodes) {
            EmbeddedChannel encoderChannel = new EmbeddedChannel(new WebSocket08FrameEncoder(true));
            EmbeddedChannel decoderChannel = new EmbeddedChannel(new WebSocket08FrameDecoder(true, true, 65535, false));

            assertTrue(encoderChannel.writeOutbound(new CloseWebSocketFrame(statusCode, "Bye")));
            assertTrue(encoderChannel.finish());
            ByteBuf serializedCloseFrame = encoderChannel.readOutbound();
            assertNull(encoderChannel.readOutbound());

            assertTrue(decoderChannel.writeInbound(serializedCloseFrame));
            assertTrue(decoderChannel.finish());

            CloseWebSocketFrame outputFrame = decoderChannel.readInbound();
            assertNull(decoderChannel.readOutbound());
            try {
                assertEquals(statusCode, outputFrame.statusCode());
            } finally {
                outputFrame.release();
            }
        }
    }

    @Test
    void protocolViolationWhenNegativeFrameLength() {
        WebSocket08FrameDecoder decoder = new WebSocket08FrameDecoder(true, true, 65535, false);
        final EmbeddedChannel channel = new EmbeddedChannel(decoder);
        final ByteBuf invalidFrame = Unpooled.buffer(10).writeByte(0x81)
                                             .writeByte(0xFF).writeLong(-1L);

        Throwable exception = assertThrows(CorruptedWebSocketFrameException.class, new Executable() {
            @Override
            public void execute() {
                channel.writeInbound(invalidFrame);
            }
        });
        assertEquals("invalid data frame length (negative length)", exception.getMessage());

        CloseWebSocketFrame closeFrame = channel.readOutbound();
        assertEquals("invalid data frame length (negative length)", closeFrame.reasonText());
        assertTrue(closeFrame.release());
        assertFalse(channel.isActive());
    }

    @Test
    void protocolViolationWhenCloseReasonEndsWithTruncatedUtf8Sequence() {
        final EmbeddedChannel channel = new EmbeddedChannel(
                new WebSocket08FrameDecoder(true, true, 65535, false));
        // Status code 1000 followed by the first byte of a two byte UTF-8 sequence.
        final ByteBuf closeFrame = encodeCloseFrame(new byte[] { 0x03, (byte) 0xE8, (byte) 0xC3 });

        CorruptedWebSocketFrameException exception =
                assertThrows(CorruptedWebSocketFrameException.class, new Executable() {
                    @Override
                    public void execute() {
                        channel.writeInbound(closeFrame);
                    }
                });
        assertEquals("bytes are not UTF-8", exception.getMessage());
        assertEquals(WebSocketCloseStatus.INVALID_PAYLOAD_DATA, exception.closeStatus());
        assertNull(channel.readInbound());
        assertFalse(channel.isActive());
    }

    @Test
    void closeReasonWithCompleteUtf8SequenceIsAccepted() {
        EmbeddedChannel channel = new EmbeddedChannel(new WebSocket08FrameDecoder(true, true, 65535, false));
        // Status code 1000 followed by a complete two byte UTF-8 sequence.
        assertTrue(channel.writeInbound(encodeCloseFrame(new byte[] { 0x03, (byte) 0xE8, (byte) 0xC3, (byte) 0xA4 })));
        assertTrue(channel.finish());

        CloseWebSocketFrame frame = channel.readInbound();
        assertNull(channel.readOutbound());
        try {
            assertEquals(1000, frame.statusCode());
            assertEquals("\u00e4", frame.reasonText());
        } finally {
            frame.release();
        }
    }

    private static ByteBuf encodeCloseFrame(byte[] payload) {
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new WebSocket08FrameEncoder(true));
        assertTrue(encoderChannel.writeOutbound(
                new CloseWebSocketFrame(true, 0, Unpooled.wrappedBuffer(payload))));
        assertTrue(encoderChannel.finish());
        ByteBuf encoded = encoderChannel.readOutbound();
        assertNull(encoderChannel.readOutbound());
        return encoded;
    }

    private static final int FIN = 0x80;
    private static final int RSV1 = 0x40;
    private static final int OPCODE_CONT = 0x0;
    private static final int OPCODE_TEXT = 0x1;
    private static final int OPCODE_BINARY = 0x2;
    private static final int OPCODE_CLOSE = 0x8;
    private static final int OPCODE_PING = 0x9;
    private static final int OPCODE_PONG = 0xA;
    private static final int MASK = 0x1A2B3C4D;
    private static final String NOT_MINIMAL_LENGTH = "invalid data frame length (not using minimal length encoding)";

    // Arguments.of(...) is a static interface method, which is not allowed with -source 6.
    private static Arguments arguments(final Object... values) {
        return new Arguments() {
            @Override
            public Object[] get() {
                return values;
            }
        };
    }

    static List<Arguments> protocolViolations() {
        WebSocketDecoderConfig server = WebSocketDecoderConfig.newBuilder().build();
        WebSocketDecoderConfig client = WebSocketDecoderConfig.newBuilder().expectMaskedFrames(false).build();
        byte[] a = { 'a' };
        return Arrays.asList(
                arguments("RSV set without negotiated extension", server,
                        masked(FIN | RSV1 | OPCODE_TEXT, a), "RSV != 0 and no extension negotiated, RSV:4"),
                arguments("server receives unmasked frame", server,
                        unmasked(FIN | OPCODE_TEXT, a), "received a frame that is not masked as expected"),
                arguments("client receives masked frame", client,
                        masked(FIN | OPCODE_TEXT, a), "received a frame that is not masked as expected"),
                arguments("fragmented control frame", server,
                        masked(OPCODE_PING, a), "fragmented control frame"),
                arguments("control frame payload > 125", server,
                        masked(FIN | OPCODE_PING, new byte[126]), "control frame with payload length > 125 octets"),
                arguments("reserved control opcode", server,
                        masked(FIN | 0xB, a), "control frame using reserved opcode 11"),
                arguments("close frame with payload length 1", server,
                        masked(FIN | OPCODE_CLOSE, new byte[] { 0x03 }),
                        "received close control frame with payload len 1"),
                arguments("reserved data opcode", server,
                        masked(FIN | 0x3, a), "data frame using reserved opcode 3"),
                arguments("continuation frame outside fragmented message", server,
                        masked(FIN | OPCODE_CONT, a), "received continuation data frame outside fragmented message"),
                arguments("16-bit length below 126", server,
                        new byte[] { (byte) (FIN | OPCODE_BINARY), (byte) 0xFE, 0x00, 0x7D }, NOT_MINIMAL_LENGTH),
                arguments("64-bit length below 65536", server,
                        new byte[] { (byte) (FIN | OPCODE_BINARY), (byte) 0xFF,
                                0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF },
                        NOT_MINIMAL_LENGTH));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("protocolViolations")
    void protocolViolationClosesWithProtocolError(String description, WebSocketDecoderConfig config,
                                                  byte[] input, String reason) {
        EmbeddedChannel channel = new EmbeddedChannel(new WebSocket08FrameDecoder(config));
        // A valid frame after the offending one must not be decoded.
        assertProtocolViolation(channel,
                concat(input, config.expectMaskedFrames() ? masked(FIN | OPCODE_TEXT, new byte[] { 'b' })
                        : unmasked(FIN | OPCODE_TEXT, new byte[] { 'b' })),
                reason);
    }

    @Test
    void nonContinuationFrameInsideFragmentedMessageIsProtocolViolation() {
        EmbeddedChannel channel = new EmbeddedChannel(new WebSocket08FrameDecoder(
                WebSocketDecoderConfig.newBuilder().build()));
        assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(masked(OPCODE_TEXT, ascii("first")))));
        TextWebSocketFrame first = channel.readInbound();
        try {
            assertThat(first.isFinalFragment()).isFalse();
            assertThat(first.text()).isEqualTo("first");
        } finally {
            first.release();
        }

        assertProtocolViolation(channel, masked(FIN | OPCODE_BINARY, ascii("second")),
                "received non-continuation data frame while inside fragmented message");
    }

    @Test
    void protocolViolationWithoutCloseOnProtocolViolationKeepsChannelOpenAndDiscardsInput() {
        final EmbeddedChannel channel = new EmbeddedChannel(new WebSocket08FrameDecoder(
                WebSocketDecoderConfig.newBuilder().closeOnProtocolViolation(false).build()));
        final byte[] valid = masked(FIN | OPCODE_TEXT, ascii("valid"));

        CorruptedWebSocketFrameException exception = writeInboundExpectingCorruption(channel,
                Unpooled.wrappedBuffer(concat(unmasked(FIN | OPCODE_TEXT, ascii("unmasked")), valid)));
        assertThat(exception).hasMessage("received a frame that is not masked as expected");
        assertThat(channel.isActive()).isTrue();
        assertThat((Object) channel.readOutbound()).isNull();

        // Once corrupted, the decoder must discard everything that follows.
        assertThat(channel.writeInbound(Unpooled.wrappedBuffer(valid))).isFalse();
        assertThat((Object) channel.readInbound()).isNull();
        assertThat(channel.finish()).isFalse();
    }

    @Test
    void dataAfterCloseFrameIsDiscarded() {
        EmbeddedChannel channel = new EmbeddedChannel(new WebSocket08FrameDecoder(
                WebSocketDecoderConfig.newBuilder().build()));
        byte[] close = masked(FIN | OPCODE_CLOSE, new byte[] { 0x03, (byte) 0xE8 });
        byte[] text = masked(FIN | OPCODE_TEXT, ascii("after close"));

        assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(concat(close, text))));
        CloseWebSocketFrame closeFrame = channel.readInbound();
        try {
            assertThat(closeFrame.statusCode()).isEqualTo(1000);
        } finally {
            closeFrame.release();
        }
        assertThat((Object) channel.readInbound()).isNull();

        assertThat(channel.writeInbound(Unpooled.wrappedBuffer(text))).isFalse();
        assertThat(channel.finish()).isFalse();
    }

    @Test
    void frameExceedingMaxPayloadLengthIsRejectedBeforeItsPayloadArrives() {
        EmbeddedChannel channel = new EmbeddedChannel(new WebSocket08FrameDecoder(
                WebSocketDecoderConfig.newBuilder().maxFramePayloadLength(65536).build()));
        // Only the header of a frame with a 64-bit payload length of 65537, the payload never arrives.
        byte[] header = { (byte) (FIN | OPCODE_BINARY), (byte) 0xFF, 0, 0, 0, 0, 0, 1, 0, 1 };
        assertProtocolViolation(channel, header, WebSocketCloseStatus.MESSAGE_TOO_BIG,
                "Max frame length of 65536 has been exceeded.");
    }

    @ParameterizedTest(name = "status code {0}")
    @ValueSource(ints = { 0, 999, 1004, 1005, 1006, 1015, 2999 })
    void closeFrameWithInvalidStatusCodeIsProtocolViolation(final int statusCode) {
        final EmbeddedChannel channel = new EmbeddedChannel(new WebSocket08FrameDecoder(
                WebSocketDecoderConfig.newBuilder().build()));
        final byte[] close = masked(FIN | OPCODE_CLOSE, new byte[] { (byte) (statusCode >> 8), (byte) statusCode });

        CorruptedWebSocketFrameException exception =
                writeInboundExpectingCorruption(channel, Unpooled.wrappedBuffer(close));
        assertThat(exception).hasMessage("Invalid close frame getStatus code: " + statusCode);
        assertThat(exception.closeStatus()).isEqualTo(WebSocketCloseStatus.PROTOCOL_ERROR);
        assertThat((Object) channel.readInbound()).isNull();
        assertThat(channel.isActive()).isFalse();
        channel.finishAndReleaseAll();
    }

    @Test
    void decodesFrameStream() {
        assertDecodesFrameStream(false);
    }

    @Test
    void decodesFrameStreamFedOneByteAtATime() {
        assertDecodesFrameStream(true);
    }

    private static void assertDecodesFrameStream(boolean byteByByte) {
        // Covers every payload length encoding, masking with a zero and a non-zero key, a fragmented message with
        // an interleaved control frame, a new message after the fragmented one has completed, and RSV bits on every
        // frame type.
        List<FrameSpec> specs = Arrays.asList(
                new FrameSpec(FIN | OPCODE_TEXT, MASK, new byte[0]),
                new FrameSpec(FIN | RSV1 | OPCODE_BINARY, MASK, payload(1)),
                new FrameSpec(FIN | OPCODE_BINARY, 0, payload(7)),
                new FrameSpec(RSV1 | OPCODE_TEXT, MASK, ascii("fragmented ")),
                new FrameSpec(FIN | 0x20 | OPCODE_PING, MASK, payload(125)),
                new FrameSpec(0x10 | OPCODE_CONT, MASK, ascii("text message")),
                new FrameSpec(FIN | OPCODE_CONT, MASK, payload(126)),
                new FrameSpec(FIN | OPCODE_BINARY, MASK, payload(65535)),
                new FrameSpec(FIN | OPCODE_BINARY, MASK, payload(65536)),
                new FrameSpec(FIN | 0x70 | OPCODE_PONG, MASK, new byte[0]),
                new FrameSpec(FIN | 0x30 | OPCODE_CLOSE, MASK, concat(new byte[] { 0x03, (byte) 0xE8 }, ascii("bye"))));

        List<byte[]> encoded = new ArrayList<byte[]>();
        for (FrameSpec spec : specs) {
            encoded.add(spec.encode());
        }
        byte[] wire = concat(encoded.toArray(new byte[0][]));

        EmbeddedChannel channel = new EmbeddedChannel(new WebSocket08FrameDecoder(
                WebSocketDecoderConfig.newBuilder().maxFramePayloadLength(65536).allowExtensions(true).build()));
        if (byteByByte) {
            for (byte b : wire) {
                channel.writeInbound(Unpooled.wrappedBuffer(new byte[] { b }));
            }
        } else {
            channel.writeInbound(Unpooled.wrappedBuffer(wire));
        }

        for (FrameSpec spec : specs) {
            WebSocketFrame frame = channel.readInbound();
            assertThat(frame).as("frame for %s", spec).isNotNull();
            try {
                spec.assertMatches(frame);
            } finally {
                frame.release();
            }
        }
        assertThat((Object) channel.readInbound()).isNull();
        assertThat((Object) channel.readOutbound()).isNull();
        assertThat(channel.finish()).isFalse();
    }

    @Test
    void rsvBitsArePassedThroughWhenExtensionsAreAllowed() {
        EmbeddedChannel channel = new EmbeddedChannel(new WebSocket08FrameDecoder(
                WebSocketDecoderConfig.newBuilder().allowExtensions(true).build()));
        assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(masked(FIN | RSV1 | OPCODE_TEXT, ascii("x")))));

        TextWebSocketFrame frame = channel.readInbound();
        try {
            assertThat(frame.rsv()).isEqualTo(4);
            assertThat(frame.text()).isEqualTo("x");
        } finally {
            frame.release();
        }
        assertThat(channel.finish()).isFalse();
    }

    @Test
    void clientDecodesUnmaskedFrames() {
        EmbeddedChannel channel = new EmbeddedChannel(new WebSocket08FrameDecoder(
                WebSocketDecoderConfig.newBuilder().expectMaskedFrames(false).build()));
        assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(unmasked(FIN | OPCODE_TEXT, ascii("hello")))));

        TextWebSocketFrame frame = channel.readInbound();
        try {
            assertThat(frame.text()).isEqualTo("hello");
        } finally {
            frame.release();
        }
        assertThat(channel.finish()).isFalse();
    }

    @ParameterizedTest(name = "expectMaskedFrames={0}")
    @ValueSource(booleans = { true, false })
    void allowMaskMismatchAcceptsFramesWithUnexpectedMasking(boolean expectMaskedFrames) {
        EmbeddedChannel channel = new EmbeddedChannel(new WebSocket08FrameDecoder(
                WebSocketDecoderConfig.newBuilder()
                        .expectMaskedFrames(expectMaskedFrames)
                        .allowMaskMismatch(true)
                        .build()));
        byte[] payload = ascii("mismatched masking");
        assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(expectMaskedFrames ?
                unmasked(FIN | OPCODE_BINARY, payload) : masked(FIN | OPCODE_BINARY, payload))));

        BinaryWebSocketFrame frame = channel.readInbound();
        try {
            assertThat(ByteBufUtil.getBytes(frame.content())).isEqualTo(payload);
        } finally {
            frame.release();
        }
        assertThat(channel.finish()).isFalse();
    }

    private static void assertProtocolViolation(EmbeddedChannel channel, byte[] input, String reason) {
        assertProtocolViolation(channel, input, WebSocketCloseStatus.PROTOCOL_ERROR, reason);
    }

    private static CorruptedWebSocketFrameException writeInboundExpectingCorruption(
            final EmbeddedChannel channel, final ByteBuf buffer) {
        return assertThrows(CorruptedWebSocketFrameException.class, new Executable() {
            @Override
            public void execute() {
                channel.writeInbound(buffer);
            }
        });
    }

    private static void assertProtocolViolation(EmbeddedChannel channel, byte[] input,
                                                WebSocketCloseStatus status, String reason) {
        ByteBuf buffer = Unpooled.wrappedBuffer(input);
        CorruptedWebSocketFrameException exception = writeInboundExpectingCorruption(channel, buffer);
        assertThat(exception).hasMessage(reason);
        assertThat(exception.closeStatus()).isEqualTo(status);
        assertThat(buffer.refCnt()).isZero();

        CloseWebSocketFrame closeFrame = channel.readOutbound();
        assertThat(closeFrame).isNotNull();
        try {
            assertThat(closeFrame.statusCode()).isEqualTo(status.code());
            assertThat(closeFrame.reasonText()).isEqualTo(reason);
        } finally {
            closeFrame.release();
        }
        assertThat(channel.isActive()).isFalse();
        assertThat((Object) channel.readInbound()).isNull();
        assertThat(channel.finish()).isFalse();
    }

    private static byte[] masked(int firstByte, byte[] payload) {
        return new FrameSpec(firstByte, MASK, payload).encode();
    }

    private static byte[] unmasked(int firstByte, byte[] payload) {
        return new FrameSpec(firstByte, null, payload).encode();
    }

    private static byte[] ascii(String s) {
        return s.getBytes(CharsetUtil.US_ASCII);
    }

    private static byte[] payload(int length) {
        byte[] payload = new byte[length];
        for (int i = 0; i < length; i++) {
            payload[i] = (byte) ('a' + i % 26);
        }
        return payload;
    }

    private static byte[] concat(byte[]... arrays) {
        int length = 0;
        for (byte[] array : arrays) {
            length += array.length;
        }
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] array : arrays) {
            System.arraycopy(array, 0, result, offset, array.length);
            offset += array.length;
        }
        return result;
    }

    private static final class FrameSpec {
        private final int firstByte;
        private final Integer mask;
        private final byte[] payload;

        FrameSpec(int firstByte, Integer mask, byte[] payload) {
            this.firstByte = firstByte;
            this.mask = mask;
            this.payload = payload;
        }

        byte[] encode() {
            ByteBuf buf = Unpooled.buffer();
            try {
                buf.writeByte(firstByte);
                int maskBit = mask != null ? 0x80 : 0;
                int length = payload.length;
                if (length <= 125) {
                    buf.writeByte(maskBit | length);
                } else if (length <= 0xFFFF) {
                    buf.writeByte(maskBit | 126);
                    buf.writeShort(length);
                } else {
                    buf.writeByte(maskBit | 127);
                    buf.writeLong(length);
                }
                if (mask != null) {
                    buf.writeInt(mask);
                    for (int i = 0; i < length; i++) {
                        buf.writeByte(payload[i] ^ mask >>> 8 * (3 - (i & 3)));
                    }
                } else {
                    buf.writeBytes(payload);
                }
                return ByteBufUtil.getBytes(buf);
            } finally {
                buf.release();
            }
        }

        void assertMatches(WebSocketFrame frame) {
            final Class<? extends WebSocketFrame> expectedType;
            switch (firstByte & 0x0F) {
            case OPCODE_CONT:
                expectedType = ContinuationWebSocketFrame.class;
                break;
            case OPCODE_TEXT:
                expectedType = TextWebSocketFrame.class;
                break;
            case OPCODE_BINARY:
                expectedType = BinaryWebSocketFrame.class;
                break;
            case OPCODE_CLOSE:
                expectedType = CloseWebSocketFrame.class;
                break;
            case OPCODE_PING:
                expectedType = PingWebSocketFrame.class;
                break;
            case OPCODE_PONG:
                expectedType = PongWebSocketFrame.class;
                break;
            default:
                throw new IllegalStateException("opcode: " + (firstByte & 0x0F));
            }
            assertThat(frame).isExactlyInstanceOf(expectedType);
            assertThat(frame.isFinalFragment()).isEqualTo((firstByte & FIN) != 0);
            assertThat(frame.rsv()).isEqualTo((firstByte & 0x70) >> 4);
            assertThat(ByteBufUtil.getBytes(frame.content())).isEqualTo(payload);
        }

        @Override
        public String toString() {
            return "FrameSpec(firstByte=0x" + Integer.toHexString(firstByte) + ", mask=" + mask +
                    ", length=" + payload.length + ')';
        }
    }
}
