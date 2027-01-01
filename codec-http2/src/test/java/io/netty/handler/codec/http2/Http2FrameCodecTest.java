/*
 * Copyright 2016 The Netty Project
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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.UnsupportedMessageTypeException;
import io.netty.handler.codec.compression.SnappyFrameEncoder;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpScheme;
import io.netty.handler.codec.http.HttpServerUpgradeHandler;
import io.netty.handler.codec.http.HttpServerUpgradeHandler.UpgradeEvent;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http2.Http2Exception.StreamException;
import io.netty.handler.codec.http2.Http2Stream.State;
import io.netty.handler.logging.LogLevel;
import io.netty.util.AbstractReferenceCounted;
import io.netty.util.AsciiString;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ReferenceCounted;
import io.netty.util.concurrent.DefaultPromise;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.Promise;
import io.netty.util.internal.ReflectionUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.netty.handler.codec.http2.Http2CodecUtil.isStreamIdValid;
import static io.netty.handler.codec.http2.Http2Error.NO_ERROR;
import static io.netty.handler.codec.http2.Http2TestUtil.anyChannelPromise;
import static io.netty.handler.codec.http2.Http2TestUtil.anyHttp2Settings;
import static io.netty.handler.codec.http2.Http2TestUtil.assertEqualsAndRelease;
import static io.netty.handler.codec.http2.Http2TestUtil.bb;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyInt;
import static org.mockito.Mockito.anyLong;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.same;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link Http2FrameCodec}.
 */
public class Http2FrameCodecTest {

    // For verifying outbound frames
    private Http2FrameWriter frameWriter;
    private Http2FrameCodec frameCodec;
    private EmbeddedChannel channel;

    // For injecting inbound frames
    private Http2FrameInboundWriter frameInboundWriter;

    private LastInboundHandler inboundHandler;

    private final Http2Headers request = new DefaultHttp2Headers()
            .method(HttpMethod.GET.asciiName()).scheme(HttpScheme.HTTPS.name())
            .authority(new AsciiString("example.org")).path(new AsciiString("/foo"));
    private final Http2Headers response = new DefaultHttp2Headers()
            .status(HttpResponseStatus.OK.codeAsText());

    @BeforeEach
    public void setUp() throws Exception {
        setUp(Http2FrameCodecBuilder.forServer(), new Http2Settings());
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (inboundHandler != null) {
            inboundHandler.finishAndReleaseAll();
            inboundHandler = null;
        }
        if (channel != null) {
            channel.finishAndReleaseAll();
            channel.close();
            channel = null;
        }
    }

    private void setUp(Http2FrameCodecBuilder frameCodecBuilder, Http2Settings initialRemoteSettings) throws Exception {
        setUp(frameCodecBuilder, initialRemoteSettings, true);
    }

    private void setUp(Http2FrameCodecBuilder frameCodecBuilder, Http2Settings initialRemoteSettings, boolean preface)
            throws Exception {
        /*
         * Some tests call this method twice. Once with JUnit's @Before and once directly to pass special settings.
         * This call ensures that in case of two consecutive calls to setUp(), the previous channel is shutdown and
         * ByteBufs are released correctly.
         */
        tearDown();

        frameWriter = Http2TestUtil.mockedFrameWriter();

        frameCodec = frameCodecBuilder.frameWriter(frameWriter).frameLogger(new Http2FrameLogger(LogLevel.TRACE))
                .initialSettings(initialRemoteSettings).build();
        inboundHandler = new LastInboundHandler();

        channel = new EmbeddedChannel();
        frameInboundWriter = new Http2FrameInboundWriter(channel);
        channel.connect(new InetSocketAddress(0));
        channel.pipeline().addLast(frameCodec);
        channel.pipeline().addLast(inboundHandler);
        channel.pipeline().fireChannelActive();

        // Handshake
        verify(frameWriter).writeSettings(eqFrameCodecCtx(), anyHttp2Settings(), anyChannelPromise());
        verifyNoMoreInteractions(frameWriter);

        if (preface) {
            channel.writeInbound(Http2CodecUtil.connectionPrefaceBuf());

            frameInboundWriter.writeInboundSettings(initialRemoteSettings);

            verify(frameWriter).writeSettingsAck(eqFrameCodecCtx(), anyChannelPromise());

            frameInboundWriter.writeInboundSettingsAck();

            Http2SettingsFrame settingsFrame = inboundHandler.readInbound();
            assertNotNull(settingsFrame);
            Http2SettingsAckFrame settingsAckFrame = inboundHandler.readInbound();
            assertNotNull(settingsAckFrame);
        }
    }

