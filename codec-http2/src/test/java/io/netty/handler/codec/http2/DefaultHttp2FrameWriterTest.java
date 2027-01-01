/*
 * Copyright 2017 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License, version 2.0 (the
 * "License"); you may not use this file except in compliance with the License. You may obtain a
 * copy of the License at:
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package io.netty.handler.codec.http2;

import io.netty.buffer.AbstractByteBufAllocator;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.VoidChannelPromise;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static io.netty.handler.codec.http2.Http2CodecUtil.MAX_PADDING;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * Tests for {@link DefaultHttp2FrameWriter}.
 */
public class DefaultHttp2FrameWriterTest {
    private DefaultHttp2FrameWriter frameWriter;

    private ByteBuf outbound;

    private ByteBuf expectedOutbound;

    private ChannelPromise promise;

    private Http2HeadersEncoder http2HeadersEncoder;

    @Mock
    private Channel channel;

    @Mock
    private ChannelFuture future;

    @Mock
    private ChannelHandlerContext ctx;

    @BeforeEach
    public void setUp() throws Exception {
        MockitoAnnotations.initMocks(this);
        http2HeadersEncoder = new DefaultHttp2HeadersEncoder(
                Http2HeadersEncoder.NEVER_SENSITIVE, new HpackEncoder(false, 16, 0));

        frameWriter = new DefaultHttp2FrameWriter(new DefaultHttp2HeadersEncoder(
                Http2HeadersEncoder.NEVER_SENSITIVE, new HpackEncoder(false, 16, 0)));

        outbound = Unpooled.buffer();

        expectedOutbound = Unpooled.EMPTY_BUFFER;

        promise = new DefaultChannelPromise(channel, ImmediateEventExecutor.INSTANCE);

        Answer<Object> answer = new Answer<Object>() {
            @Override
            public Object answer(InvocationOnMock var1) throws Throwable {
                Object msg = var1.getArgument(0);
                if (msg instanceof ByteBuf) {
                    outbound.writeBytes((ByteBuf) msg);
                }
                ReferenceCountUtil.release(msg);
                return future;
            }
        };
        when(ctx.write(any())).then(answer);
        when(ctx.write(any(), any(ChannelPromise.class))).then(answer);
        when(ctx.alloc()).thenReturn(UnpooledByteBufAllocator.DEFAULT);
        when(ctx.channel()).thenReturn(channel);
        when(ctx.executor()).thenReturn(ImmediateEventExecutor.INSTANCE);
    }

    @AfterEach
    public void tearDown() throws Exception {
        outbound.release();
        expectedOutbound.release();
        frameWriter.close();
    }

