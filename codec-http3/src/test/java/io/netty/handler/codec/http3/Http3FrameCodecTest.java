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
import io.netty.buffer.ByteBufHolder;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.codec.quic.QuicStreamType;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.DefaultEventExecutor;
import io.netty.util.concurrent.EventExecutorGroup;
import io.netty.util.test.Fragmentations;
import io.netty.util.test.Fragmentations.Fragmentation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static io.netty.handler.codec.http3.Http3CodecUtils.HTTP3_CANCEL_PUSH_FRAME_MAX_LEN;
import static io.netty.handler.codec.http3.Http3CodecUtils.HTTP3_CANCEL_PUSH_FRAME_TYPE;
import static io.netty.handler.codec.http3.Http3CodecUtils.HTTP3_GO_AWAY_FRAME_MAX_LEN;
import static io.netty.handler.codec.http3.Http3CodecUtils.HTTP3_GO_AWAY_FRAME_TYPE;
import static io.netty.handler.codec.http3.Http3CodecUtils.HTTP3_HEADERS_FRAME_TYPE;
import static io.netty.handler.codec.http3.Http3CodecUtils.HTTP3_MAX_PUSH_ID_FRAME_TYPE;
import static io.netty.handler.codec.http3.Http3CodecUtils.HTTP3_PUSH_PROMISE_FRAME_TYPE;
import static io.netty.handler.codec.http3.Http3CodecUtils.HTTP3_SETTINGS_FRAME_MAX_LEN;
import static io.netty.handler.codec.http3.Http3CodecUtils.HTTP3_SETTINGS_FRAME_TYPE;
import static io.netty.handler.codec.http3.Http3CodecUtils.writeVariableLengthInteger;
import static io.netty.handler.codec.http3.Http3TestUtils.assertException;
import static io.netty.handler.codec.http3.Http3TestUtils.verifyClose;
import static io.netty.handler.codec.http3.QpackUtil.encodePrefixedInteger;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class Http3FrameCodecTest {
    private static final int MAX_HEADER_SIZE = 1024;
    private QpackEncoder encoder;
    private QpackDecoder decoder;
    private EmbeddedQuicStreamChannel encoderStream;
    private EmbeddedQuicStreamChannel decoderStream;
    private EmbeddedQuicChannel parent;
    private QpackEncoderHandler qpackEncoderHandler;
    private QpackDecoderHandler qpackDecoderHandler;
    private QpackAttributes qpackAttributes;
    private long maxTableCapacity;
    private DefaultEventExecutor codecExecutor;
    private Semaphore unblockCodecExecutor;

    public static Collection<Object[]> data() {
        return asList(
                new Object[]{true, 0, false},
                new Object[]{true, 0, true},
                new Object[]{true, 100, false},
                new Object[]{true, 100, true},
                new Object[]{false, 0, false},
                new Object[]{false, 0, true},
                new Object[]{false, 100, false},
                new Object[]{false, 100, true}
        );
    }

    public static Collection<Object[]> dataNoFragment() {
        return asList(
                new Object[]{0, false},
                new Object[]{0, true},
                new Object[]{100, false},
                new Object[]{100, true}
        );
    }

    private EmbeddedQuicStreamChannel codecChannel;

    private void setUp(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams, Integer.MAX_VALUE);
    }

    private void setUp(int maxBlockedStreams, boolean delayQpackStreams, int maxUnknownFramePayloadLength)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams, maxUnknownFramePayloadLength, null);
    }

    private void setUp(int maxBlockedStreams, boolean delayQpackStreams, int maxUnknownFramePayloadLength,
                       EventExecutorGroup executor) throws Exception {
        parent = new EmbeddedQuicChannel(true);
        qpackAttributes = new QpackAttributes(parent, false);
        Http3.setQpackAttributes(parent, qpackAttributes);
        final Http3SettingsFrame http3SettingsFrame = new DefaultHttp3SettingsFrame();
        maxTableCapacity = 1024L;
        http3SettingsFrame.settings().put(Http3SettingIdentifier.HTTP3_SETTINGS_QPACK_MAX_TABLE_CAPACITY.id(),
                maxTableCapacity);
        http3SettingsFrame.settings().put(Http3SettingIdentifier.HTTP3_SETTINGS_QPACK_BLOCKED_STREAMS.id(),
                (long) maxBlockedStreams);
        decoder = new QpackDecoder(maxTableCapacity, maxBlockedStreams);
        decoder.setDynamicTableCapacity(maxTableCapacity);
        qpackEncoderHandler = new QpackEncoderHandler(maxTableCapacity, decoder);
        encoderStream = (EmbeddedQuicStreamChannel) parent.createStream(QuicStreamType.UNIDIRECTIONAL,
                new ChannelOutboundHandlerAdapter()).get();
        encoder = new QpackEncoder(QpackSensitivityDetector.NEVER_SENSITIVE);
        qpackDecoderHandler = new QpackDecoderHandler(encoder);
        decoderStream = (EmbeddedQuicStreamChannel) parent.createStream(QuicStreamType.UNIDIRECTIONAL,
                new ChannelOutboundHandlerAdapter()).get();
        qpackAttributes.whenEncoderStreamAvailable(future -> {
            if (future.isSuccess()) {
                encoder.configureDynamicTable(qpackAttributes, maxTableCapacity, maxBlockedStreams);
            }
        });
        if (!delayQpackStreams) {
            setQpackStreams();
        }
        codecChannel = (EmbeddedQuicStreamChannel) parent.createStream(QuicStreamType.BIDIRECTIONAL,
                new ChannelInitializer<QuicStreamChannel>() {
                    @Override
                    protected void initChannel(QuicStreamChannel ch) {
                        Http3RequestStreamEncodeStateValidator encStateValidator =
                                new Http3RequestStreamEncodeStateValidator();
                        Http3RequestStreamDecodeStateValidator decStateValidator =
                                new Http3RequestStreamDecodeStateValidator();
                        Http3FrameCodec frameCodec = new Http3FrameCodec(Http3FrameTypeValidator.NO_VALIDATION,
                                decoder, MAX_HEADER_SIZE, maxUnknownFramePayloadLength, encoder,
                                encStateValidator, decStateValidator, (id, v) -> false);
                        if (executor == null) {
                            ch.pipeline().addLast(frameCodec);
                        } else {
                            ch.pipeline().addLast(executor, frameCodec);
                        }
                        ch.pipeline().addLast(encStateValidator);
                        ch.pipeline().addLast(decStateValidator);
                    }
                }).get();
    }

    private void setQpackStreams() {
        setQpackEncoderStream();
        setQpackDecoderStream();
    }

    private void setQpackEncoderStream() {
        qpackAttributes.encoderStream(encoderStream);
        final Object written = encoderStream.readOutbound();
        assertNotNull(written);
        ReferenceCountUtil.release(written);
    }

    private void setQpackDecoderStream() {
        qpackAttributes.decoderStream(decoderStream);
    }

    @AfterEach
    public void tearDown() {
        if (unblockCodecExecutor != null) {
            unblockCodecExecutor.release();
        }
        assertFalse(codecChannel.finish());
        assertFalse(decoderStream.finish());
        assertFalse(encoderStream.finish());
        assertFalse(parent.finish());
        if (codecExecutor != null) {
            codecExecutor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3CancelPushFrame_63(boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testFrameEncodedAndDecoded(
                fragmented, maxBlockedStreams, delayQpackStreams, new DefaultHttp3CancelPushFrame(63));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3CancelPushFrame_16383(boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testFrameEncodedAndDecoded(
                fragmented, maxBlockedStreams, delayQpackStreams, new DefaultHttp3CancelPushFrame(16383));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3CancelPushFrame_1073741823(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testFrameEncodedAndDecoded(
                fragmented, maxBlockedStreams, delayQpackStreams, new DefaultHttp3CancelPushFrame(1073741823));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3CancelPushFrame_4611686018427387903(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams,
                new DefaultHttp3CancelPushFrame(4611686018427387903L));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3DataFrame(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        byte[] bytes = new byte[1024];
        ThreadLocalRandom.current().nextBytes(bytes);
        final DefaultHttp3HeadersFrame headersFrame = new DefaultHttp3HeadersFrame(new DefaultHttp3Headers());
        addRequestHeaders(headersFrame.headers());
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams, headersFrame);
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams,
                new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(bytes)));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3GoAwayFrame_63(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testFrameEncodedAndDecoded(
                fragmented, maxBlockedStreams, delayQpackStreams, new DefaultHttp3GoAwayFrame(63));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3GoAwayFrame_16383(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testFrameEncodedAndDecoded(
                fragmented, maxBlockedStreams, delayQpackStreams, new DefaultHttp3GoAwayFrame(16383));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3GoAwayFrame_1073741823(boolean fragmented,
                                                int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testFrameEncodedAndDecoded(
                fragmented, maxBlockedStreams, delayQpackStreams, new DefaultHttp3GoAwayFrame(1073741823));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3MaxPushIdFrame_63(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testFrameEncodedAndDecoded(
                fragmented, maxBlockedStreams, delayQpackStreams, new DefaultHttp3MaxPushIdFrame(63));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3MaxPushIdFrame_16383(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testFrameEncodedAndDecoded(
                fragmented, maxBlockedStreams, delayQpackStreams, new DefaultHttp3MaxPushIdFrame(16383));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3MaxPushIdFrame_1073741823(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testFrameEncodedAndDecoded(
                fragmented, maxBlockedStreams, delayQpackStreams, new DefaultHttp3MaxPushIdFrame(1073741823));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3SettingsFrame(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        Http3SettingsFrame settingsFrame = new DefaultHttp3SettingsFrame();
        settingsFrame.settings().put(Http3SettingIdentifier.HTTP3_SETTINGS_QPACK_MAX_TABLE_CAPACITY.id(), 100L);
        settingsFrame.settings().put(Http3SettingIdentifier.HTTP3_SETTINGS_QPACK_BLOCKED_STREAMS.id(), 1L);
        settingsFrame.settings().put(Http3SettingIdentifier.HTTP3_SETTINGS_MAX_FIELD_SECTION_SIZE.id(), 128L);
        settingsFrame.settings().put(Http3SettingIdentifier.HTTP3_SETTINGS_ENABLE_CONNECT_PROTOCOL.id(), 0L);
        settingsFrame.settings().put(Http3SettingIdentifier.HTTP3_SETTINGS_H3_DATAGRAM.id(), 1L);
        // Ensure we can encode and decode all sizes correctly.
        // unknown settings id/key will be ignored
        settingsFrame.settings().put(63, 63L);
        settingsFrame.settings().put(16383, 16383L);
        settingsFrame.settings().put(1073741823, 1073741823L);
        settingsFrame.settings().put(4611686018427387903L, 4611686018427387903L);
        testFrameEncodedAndDecoded(
                fragmented, maxBlockedStreams, delayQpackStreams, settingsFrame);
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3HeadersFrame(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        Http3HeadersFrame headersFrame = new DefaultHttp3HeadersFrame();
        addRequestHeaders(headersFrame.headers());
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams, headersFrame);
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3HeadersFrameWithTrailers(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        Http3HeadersFrame headersFrame = new DefaultHttp3HeadersFrame();
        addRequestHeaders(headersFrame.headers());
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams, headersFrame);

        final DefaultHttp3HeadersFrame trailers = new DefaultHttp3HeadersFrame();
        // add an extra header to block decoding if dynamic table enabled.
        trailers.headers().add("foo", "bar");
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams, trailers);
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3HeadersFrameWithInvalidTrailers(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        Http3HeadersFrame headersFrame = new DefaultHttp3HeadersFrame();
        addRequestHeaders(headersFrame.headers());
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams, headersFrame);

        final DefaultHttp3HeadersFrame trailer = new DefaultHttp3HeadersFrame();
        trailer.headers().add(":method", "GET");
        assertThrows(Http3HeadersValidationException.class,
                () -> testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams, trailer));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3PushPromiseFrame(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        Http3PushPromiseFrame pushPromiseFrame = new DefaultHttp3PushPromiseFrame(9);
        addRequestHeaders(pushPromiseFrame.headers());
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams, pushPromiseFrame);
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testMultipleHttp3PushPromiseFrame(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        Http3PushPromiseFrame pushPromiseFrame = new DefaultHttp3PushPromiseFrame(9);
        addRequestHeaders(pushPromiseFrame.headers());
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams, pushPromiseFrame);

        Http3PushPromiseFrame pushPromiseFrame2 = new DefaultHttp3PushPromiseFrame(10);
        addRequestHeaders(pushPromiseFrame2.headers());
        // add an extra header to block decoding if dynamic table enabled.
        pushPromiseFrame2.headers().add("foo", "bar");
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams, pushPromiseFrame2);
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testMultipleHttp3PushPromiseFrameWithInvalidHeaders(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        Http3PushPromiseFrame pushPromiseFrame = new DefaultHttp3PushPromiseFrame(9);
        addRequestHeaders(pushPromiseFrame.headers());
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams, pushPromiseFrame);

        Http3PushPromiseFrame pushPromiseFrame2 = new DefaultHttp3PushPromiseFrame(10);
        assertThrows(Http3HeadersValidationException.class,
                () -> testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams, pushPromiseFrame2));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3UnknownFrame(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams,
                new DefaultHttp3UnknownFrame(Http3CodecUtils.MIN_RESERVED_FRAME_TYPE, Unpooled.buffer().writeLong(8)));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testHttp3UnknownFrameWithInvalidPayloadLength(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams, 127);
        assertThrows(Http3Exception.class, () ->
                testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams,
                        new DefaultHttp3UnknownFrame(Http3CodecUtils.MIN_RESERVED_FRAME_TYPE,
                                Unpooled.buffer().writeZero(128))));
    }

    // Reserved types that were used in HTTP/2 and should close the connection with an error
    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testDecodeReservedFrameType0x2(boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testDecodeReservedFrameType(fragmented, 0x2);
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testDecodeReservedFrameType0x6(boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testDecodeReservedFrameType(fragmented, 0x6);
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testDecodeReservedFrameType0x8(boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testDecodeReservedFrameType(fragmented, 0x8);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testDecodeReservedFrameType0x9(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testDecodeReservedFrameType(delayQpackStreams, 0x9);
    }

    private void testDecodeReservedFrameType(boolean delayQpackStreams, long type) {
        ByteBuf buffer = Unpooled.buffer();
        Http3CodecUtils.writeVariableLengthInteger(buffer, type);

        Exception e = assertThrows(Exception.class, () -> {
            assertFalse(codecChannel.writeInbound(buffer));
            if (delayQpackStreams) {
                setQpackStreams();
                codecChannel.checkException();
            }
        });
        assertException(Http3ErrorCode.H3_FRAME_UNEXPECTED, e);
        verifyClose(Http3ErrorCode.H3_FRAME_UNEXPECTED, parent);
        assertEquals(0, buffer.refCnt());
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testEncodeReservedFrameType0x2(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testEncodeReservedFrameType(delayQpackStreams, 0x2);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testEncodeReservedFrameType0x6(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testEncodeReservedFrameType(delayQpackStreams, 0x6);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testEncodeReservedFrameType0x8(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testEncodeReservedFrameType(delayQpackStreams, 0x8);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testEncodeReservedFrameType0x9(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testEncodeReservedFrameType(delayQpackStreams, 0x9);
    }

    private void testEncodeReservedFrameType(boolean delayQpackStreams, long type) {
        Http3UnknownFrame frame = mock(Http3UnknownFrame.class);
        when(frame.type()).thenReturn(type);
        when(frame.touch()).thenReturn(frame);
        when(frame.touch(any())).thenReturn(frame);
        Exception e = assertThrows(Exception.class, () -> {
            assertFalse(codecChannel.writeOutbound(frame));
            if (delayQpackStreams) {
                setQpackStreams();
                codecChannel.checkException();
            }
        });
        assertException(Http3ErrorCode.H3_FRAME_UNEXPECTED, e);
        // should have released the frame as well
        verify(frame, times(1)).release();
        verifyClose(Http3ErrorCode.H3_FRAME_UNEXPECTED, parent);
    }

    // Reserved types that were used in HTTP/2 and should close the connection with an error
    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testDecodeReservedSettingsKey0x2(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testDecodeReservedSettingsKey(delayQpackStreams, 0x2);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testDecodeReservedSettingsKey0x3(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testDecodeReservedSettingsKey(delayQpackStreams, 0x3);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testDecodeReservedSettingsKey0x4(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testDecodeReservedSettingsKey(delayQpackStreams, 0x4);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testDecodeReservedSettingsKey0x5(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testDecodeReservedSettingsKey(delayQpackStreams, 0x5);
    }

    private void testDecodeReservedSettingsKey(boolean delayQpackStreams, long key) {
        ByteBuf buffer = Unpooled.buffer();
        Http3CodecUtils.writeVariableLengthInteger(buffer, Http3CodecUtils.HTTP3_SETTINGS_FRAME_TYPE);
        Http3CodecUtils.writeVariableLengthInteger(buffer, 2);
        // Write the key and some random value... Both should be only 1 byte long each.
        Http3CodecUtils.writeVariableLengthInteger(buffer, key);
        Http3CodecUtils.writeVariableLengthInteger(buffer, 1);
        testDecodeInvalidSettings(delayQpackStreams, buffer);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testDecodeSettingsWithSameKey(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        ByteBuf buffer = Unpooled.buffer();
        Http3CodecUtils.writeVariableLengthInteger(buffer, Http3CodecUtils.HTTP3_SETTINGS_FRAME_TYPE);
        Http3CodecUtils.writeVariableLengthInteger(buffer, 4);
        // Write the key and some random value... Both should be only 1 byte long each.
        Http3CodecUtils.writeVariableLengthInteger(buffer,
                Http3SettingIdentifier.HTTP3_SETTINGS_MAX_FIELD_SECTION_SIZE.id());
        Http3CodecUtils.writeVariableLengthInteger(buffer, 1);
        Http3CodecUtils.writeVariableLengthInteger(buffer,
                Http3SettingIdentifier.HTTP3_SETTINGS_MAX_FIELD_SECTION_SIZE.id());
        Http3CodecUtils.writeVariableLengthInteger(buffer, 1);

        testDecodeInvalidSettings(delayQpackStreams, buffer);
    }

    private void testDecodeInvalidSettings(boolean delayQpackStreams, ByteBuf buffer) {
        Exception e = assertThrows(Exception.class, () -> {
            assertFalse(codecChannel.writeInbound(buffer));
            if (delayQpackStreams) {
                setQpackStreams();
                codecChannel.checkException();
            }
        });
        assertException(Http3ErrorCode.H3_SETTINGS_ERROR, e);
        verifyClose(Http3ErrorCode.H3_SETTINGS_ERROR, parent);
        assertEquals(0, buffer.refCnt());
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testEncodeReservedSettingsKey0x2(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testEncodeReservedSettingsKey(delayQpackStreams, 0x2);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testEncodeReservedSettingsKey0x3(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testEncodeReservedSettingsKey(delayQpackStreams, 0x3);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testEncodeReservedSettingsKey0x4(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testEncodeReservedSettingsKey(delayQpackStreams, 0x4);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testEncodeReservedSettingsKey0x5(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testEncodeReservedSettingsKey(delayQpackStreams, 0x5);
    }

    private void testEncodeReservedSettingsKey(boolean delayQpackStreams, long key) {
        Http3SettingsFrame frame = mock(Http3SettingsFrame.class);
        when(frame.iterator()).thenReturn(Collections.singletonMap(key, 0L).entrySet().iterator());
        Exception e = assertThrows(Exception.class, () -> {
            assertFalse(codecChannel.writeOutbound(frame));
            if (delayQpackStreams) {
                setQpackStreams();
                codecChannel.checkException();
            }
        });
        assertException(Http3ErrorCode.H3_SETTINGS_ERROR, e);
        verifyClose(Http3ErrorCode.H3_SETTINGS_ERROR, parent);
    }

    private static void addPseudoRequestHeaders(Http3Headers headers) {
        headers.add(":authority", "netty.quic"); // name only
        headers.add(":path", "/"); // name & value
        headers.add(":method", "GET"); // name & value with few options per name
        headers.add(":scheme", "https");
    }

    @Test
    public void testFramesDecodedRegardlessOfHowInputIsFragmented() throws Exception {
        byte[] wire = encodeRequestStream();
        List<String> expected = asList(
                "HEADERS " + render(requestStreamHeaders()),
                "DATA " + ByteBufUtil.hexDump(requestStreamData()),
                "UNKNOWN type=" + LARGE_RESERVED_FRAME_TYPE + " 756e6b6e6f776e",
                "DATA 7461696c",
                "HEADERS " + render(requestStreamTrailers()));
        tearDown();

        for (Fragmentation fragmentation : Fragmentations.of(wire)) {
            // Encoding again on fresh channels yields the same bytes and leaves the QPACK state that decoding
            // them requires.
            assertArrayEquals(wire, encodeRequestStream(), fragmentation.toString());
            for (byte[] chunk : fragmentation.chunks()) {
                codecChannel.writeInbound(Unpooled.wrappedBuffer(chunk));
            }
            assertEquals(expected, readRequestStream(), fragmentation.toString());
            tearDown();
        }
    }

    // A reserved frame type whose variable-length integer encoding takes four bytes.
    private static final long LARGE_RESERVED_FRAME_TYPE = 0x1f * 1000 + 0x21;

    private static Http3Headers requestStreamHeaders() {
        Http3Headers headers = new DefaultHttp3Headers();
        addRequestHeaders(headers);
        return headers;
    }

    private static Http3Headers requestStreamTrailers() {
        return new DefaultHttp3Headers().add("x-trailer", "done");
    }

    private static byte[] requestStreamData() {
        // Long enough that the frame length takes two bytes.
        byte[] data = new byte[300];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) i;
        }
        return data;
    }

    private byte[] encodeRequestStream() throws Exception {
        setUp(0, false);
        codecChannel.writeOutbound(new DefaultHttp3HeadersFrame(requestStreamHeaders()));
        codecChannel.writeOutbound(new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(requestStreamData())));
        codecChannel.writeOutbound(new DefaultHttp3UnknownFrame(LARGE_RESERVED_FRAME_TYPE,
                Unpooled.copiedBuffer("unknown", CharsetUtil.US_ASCII)));
        codecChannel.writeOutbound(new DefaultHttp3DataFrame(Unpooled.copiedBuffer("tail", CharsetUtil.US_ASCII)));
        codecChannel.writeOutbound(new DefaultHttp3HeadersFrame(requestStreamTrailers()));
        relayQPACKEncoderInstructions();

        CompositeByteBuf encoded = Unpooled.compositeBuffer();
        try {
            ByteBuf buf;
            while ((buf = codecChannel.readOutbound()) != null) {
                encoded.addComponent(true, buf);
            }
            return ByteBufUtil.getBytes(encoded);
        } finally {
            encoded.release();
        }
    }

    private List<String> readRequestStream() {
        // DATA may be delivered in several frames as it arrives, so consecutive DATA frames are merged.
        List<String> frames = new ArrayList<>();
        StringBuilder data = null;
        Object msg;
        while ((msg = codecChannel.readInbound()) != null) {
            try {
                if (msg instanceof Http3DataFrame) {
                    if (data == null) {
                        data = new StringBuilder("DATA ");
                    }
                    data.append(ByteBufUtil.hexDump(((Http3DataFrame) msg).content()));
                    continue;
                }
                if (data != null) {
                    frames.add(data.toString());
                    data = null;
                }
                if (msg instanceof Http3HeadersFrame) {
                    frames.add("HEADERS " + render(((Http3HeadersFrame) msg).headers()));
                } else if (msg instanceof Http3UnknownFrame) {
                    Http3UnknownFrame unknown = (Http3UnknownFrame) msg;
                    frames.add("UNKNOWN type=" + unknown.type() + ' ' + ByteBufUtil.hexDump(unknown.content()));
                } else {
                    frames.add(String.valueOf(msg));
                }
            } finally {
                ReferenceCountUtil.release(msg);
            }
        }
        if (data != null) {
            frames.add(data.toString());
        }
        return frames;
    }

    private static String render(Http3Headers headers) {
        List<String> entries = new ArrayList<>();
        for (Map.Entry<CharSequence, CharSequence> entry : headers) {
            entries.add(entry.getKey() + "=" + entry.getValue());
        }
        return entries.toString();
    }

    private static void addRequestHeaders(Http3Headers headers) {
        addPseudoRequestHeaders(headers);
        headers.add("x-qpack-draft", "19");
    }

    private void testFrameEncodedAndDecoded(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams, Http3Frame frame) throws Exception {
        final boolean isDataFrame = frame instanceof Http3DataFrame;
        final boolean isHeaderFrame = frameContainsHeaders(frame);

        encodeFrame(delayQpackStreams, frame, isHeaderFrame);

        if (isWriteBuffered(delayQpackStreams, isHeaderFrame)) {
            setQpackStreams();
            codecChannel.checkException();
        }
        ByteBuf buffer = codecChannel.readOutbound();

        if (fragmented) {
            try {
                do {
                    ByteBuf slice = buffer.readRetainedSlice(
                            ThreadLocalRandom.current().nextInt(buffer.readableBytes() + 1));
                    boolean producedData = codecChannel.writeInbound(slice);
                    if (!isDataFrame) {
                        if (buffer.isReadable() || (isHeaderFrame && maxBlockedStreams > 0)) {
                            assertFalse(producedData);
                        } else {
                            assertTrue(producedData);
                        }
                    }
                } while (buffer.isReadable());
            } catch (Exception e) {
                if (isDataFrame) {
                    ReferenceCountUtil.release(frame);
                }
                throw e;
            } finally {
                buffer.release();
            }
        } else {
            if (maxBlockedStreams > 0 && isHeaderFrame) {
                assertFalse(codecChannel.writeInbound(buffer));
            } else {
                assertTrue(codecChannel.writeInbound(buffer));
            }
        }

        relayQPACKEncoderInstructions();

        final Http3Frame actualFrame;
        if (isDataFrame) {
            CompositeByteBuf composite = Unpooled.compositeBuffer();
            for (;;) {
                Http3DataFrame dataFrame = codecChannel.readInbound();
                if (dataFrame == null) {
                    break;
                }
                composite.addComponent(true, dataFrame.content());
            }
            actualFrame = new DefaultHttp3DataFrame(composite);
        } else {
            actualFrame = codecChannel.readInbound();
        }
        Http3TestUtils.assertFrameEquals(frame, actualFrame);
    }

    private boolean isWriteBuffered(boolean delayQpackStreams, boolean isHeaderFrame) {
        return delayQpackStreams && !qpackAttributes.encoderStreamAvailable() && isHeaderFrame;
    }

    private void encodeFrame(boolean delayQpackStreams, Http3Frame frame, boolean isHeaderFrame) {
        boolean wroteData = codecChannel.writeOutbound(retainAndDuplicate(frame));
        assertEquals(!isWriteBuffered(delayQpackStreams, isHeaderFrame), wroteData);
    }

    private static Http3Frame retainAndDuplicate(Http3Frame frame) {
        if (frame instanceof ByteBufHolder) {
            return (Http3Frame) ((ByteBufHolder) frame).retainedDuplicate();
        }
        return frame;
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testMultipleFramesEncodedAndDecodedInOneBufferHeaders(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        Http3HeadersFrame headersFrame = new DefaultHttp3HeadersFrame();
        addRequestHeaders(headersFrame.headers());
        testMultipleFramesEncodedAndDecodedInOneBuffer(maxBlockedStreams, delayQpackStreams, headersFrame,
                new DefaultHttp3DataFrame(Unpooled.buffer().writeLong(1)));
    }

    @ParameterizedTest(name = "{index}: fragmented = {0}, maxBlockedStreams = {1}, delayQpackStreams = {2}")
    @MethodSource("data")
    public void testMultipleFramesEncodedAndDecodedInOneBufferPushPromise(
            boolean fragmented, int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        final DefaultHttp3HeadersFrame headersFrame = new DefaultHttp3HeadersFrame(new DefaultHttp3Headers());
        addPseudoRequestHeaders(headersFrame.headers());
        testFrameEncodedAndDecoded(fragmented, maxBlockedStreams, delayQpackStreams, headersFrame);

        Http3PushPromiseFrame pushPromiseFrame = new DefaultHttp3PushPromiseFrame(9);
        addRequestHeaders(pushPromiseFrame.headers());
        testMultipleFramesEncodedAndDecodedInOneBuffer(maxBlockedStreams, delayQpackStreams, pushPromiseFrame,
                new DefaultHttp3DataFrame(Unpooled.buffer().writeLong(1)));
    }

    private void testMultipleFramesEncodedAndDecodedInOneBuffer(
            int maxBlockedStreams, boolean delayQpackStreams, Http3Frame first, Http3Frame second) throws Exception {
        final boolean hasHeaderFrame = frameContainsHeaders(first) || frameContainsHeaders(second);
        final boolean writeBuffered = isWriteBuffered(delayQpackStreams, hasHeaderFrame);

        assertEquals(!writeBuffered, codecChannel.writeOutbound(retainAndDuplicate(first)));
        assertEquals(!writeBuffered, codecChannel.writeOutbound(retainAndDuplicate(second)));

        if (writeBuffered) {
            setQpackStreams();
            codecChannel.checkException();
        }

        ByteBuf mergedBuffer = Unpooled.buffer();
        for (;;) {
            ByteBuf buffer = codecChannel.readOutbound();
            if (buffer == null) {
                break;
            }
            mergedBuffer.writeBytes(buffer);
            buffer.release();
        }

        if (maxBlockedStreams > 0 && hasHeaderFrame) {
            assertFalse(codecChannel.writeInbound(mergedBuffer));
        } else {
            assertTrue(codecChannel.writeInbound(mergedBuffer));
        }
        relayQPACKEncoderInstructions();

        Http3Frame readFrame = codecChannel.readInbound();
        Http3TestUtils.assertFrameEquals(first, readFrame);
        readFrame = codecChannel.readInbound();
        Http3TestUtils.assertFrameEquals(second, readFrame);

        assertFalse(codecChannel.finish());
    }

    @Test
    public void testBufferedHeadersWrittenWhenStreamClosedBeforeEncoderStreamAvailable() throws Exception {
        setUp(0, true);
        Http3HeadersFrame headersFrame = new DefaultHttp3HeadersFrame();
        addRequestHeaders(headersFrame.headers());
        // The encoder stream is not available yet, so the write is buffered.
        assertFalse(codecChannel.writeOutbound(headersFrame));
        assertFalse(qpackAttributes.encoderStreamAvailable());

        // Closing the stream drains the buffered write while the encoder stream is still not available. The headers
        // must be encoded without using the dynamic table.
        codecChannel.close().syncUninterruptibly();
        // The buffered write fails as the channel is closed, but encoding it must not fail otherwise.
        assertThrows(ClosedChannelException.class, codecChannel::checkException);

        // Completing the encoder stream later must not touch the already closed stream again.
        setQpackEncoderStream();
        codecChannel.checkException();
    }

    @Test
    public void testReadResumptionUsesHandlerExecutor() throws Exception {
        codecExecutor = new DefaultEventExecutor();
        unblockCodecExecutor = new Semaphore(0);
        setUp(1, true, Integer.MAX_VALUE, codecExecutor);
        codecExecutor.submit(() -> { }).syncUninterruptibly();

        CountDownLatch executorBlocked = new CountDownLatch(1);
        codecExecutor.execute(() -> {
            executorBlocked.countDown();
            unblockCodecExecutor.acquireUninterruptibly();
        });
        assertTrue(executorBlocked.await(5, TimeUnit.SECONDS));
        assertEquals(0, codecExecutor.pendingTasks());

        setQpackDecoderStream();

        assertEquals(1, codecExecutor.pendingTasks());
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3MaxPushIdFrame(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidHttp3Frame0(delayQpackStreams, HTTP3_MAX_PUSH_ID_FRAME_TYPE,
                HTTP3_CANCEL_PUSH_FRAME_MAX_LEN + 1, Http3ErrorCode.H3_FRAME_ERROR);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3GoAwayFrame(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidHttp3Frame0(delayQpackStreams, HTTP3_GO_AWAY_FRAME_TYPE,
                HTTP3_GO_AWAY_FRAME_MAX_LEN + 1, Http3ErrorCode.H3_FRAME_ERROR);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3SettingsFrame(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidHttp3Frame0(delayQpackStreams, HTTP3_SETTINGS_FRAME_TYPE,
                HTTP3_SETTINGS_FRAME_MAX_LEN + 1, Http3ErrorCode.H3_EXCESSIVE_LOAD);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3CancelPushFrame(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidHttp3Frame0(delayQpackStreams, HTTP3_CANCEL_PUSH_FRAME_TYPE,
                HTTP3_CANCEL_PUSH_FRAME_MAX_LEN + 1, Http3ErrorCode.H3_FRAME_ERROR);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3HeadersFrame(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidHttp3Frame0(delayQpackStreams, HTTP3_HEADERS_FRAME_TYPE,
                MAX_HEADER_SIZE + 1, Http3ErrorCode.H3_EXCESSIVE_LOAD);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3PushPromiseFrame(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidHttp3Frame0(delayQpackStreams,  HTTP3_PUSH_PROMISE_FRAME_TYPE,
                MAX_HEADER_SIZE + 9, Http3ErrorCode.H3_EXCESSIVE_LOAD);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3CancelPushFrameIdLength(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidIdLengthFrame0(delayQpackStreams, HTTP3_CANCEL_PUSH_FRAME_TYPE);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3GoAwayFrameIdLength(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidIdLengthFrame0(delayQpackStreams, HTTP3_GO_AWAY_FRAME_TYPE);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3MaxPushIdFrameIdLength(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidIdLengthFrame0(delayQpackStreams, HTTP3_MAX_PUSH_ID_FRAME_TYPE);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3PushPromiseFrameIdLength(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidIdLengthFrame0(delayQpackStreams, HTTP3_PUSH_PROMISE_FRAME_TYPE);
    }

    // Declares a frame whose payload length is only 1 byte, but whose sole payload byte (prefix bits 11) encodes
    // a variable length integer that requires 8 bytes. Before the fix, the codec derived the integer's length
    // purely from that byte and read past the declared/available length via readLong(), throwing a raw
    // IndexOutOfBoundsException instead of failing the connection with H3_FRAME_ERROR.
    private void testInvalidIdLengthFrame0(boolean delayQpackStreams, int type) {
        ByteBuf buffer = Unpooled.buffer();
        writeVariableLengthInteger(buffer, type);
        writeVariableLengthInteger(buffer, 1);
        buffer.writeByte(0xC0);

        Exception e = assertThrows(Exception.class, () -> {
            assertFalse(codecChannel.writeInbound(buffer));
            if (delayQpackStreams) {
                setQpackStreams();
                codecChannel.checkException();
            }
        });
        assertException(Http3ErrorCode.H3_FRAME_ERROR, e);
        verifyClose(Http3ErrorCode.H3_FRAME_ERROR, parent);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testHttp3CancelPushFrameTrailingBytesNotReparsed(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testTrailingBytesNotReparsed0(delayQpackStreams, HTTP3_CANCEL_PUSH_FRAME_TYPE);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testHttp3GoAwayFrameTrailingBytesNotReparsed(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testTrailingBytesNotReparsed0(delayQpackStreams, HTTP3_GO_AWAY_FRAME_TYPE);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testHttp3MaxPushIdFrameTrailingBytesNotReparsed(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testTrailingBytesNotReparsed0(delayQpackStreams, HTTP3_MAX_PUSH_ID_FRAME_TYPE);
    }

    // Declares a frame whose payload length is the maximum of 8 bytes, but whose sole payload byte (prefix bits 00)
    // encodes a 1-byte variable length integer, followed by 7 trailing bytes that (if the codec incorrectly
    // considered the frame fully consumed after reading only 1 byte) would be re-parsed as the type/length/payload
    // of a bogus subsequent frame. The codec must reject the mismatched length with H3_FRAME_ERROR instead of
    // treating the frame as consumed and letting the trailing bytes desynchronize the stream.
    private void testTrailingBytesNotReparsed0(boolean delayQpackStreams, int type) {
        ByteBuf buffer = Unpooled.buffer();
        writeVariableLengthInteger(buffer, type);
        writeVariableLengthInteger(buffer, 8);
        buffer.writeByte(0x01);
        // Trailing bytes crafted to look like a HEADERS frame (illegal on the control stream) if the codec were
        // to treat these bytes as the start of the next frame.
        buffer.writeBytes(new byte[] { HTTP3_HEADERS_FRAME_TYPE, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06 });

        Exception e = assertThrows(Exception.class, () -> {
            assertFalse(codecChannel.writeInbound(buffer));
            if (delayQpackStreams) {
                setQpackStreams();
                codecChannel.checkException();
            }
        });
        assertException(Http3ErrorCode.H3_FRAME_ERROR, e);
        verifyClose(Http3ErrorCode.H3_FRAME_ERROR, parent);
        // The connection is in an error state, so no frame should have been produced and the trailing bytes must
        // not have been decoded as a subsequent frame.
        assertNull(codecChannel.readInbound());
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3SettingsFrameKeyLength(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        ByteBuf buffer = Unpooled.buffer();
        writeVariableLengthInteger(buffer, HTTP3_SETTINGS_FRAME_TYPE);
        // Declare a 2-byte payload (room for a 1-byte key + 1-byte value), but the key's own first byte
        // (prefix bits 11) encodes an 8-byte variable length integer, which does not fit in the declared length.
        writeVariableLengthInteger(buffer, 2);
        buffer.writeByte(0xC0);
        buffer.writeByte(0x01);

        Exception e = assertThrows(Exception.class, () -> {
            assertFalse(codecChannel.writeInbound(buffer));
            if (delayQpackStreams) {
                setQpackStreams();
                codecChannel.checkException();
            }
        });
        assertException(Http3ErrorCode.H3_FRAME_ERROR, e);
        verifyClose(Http3ErrorCode.H3_FRAME_ERROR, parent);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3SettingsFrameValueLength(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        ByteBuf buffer = Unpooled.buffer();
        writeVariableLengthInteger(buffer, HTTP3_SETTINGS_FRAME_TYPE);
        // Declare a 2-byte payload; the 1-byte key consumes the first byte, leaving 1 declared byte for the
        // value, but the value's own first byte (prefix bits 11) encodes an 8-byte variable length integer.
        writeVariableLengthInteger(buffer, 2);
        buffer.writeByte(0x01);
        buffer.writeByte(0xC0);

        Exception e = assertThrows(Exception.class, () -> {
            assertFalse(codecChannel.writeInbound(buffer));
            if (delayQpackStreams) {
                setQpackStreams();
                codecChannel.checkException();
            }
        });
        assertException(Http3ErrorCode.H3_FRAME_ERROR, e);
        verifyClose(Http3ErrorCode.H3_FRAME_ERROR, parent);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testSkipUnknown(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        ByteBuf buffer = Unpooled.buffer();
        writeVariableLengthInteger(buffer, 4611686018427387903L);
        writeVariableLengthInteger(buffer, 10);
        buffer.writeZero(10);

        assertFalse(codecChannel.writeInbound(buffer));
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testSkipFragmentedUnknown(int maxBlockedStreams, boolean delayQpackStreams) throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        ByteBuf first = Unpooled.buffer();
        writeVariableLengthInteger(first, 0xa);
        writeVariableLengthInteger(first, 10);
        first.writeZero(3);

        assertFalse(codecChannel.writeInbound(first));

        ByteBuf second = Unpooled.buffer();
        second.writeZero(7);

        assertFalse(codecChannel.writeInbound(second));
        assertFalse(codecChannel.finish());
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3CancelPushFrameZeroLength(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidHttp3Frame0(delayQpackStreams,
            Unpooled.wrappedBuffer(new byte[] {(byte) HTTP3_CANCEL_PUSH_FRAME_TYPE, 0}),
            Http3ErrorCode.H3_FRAME_ERROR);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3GoAwayFrameZeroLength(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidHttp3Frame0(delayQpackStreams,
            Unpooled.wrappedBuffer(new byte[] {(byte) HTTP3_GO_AWAY_FRAME_TYPE, 0}),
            Http3ErrorCode.H3_FRAME_ERROR);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3MaxPushIdFrameZeroLength(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidHttp3Frame0(delayQpackStreams,
            Unpooled.wrappedBuffer(new byte[] {(byte) HTTP3_MAX_PUSH_ID_FRAME_TYPE, 0}),
            Http3ErrorCode.H3_FRAME_ERROR);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3PushPromiseFrameZeroLength(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidHttp3Frame0(delayQpackStreams,
            Unpooled.wrappedBuffer(new byte[] {(byte) HTTP3_PUSH_PROMISE_FRAME_TYPE, 0}),
            Http3ErrorCode.H3_FRAME_ERROR);
    }

    @ParameterizedTest(name = "{index}: maxBlockedStreams = {0}, delayQpackStreams = {1}")
    @MethodSource("dataNoFragment")
    public void testInvalidHttp3SettingsFrameKeyWithoutValue(int maxBlockedStreams, boolean delayQpackStreams)
            throws Exception {
        setUp(maxBlockedStreams, delayQpackStreams);
        testInvalidHttp3Frame0(delayQpackStreams,
            Unpooled.wrappedBuffer(new byte[] {(byte) HTTP3_SETTINGS_FRAME_TYPE, 1, 1}),
            Http3ErrorCode.H3_FRAME_ERROR);
    }

    @Test
    public void testClosingBlockedStreamReleasesBlockedStream() throws Exception {
        setUp(1, false);
        assertFalse(codecChannel.writeInbound(blockingHeadersFrame()));
        codecChannel.close().syncUninterruptibly();
        ByteBuf expected = Unpooled.buffer();
        encodePrefixedInteger(expected, (byte) 0b0100_0000, 6, codecChannel.streamId());
        ByteBuf canceled = decoderStream.readOutbound();
        try {
            assertEquals(expected, canceled);
        } finally {
            canceled.release();
            expected.release();
        }
    }

    @Test
    public void testFinOnBlockedStreamReleasesBlockedStream() throws Exception {
        setUp(1, false);
        EmbeddedQuicStreamChannel first = newValidatedRequestStream();
        EmbeddedQuicStreamChannel second = newValidatedRequestStream();
        try {
            assertFalse(first.writeInboundWithFin(blockingHeadersFrame()));
            assertTrue(first.isActive());
            assertFalse(second.writeInbound(blockingHeadersFrame()));
        } finally {
            first.finishAndReleaseAll();
            second.finishAndReleaseAll();
            decoderStream.releaseOutbound();
        }
    }

    private static ByteBuf blockingHeadersFrame() {
        ByteBuf buffer = Unpooled.buffer();
        writeVariableLengthInteger(buffer, HTTP3_HEADERS_FRAME_TYPE);
        writeVariableLengthInteger(buffer, 3);
        buffer.writeByte(0x02);
        buffer.writeByte(0x00);
        buffer.writeByte(0x80);
        return buffer;
    }

    private EmbeddedQuicStreamChannel newValidatedRequestStream() throws Exception {
        return (EmbeddedQuicStreamChannel) parent.createStream(QuicStreamType.BIDIRECTIONAL,
            new ChannelInitializer<QuicStreamChannel>() {
                @Override
                protected void initChannel(QuicStreamChannel ch) {
                    Http3RequestStreamEncodeStateValidator encStateValidator =
                        new Http3RequestStreamEncodeStateValidator();
                    Http3RequestStreamDecodeStateValidator decStateValidator =
                        new Http3RequestStreamDecodeStateValidator();
                    ch.pipeline().addLast(new Http3FrameCodec(Http3FrameTypeValidator.NO_VALIDATION,
                        decoder, MAX_HEADER_SIZE, Integer.MAX_VALUE, encoder,
                        encStateValidator, decStateValidator, (id, v) -> false));
                    ch.pipeline().addLast(encStateValidator);
                    ch.pipeline().addLast(decStateValidator);
                    ch.pipeline().addLast(Http3RequestStreamValidationHandler.newServerValidator(
                        qpackAttributes, decoder, encStateValidator, decStateValidator));
                }
            }).get();
    }

    private void testInvalidHttp3Frame0(boolean delayQpackStreams, int type, int length, Http3ErrorCode code) {
        ByteBuf buffer = Unpooled.buffer();
        writeVariableLengthInteger(buffer, type);
        writeVariableLengthInteger(buffer, length);
        testInvalidHttp3Frame0(delayQpackStreams, buffer, code);
    }

    private void testInvalidHttp3Frame0(boolean delayQpackStreams, ByteBuf buffer, Http3ErrorCode code) {
        Exception e = assertThrows(Exception.class, () -> {
            assertFalse(codecChannel.writeInbound(buffer));
            if (delayQpackStreams) {
                setQpackStreams();
                codecChannel.checkException();
            }
        });
        assertException(code, e);
        verifyClose(code, parent);
    }

    private void relayQPACKEncoderInstructions() throws Exception {
        Object msg;
        while ((msg = encoderStream.readOutbound()) != null) {
            qpackEncoderHandler.channelRead(encoderStream.pipeline().firstContext(), msg);
        }
        while ((msg = decoderStream.readOutbound()) != null) {
            qpackDecoderHandler.channelRead(decoderStream.pipeline().firstContext(), msg);
        }
    }

    private static boolean frameContainsHeaders(Http3Frame frame) {
        return frame instanceof Http3HeadersFrame || frame instanceof Http3PushPromiseFrame;
    }
}