    @Test
    public void gracefulShutdownWritesAllDataOfFramesMergedWhileWaitingForTheWindow() throws Exception {
        // Use the real frame writer so that we can see what is written to the channel.
        EmbeddedChannel ch = new EmbeddedChannel(Http2FrameCodecBuilder.forServer().build());
        try {
            Http2FrameInboundWriter inboundWriter = new Http2FrameInboundWriter(ch);
            ch.writeInbound(Http2CodecUtil.connectionPrefaceBuf());
            // The client accepts only 8 bytes per stream until it sends a WINDOW_UPDATE.
            inboundWriter.writeInboundSettings(new Http2Settings().initialWindowSize(8));
            inboundWriter.writeInboundSettingsAck();
            inboundWriter.writeInboundHeaders(3, request, 0, true);
            Http2FrameStream stream = null;
            for (Object msg; (msg = ch.readInbound()) != null;) {
                if (msg instanceof Http2HeadersFrame) {
                    stream = ((Http2HeadersFrame) msg).stream();
                }
                ReferenceCountUtil.release(msg);
            }
            assertNotNull(stream);
            // Used to parse what was written, the handlers are removed once the channel is closed.
            final ChannelHandlerContext readerCtx = ch.pipeline().firstContext();

            // The two DATA frames are merged in the flow controller. Only the first one fits into the window.
            ch.write(new DefaultHttp2HeadersFrame(response).stream(stream));
            ChannelFuture first = ch.write(new DefaultHttp2DataFrame(bb("abcdefgh")).stream(stream));
            ChannelFuture last = ch.writeAndFlush(new DefaultHttp2DataFrame(bb("ijklmnop"), true).stream(stream));
            assertTrue(first.isSuccess());
            assertFalse(last.isDone());

            // Graceful shutdown: the connection must stay open until the stream is done. Don't use
            // EmbeddedChannel.close() as it also cancels the scheduled graceful shutdown timeout and closes.
            ChannelFuture closeFuture = ch.pipeline().close();
            assertFalse(closeFuture.isDone());
            assertTrue(ch.isActive());

            // The client opens the window, so the rest of the data is written and the connection is closed.
            inboundWriter.writeInboundWindowUpdate(3, 8);
            assertTrue(last.isSuccess());
            assertTrue(closeFuture.isDone());

            // Check the END_STREAM DATA frame was flushed to the channel and not dropped by the close.
            final StringBuilder data = new StringBuilder();
            final AtomicBoolean endOfStream = new AtomicBoolean();
            DefaultHttp2FrameReader reader = new DefaultHttp2FrameReader();
            CompositeByteBuf written = Unpooled.compositeBuffer();
            try {
                for (ByteBuf buf; (buf = ch.readOutbound()) != null;) {
                    written.addComponent(true, buf);
                }
                int readable;
                do {
                    readable = written.readableBytes();
                    reader.readFrame(readerCtx, written, new Http2FrameAdapter() {
                        @Override
                        public int onDataRead(ChannelHandlerContext ctx, int streamId, ByteBuf buf, int padding,
                                              boolean endStream) {
                            data.append(buf.toString(CharsetUtil.US_ASCII));
                            endOfStream.compareAndSet(false, endStream);
                            return buf.readableBytes() + padding;
                        }
                    });
                    // Stop if the rest is a truncated frame, the assertions below then fail instead of looping forever.
                } while (written.isReadable() && written.readableBytes() < readable);
            } finally {
                written.release();
                reader.close();
            }
            assertEquals("abcdefghijklmnop", data.toString());
            assertTrue(endOfStream.get());
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    public void stateChanges() throws Exception {
        frameInboundWriter.writeInboundHeaders(1, request, 31, true);

        Http2Stream stream = frameCodec.connection().stream(1);
        assertNotNull(stream);
        assertEquals(State.HALF_CLOSED_REMOTE, stream.state());

        Http2FrameStreamEvent event = inboundHandler.readInboundMessageOrUserEvent();
        assertEquals(State.HALF_CLOSED_REMOTE, event.stream().state());

        Http2StreamFrame inboundFrame = inboundHandler.readInbound();
        Http2FrameStream stream2 = inboundFrame.stream();
        assertNotNull(stream2);
        assertEquals(1, stream2.id());
        assertEquals(inboundFrame, new DefaultHttp2HeadersFrame(request, true, 31).stream(stream2));
        assertNull(inboundHandler.readInbound());

        channel.writeOutbound(new DefaultHttp2HeadersFrame(response, true, 27).stream(stream2));
        verify(frameWriter).writeHeaders(
                eqFrameCodecCtx(), eq(1), eq(response),
                eq(27), eq(true), anyChannelPromise());
        verify(frameWriter, never()).writeRstStream(
                eqFrameCodecCtx(), anyInt(), anyLong(), anyChannelPromise());

        assertEquals(State.CLOSED, stream.state());
        event = inboundHandler.readInboundMessageOrUserEvent();
        assertEquals(State.CLOSED, event.stream().state());

        assertTrue(channel.isActive());
    }

    @Test
    public void headerRequestHeaderResponse() throws Exception {
        frameInboundWriter.writeInboundHeaders(1, request, 31, true);

        Http2Stream stream = frameCodec.connection().stream(1);
        assertNotNull(stream);
        assertEquals(State.HALF_CLOSED_REMOTE, stream.state());

        Http2StreamFrame inboundFrame = inboundHandler.readInbound();
        Http2FrameStream stream2 = inboundFrame.stream();
        assertNotNull(stream2);
        assertEquals(1, stream2.id());
        assertEquals(inboundFrame, new DefaultHttp2HeadersFrame(request, true, 31).stream(stream2));
        assertNull(inboundHandler.readInbound());

        channel.writeOutbound(new DefaultHttp2HeadersFrame(response, true, 27).stream(stream2));
        verify(frameWriter).writeHeaders(
                eqFrameCodecCtx(), eq(1), eq(response),
                eq(27), eq(true), anyChannelPromise());
        verify(frameWriter, never()).writeRstStream(
                eqFrameCodecCtx(), anyInt(), anyLong(), anyChannelPromise());

        assertEquals(State.CLOSED, stream.state());
        assertTrue(channel.isActive());
    }

    @Test
    public void flowControlShouldBeResilientToMissingStreams() throws Http2Exception {
        Http2Connection conn = new DefaultHttp2Connection(true);
        Http2ConnectionEncoder enc = new DefaultHttp2ConnectionEncoder(conn, new DefaultHttp2FrameWriter());
        Http2ConnectionDecoder dec = new DefaultHttp2ConnectionDecoder(conn, enc, new DefaultHttp2FrameReader());
        Http2FrameCodec codec = new Http2FrameCodec(enc, dec, new Http2Settings(), false, true);
        EmbeddedChannel em = new EmbeddedChannel(codec);

        // We call #consumeBytes on a stream id which has not been seen yet to emulate the case
        // where a stream is deregistered which in reality can happen in response to a RST.
        assertFalse(codec.consumeBytes(1, 1));
        assertTrue(em.finishAndReleaseAll());
    }

    @Test
    public void canCreateCustomUnknownFrame() {
        Http2Connection conn = new DefaultHttp2Connection(true);
        Http2ConnectionEncoder enc = new DefaultHttp2ConnectionEncoder(conn, new DefaultHttp2FrameWriter());
        Http2ConnectionDecoder dec = new DefaultHttp2ConnectionDecoder(conn, enc, new DefaultHttp2FrameReader());
        new Http2FrameCodec(enc, dec, new Http2Settings(), false, true) {
            @Override
            protected Http2StreamFrame newHttp2UnknownFrame(byte frameType,
                                                      int streamId,
                                                      Http2Flags flags,
                                                      ByteBuf payload) {
                return super.newHttp2UnknownFrame(frameType, streamId, flags, payload);
            }
        };
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void decompressionWithDelayedConsumption(boolean endStream) throws Exception {
        frameCodec.decoder().frameListener(new DelegatingDecompressorFrameListener(frameCodec.connection(),
                frameCodec.decoder().frameListener(), 0));
        request.set("content-encoding", "snappy");
        frameInboundWriter.writeInboundHeaders(3, request, 0, false);
        Http2HeadersFrame headers = inboundHandler.readInbound();
        Http2Stream stream = frameCodec.connection().stream(3);
        Http2LocalFlowController flow = frameCodec.connection().local().flowController();
        EmbeddedChannel compressor = new EmbeddedChannel(new SnappyFrameEncoder());
        try {
            compressor.writeOutbound(bb("first"));
            frameInboundWriter.writeInboundData(3, compressor.<ByteBuf>readOutbound(), 0, false);
            Http2DataFrame first = inboundHandler.readInbound();
            try {
                assertThat(flow.unconsumedBytes(stream)).isPositive();
                compressor.writeOutbound(bb("second"));
                ByteBuf compressed = compressor.readOutbound();
                try {
                    // Keep the first output outstanding while a later frame only buffers compressed input.
                    int unconsumedBefore = flow.unconsumedBytes(stream);
                    frameInboundWriter.writeInboundData(3, compressed.readRetainedSlice(2), 10, false);
                    assertThat(inboundHandler.<Object>readInbound()).isNull();
                    // "first" is still held, so no credit may be released: 2 bytes of data plus 10 of padding.
                    assertThat(flow.unconsumedBytes(stream)).isEqualTo(unconsumedBefore + 12);
                    frameInboundWriter.writeInboundData(3, compressed.retain(), 3, endStream);
                } finally {
                    compressed.release();
                }
                Http2DataFrame second = inboundHandler.readInbound();
                try {
                    assertThat(first.content().toString(CharsetUtil.US_ASCII)).isEqualTo("first");
                    assertThat(second.content().toString(CharsetUtil.US_ASCII)).isEqualTo("second");
                    channel.writeOutbound(new DefaultHttp2WindowUpdateFrame(first.initialFlowControlledBytes())
                            .stream(headers.stream()));
                    channel.writeOutbound(new DefaultHttp2WindowUpdateFrame(second.initialFlowControlledBytes())
                            .stream(headers.stream()));
                } finally {
                    second.release();
                }
                if (!endStream) {
                    frameInboundWriter.writeInboundData(3, Unpooled.EMPTY_BUFFER, 0, true);
                }
                Http2DataFrame end = inboundHandler.readInbound();
                try {
                    assertThat(end.isEndStream()).isTrue();
                    assertThat(end.content().isReadable()).isFalse();
                } finally {
                    end.release();
                }
                assertThat(flow.unconsumedBytes(stream)).isZero();
                assertThat(flow.unconsumedBytes(frameCodec.connection().connectionStream())).isZero();
                assertThat(inboundHandler.<Object>readInbound()).isNull();
            } finally {
                first.release();
            }
        } finally {
            compressor.finishAndReleaseAll();
        }
    }

    @Test
    public void entityRequestEntityResponse() throws Exception {
        frameInboundWriter.writeInboundHeaders(1, request, 0, false);

        Http2Stream stream = frameCodec.connection().stream(1);
        assertNotNull(stream);
        assertEquals(State.OPEN, stream.state());

        Http2HeadersFrame inboundHeaders = inboundHandler.readInbound();
        Http2FrameStream stream2 = inboundHeaders.stream();
        assertNotNull(stream2);
        assertEquals(1, stream2.id());
        assertEquals(new DefaultHttp2HeadersFrame(request, false).stream(stream2), inboundHeaders);
        assertNull(inboundHandler.readInbound());

        ByteBuf hello = bb("hello");
        frameInboundWriter.writeInboundData(1, hello, 31, true);
        Http2DataFrame inboundData = inboundHandler.readInbound();
        Http2DataFrame expected = new DefaultHttp2DataFrame(bb("hello"), true, 31).stream(stream2);
        assertEqualsAndRelease(expected, inboundData);

        assertNull(inboundHandler.readInbound());

        channel.writeOutbound(new DefaultHttp2HeadersFrame(response, false).stream(stream2));
        verify(frameWriter).writeHeaders(eqFrameCodecCtx(), eq(1), eq(response),
                eq(0), eq(false), anyChannelPromise());

        channel.writeOutbound(new DefaultHttp2DataFrame(bb("world"), true, 27).stream(stream2));
        ArgumentCaptor<ByteBuf> outboundData = ArgumentCaptor.forClass(ByteBuf.class);
        verify(frameWriter).writeData(eqFrameCodecCtx(), eq(1), outboundData.capture(), eq(27),
                                      eq(true), anyChannelPromise());

        ByteBuf bb = bb("world");
        assertEquals(bb, outboundData.getValue());
        assertEquals(1, outboundData.getValue().refCnt());
        bb.release();
        outboundData.getValue().release();

        verify(frameWriter, never()).writeRstStream(eqFrameCodecCtx(), anyInt(), anyLong(), anyChannelPromise());
        assertTrue(channel.isActive());
    }

    private Http2Headers newRequest(CharSequence method) {
        return new DefaultHttp2Headers()
                .method(method).scheme(HttpScheme.HTTPS.name())
                .authority(new AsciiString("example.org")).path(new AsciiString("/foo"));
    }

    // See https://www.rfc-editor.org/rfc/rfc9113.html#section-8.1.1: a response to a HEAD request is defined to
    // have no content, so a non-zero content-length is allowed even though no DATA is received.
    @Test
    public void headResponseAllowsContentLengthDataMismatch() throws Exception {
        headResponseAllowsContentLengthDataMismatch(Http2FrameCodecBuilder.forClient());
    }

    // The HEAD-tracking property must still be found even when the encoder is wrapped, e.g. by
    // StreamBufferingEncoder (enabled via encoderEnforceMaxConcurrentStreams).
    @Test
    public void headResponseAllowsContentLengthDataMismatchWithBufferedStreams() throws Exception {
        headResponseAllowsContentLengthDataMismatch(
                Http2FrameCodecBuilder.forClient().encoderEnforceMaxConcurrentStreams(true));
    }

    private void headResponseAllowsContentLengthDataMismatch(Http2FrameCodecBuilder builder) throws Exception {
        setUp(builder, new Http2Settings(), false);
        // A client does not receive the connection preface bytes, but still needs the server's initial SETTINGS
        // to complete the handshake before any stream traffic can flow.
        frameInboundWriter.writeInboundSettings(new Http2Settings());
        assertNotNull(inboundHandler.readInbound());

        final Http2FrameStream stream = frameCodec.newStream();
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(newRequest(HttpMethod.HEAD.asciiName()), true)
                .stream(stream)).syncUninterruptibly();

        Http2Headers headResponse = new DefaultHttp2Headers()
                .status(HttpResponseStatus.OK.codeAsText())
                .setLong(HttpHeaderNames.CONTENT_LENGTH, 5L);
        frameInboundWriter.writeInboundHeaders(stream.id(), headResponse, 0, false);
        frameInboundWriter.writeInboundData(stream.id(), Unpooled.EMPTY_BUFFER, 0, true);

        Http2HeadersFrame headersFrame = inboundHandler.readInbound();
        assertNotNull(headersFrame);
        assertEquals(headResponse, headersFrame.headers());

        Http2DataFrame dataFrame = inboundHandler.readInbound();
        assertNotNull(dataFrame);
        assertTrue(dataFrame.isEndStream());
        dataFrame.release();
        assertNull(inboundHandler.readInbound());

        inboundHandler.checkException();
        assertTrue(channel.isActive());
    }

    // The response to a HEAD request that was promised by the server is handled the same way as the response to a
    // HEAD request that we sent.
    @Test
    public void pushedHeadResponseAllowsContentLengthDataMismatch() throws Exception {
        setUp(Http2FrameCodecBuilder.forClient(), new Http2Settings(), false);
        frameInboundWriter.writeInboundSettings(new Http2Settings());
        assertNotNull(inboundHandler.readInbound());

        final Http2FrameStream stream = frameCodec.newStream();
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(newRequest(HttpMethod.GET.asciiName()), true)
                .stream(stream)).syncUninterruptibly();

        int pushPromiseId = 2;
        frameInboundWriter.writePushPromise(stream.id(), pushPromiseId, newRequest(HttpMethod.HEAD.asciiName()), 0);
        Http2Headers headResponse = new DefaultHttp2Headers()
                .status(HttpResponseStatus.OK.codeAsText())
                .setLong(HttpHeaderNames.CONTENT_LENGTH, 5L);
        frameInboundWriter.writeInboundHeaders(pushPromiseId, headResponse, 0, false);
        frameInboundWriter.writeInboundData(pushPromiseId, Unpooled.EMPTY_BUFFER, 0, true);

        releaseInbound();
        inboundHandler.checkException();
        assertTrue(channel.isActive());
    }

    // A pushed response to a request that is not HEAD must still be checked.
    @Test
    public void pushedGetResponseContentLengthDataMismatchIsRejected() throws Exception {
        setUp(Http2FrameCodecBuilder.forClient(), new Http2Settings(), false);
        frameInboundWriter.writeInboundSettings(new Http2Settings());
        assertNotNull(inboundHandler.readInbound());

        final Http2FrameStream stream = frameCodec.newStream();
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(newRequest(HttpMethod.GET.asciiName()), true)
                .stream(stream)).syncUninterruptibly();

        int pushPromiseId = 2;
        frameInboundWriter.writePushPromise(stream.id(), pushPromiseId, newRequest(HttpMethod.GET.asciiName()), 0);
        Http2Headers response = new DefaultHttp2Headers()
                .status(HttpResponseStatus.OK.codeAsText())
                .setLong(HttpHeaderNames.CONTENT_LENGTH, 5L);
        frameInboundWriter.writeInboundHeaders(pushPromiseId, response, 0, false);
        frameInboundWriter.writeInboundData(pushPromiseId, Unpooled.EMPTY_BUFFER, 0, true);

        releaseInbound();
        assertThrows(Http2FrameStreamException.class, inboundHandler::checkException);
    }