    @Test
    public void writeHeaders() throws Exception {
        int streamId = 1;
        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET").path("/").authority("foo.com").scheme("https");

        frameWriter.writeHeaders(ctx, streamId, headers, 0, true, promise);

        byte[] expectedPayload = headerPayload(streamId, headers);
        byte[] expectedFrameBytes = {
                (byte) 0x00, (byte) 0x00, (byte) 0x0a, // payload length = 10
                (byte) 0x01, // payload type = 1
                (byte) 0x05, // flags = (0x01 | 0x04)
                (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x01 // stream id = 1
        };
        expectedOutbound = Unpooled.copiedBuffer(expectedFrameBytes, expectedPayload);
        assertEquals(expectedOutbound, outbound);
    }

    @Test
    public void writeHeadersWithPadding() throws Exception {
        int streamId = 1;
        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET").path("/").authority("foo.com").scheme("https");

        frameWriter.writeHeaders(ctx, streamId, headers, 5, true, promise);

        byte[] expectedPayload = headerPayload(streamId, headers, (byte) 4);
        byte[] expectedFrameBytes = {
                (byte) 0x00, (byte) 0x00, (byte) 0x0f, // payload length = 16
                (byte) 0x01, // payload type = 1
                (byte) 0x0d, // flags = (0x01 | 0x04 | 0x08)
                (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x01 // stream id = 1
        };
        expectedOutbound = Unpooled.copiedBuffer(expectedFrameBytes, expectedPayload);
        assertEquals(expectedOutbound, outbound);
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, MAX_PADDING + 1})
    public void writeHeadersRejectsInvalidPadding(int padding) {
        int streamId = 1;
        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET").path("/").authority("foo.com").scheme("https");

        assertThrows(IllegalArgumentException.class,
                () -> frameWriter.writeHeaders(ctx, streamId, headers, padding, true, promise));

        assertInstanceOf(IllegalArgumentException.class, promise.cause());
        assertFalse(outbound.isReadable());
    }

    @Test
    public void writeHeadersNotEndStream() throws Exception {
        int streamId = 1;
        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET").path("/").authority("foo.com").scheme("https");

        frameWriter.writeHeaders(ctx, streamId, headers, 0, false, promise);

        byte[] expectedPayload = headerPayload(streamId, headers);
        byte[] expectedFrameBytes = {
                (byte) 0x00, (byte) 0x00, (byte) 0x0a, // payload length = 10
                (byte) 0x01, // payload type = 1
                (byte) 0x04, // flags = 0x04
                (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x01 // stream id = 1
        };
        ByteBuf expectedOutbound = Unpooled.copiedBuffer(expectedFrameBytes, expectedPayload);
        assertEquals(expectedOutbound, outbound);
    }

    @Test
    public void writeEmptyDataWithPadding() {
        int streamId = 1;

        ByteBuf payloadByteBuf = Unpooled.buffer();
        frameWriter.writeData(ctx, streamId, payloadByteBuf, 2, true, promise);

        assertEquals(0, payloadByteBuf.refCnt());

        byte[] expectedFrameBytes = {
            (byte) 0x00, (byte) 0x00, (byte) 0x02, // payload length
            (byte) 0x00, // payload type
            (byte) 0x09, // flags
            (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x01, // stream id
            (byte) 0x01, (byte) 0x00, // padding
        };
        expectedOutbound = Unpooled.copiedBuffer(expectedFrameBytes);
        assertEquals(expectedOutbound, outbound);
    }

    /**
     * Test large headers that exceed {@link DefaultHttp2FrameWriter#maxFrameSize()}
     * the remaining headers will be sent in a CONTINUATION frame
     */
    @Test
    public void writeLargeHeaders() throws Exception {
        int streamId = 1;
        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET").path("/").authority("foo.com").scheme("https");
        headers = dummyHeaders(headers, 60);

        http2HeadersEncoder.configuration().maxHeaderListSize(Integer.MAX_VALUE);
        frameWriter.headersConfiguration().maxHeaderListSize(Integer.MAX_VALUE);
        frameWriter.maxFrameSize(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND);
        frameWriter.writeHeaders(ctx, streamId, headers, 0, true, promise);

        byte[] expectedPayload = headerPayload(streamId, headers);

        // First frame: HEADER(length=0x4000, type=0x01, flags=0x01)
        assertEquals(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND,
                     outbound.readUnsignedMedium());
        assertEquals(0x01, outbound.readByte());
        assertEquals(0x01, outbound.readByte());
        assertEquals(streamId, outbound.readInt());

        byte[] firstPayload = new byte[Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND];
        outbound.readBytes(firstPayload);
        int index = 0;
        assertArrayEquals(Arrays.copyOfRange(expectedPayload, index, index + firstPayload.length),
                          firstPayload);
        index += firstPayload.length;

        // Second frame: HEADER(length=0x4000, type=0x09, flags=0x00)
        assertEquals(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND,
                     outbound.readUnsignedMedium());
        assertEquals(0x09, outbound.readByte());
        assertEquals(0x00, outbound.readByte());
        assertEquals(streamId, outbound.readInt());

        byte[] secondPayload = new byte[Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND];
        outbound.readBytes(secondPayload);
        assertArrayEquals(Arrays.copyOfRange(expectedPayload, index, index + secondPayload.length),
                          secondPayload);
        index += secondPayload.length;

        // third frame: HEADER(length=0x4000, type=0x09, flags=0x00)
        assertEquals(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND,
                     outbound.readUnsignedMedium());
        assertEquals(0x09, outbound.readByte());
        assertEquals(0x00, outbound.readByte());
        assertEquals(streamId, outbound.readInt());

        byte[] thirdPayload = new byte[Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND];
        outbound.readBytes(thirdPayload);
        assertArrayEquals(Arrays.copyOfRange(expectedPayload, index, index + thirdPayload.length),
                          thirdPayload);
        index += thirdPayload.length;

        int remainPayloadLength = expectedPayload.length - index;
        // Second frame: CONTINUATION(length=remainPayloadLength, type=0x09, flags=0x04)
        assertEquals(remainPayloadLength, outbound.readUnsignedMedium());
        assertEquals(0x09, outbound.readByte());
        assertEquals(0x04, outbound.readByte());
        assertEquals(streamId, outbound.readInt());

        byte[] fourthPayload = new byte[remainPayloadLength];
        outbound.readBytes(fourthPayload);

        assertArrayEquals(Arrays.copyOfRange(expectedPayload, index, index + fourthPayload.length),
                          fourthPayload);
    }

    @Test
    public void writeLargeHeaderWithPadding() throws Exception {
        int streamId = 1;
        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET").path("/").authority("foo.com").scheme("https");
        headers = dummyHeaders(headers, 20);

        http2HeadersEncoder.configuration().maxHeaderListSize(Integer.MAX_VALUE);
        frameWriter.headersConfiguration().maxHeaderListSize(Integer.MAX_VALUE);
        frameWriter.maxFrameSize(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND);
        frameWriter.writeHeaders(ctx, streamId, headers, 5, true, promise);

        byte[] expectedPayload = buildLargeHeaderPayload(streamId, headers, (byte) 4,
                Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND);

        // First frame: HEADER(length=0x4000, flags=0x09)
        assertEquals(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND,
                outbound.readUnsignedMedium());
        assertEquals(0x01, outbound.readByte());
        assertEquals(0x09, outbound.readByte()); // 0x01 + 0x08
        assertEquals(streamId, outbound.readInt());

        byte[] firstPayload = new byte[Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND];
        outbound.readBytes(firstPayload);

        int remainPayloadLength = expectedPayload.length - Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND;
        // Second frame: CONTINUATION(length=remainPayloadLength, flags=0x04)
        assertEquals(remainPayloadLength, outbound.readUnsignedMedium());
        assertEquals(0x09, outbound.readByte());
        assertEquals(0x04, outbound.readByte());
        assertEquals(streamId, outbound.readInt());

        byte[] secondPayload = new byte[remainPayloadLength];
        outbound.readBytes(secondPayload);

        assertArrayEquals(Arrays.copyOfRange(expectedPayload, 0, firstPayload.length),
                firstPayload);
        assertArrayEquals(Arrays.copyOfRange(expectedPayload, firstPayload.length,
                expectedPayload.length),
                secondPayload);
    }

    @Test
    public void writeFrameZeroPayload() throws Exception {
        frameWriter.writeFrame(ctx, (byte) 0xf, 0, new Http2Flags(), Unpooled.EMPTY_BUFFER, promise);

        byte[] expectedFrameBytes = {
                (byte) 0x00, (byte) 0x00, (byte) 0x00, // payload length
                (byte) 0x0f, // payload type
                (byte) 0x00, // flags
                (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00 // stream id
        };

        expectedOutbound = Unpooled.wrappedBuffer(expectedFrameBytes);
        assertEquals(expectedOutbound, outbound);
    }

    @Test
    public void writeFrameHasPayload() throws Exception {
        byte[] payload = {(byte) 0x01, (byte) 0x03, (byte) 0x05, (byte) 0x07, (byte) 0x09};

        // will auto release after frameWriter.writeFrame succeed
        ByteBuf payloadByteBuf = Unpooled.wrappedBuffer(payload);
        frameWriter.writeFrame(ctx, (byte) 0xf, 0, new Http2Flags(), payloadByteBuf, promise);

        byte[] expectedFrameHeaderBytes = {
                (byte) 0x00, (byte) 0x00, (byte) 0x05, // payload length
                (byte) 0x0f, // payload type
                (byte) 0x00, // flags
                (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00 // stream id
        };
        expectedOutbound = Unpooled.copiedBuffer(expectedFrameHeaderBytes, payload);
        assertEquals(expectedOutbound, outbound);
    }

    @Test
    public void writeFrameExceedingMaxFrameSizeFailsPromiseAndReleasesPayload() throws Exception {
        frameWriter.maxFrameSize(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND);
        ByteBuf payload = Unpooled.buffer().writeZero(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND + 1);

        ChannelFuture future = frameWriter.writeFrame(ctx, (byte) 0xf, 0, new Http2Flags(), payload, promise);

        assertTrue(future.isDone());
        assertFalse(future.isSuccess());
        assertInstanceOf(IllegalArgumentException.class, future.cause());
        assertTrue(future.cause().getMessage().contains("0xf"));
        // Nothing must have been written and the payload must have been released
        assertEquals(0, outbound.readableBytes());
        assertEquals(0, payload.refCnt());
        verify(ctx, never()).write(any(), any(ChannelPromise.class));
    }

    @Test
    public void writeFrameAtMaxFrameSizeSucceeds() throws Exception {
        frameWriter.maxFrameSize(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND);
        ByteBuf payload = Unpooled.buffer().writeZero(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND);

        ChannelFuture future = frameWriter.writeFrame(ctx, (byte) 0xf, 0, new Http2Flags(), payload, promise);

        // The mocked context never completes the writes, so only verify that the write was not rejected
        assertFalse(future.isDone() && !future.isSuccess());
        assertEquals(Http2CodecUtil.FRAME_HEADER_LENGTH + Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND,
                outbound.readableBytes());
        // 24 bit payload length field must hold exactly the payload size
        assertEquals(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND, outbound.getUnsignedMedium(0));
    }

    @Test
    public void writeSettingsExceedingMaxFrameSizeFailsPromise() throws Exception {
        frameWriter.maxFrameSize(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND);
        Http2Settings settings = new Http2Settings();
        // Each setting takes 6 bytes, so this is one entry more than fits into a single frame
        int entries = Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND / Http2CodecUtil.SETTING_ENTRY_LENGTH + 1;
        for (int i = 0; i < entries; i++) {
            settings.put((char) (0x100 + i), Long.valueOf(0));
        }

        ChannelFuture future = frameWriter.writeSettings(ctx, settings, promise);

        assertTrue(future.isDone());
        assertFalse(future.isSuccess());
        assertInstanceOf(IllegalArgumentException.class, future.cause());
        assertTrue(future.cause().getMessage().contains("0x4"));
        assertEquals(0, outbound.readableBytes());
    }

    @Test
    public void writeGoAwayTruncatesDebugDataExceedingMaxFrameSize() throws Exception {
        frameWriter.maxFrameSize(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND);
        ByteBuf debugData = Unpooled.buffer().writeZero(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND);

        frameWriter.writeGoAway(ctx, 0, Http2Error.NO_ERROR.code(), debugData, promise);

        // 8 bytes of last stream id and error code plus the truncated debug data fill exactly one frame
        assertEquals(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND, outbound.getUnsignedMedium(0));
        assertEquals(Http2CodecUtil.FRAME_HEADER_LENGTH + Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND,
                outbound.readableBytes());
        // The original debug data buffer must have been released
        assertEquals(0, debugData.refCnt());
    }

    @Test
    public void writePriority() {
        frameWriter.writePriority(
            ctx, /* streamId= */ 1, /* dependencyId= */ 2, /* weight= */ (short) 256, /* exclusive= */ true, promise);

        expectedOutbound = Unpooled.copiedBuffer(new byte[] {
                (byte) 0x00, (byte) 0x00, (byte) 0x05, // payload length = 5
                (byte) 0x02, // payload type = 2
                (byte) 0x00, // flags = 0x00
                (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x01, // stream id = 1
                (byte) 0x80, (byte) 0x00, (byte) 0x00, (byte) 0x02, // dependency id = 2 | exclusive = 1 << 63
                (byte) 0xFF, // weight = 255 (implicit +1)
        });
        assertEquals(expectedOutbound, outbound);
    }

    @Test
    public void writePriorityDefaults() {
        frameWriter.writePriority(
            ctx, /* streamId= */ 1, /* dependencyId= */ 0, /* weight= */ (short) 16, /* exclusive= */ false, promise);

        expectedOutbound = Unpooled.copiedBuffer(new byte[] {
                (byte) 0x00, (byte) 0x00, (byte) 0x05, // payload length = 5
                (byte) 0x02, // payload type = 2
                (byte) 0x00, // flags = 0x00
                (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x01, // stream id = 1
                (byte) 0x00, (byte) 0x00, (byte) 0x00, (byte) 0x00, // dependency id = 0 | exclusive = 0 << 63
                (byte) 0x0F, // weight = 15 (implicit +1)
        });
        assertEquals(expectedOutbound, outbound);
    }

    @Test
    public void writeHeadersReleasesHeaderBlockWhenFrameHeaderAllocationFails() throws Exception {
        TrackingFailingAllocator allocator =
                new TrackingFailingAllocator(Http2CodecUtil.HEADERS_FRAME_HEADER_LENGTH);
        when(ctx.alloc()).thenReturn(allocator);

        int streamId = 1;
        // The frame header is only allocated separately if the header block needs CONTINUATION frames.
        Http2Headers headers = largeHeaders();

        assertThrows(OutOfMemoryError.class,
                () -> frameWriter.writeHeaders(ctx, streamId, headers, 0, true, promise));

        assertAllTrackedBuffersReleased(allocator);
    }

    @Test
    public void writePushPromiseReleasesHeaderBlockWhenFrameHeaderAllocationFails() throws Exception {
        TrackingFailingAllocator allocator =
                new TrackingFailingAllocator(Http2CodecUtil.PUSH_PROMISE_FRAME_HEADER_LENGTH);
        when(ctx.alloc()).thenReturn(allocator);

        int streamId = 1;
        int promisedStreamId = 2;
        // The frame header is only allocated separately if the header block needs CONTINUATION frames.
        Http2Headers headers = largeHeaders();

        assertThrows(OutOfMemoryError.class,
                () -> frameWriter.writePushPromise(ctx, streamId, promisedStreamId, headers, 0, promise));

        assertAllTrackedBuffersReleased(allocator);
    }

    @Test
    public void writeContinuationFramesReleasesHeaderBlockWhenFrameHeaderAllocationFails() throws Exception {
        int streamId = 1;
        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET").path("/").authority("foo.com").scheme("https");
        final Http2Headers largeHeaders = dummyHeaders(headers, 60);

        http2HeadersEncoder.configuration().maxHeaderListSize(Integer.MAX_VALUE);
        frameWriter.headersConfiguration().maxHeaderListSize(Integer.MAX_VALUE);
        frameWriter.maxFrameSize(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND);

        TrackingFailingAllocator allocator =
                new TrackingFailingAllocator(Http2CodecUtil.CONTINUATION_FRAME_HEADER_LENGTH);
        when(ctx.alloc()).thenReturn(allocator);

        assertThrows(OutOfMemoryError.class,
                () -> frameWriter.writeHeaders(ctx, streamId, largeHeaders, 0, true, promise));

        assertAllTrackedBuffersReleased(allocator);
    }

    private Http2Headers largeHeaders() throws Http2Exception {
        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET").path("/").authority("foo.com").scheme("https");
        http2HeadersEncoder.configuration().maxHeaderListSize(Integer.MAX_VALUE);
        frameWriter.headersConfiguration().maxHeaderListSize(Integer.MAX_VALUE);
        frameWriter.maxFrameSize(Http2CodecUtil.MAX_FRAME_SIZE_LOWER_BOUND);
        return dummyHeaders(headers, 60);
    }

    @Test
    public void writeHeadersThatFitIntoOneFrameUsesASingleWrite() throws Exception {
        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET").path("/").authority("foo.com").scheme("https");
        // Without padding and priority, with padding, with priority and with both.
        frameWriter.writeHeaders(ctx, 1, headers, 0, true, promise);
        ChannelPromise promise2 = newPromise();
        frameWriter.writeHeaders(ctx, 3, headers, 10, false, promise2);
        ChannelPromise promise3 = newPromise();
        frameWriter.writeHeaders(ctx, 5, headers, 3, (short) 16, true, 0, true, promise3);
        ChannelPromise promise4 = newPromise();
        frameWriter.writeHeaders(ctx, 7, headers, 3, (short) 256, false, 256, false, promise4);

        verify(ctx).write(any(ByteBuf.class), same(promise));
        verify(ctx).write(any(ByteBuf.class), same(promise2));
        verify(ctx).write(any(ByteBuf.class), same(promise3));
        verify(ctx).write(any(ByteBuf.class), same(promise4));
        verify(ctx, times(4)).write(any(), any(ChannelPromise.class));
        // Use the same reader for all frames, as HPACK is stateful.
        DefaultHttp2FrameReader reader = new DefaultHttp2FrameReader();
        try {
            assertReadHeaders(reader, outbound, 1, headers, 0, true, null);
            assertReadHeaders(reader, outbound, 3, headers, 10, false, null);
            assertReadHeaders(reader, outbound, 5, headers, 0, true, new int[] {3, 16, 1});
            assertReadHeaders(reader, outbound, 7, headers, 256, false, new int[] {3, 256, 0});
        } finally {
            reader.close();
        }
        assertFalse(outbound.isReadable());
    }

    @Test
    public void writePushPromiseThatFitsIntoOneFrameUsesASingleWrite() throws Exception {
        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET").path("/").authority("foo.com").scheme("https");
        frameWriter.writePushPromise(ctx, 1, 2, headers, 0, promise);
        ChannelPromise promise2 = newPromise();
        frameWriter.writePushPromise(ctx, 1, 4, headers, 20, promise2);

        verify(ctx).write(any(ByteBuf.class), same(promise));
        verify(ctx).write(any(ByteBuf.class), same(promise2));
        verify(ctx, times(2)).write(any(), any(ChannelPromise.class));

        final List<Object[]> read = new ArrayList<Object[]>();
        DefaultHttp2FrameReader reader = new DefaultHttp2FrameReader();
        try {
            reader.readFrame(ctx, outbound, new Http2FrameAdapter() {
                @Override
                public void onPushPromiseRead(ChannelHandlerContext ctx, int streamId, int promisedStreamId,
                                              Http2Headers headers, int padding) {
                    read.add(new Object[] {streamId, promisedStreamId, headers, padding});
                }
            });
        } finally {
            reader.close();
        }
        assertEquals(2, read.size());
        assertArrayEquals(new Object[] {1, 2, headers, 0}, read.get(0));
        assertArrayEquals(new Object[] {1, 4, headers, 20}, read.get(1));
    }

    @Test
    public void writeHeadersWithEncoderThatDiscardsReadBytes() throws Exception {
        final Http2HeadersEncoder delegate = new DefaultHttp2HeadersEncoder(
                Http2HeadersEncoder.NEVER_SENSITIVE, new HpackEncoder(false, 16, 0));
        frameWriter = new DefaultHttp2FrameWriter(new Http2HeadersEncoder() {
            @Override
            public void encodeHeaders(int streamId, Http2Headers headers, ByteBuf buffer) throws Http2Exception {
                // Overwrites the bytes that were reserved in front of the header block.
                buffer.discardReadBytes();
                delegate.encodeHeaders(streamId, headers, buffer);
            }

            @Override
            public Configuration configuration() {
                return delegate.configuration();
            }
        });
        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET").path("/").authority("foo.com").scheme("https");
        frameWriter.writeHeaders(ctx, 1, headers, 5, (short) 16, false, 10, true, promise);

        DefaultHttp2FrameReader reader = new DefaultHttp2FrameReader();
        try {
            assertReadHeaders(reader, outbound, 1, headers, 10, true, new int[] {5, 16, 0});
        } finally {
            reader.close();
        }
        assertFalse(outbound.isReadable());
    }

    @Test
    public void writeHeadersWithVoidPromise() throws Exception {
        ChannelPromise voidPromise = new VoidChannelPromise(channel, false);
        Http2Headers headers = new DefaultHttp2Headers()
                .method("GET").path("/").authority("foo.com").scheme("https");
        frameWriter.writeHeaders(ctx, 1, headers, 0, true, voidPromise);
        verify(ctx).write(any(ByteBuf.class), same(voidPromise));

        DefaultHttp2FrameReader reader = new DefaultHttp2FrameReader();
        try {
            assertReadHeaders(reader, outbound, 1, headers, 0, true, null);
        } finally {
            reader.close();
        }
    }

    @Test
    public void writeHeadersFailsPromiseAndReleasesHeaderBlockWhenEncodingFails() throws Exception {
        TrackingFailingAllocator allocator = new TrackingFailingAllocator();
        when(ctx.alloc()).thenReturn(allocator);
        Http2Headers headers = new DefaultHttp2Headers().add("foo", "bar");
        frameWriter.headersConfiguration().maxHeaderListSize(4);

        ChannelFuture f = frameWriter.writeHeaders(ctx, 1, headers, 0, true, promise);
        assertInstanceOf(Http2Exception.class, promise.cause());
        assertSame(promise.cause(), f.cause());
        verify(ctx, never()).write(any(), any(ChannelPromise.class));
        assertAllTrackedBuffersReleased(allocator);
    }

    @Test
    public void writePushPromiseWithVoidPromiseReturnsFailedFutureWhenEncodingFails() throws Exception {
        TrackingFailingAllocator allocator = new TrackingFailingAllocator();
        when(ctx.alloc()).thenReturn(allocator);
        when(ctx.newFailedFuture(any(Throwable.class))).then(new Answer<ChannelFuture>() {
            @Override
            public ChannelFuture answer(InvocationOnMock in) {
                return newPromise().setFailure((Throwable) in.getArgument(0));
            }
        });
        Http2Headers headers = new DefaultHttp2Headers().add("foo", "bar");
        frameWriter.headersConfiguration().maxHeaderListSize(4);

        ChannelFuture f = frameWriter.writePushPromise(ctx, 1, 2, headers, 0,
                new VoidChannelPromise(channel, false));
        assertInstanceOf(Http2Exception.class, f.cause());
        verify(ctx, never()).write(any(), any(ChannelPromise.class));
        assertAllTrackedBuffersReleased(allocator);
    }

    private ChannelPromise newPromise() {
        return new DefaultChannelPromise(channel, ImmediateEventExecutor.INSTANCE);
    }

    /**
     * Reads a HEADERS frame and checks it. {@code priority} contains the stream dependency, the weight and 1 if the
     * dependency is exclusive, or is {@code null} if there is no priority.
     */
    private void assertReadHeaders(DefaultHttp2FrameReader reader, ByteBuf in, int streamId, Http2Headers headers,
                                   int padding, boolean endStream, int[] priority) throws Http2Exception {
        final List<Object[]> read = new ArrayList<Object[]>();
        // Only read the next frame.
        int length = in.getUnsignedMedium(in.readerIndex()) + Http2CodecUtil.FRAME_HEADER_LENGTH;
        reader.readFrame(ctx, in.readSlice(length), new Http2FrameAdapter() {
            @Override
            public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers,
                                      int padding, boolean endStream) {
                read.add(new Object[] {streamId, headers, padding, endStream});
            }

            @Override
            public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers,
                                      int streamDependency, short weight, boolean exclusive, int padding,
                                      boolean endStream) {
                read.add(new Object[] {streamId, headers, padding, endStream,
                        streamDependency, (int) weight, exclusive ? 1 : 0});
            }
        });
        assertEquals(1, read.size());
        Object[] expected = priority == null ? new Object[] {streamId, headers, padding, endStream} :
                new Object[] {streamId, headers, padding, endStream, priority[0], priority[1], priority[2]};
        assertArrayEquals(expected, read.get(0));
    }

    private static void assertAllTrackedBuffersReleased(TrackingFailingAllocator allocator) {
        assertFalse(allocator.allocated.isEmpty(), "expected at least one buffer to be allocated");
        for (ByteBuf buf : allocator.allocated) {
            assertEquals(0, buf.refCnt(), "expected tracked buffer to be fully released");
        }
    }

    /**
     * A {@link ByteBufAllocator} that throws an {@link OutOfMemoryError} when asked to allocate a buffer with a
     * given {@code initialCapacity}, and otherwise delegates to an unpooled allocator while tracking every
     * successfully allocated buffer for leak verification.
     */
    private static final class TrackingFailingAllocator extends AbstractByteBufAllocator {
        private static final int NEVER_FAIL = -1;

        private final ByteBufAllocator delegate = new UnpooledByteBufAllocator(false);
        private final List<ByteBuf> allocated = new ArrayList<ByteBuf>();
        private final int failOnInitialCapacity;

        TrackingFailingAllocator() {
            this(NEVER_FAIL);
        }

        TrackingFailingAllocator(int failOnInitialCapacity) {
            super(false);
            this.failOnInitialCapacity = failOnInitialCapacity;
        }

        private void failIfTargeted(int initialCapacity) {
            if (failOnInitialCapacity != NEVER_FAIL && initialCapacity == failOnInitialCapacity) {
                throw new OutOfMemoryError("simulated allocation failure for capacity " + initialCapacity);
            }
        }

        @Override
        protected ByteBuf newHeapBuffer(int initialCapacity, int maxCapacity) {
            failIfTargeted(initialCapacity);
            ByteBuf buf = delegate.heapBuffer(initialCapacity, maxCapacity);
            allocated.add(buf);
            return buf;
        }

        @Override
        protected ByteBuf newDirectBuffer(int initialCapacity, int maxCapacity) {
            failIfTargeted(initialCapacity);
            ByteBuf buf = delegate.directBuffer(initialCapacity, maxCapacity);
            allocated.add(buf);
            return buf;
        }

        @Override
        public boolean isDirectBufferPooled() {
            return delegate.isDirectBufferPooled();
        }
    }

    private byte[] headerPayload(int streamId, Http2Headers headers, byte padding) throws Http2Exception, IOException {
        if (padding == 0) {
            return headerPayload(streamId, headers);
        }

        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        outputStream.write(padding);
        outputStream.write(headerPayload(streamId, headers));
        outputStream.write(new byte[padding]);
        return outputStream.toByteArray();
    }

    private byte[] headerPayload(int streamId, Http2Headers headers) throws Http2Exception {
        ByteBuf byteBuf = Unpooled.buffer();
        try {
            http2HeadersEncoder.encodeHeaders(streamId, headers, byteBuf);
            byte[] bytes = new byte[byteBuf.readableBytes()];
            byteBuf.readBytes(bytes);
            return bytes;
        } finally {
            byteBuf.release();
        }
    }

    private byte[] buildLargeHeaderPayload(int streamId, Http2Headers headers, byte padding, int maxFrameSize)
            throws Http2Exception, IOException {
        ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
        outputStream.write(padding);
        byte[] payload = headerPayload(streamId, headers);
        int firstPayloadSize = maxFrameSize - (padding + 1); //1 for padding length
        outputStream.write(payload, 0, firstPayloadSize);
        outputStream.write(new byte[padding]);
        outputStream.write(payload, firstPayloadSize, payload.length - firstPayloadSize);
        return outputStream.toByteArray();
    }

    private static Http2Headers dummyHeaders(Http2Headers headers, int times) {
        final String largeValue = repeat("dummy-value", 100);
        for (int i = 0; i < times; i++) {
            headers.add(String.format("dummy-%d", i), largeValue);
        }
        return headers;
    }

    private static String repeat(String str, int count) {
        return String.format(String.format("%%%ds", count), " ").replace(" ", str);
    }
}
