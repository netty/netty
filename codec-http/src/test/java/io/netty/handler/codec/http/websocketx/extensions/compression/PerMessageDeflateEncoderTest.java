/*
 * Copyright 2014 The Netty Project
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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.EncoderException;
import io.netty.handler.codec.compression.ZlibCodecFactory;
import io.netty.handler.codec.compression.ZlibWrapper;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.extensions.WebSocketExtension;
import io.netty.handler.codec.http.websocketx.extensions.WebSocketExtensionFilter;
import io.netty.util.internal.PlatformDependent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.Random;
import java.util.SplittableRandom;

import static io.netty.handler.codec.http.websocketx.extensions.WebSocketExtensionFilter.ALWAYS_SKIP;
import static io.netty.handler.codec.http.websocketx.extensions.WebSocketExtensionFilter.NEVER_SKIP;
import static io.netty.handler.codec.http.websocketx.extensions.compression.DeflateDecoder.EMPTY_DEFLATE_BLOCK;
import static io.netty.util.CharsetUtil.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class PerMessageDeflateEncoderTest {

    private static final Random random = new Random();

    @Test
    public void testCompressedFrame() {
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(9, 15, false));
        EmbeddedChannel decoderChannel = new EmbeddedChannel(
                ZlibCodecFactory.newZlibDecoder(ZlibWrapper.NONE, 0));

        // initialize
        byte[] payload = new byte[300];
        PlatformDependent.splittableRandomNextBytes(new SplittableRandom(random.nextLong()), payload);
        BinaryWebSocketFrame frame = new BinaryWebSocketFrame(true,
                                                              WebSocketExtension.RSV3, Unpooled.wrappedBuffer(payload));

        // execute
        assertTrue(encoderChannel.writeOutbound(frame));
        BinaryWebSocketFrame compressedFrame = encoderChannel.readOutbound();

        // test
        assertNotNull(compressedFrame);
        assertNotNull(compressedFrame.content());
        assertEquals(WebSocketExtension.RSV1 | WebSocketExtension.RSV3, compressedFrame.rsv());

        assertTrue(decoderChannel.writeInbound(compressedFrame.content()));
        assertTrue(decoderChannel.writeInbound(DeflateDecoder.FRAME_TAIL.duplicate()));
        ByteBuf uncompressedPayload = decoderChannel.readInbound();
        assertEquals(300, uncompressedPayload.readableBytes());

        byte[] finalPayload = new byte[300];
        uncompressedPayload.readBytes(finalPayload);
        assertArrayEquals(finalPayload, payload);
        uncompressedPayload.release();
    }

    @Test
    public void testAlreadyCompressedFrame() {
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(9, 15, false));

        // initialize
        byte[] payload = new byte[300];
        PlatformDependent.splittableRandomNextBytes(new SplittableRandom(random.nextLong()), payload);

        BinaryWebSocketFrame frame = new BinaryWebSocketFrame(true,
                                                              WebSocketExtension.RSV3 | WebSocketExtension.RSV1,
                                                              Unpooled.wrappedBuffer(payload));

        // execute
        assertTrue(encoderChannel.writeOutbound(frame));
        BinaryWebSocketFrame newFrame = encoderChannel.readOutbound();

        // test
        assertNotNull(newFrame);
        assertNotNull(newFrame.content());
        assertEquals(WebSocketExtension.RSV3 | WebSocketExtension.RSV1, newFrame.rsv());
        assertEquals(300, newFrame.content().readableBytes());

        byte[] finalPayload = new byte[300];
        newFrame.content().readBytes(finalPayload);
        assertArrayEquals(finalPayload, payload);
        newFrame.release();
    }

    @Test
    public void testFragmentedFrame() {
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(9, 15, false,
                                                                                          NEVER_SKIP));
        EmbeddedChannel decoderChannel = new EmbeddedChannel(
                ZlibCodecFactory.newZlibDecoder(ZlibWrapper.NONE, 0));

        // initialize
        byte[] payload1 = new byte[100];
        SplittableRandom rng = new SplittableRandom(random.nextLong());
        PlatformDependent.splittableRandomNextBytes(rng, payload1);
        byte[] payload2 = new byte[100];
        PlatformDependent.splittableRandomNextBytes(rng, payload2);
        byte[] payload3 = new byte[100];
        PlatformDependent.splittableRandomNextBytes(rng, payload3);

        BinaryWebSocketFrame frame1 = new BinaryWebSocketFrame(false,
                                                               WebSocketExtension.RSV3,
                                                               Unpooled.wrappedBuffer(payload1));
        ContinuationWebSocketFrame frame2 = new ContinuationWebSocketFrame(false,
                                                                           WebSocketExtension.RSV3,
                                                                           Unpooled.wrappedBuffer(payload2));
        ContinuationWebSocketFrame frame3 = new ContinuationWebSocketFrame(true,
                                                                           WebSocketExtension.RSV3,
                                                                           Unpooled.wrappedBuffer(payload3));

        // execute
        assertTrue(encoderChannel.writeOutbound(frame1));
        assertTrue(encoderChannel.writeOutbound(frame2));
        assertTrue(encoderChannel.writeOutbound(frame3));
        BinaryWebSocketFrame compressedFrame1 = encoderChannel.readOutbound();
        ContinuationWebSocketFrame compressedFrame2 = encoderChannel.readOutbound();
        ContinuationWebSocketFrame compressedFrame3 = encoderChannel.readOutbound();

        // test
        assertNotNull(compressedFrame1);
        assertNotNull(compressedFrame2);
        assertNotNull(compressedFrame3);
        assertEquals(WebSocketExtension.RSV1 | WebSocketExtension.RSV3, compressedFrame1.rsv());
        assertEquals(WebSocketExtension.RSV3, compressedFrame2.rsv());
        assertEquals(WebSocketExtension.RSV3, compressedFrame3.rsv());
        assertFalse(compressedFrame1.isFinalFragment());
        assertFalse(compressedFrame2.isFinalFragment());
        assertTrue(compressedFrame3.isFinalFragment());

        assertTrue(decoderChannel.writeInbound(compressedFrame1.content()));
        ByteBuf uncompressedPayload1 = decoderChannel.readInbound();
        byte[] finalPayload1 = new byte[100];
        uncompressedPayload1.readBytes(finalPayload1);
        assertArrayEquals(finalPayload1, payload1);
        uncompressedPayload1.release();

        assertTrue(decoderChannel.writeInbound(compressedFrame2.content()));
        ByteBuf uncompressedPayload2 = decoderChannel.readInbound();
        byte[] finalPayload2 = new byte[100];
        uncompressedPayload2.readBytes(finalPayload2);
        assertArrayEquals(finalPayload2, payload2);
        uncompressedPayload2.release();

        assertTrue(decoderChannel.writeInbound(compressedFrame3.content()));
        assertTrue(decoderChannel.writeInbound(DeflateDecoder.FRAME_TAIL.duplicate()));
        ByteBuf uncompressedPayload3 = decoderChannel.readInbound();
        byte[] finalPayload3 = new byte[100];
        uncompressedPayload3.readBytes(finalPayload3);
        assertArrayEquals(finalPayload3, payload3);
        uncompressedPayload3.release();
    }

    @Test
    public void testCompressionSkipForBinaryFrame() {
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(9, 15, false,
                                                                                          ALWAYS_SKIP));
        byte[] payload = new byte[300];
        PlatformDependent.splittableRandomNextBytes(new SplittableRandom(random.nextLong()), payload);

        WebSocketFrame binaryFrame = new BinaryWebSocketFrame(Unpooled.wrappedBuffer(payload));

        assertTrue(encoderChannel.writeOutbound(binaryFrame.copy()));
        WebSocketFrame outboundFrame = encoderChannel.readOutbound();

        assertEquals(0, outboundFrame.rsv());
        assertArrayEquals(payload, ByteBufUtil.getBytes(outboundFrame.content()));
        assertTrue(outboundFrame.release());

        assertFalse(encoderChannel.finish());
    }

    @Test
    public void testSelectivityCompressionSkip() {
        WebSocketExtensionFilter selectivityCompressionFilter = new WebSocketExtensionFilter() {
            @Override
            public boolean mustSkip(WebSocketFrame frame) {
                return  (frame instanceof TextWebSocketFrame || frame instanceof BinaryWebSocketFrame)
                    && frame.content().readableBytes() < 100;
            }
        };
        EmbeddedChannel encoderChannel = new EmbeddedChannel(
                new PerMessageDeflateEncoder(9, 15, false, selectivityCompressionFilter));
        EmbeddedChannel decoderChannel = new EmbeddedChannel(
                ZlibCodecFactory.newZlibDecoder(ZlibWrapper.NONE, 0));

        String textPayload = "not compressed payload";
        byte[] binaryPayload = new byte[101];
        PlatformDependent.splittableRandomNextBytes(new SplittableRandom(random.nextLong()), binaryPayload);

        WebSocketFrame textFrame = new TextWebSocketFrame(textPayload);
        BinaryWebSocketFrame binaryFrame = new BinaryWebSocketFrame(Unpooled.wrappedBuffer(binaryPayload));

        assertTrue(encoderChannel.writeOutbound(textFrame));
        assertTrue(encoderChannel.writeOutbound(binaryFrame));

        WebSocketFrame outboundTextFrame = encoderChannel.readOutbound();

        //compression skipped for textFrame
        assertEquals(0, outboundTextFrame.rsv());
        assertEquals(textPayload, outboundTextFrame.content().toString(UTF_8));
        assertTrue(outboundTextFrame.release());

        WebSocketFrame outboundBinaryFrame = encoderChannel.readOutbound();

        //compression not skipped for binaryFrame
        assertEquals(WebSocketExtension.RSV1, outboundBinaryFrame.rsv());

        assertTrue(decoderChannel.writeInbound(outboundBinaryFrame.content().retain()));
        ByteBuf uncompressedBinaryPayload = decoderChannel.readInbound();

        assertArrayEquals(binaryPayload, ByteBufUtil.getBytes(uncompressedBinaryPayload));

        assertTrue(outboundBinaryFrame.release());
        assertTrue(uncompressedBinaryPayload.release());

        assertFalse(encoderChannel.finish());
        assertFalse(decoderChannel.finish());
    }

    @Test
    public void testIllegalStateWhenCompressionInProgress() {
        WebSocketExtensionFilter selectivityCompressionFilter = new WebSocketExtensionFilter() {
            @Override
            public boolean mustSkip(WebSocketFrame frame) {
                return frame.content().readableBytes() < 100;
            }
        };
        final EmbeddedChannel encoderChannel = new EmbeddedChannel(
                new PerMessageDeflateEncoder(9, 15, false, selectivityCompressionFilter));

        byte[] firstPayload = new byte[200];
        SplittableRandom rng = new SplittableRandom(random.nextLong());
        PlatformDependent.splittableRandomNextBytes(rng, firstPayload);

        byte[] finalPayload = new byte[90];
        PlatformDependent.splittableRandomNextBytes(rng, finalPayload);

        BinaryWebSocketFrame firstPart = new BinaryWebSocketFrame(false, 0, Unpooled.wrappedBuffer(firstPayload));
        final ContinuationWebSocketFrame finalPart = new ContinuationWebSocketFrame(true, 0,
                                                                              Unpooled.wrappedBuffer(finalPayload));
        assertTrue(encoderChannel.writeOutbound(firstPart));

        BinaryWebSocketFrame outboundFirstPart = encoderChannel.readOutbound();
        //first part is compressed
        assertEquals(WebSocketExtension.RSV1, outboundFirstPart.rsv());
        assertFalse(Arrays.equals(firstPayload, ByteBufUtil.getBytes(outboundFirstPart.content())));
        assertTrue(outboundFirstPart.release());

        //final part throwing exception
        try {
            assertThrows(EncoderException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    encoderChannel.writeOutbound(finalPart);
                }
            });
        } finally {
            assertTrue(finalPart.release());
            assertFalse(encoderChannel.finishAndReleaseAll());
        }
    }

    @Test
    public void testEmptyFrameCompression() {
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(9, 15, false));

        TextWebSocketFrame emptyFrame = new TextWebSocketFrame("");

        assertTrue(encoderChannel.writeOutbound(emptyFrame));
        TextWebSocketFrame emptyDeflateFrame = encoderChannel.readOutbound();

        assertEquals(WebSocketExtension.RSV1, emptyDeflateFrame.rsv());
        assertTrue(ByteBufUtil.equals(EMPTY_DEFLATE_BLOCK, emptyDeflateFrame.content()));
        // Unreleasable buffer
        assertFalse(emptyDeflateFrame.release());

        assertFalse(encoderChannel.finish());
    }

    @Test
    public void testEmptyNotFinFirstFragmentKeepsRsv1() {
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(9, 15, false));

        // https://tools.ietf.org/html/rfc7692#section-6: the first fragment of a compressed message has RSV1 set,
        // even if its payload is empty.
        assertTrue(encoderChannel.writeOutbound(new TextWebSocketFrame(false, 0, "")));
        TextWebSocketFrame frame = encoderChannel.readOutbound();
        assertFalse(frame.isFinalFragment());
        assertEquals(WebSocketExtension.RSV1, frame.rsv());
        assertFalse(frame.content().isReadable());
        frame.release();

        assertFalse(encoderChannel.finish());
    }

    @Test
    public void testEmptyNotFinContinuationFragmentDoesNotSetRsv1() {
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(9, 15, false));

        assertTrue(encoderChannel.writeOutbound(new TextWebSocketFrame(false, 0, "Hello")));
        assertTrue(encoderChannel.writeOutbound(new ContinuationWebSocketFrame(false, 0, Unpooled.EMPTY_BUFFER)));
        ((WebSocketFrame) encoderChannel.readOutbound()).release();

        // https://tools.ietf.org/html/rfc7692#section-6: non-first fragments must not have RSV1 set.
        ContinuationWebSocketFrame frame = encoderChannel.readOutbound();
        assertFalse(frame.isFinalFragment());
        assertEquals(0, frame.rsv());
        assertFalse(frame.content().isReadable());
        frame.release();

        assertFalse(encoderChannel.finish());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void testRoundTripWithEmptyNotFinFragments(boolean noContext) {
        String text = "Hello world, hello world, hello world!";
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(9, 15, noContext));
        EmbeddedChannel decoderChannel = new EmbeddedChannel(new PerMessageDeflateDecoder(noContext, 0));

        // Empty first fragment, content, empty middle fragment, content, final fragment. Then a second message.
        assertTrue(encoderChannel.writeOutbound(new TextWebSocketFrame(false, 0, Unpooled.EMPTY_BUFFER)));
        assertTrue(encoderChannel.writeOutbound(new ContinuationWebSocketFrame(false, 0, text)));
        assertTrue(encoderChannel.writeOutbound(new ContinuationWebSocketFrame(false, 0, Unpooled.EMPTY_BUFFER)));
        assertTrue(encoderChannel.writeOutbound(new ContinuationWebSocketFrame(true, 0, text)));
        assertTrue(encoderChannel.writeOutbound(new TextWebSocketFrame(true, 0, text)));

        StringBuilder messages = new StringBuilder();
        for (;;) {
            WebSocketFrame encoded = encoderChannel.readOutbound();
            if (encoded == null) {
                break;
            }
            decoderChannel.writeInbound(encoded);
            for (;;) {
                WebSocketFrame decoded = decoderChannel.readInbound();
                if (decoded == null) {
                    break;
                }
                messages.append(decoded.content().toString(UTF_8));
                if (decoded.isFinalFragment()) {
                    messages.append('|');
                }
                decoded.release();
            }
        }
        assertThat(messages.toString()).isEqualTo(text + text + '|' + text + '|');

        assertFalse(encoderChannel.finish());
        assertFalse(decoderChannel.finish());
    }

    @Test
    public void testNoContextNextMessageAfterEmptyFinalFragmentIsSelfContained() {
        String text = "Hello world, hello world, hello world!";
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(9, 15, true));
        WebSocketFrame[] frames = encodeMessageWithEmptyFinalFragmentThenMessage(encoderChannel, text);
        frames[0].release();
        frames[1].release();

        // With no context takeover the peer may use an empty sliding window for every message,
        // so the second message must decompress on its own.
        EmbeddedChannel decoderChannel = new EmbeddedChannel(
                ZlibCodecFactory.newZlibDecoder(ZlibWrapper.NONE, 0));
        decoderChannel.writeInbound(frames[2].content());
        decoderChannel.writeInbound(DeflateDecoder.FRAME_TAIL.duplicate());
        ByteBuf uncompressed = decoderChannel.readInbound();
        assertThat(uncompressed.toString(UTF_8)).isEqualTo(text);
        uncompressed.release();

        assertFalse(encoderChannel.finish());
        assertFalse(decoderChannel.finish());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void testRoundTripWithEmptyFinalFragment(boolean noContext) {
        String text = "Hello world, hello world, hello world!";
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(9, 15, noContext));
        EmbeddedChannel decoderChannel = new EmbeddedChannel(new PerMessageDeflateDecoder(noContext, 0));

        StringBuilder messages = new StringBuilder();
        for (WebSocketFrame frame : encodeMessageWithEmptyFinalFragmentThenMessage(encoderChannel, text)) {
            decoderChannel.writeInbound(frame);
            for (;;) {
                WebSocketFrame decoded = decoderChannel.readInbound();
                if (decoded == null) {
                    break;
                }
                messages.append(decoded.content().toString(UTF_8));
                if (decoded.isFinalFragment()) {
                    messages.append('|');
                }
                decoded.release();
            }
        }
        assertThat(messages.toString()).isEqualTo(text + '|' + text + '|');

        assertFalse(encoderChannel.finish());
        assertFalse(decoderChannel.finish());
    }

    @Test
    public void testNoContextMessagesAreSelfContained() {
        String text = "Hello world, hello world, hello world!";
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(6, 15, true));
        ByteBuf first = encode(encoderChannel, new TextWebSocketFrame(text));
        for (int i = 0; i < 5; i++) {
            ByteBuf next = encode(encoderChannel, new TextWebSocketFrame(text));
            assertEquals(first, next);
            assertEquals(text, inflate(next));
        }
        first.release();
        assertFalse(encoderChannel.finish());
    }

    @Test
    public void testNoContextFragmentsOfTwoChannelsInterleaved() {
        EmbeddedChannel channel1 = new EmbeddedChannel(new PerMessageDeflateEncoder(6, 15, true));
        EmbeddedChannel channel2 = new EmbeddedChannel(new PerMessageDeflateEncoder(6, 15, true));
        for (int i = 0; i < 3; i++) {
            ByteBuf message1 = encode(channel1, new TextWebSocketFrame(false, 0, "first channel, "));
            ByteBuf message2 = encode(channel2, new TextWebSocketFrame(false, 0, "second channel, "));
            message1 = Unpooled.wrappedBuffer(message1,
                    encode(channel1, new ContinuationWebSocketFrame(true, 0, "first channel")));
            message2 = Unpooled.wrappedBuffer(message2,
                    encode(channel2, new ContinuationWebSocketFrame(true, 0, "second channel")));
            assertEquals("first channel, first channel", inflate(message1));
            assertEquals("second channel, second channel", inflate(message2));
        }
        assertFalse(channel1.finish());
        assertFalse(channel2.finish());
    }

    @Test
    public void testNoContextAfterChannelClosedWithinMessage() {
        EmbeddedChannel closed = new EmbeddedChannel(new PerMessageDeflateEncoder(6, 15, true));
        encode(closed, new TextWebSocketFrame(false, 0, "never finished")).release();
        assertFalse(closed.finish());

        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(6, 15, true));
        assertEquals("finished", inflate(encode(encoderChannel, new TextWebSocketFrame("finished"))));
        assertFalse(encoderChannel.finish());
    }

    @ParameterizedTest
    @CsvSource({
            "1, false, false", "1, true, false", "1, false, true", "1, true, true",
            "65536, false, false", "65536, true, false", "65536, false, true", "65536, true, true",
            "300000, false, false", "300000, true, false", "300000, false, true", "300000, true, true"
    })
    public void testRoundTripOfPayloadSizes(int size, boolean direct, boolean compressible) {
        byte[] payload = new byte[size];
        if (!compressible) {
            PlatformDependent.splittableRandomNextBytes(new SplittableRandom(random.nextLong()), payload);
        }
        EmbeddedChannel encoderChannel = new EmbeddedChannel(new PerMessageDeflateEncoder(6, 15, true));
        for (int i = 0; i < 2; i++) {
            ByteBuf content = direct ? Unpooled.directBuffer(size + 1) : Unpooled.buffer(size + 1);
            content.writeByte(1).writeBytes(payload).skipBytes(1);
            ByteBuf inflated = inflateToBuffer(encode(encoderChannel, new BinaryWebSocketFrame(content)));
            assertEquals(0, content.refCnt());
            assertArrayEquals(payload, ByteBufUtil.getBytes(inflated));
            inflated.release();
        }
        assertFalse(encoderChannel.finish());
    }

    private static ByteBuf encode(EmbeddedChannel encoderChannel, WebSocketFrame frame) {
        assertTrue(encoderChannel.writeOutbound(frame));
        WebSocketFrame encoded = encoderChannel.readOutbound();
        assertNotNull(encoded);
        return encoded.content();
    }

    private static String inflate(ByteBuf message) {
        ByteBuf inflated = inflateToBuffer(message);
        String text = inflated.toString(UTF_8);
        inflated.release();
        return text;
    }

    private static ByteBuf inflateToBuffer(ByteBuf message) {
        EmbeddedChannel decoderChannel = new EmbeddedChannel(ZlibCodecFactory.newZlibDecoder(ZlibWrapper.NONE, 0));
        decoderChannel.writeInbound(message, DeflateDecoder.FRAME_TAIL.duplicate());
        ByteBuf inflated = Unpooled.buffer();
        for (;;) {
            ByteBuf part = decoderChannel.readInbound();
            if (part == null) {
                break;
            }
            inflated.writeBytes(part);
            part.release();
        }
        assertFalse(decoderChannel.finish());
        return inflated;
    }

    /**
     * Encodes a message whose size is not known up front: its content, then an empty final fragment
     * (<a href="https://tools.ietf.org/html/rfc7692#section-7.2.3.6">RFC 7692, 7.2.3.6</a>). Then it encodes a
     * second message with the same content.
     */
    private static WebSocketFrame[] encodeMessageWithEmptyFinalFragmentThenMessage(
            EmbeddedChannel encoderChannel, String text) {
        assertTrue(encoderChannel.writeOutbound(new TextWebSocketFrame(false, 0, text)));
        assertTrue(encoderChannel.writeOutbound(new ContinuationWebSocketFrame(true, 0, Unpooled.EMPTY_BUFFER)));
        assertTrue(encoderChannel.writeOutbound(new TextWebSocketFrame(true, 0, text)));
        WebSocketFrame[] frames = new WebSocketFrame[3];
        for (int i = 0; i < frames.length; i++) {
            frames[i] = encoderChannel.readOutbound();
            assertNotNull(frames[i]);
        }
        assertTrue(ByteBufUtil.equals(EMPTY_DEFLATE_BLOCK, frames[1].content()));
        return frames;
    }
}