    // A successful response to CONNECT establishes a tunnel, so its content-length (which must not be sent) means
    // nothing. This must not be treated as a mismatch with the data of the tunnel.
    @Test
    public void connectSuccessResponseContentLengthIsIgnored() throws Exception {
        connectResponse(HttpResponseStatus.OK);
        inboundHandler.checkException();
        assertTrue(channel.isActive());
    }

    @Test
    public void connectErrorResponseContentLengthDataMismatchIsRejected() throws Exception {
        connectResponse(HttpResponseStatus.FORBIDDEN);
        assertThrows(Http2FrameStreamException.class, inboundHandler::checkException);
    }

    private void connectResponse(HttpResponseStatus status) throws Exception {
        setUp(Http2FrameCodecBuilder.forClient(), new Http2Settings(), false);
        frameInboundWriter.writeInboundSettings(new Http2Settings());
        assertNotNull(inboundHandler.readInbound());

        final Http2FrameStream stream = frameCodec.newStream();
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers().method("CONNECT")
                .authority("example.org:443"), false).stream(stream)).syncUninterruptibly();

        Http2Headers response = new DefaultHttp2Headers()
                .status(status.codeAsText())
                .setLong(HttpHeaderNames.CONTENT_LENGTH, 5L);
        frameInboundWriter.writeInboundHeaders(stream.id(), response, 0, false);
        frameInboundWriter.writeInboundData(stream.id(), Unpooled.wrappedBuffer(new byte[2]), 0, true);
        releaseInbound();
    }

    private void releaseInbound() {
        for (;;) {
            Object msg = inboundHandler.readInbound();
            if (msg == null) {
                break;
            }
            ReferenceCountUtil.release(msg);
        }
    }

    // A normal (non-HEAD, non-204/304) response must still be rejected as malformed if its content-length does
    // not match the amount of DATA received, per https://www.rfc-editor.org/rfc/rfc9113.html#section-8.1.1.
    @Test
    public void nonHeadResponseContentLengthDataMismatchIsRejected() throws Exception {
        setUp(Http2FrameCodecBuilder.forClient(), new Http2Settings(), false);
        frameInboundWriter.writeInboundSettings(new Http2Settings());

        final Http2FrameStream stream = frameCodec.newStream();
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(newRequest(HttpMethod.GET.asciiName()), true)
                .stream(stream)).syncUninterruptibly();

        Http2Headers headResponse = new DefaultHttp2Headers()
                .status(HttpResponseStatus.OK.codeAsText())
                .setLong(HttpHeaderNames.CONTENT_LENGTH, 5L);
        frameInboundWriter.writeInboundHeaders(stream.id(), headResponse, 0, false);
        frameInboundWriter.writeInboundData(stream.id(), Unpooled.EMPTY_BUFFER, 0, true);

        Http2FrameStreamException e = assertThrows(Http2FrameStreamException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                inboundHandler.checkException();
            }
        });
        assertInstanceOf(StreamException.class, e.getCause());
        assertEquals(Http2Error.PROTOCOL_ERROR, ((StreamException) e.getCause()).error());
    }

    // 204/304 responses are always defined as having no content, regardless of the request method.
    @Test
    public void noContentStatusResponseAllowsContentLengthDataMismatch() throws Exception {
        setUp(Http2FrameCodecBuilder.forClient(), new Http2Settings(), false);
        frameInboundWriter.writeInboundSettings(new Http2Settings());
        assertNotNull(inboundHandler.readInbound());

        final Http2FrameStream stream = frameCodec.newStream();
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(newRequest(HttpMethod.GET.asciiName()), true)
                .stream(stream)).syncUninterruptibly();

        Http2Headers headResponse = new DefaultHttp2Headers()
                .status(HttpResponseStatus.NO_CONTENT.codeAsText())
                .setLong(HttpHeaderNames.CONTENT_LENGTH, 5L);
        frameInboundWriter.writeInboundHeaders(stream.id(), headResponse, 0, false);
        frameInboundWriter.writeInboundData(stream.id(), Unpooled.EMPTY_BUFFER, 0, true);

        assertNotNull(inboundHandler.readInbound());
        Http2DataFrame dataFrame = inboundHandler.readInbound();
        assertNotNull(dataFrame);
        dataFrame.release();

        inboundHandler.checkException();
    }

    @Test
    public void sendRstStream() throws Exception {
        frameInboundWriter.writeInboundHeaders(3, request, 31, true);

        Http2Stream stream = frameCodec.connection().stream(3);
        assertNotNull(stream);
        assertEquals(State.HALF_CLOSED_REMOTE, stream.state());

        Http2HeadersFrame inboundHeaders = inboundHandler.readInbound();
        assertNotNull(inboundHeaders);
        assertTrue(inboundHeaders.isEndStream());

        Http2FrameStream stream2 = inboundHeaders.stream();
        assertNotNull(stream2);
        assertEquals(3, stream2.id());

        channel.writeOutbound(new DefaultHttp2ResetFrame(314 /* non-standard error */).stream(stream2));
        verify(frameWriter).writeRstStream(eqFrameCodecCtx(), eq(3), eq(314L), anyChannelPromise());
        assertEquals(State.CLOSED, stream.state());
        assertTrue(channel.isActive());
    }

    @Test
    public void validateRequiredPseudoHeadersOptionRejectsMalformedRequest() throws Exception {
        // Verify the builder option is propagated into the decoder end-to-end.
        setUp(Http2FrameCodecBuilder.forServer().validateRequiredPseudoHeaders(true), new Http2Settings());

        Http2Headers malformed = new DefaultHttp2Headers().method(HttpMethod.GET.asciiName());
        frameInboundWriter.writeInboundHeaders(3, malformed, 31, false);

        // The malformed request (no :scheme/:path) must be rejected with a PROTOCOL_ERROR stream error.
        Http2FrameStreamException e = assertThrows(Http2FrameStreamException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                inboundHandler.checkException();
            }
        });
        assertEquals(Http2Error.PROTOCOL_ERROR, e.error());
        // It must not be delivered as a HEADERS frame.
        Object msg;
        while ((msg = inboundHandler.readInboundMessageOrUserEvent()) != null) {
            assertFalse(msg instanceof Http2HeadersFrame);
            ReferenceCountUtil.release(msg);
        }
    }

    @Test
    public void receiveRstStream() throws Exception {
        frameInboundWriter.writeInboundHeaders(3, request, 31, false);

        Http2Stream stream = frameCodec.connection().stream(3);
        assertNotNull(stream);
        assertEquals(State.OPEN, stream.state());

        Http2HeadersFrame expectedHeaders = new DefaultHttp2HeadersFrame(request, false, 31);
        Http2HeadersFrame actualHeaders = inboundHandler.readInbound();
        assertEquals(expectedHeaders.stream(actualHeaders.stream()), actualHeaders);

        frameInboundWriter.writeInboundRstStream(3, NO_ERROR.code());

        Http2ResetFrame expectedRst = new DefaultHttp2ResetFrame(NO_ERROR).stream(actualHeaders.stream());
        Http2ResetFrame actualRst = inboundHandler.readInbound();
        assertEquals(expectedRst, actualRst);

        assertNull(inboundHandler.readInbound());
    }

    @Test
    public void sendGoAway() throws Exception {
        frameInboundWriter.writeInboundHeaders(3, request, 31, false);
        Http2Stream stream = frameCodec.connection().stream(3);
        assertNotNull(stream);
        assertEquals(State.OPEN, stream.state());

        ByteBuf debugData = bb("debug");
        ByteBuf expected = debugData.copy();

        Http2GoAwayFrame goAwayFrame = new DefaultHttp2GoAwayFrame(NO_ERROR.code(),
                debugData.retainedDuplicate());
        goAwayFrame.setExtraStreamIds(2);

        channel.writeOutbound(goAwayFrame);
        verify(frameWriter).writeGoAway(eqFrameCodecCtx(), eq(7),
                eq(NO_ERROR.code()), eq(expected), anyChannelPromise());
        assertEquals(State.OPEN, stream.state());
        assertTrue(channel.isActive());
        expected.release();
        debugData.release();
    }

    @Test
    public void receiveGoaway() throws Exception {
        ByteBuf debugData = bb("foo");
        frameInboundWriter.writeInboundGoAway(2, NO_ERROR.code(), debugData);
        Http2GoAwayFrame expectedFrame = new DefaultHttp2GoAwayFrame(2, NO_ERROR.code(), bb("foo"));
        Http2GoAwayFrame actualFrame = inboundHandler.readInbound();

        assertEqualsAndRelease(expectedFrame, actualFrame);

        assertNull(inboundHandler.readInbound());
    }

    @Test
    public void unknownFrameTypeShouldThrowAndBeReleased() throws Exception {
        class UnknownHttp2Frame extends AbstractReferenceCounted implements Http2Frame {
            @Override
            public String name() {
                return "UNKNOWN";
            }

            @Override
            protected void deallocate() {
            }

            @Override
            public ReferenceCounted touch(Object hint) {
                return this;
            }
        }

        UnknownHttp2Frame frame = new UnknownHttp2Frame();
        assertEquals(1, frame.refCnt());

        ChannelFuture f = channel.write(frame);
        f.await();
        assertTrue(f.isDone());
        assertFalse(f.isSuccess());
        assertInstanceOf(UnsupportedMessageTypeException.class, f.cause());
        assertEquals(0, frame.refCnt());
    }

    @Test
    public void unknownFrameTypeOnConnectionStream() throws Exception {
        // handle the case where unknown frames are sent before a stream is created,
        // for example: HTTP/2 GREASE testing
        ByteBuf debugData = bb("debug");
        frameInboundWriter.writeInboundFrame((byte) 0xb, 0, new Http2Flags(), debugData);
        channel.flush();

        assertEquals(0, debugData.refCnt());
        assertTrue(channel.isActive());
    }

    @Test
    public void unknownFrameOnMissingStream() throws Exception {
        ByteBuf debugData = bb("debug");
        frameInboundWriter.writeInboundFrame((byte) 0xb, 101, new Http2Flags(), debugData);
        channel.flush();

        assertEquals(0, debugData.refCnt());
        assertTrue(channel.isActive());
    }

    @Test
    public void unknownFrameOnMissingStreamFirstPacket() throws Exception {
        setUp(Http2FrameCodecBuilder.forClient(), new Http2Settings(), false);

        // SETTINGS and UNKNOWN must come in on the same packet to trigger the bug
        channel.pipeline().addFirst("combine", new ChannelInboundHandlerAdapter() {
            CompositeByteBuf accumulate;

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                if (accumulate == null) {
                    accumulate = ctx.alloc().compositeBuffer();
                }
                accumulate.addComponent(true, (ByteBuf) msg);
            }

            @Override
            public void handlerRemoved(ChannelHandlerContext ctx) {
                if (accumulate != null) {
                    ctx.fireChannelRead(accumulate);
                    ctx.fireChannelReadComplete();
                }
            }
        });

        frameInboundWriter.writeInboundSettings(new Http2Settings());

        ByteBuf debugData = bb("debug");
        frameInboundWriter.writeInboundFrame((byte) 0xb, 101, new Http2Flags(), debugData);

        channel.pipeline().remove("combine");
        channel.flushInbound();

        assertEquals(0, debugData.refCnt());
        assertTrue(channel.isActive());
    }

    @Test
    public void goAwayLastStreamIdOverflowed() throws Exception {
        frameInboundWriter.writeInboundHeaders(5, request, 31, false);

        Http2Stream stream = frameCodec.connection().stream(5);
        assertNotNull(stream);
        assertEquals(State.OPEN, stream.state());

        ByteBuf debugData = bb("debug");
        Http2GoAwayFrame goAwayFrame = new DefaultHttp2GoAwayFrame(NO_ERROR.code(),
                debugData.retainedDuplicate());
        goAwayFrame.setExtraStreamIds(Integer.MAX_VALUE);

        channel.writeOutbound(goAwayFrame);
        // When the last stream id computation overflows, the last stream id should just be set to 2^31 - 1.
        verify(frameWriter).writeGoAway(eqFrameCodecCtx(), eq(Integer.MAX_VALUE),
                eq(NO_ERROR.code()), eq(debugData), anyChannelPromise());
        debugData.release();
        assertEquals(State.OPEN, stream.state());
        assertTrue(channel.isActive());
    }

    @Test
    public void streamErrorShouldFireExceptionForInbound() throws Exception {
        frameInboundWriter.writeInboundHeaders(3, request, 31, false);

        Http2Stream stream = frameCodec.connection().stream(3);
        assertNotNull(stream);

        StreamException streamEx = new StreamException(3, Http2Error.INTERNAL_ERROR, "foo");
        channel.pipeline().fireExceptionCaught(streamEx);

        Http2FrameStreamEvent event = inboundHandler.readInboundMessageOrUserEvent();
        assertEquals(Http2FrameStreamEvent.Type.State, event.type());
        assertEquals(State.OPEN, event.stream().state());
        Http2HeadersFrame headersFrame = inboundHandler.readInboundMessageOrUserEvent();
        assertNotNull(headersFrame);

        Http2FrameStreamException e = assertThrows(Http2FrameStreamException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                inboundHandler.checkException();
            }
        });
        assertEquals(streamEx, e.getCause());

        assertNull(inboundHandler.readInboundMessageOrUserEvent());
    }

    @Test
    public void streamErrorShouldNotFireExceptionForOutbound() throws Exception {
        frameInboundWriter.writeInboundHeaders(3, request, 31, false);

        Http2Stream stream = frameCodec.connection().stream(3);
        assertNotNull(stream);

        StreamException streamEx = new StreamException(3, Http2Error.INTERNAL_ERROR, "foo");
        frameCodec.onError(frameCodec.ctx, true, streamEx);

        Http2FrameStreamEvent event = inboundHandler.readInboundMessageOrUserEvent();
        assertEquals(Http2FrameStreamEvent.Type.State, event.type());
        assertEquals(State.OPEN, event.stream().state());
        Http2HeadersFrame headersFrame = inboundHandler.readInboundMessageOrUserEvent();
        assertNotNull(headersFrame);

        // No exception expected
        inboundHandler.checkException();

        assertNull(inboundHandler.readInboundMessageOrUserEvent());
    }

    @Test
    public void windowUpdateFrameDecrementsConsumedBytes() throws Exception {
        frameInboundWriter.writeInboundHeaders(3, request, 31, false);

        Http2Connection connection = frameCodec.connection();
        Http2Stream stream = connection.stream(3);
        assertNotNull(stream);

        ByteBuf data = Unpooled.buffer(100).writeZero(100);
        frameInboundWriter.writeInboundData(3, data, 0, false);

        Http2HeadersFrame inboundHeaders = inboundHandler.readInbound();
        assertNotNull(inboundHeaders);
        assertNotNull(inboundHeaders.stream());

        Http2FrameStream stream2 = inboundHeaders.stream();

        int before = connection.local().flowController().unconsumedBytes(stream);
        ChannelFuture f = channel.write(new DefaultHttp2WindowUpdateFrame(100).stream(stream2));
        int after = connection.local().flowController().unconsumedBytes(stream);
        assertEquals(100, before - after);
        assertTrue(f.isSuccess());
    }

    @Test
    public void windowUpdateMayFail() throws Exception {
        frameInboundWriter.writeInboundHeaders(3, request, 31, false);
        Http2Connection connection = frameCodec.connection();
        Http2Stream stream = connection.stream(3);
        assertNotNull(stream);

        Http2HeadersFrame inboundHeaders = inboundHandler.readInbound();
        assertNotNull(inboundHeaders);

        Http2FrameStream stream2 = inboundHeaders.stream();

        // Fails, cause trying to return too many bytes to the flow controller
        ChannelFuture f = channel.write(new DefaultHttp2WindowUpdateFrame(100).stream(stream2));
        assertTrue(f.isDone());
        assertFalse(f.isSuccess());
        assertInstanceOf(Http2Exception.class, f.cause());
    }

    @Test
    public void inboundWindowUpdateShouldBeForwarded() throws Exception {
        frameInboundWriter.writeInboundHeaders(3, request, 31, false);
        frameInboundWriter.writeInboundWindowUpdate(3, 100);
        // Connection-level window update
        frameInboundWriter.writeInboundWindowUpdate(0, 100);

        Http2HeadersFrame headersFrame = inboundHandler.readInbound();
        assertNotNull(headersFrame);

        Http2WindowUpdateFrame windowUpdateFrame = inboundHandler.readInbound();
        assertNotNull(windowUpdateFrame);
        assertEquals(3, windowUpdateFrame.stream().id());
        assertEquals(100, windowUpdateFrame.windowSizeIncrement());

        // Window update for the connection should not be forwarded.
        assertNull(inboundHandler.readInbound());
    }

    @Test
    public void streamZeroWindowUpdateIncrementsConnectionWindow() throws Http2Exception {
        Http2Connection connection = frameCodec.connection();
        Http2LocalFlowController localFlow = connection.local().flowController();
        int initialWindowSizeBefore = localFlow.initialWindowSize();
        Http2Stream connectionStream = connection.connectionStream();
        int connectionWindowSizeBefore = localFlow.windowSize(connectionStream);
        // We only replenish the flow control window after the amount consumed drops below the following threshold.
        // We make the threshold very "high" so that window updates will be sent when the delta is relatively small.
        ((DefaultHttp2LocalFlowController) localFlow).windowUpdateRatio(connectionStream, .999f);

        int windowUpdate = 1024;

        channel.write(new DefaultHttp2WindowUpdateFrame(windowUpdate));

        // The initial window size is only changed by Http2Settings, so it shouldn't change.
        assertEquals(initialWindowSizeBefore, localFlow.initialWindowSize());
        // The connection window should be increased by the delta amount.
        assertEquals(connectionWindowSizeBefore + windowUpdate, localFlow.windowSize(connectionStream));
    }

    @Test
    public void windowUpdateDoesNotOverflowConnectionWindow() {
        Http2Connection connection = frameCodec.connection();
        Http2LocalFlowController localFlow = connection.local().flowController();
        int initialWindowSizeBefore = localFlow.initialWindowSize();

        channel.write(new DefaultHttp2WindowUpdateFrame(Integer.MAX_VALUE));

        // The initial window size is only changed by Http2Settings, so it shouldn't change.
        assertEquals(initialWindowSizeBefore, localFlow.initialWindowSize());
        // The connection window should be increased by the delta amount.
        assertEquals(Integer.MAX_VALUE, localFlow.windowSize(connection.connectionStream()));
    }

    @Test
    public void writeUnknownFrame() {
        final Http2FrameStream stream = frameCodec.newStream();

        ByteBuf buffer = Unpooled.buffer().writeByte(1);
        DefaultHttp2UnknownFrame unknownFrame = new DefaultHttp2UnknownFrame(
                (byte) 20, new Http2Flags().ack(true), buffer);
        unknownFrame.stream(stream);
        channel.write(unknownFrame);

        verify(frameWriter).writeFrame(eqFrameCodecCtx(), eq(unknownFrame.frameType()),
                eq(unknownFrame.stream().id()), eq(unknownFrame.flags()), eq(buffer), any(ChannelPromise.class));
    }

    @Test
    public void sendSettingsFrame() {
        Http2Settings settings = new Http2Settings();
        channel.write(new DefaultHttp2SettingsFrame(settings));

        verify(frameWriter).writeSettings(eqFrameCodecCtx(), same(settings), any(ChannelPromise.class));
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void newOutboundStream() {
        final Http2FrameStream stream = frameCodec.newStream();

        assertNotNull(stream);
        assertFalse(isStreamIdValid(stream.id()));

        final Promise<Void> listenerExecuted = new DefaultPromise<Void>(GlobalEventExecutor.INSTANCE);

        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers(), false).stream(stream))
               .addListener(future -> {
                   assertTrue(future.isSuccess());
                   assertTrue(isStreamIdValid(stream.id()));
                   listenerExecuted.setSuccess(null);
               });
        ByteBuf data = Unpooled.buffer().writeZero(100);
        ChannelFuture f = channel.writeAndFlush(new DefaultHttp2DataFrame(data).stream(stream));
        assertTrue(f.isSuccess());

        listenerExecuted.syncUninterruptibly();
        assertTrue(listenerExecuted.isSuccess());
    }

    @Test
    public void newOutboundStreamsShouldBeBuffered() throws Exception {
        setUp(Http2FrameCodecBuilder.forServer().encoderEnforceMaxConcurrentStreams(true),
              new Http2Settings().maxConcurrentStreams(1));

        Http2FrameStream stream1 = frameCodec.newStream();
        Http2FrameStream stream2 = frameCodec.newStream();

        ChannelPromise promise1 = channel.newPromise();
        ChannelPromise promise2 = channel.newPromise();

        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(stream1), promise1);
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(stream2), promise2);

        assertTrue(isStreamIdValid(stream1.id()));
        channel.runPendingTasks();
        assertTrue(isStreamIdValid(stream2.id()));

        assertTrue(promise1.syncUninterruptibly().isSuccess());
        assertFalse(promise2.isDone());

        // Increase concurrent streams limit to 2
        frameInboundWriter.writeInboundSettings(new Http2Settings().maxConcurrentStreams(2));

        channel.flush();

        assertTrue(promise2.syncUninterruptibly().isSuccess());
    }

    @Test
    public void multipleNewOutboundStreamsShouldBeBuffered() throws Exception {
        // We use a limit of 1 and then increase it step by step.
        setUp(Http2FrameCodecBuilder.forServer().encoderEnforceMaxConcurrentStreams(true),
                new Http2Settings().maxConcurrentStreams(1));

        Http2FrameStream stream1 = frameCodec.newStream();
        Http2FrameStream stream2 = frameCodec.newStream();
        Http2FrameStream stream3 = frameCodec.newStream();

        ChannelPromise promise1 = channel.newPromise();
        ChannelPromise promise2 = channel.newPromise();
        ChannelPromise promise3 = channel.newPromise();

        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(stream1), promise1);
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(stream2), promise2);
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(stream3), promise3);

        assertTrue(isStreamIdValid(stream1.id()));
        channel.runPendingTasks();
        assertTrue(isStreamIdValid(stream2.id()));

        assertTrue(promise1.syncUninterruptibly().isSuccess());
        assertFalse(promise2.isDone());
        assertFalse(promise3.isDone());

        // Increase concurrent streams limit to 2
        frameInboundWriter.writeInboundSettings(new Http2Settings().maxConcurrentStreams(2));
        channel.flush();

        // As we increased the limit to 2 we should have also succeed the second frame.
        assertTrue(promise2.syncUninterruptibly().isSuccess());
        assertFalse(promise3.isDone());

        frameInboundWriter.writeInboundSettings(new Http2Settings().maxConcurrentStreams(3));
        channel.flush();

        // With the max streams of 3 all streams should be succeed now.
        assertTrue(promise3.syncUninterruptibly().isSuccess());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void doNotLeakOnFailedInitializationForChannels() throws Exception {
        setUp(Http2FrameCodecBuilder.forServer(), new Http2Settings().maxConcurrentStreams(2));

        Http2FrameStream stream1 = frameCodec.newStream();
        Http2FrameStream stream2 = frameCodec.newStream();

        ChannelPromise stream1HeaderPromise = channel.newPromise();
        ChannelPromise stream2HeaderPromise = channel.newPromise();

        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(stream1),
                              stream1HeaderPromise);
        channel.runPendingTasks();

        frameInboundWriter.writeInboundGoAway(stream1.id(), 0L, Unpooled.EMPTY_BUFFER);

        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(stream2),
                              stream2HeaderPromise);
        channel.runPendingTasks();

        assertTrue(stream1HeaderPromise.syncUninterruptibly().isSuccess());
        assertTrue(stream2HeaderPromise.isDone());

        assertEquals(0, frameCodec.numInitializingStreams());
        assertFalse(channel.finishAndReleaseAll());
    }

    @ParameterizedTest
    @ValueSource(longs = { 30000, -1 })
    public void gracefulShutdownCompletesWhenBufferedStreamIsWrittenAndClosed(long gracefulShutdownTimeoutMillis)
            throws Exception {
        setUpWithBufferedStreams(gracefulShutdownTimeoutMillis);
        Http2FrameStream stream = frameCodec.newStream();
        ChannelFuture headersFuture = writeBufferedHeaders(stream);
        ChannelFuture closeFuture = startGracefulShutdown();

        // The remote peer now allows one stream, so the buffered stream is created and its HEADERS are written.
        frameInboundWriter.writeInboundSettings(new Http2Settings().maxConcurrentStreams(1));
        channel.runPendingTasks();

        assertTrue(headersFuture.isSuccess());
        assertEquals(1, frameCodec.connection().numActiveStreams());
        assertFalse(closeFuture.isDone(), "close() must wait for the stream that is now active");

        frameInboundWriter.writeInboundRstStream(stream.id(), Http2Error.CANCEL.code());
        channel.runPendingTasks();

        assertEquals(0, frameCodec.connection().numActiveStreams());
        assertTrue(closeFuture.isSuccess(), "close() must complete once the last stream is closed");
        assertFalse(channel.isOpen());
    }

    @ParameterizedTest
    @ValueSource(longs = { 30000, -1 })
    public void gracefulShutdownCompletesWhenGoAwayFailsBufferedStream(long gracefulShutdownTimeoutMillis)
            throws Exception {
        setUpWithBufferedStreams(gracefulShutdownTimeoutMillis);
        ChannelFuture headersFuture = writeBufferedHeaders(frameCodec.newStream());
        ChannelFuture closeFuture = startGracefulShutdown();

        // The remote peer shuts down without having seen the buffered stream, so the stream is never created.
        // The GOAWAY is written as a single buffer, as the channel is closed while it is read.
        channel.writeInbound(Unpooled.wrappedBuffer(new byte[] {
                0, 0, 8, // length
                7, // type: GOAWAY
                0, // flags
                0, 0, 0, 0, // stream id
                0, 0, 0, 0, // last stream id
                0, 0, 0, 0 // error code: NO_ERROR
        }));
        channel.runPendingTasks();

        assertInstanceOf(StreamBufferingEncoder.Http2GoAwayException.class, headersFuture.cause());
        assertTrue(closeFuture.isSuccess(), "close() must complete once no stream is buffered anymore");
        assertFalse(channel.isOpen());
    }

    @ParameterizedTest
    @ValueSource(longs = { 30000, -1 })
    public void gracefulShutdownCompletesWhenChannelCloseFailsBufferedStream(long gracefulShutdownTimeoutMillis)
            throws Exception {
        setUpWithBufferedStreams(gracefulShutdownTimeoutMillis);
        ChannelFuture headersFuture = writeBufferedHeaders(frameCodec.newStream());
        ChannelFuture closeFuture = startGracefulShutdown();

        // The connection is lost while the graceful shutdown waits for the buffered stream.
        channel.unsafe().close(channel.voidPromise());
        channel.runPendingTasks();

        assertInstanceOf(StreamBufferingEncoder.Http2ChannelClosedException.class, headersFuture.cause());
        assertFalse(channel.isOpen());
        assertTrue(closeFuture.isSuccess(), "close() must complete once the channel is closed");
    }

    @Test
    public void gracefulShutdownCompletesWhenPendingPushPromiseIsWritten() throws Exception {
        setUp(Http2FrameCodecBuilder.forServer().gracefulShutdownTimeoutMillis(30000), new Http2Settings());
        channel.freezeTime();

        // Keep the PUSH_PROMISE write pending, so the new stream is counted as buffered.
        final AtomicReference<ChannelPromise> pushPromisePromise = new AtomicReference<>();
        when(frameWriter.writePushPromise(any(ChannelHandlerContext.class), anyInt(), anyInt(), any(Http2Headers.class),
                anyInt(), anyChannelPromise())).thenAnswer(invocation -> {
            ChannelPromise promise = invocation.getArgument(5);
            pushPromisePromise.set(promise);
            return promise;
        });

        frameInboundWriter.writeInboundHeaders(1, request, 0, true);
        Http2HeadersFrame requestFrame = inboundHandler.readInbound();
        assertNotNull(requestFrame);

        ChannelFuture pushFuture = channel.writeAndFlush(new DefaultHttp2PushPromiseFrame(response)
                .pushStream(frameCodec.newStream()).stream(requestFrame.stream()));
        assertFalse(pushFuture.isDone());
        assertNotNull(pushPromisePromise.get());

        // Complete the request, so that only the pending PUSH_PROMISE keeps the graceful shutdown from completing.
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(response, true).stream(requestFrame.stream()));
        assertEquals(0, frameCodec.connection().numActiveStreams());
        ChannelFuture closeFuture = startGracefulShutdown();

        // The reserved push stream is not active, so nothing but the completed write can finish the graceful shutdown.
        pushPromisePromise.get().setSuccess();
        channel.runPendingTasks();

        assertTrue(pushFuture.isSuccess());
        assertTrue(closeFuture.isSuccess(), "close() must complete once no stream is buffered anymore");
        assertFalse(channel.isOpen());
    }

    private void setUpWithBufferedStreams(long gracefulShutdownTimeoutMillis) throws Exception {
        // The remote peer does not allow any stream yet, so new outbound streams are buffered.
        setUp(Http2FrameCodecBuilder.forServer().encoderEnforceMaxConcurrentStreams(true)
                        .gracefulShutdownTimeoutMillis(gracefulShutdownTimeoutMillis),
                new Http2Settings().maxConcurrentStreams(0));
        // The graceful shutdown timeout must not elapse during the test.
        channel.freezeTime();
    }

    private ChannelFuture writeBufferedHeaders(Http2FrameStream stream) {
        ChannelFuture headersFuture = channel.writeAndFlush(
                new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(stream));
        assertFalse(headersFuture.isDone());
        assertEquals(0, frameCodec.connection().numActiveStreams());
        return headersFuture;
    }

    private ChannelFuture startGracefulShutdown() {
        // Close via the pipeline: EmbeddedChannel.close() would cancel the graceful shutdown timeout task.
        ChannelFuture closeFuture = channel.pipeline().close();
        assertFalse(closeFuture.isDone(), "close() must wait for the buffered stream");
        return closeFuture;
    }

    @Test
    public void streamIdentifiersExhausted() throws Http2Exception {
        int maxServerStreamId = Integer.MAX_VALUE - 1;

        assertNotNull(frameCodec.connection().local().createStream(maxServerStreamId, false));

        Http2FrameStream stream = frameCodec.newStream();
        assertNotNull(stream);

        ChannelPromise writePromise = channel.newPromise();
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(stream), writePromise);

        Http2GoAwayFrame goAwayFrame = inboundHandler.readInbound();
        assertNotNull(goAwayFrame);
        assertEquals(NO_ERROR.code(), goAwayFrame.errorCode());
        assertEquals(Integer.MAX_VALUE, goAwayFrame.lastStreamId());
        goAwayFrame.release();
        assertInstanceOf(Http2NoMoreStreamIdsException.class, writePromise.cause());
    }

    @Test
    public void receivePing() throws Http2Exception {
        frameInboundWriter.writeInboundPing(false, 12345L);

        Http2PingFrame pingFrame = inboundHandler.readInbound();
        assertNotNull(pingFrame);

        assertEquals(12345, pingFrame.content());
        assertFalse(pingFrame.ack());
    }

    @Test
    public void sendPing() {
        channel.writeAndFlush(new DefaultHttp2PingFrame(12345));

        verify(frameWriter).writePing(eqFrameCodecCtx(), eq(false), eq(12345L), anyChannelPromise());
    }

    @Test
    public void receiveSettings() throws Http2Exception {
        Http2Settings settings = new Http2Settings().maxConcurrentStreams(1);
        frameInboundWriter.writeInboundSettings(settings);

        Http2SettingsFrame settingsFrame = inboundHandler.readInbound();
        assertNotNull(settingsFrame);
        assertEquals(settings, settingsFrame.settings());
    }

    @Test
    public void sendSettings() {
        Http2Settings settings = new Http2Settings().maxConcurrentStreams(1);
        channel.writeAndFlush(new DefaultHttp2SettingsFrame(settings));

        verify(frameWriter).writeSettings(eqFrameCodecCtx(), eq(settings), anyChannelPromise());
    }

    @Test
    public void iterateActiveStreams() throws Exception {
        setUp(Http2FrameCodecBuilder.forServer().encoderEnforceMaxConcurrentStreams(true),
              new Http2Settings().maxConcurrentStreams(1));

        frameInboundWriter.writeInboundHeaders(3, request, 0, false);

        Http2HeadersFrame headersFrame = inboundHandler.readInbound();
        assertNotNull(headersFrame);

        Http2FrameStream activeInbond = headersFrame.stream();

        Http2FrameStream activeOutbound = frameCodec.newStream();
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(activeOutbound));

        Http2FrameStream bufferedOutbound = frameCodec.newStream();
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(bufferedOutbound));

        @SuppressWarnings("unused")
        Http2FrameStream idleStream = frameCodec.newStream();

        final Set<Http2FrameStream> activeStreams = new HashSet<Http2FrameStream>();
        frameCodec.forEachActiveStream(new Http2FrameStreamVisitor() {
            @Override
            public boolean visit(Http2FrameStream stream) {
                activeStreams.add(stream);
                return true;
            }
        });

        assertEquals(2, activeStreams.size());

        Set<Http2FrameStream> expectedStreams = new HashSet<Http2FrameStream>();
        expectedStreams.add(activeInbond);
        expectedStreams.add(activeOutbound);
        assertEquals(expectedStreams, activeStreams);
    }

    @Test
    public void autoAckPingTrue() throws Exception {
        setUp(Http2FrameCodecBuilder.forServer().autoAckPingFrame(true), new Http2Settings());
        frameInboundWriter.writeInboundPing(false, 8);
        Http2PingFrame frame = inboundHandler.readInbound();
        assertFalse(frame.ack());
        assertEquals(8, frame.content());
        verify(frameWriter).writePing(eqFrameCodecCtx(), eq(true), eq(8L), anyChannelPromise());
    }

    @Test
    public void autoAckPingFalse() throws Exception {
        setUp(Http2FrameCodecBuilder.forServer().autoAckPingFrame(false), new Http2Settings());
        frameInboundWriter.writeInboundPing(false, 8);
        verify(frameWriter, never()).writePing(eqFrameCodecCtx(), eq(true), eq(8L), anyChannelPromise());
        Http2PingFrame frame = inboundHandler.readInbound();
        assertFalse(frame.ack());
        assertEquals(8, frame.content());

        // Now ack the frame manually.
        channel.writeAndFlush(new DefaultHttp2PingFrame(8, true));
        verify(frameWriter).writePing(eqFrameCodecCtx(), eq(true), eq(8L), anyChannelPromise());
    }

    @Test
    public void streamShouldBeOpenInListener() {
        final Http2FrameStream stream2 = frameCodec.newStream();
        assertEquals(State.IDLE, stream2.state());

        final AtomicBoolean listenerExecuted = new AtomicBoolean();
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(stream2))
                .addListener(future -> {
                    assertTrue(future.isSuccess());
                    assertEquals(State.OPEN, stream2.state());
                    listenerExecuted.set(true);
                });

        assertTrue(listenerExecuted.get());
    }

    @Test
    public void writeHeadersVoidPromise() {
        final Http2FrameStream stream = frameCodec.newStream();
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(new DefaultHttp2Headers()).stream(stream),
                channel.voidPromise());
    }

    @Test
    public void upgradeEventNoRefCntError() throws Exception {
        frameInboundWriter.writeInboundHeaders(Http2CodecUtil.HTTP_UPGRADE_STREAM_ID, request, 31, false);
        // Using reflect as the constructor is package-private and the class is final.
        Constructor<UpgradeEvent> constructor =
                UpgradeEvent.class.getDeclaredConstructor(CharSequence.class, FullHttpRequest.class);

        // Check if we could make it accessible which may fail on java9.
        Assumptions.assumeTrue(ReflectionUtil.trySetAccessible(constructor, true) == null);

        HttpServerUpgradeHandler.UpgradeEvent upgradeEvent = constructor.newInstance(
                "HTTP/2", new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/"));
        channel.pipeline().fireUserEventTriggered(upgradeEvent);
        assertEquals(1, upgradeEvent.refCnt());
    }

    @Test
    public void upgradeWithoutFlowControlling() throws Exception {
        channel.pipeline().addAfter(frameCodec.ctx.name(), null, new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(final ChannelHandlerContext ctx, Object msg) throws Exception {
                if (msg instanceof Http2DataFrame) {
                    // Simulate consuming the frame and update the flow-controller.
                    Http2DataFrame data = (Http2DataFrame) msg;
                    ctx.writeAndFlush(new DefaultHttp2WindowUpdateFrame(data.initialFlowControlledBytes())
                            .stream(data.stream())).addListener(future -> {
                                Throwable cause = future.cause();
                                if (cause != null) {
                                    ctx.fireExceptionCaught(cause);
                                }
                            });
                }
                ReferenceCountUtil.release(msg);
            }
        });

        frameInboundWriter.writeInboundHeaders(Http2CodecUtil.HTTP_UPGRADE_STREAM_ID, request, 31, false);

        // Using reflect as the constructor is package-private and the class is final.
        Constructor<UpgradeEvent> constructor =
                UpgradeEvent.class.getDeclaredConstructor(CharSequence.class, FullHttpRequest.class);

        // Check if we could make it accessible which may fail on java9.
        Assumptions.assumeTrue(ReflectionUtil.trySetAccessible(constructor, true) == null);

        String longString = new String(new char[70000]).replace("\0", "*");
        DefaultFullHttpRequest request =
            new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "/", bb(longString));

        HttpServerUpgradeHandler.UpgradeEvent upgradeEvent = constructor.newInstance(
            "HTTP/2", request);
        channel.pipeline().fireUserEventTriggered(upgradeEvent);
    }

    @Test
    public void priorityForNonExistingStream() {
        writeHeaderAndAssert(1);

        frameInboundWriter.writeInboundPriority(3, 1, (short) 31, true);
    }

    @Test
    public void priorityForExistingStream() {
        writeHeaderAndAssert(1);
        writeHeaderAndAssert(3);
        frameInboundWriter.writeInboundPriority(3, 1, (short) 31, true);

        assertInboundStreamFrame(3, new DefaultHttp2PriorityFrame(1, (short) 31, true));
    }

    private void writeHeaderAndAssert(int streamId) {
        frameInboundWriter.writeInboundHeaders(streamId, request, 31, false);

        Http2Stream stream = frameCodec.connection().stream(streamId);
        assertNotNull(stream);
        assertEquals(State.OPEN, stream.state());

        assertInboundStreamFrame(streamId, new DefaultHttp2HeadersFrame(request, false, 31));
    }

    private void assertInboundStreamFrame(int expectedId, Http2StreamFrame streamFrame) {
        Http2StreamFrame inboundFrame = inboundHandler.readInbound();
        Http2FrameStream stream2 = inboundFrame.stream();
        assertNotNull(stream2);
        assertEquals(expectedId, stream2.id());
        assertEquals(inboundFrame, streamFrame.stream(stream2));
    }

    private ChannelHandlerContext eqFrameCodecCtx() {
        return eq(frameCodec.ctx);
    }

    @Test
    public void invalidPayloadLength() throws Exception {
        frameInboundWriter.writeInboundSettings(new Http2Settings());
        channel.writeInbound(Unpooled.wrappedBuffer(new byte[]{
                0, 0, 4, // length
                0, // type: DATA
                9, // flags: PADDED, END_STREAM
                1, 0, 0, 0, // stream id
                4, // pad length
                0, 0, 0 // not enough space for padding
        }));
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                inboundHandler.checkException();
            }
        });
    }
}
