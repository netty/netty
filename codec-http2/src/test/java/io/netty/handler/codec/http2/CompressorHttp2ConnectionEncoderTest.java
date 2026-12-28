/*
 * Copyright 2026 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License, version 2.0 (the
 * "License"); you may not use this file except in compliance with the License. You may obtain a
 * copy of the License at:
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed
 * on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for
 * the specific language governing permissions and limitations under the License.
 */
package io.netty.handler.codec.http2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import static io.netty.handler.codec.http.HttpHeaderNames.CONTENT_ENCODING;
import static io.netty.handler.codec.http.HttpHeaderValues.GZIP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class CompressorHttp2ConnectionEncoderTest {
    private static final int STREAM_ID = 3;

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void compressorIsClosedWhenHeadersWriteDoesNotCreateStream(boolean hasPriority) {
        Http2Connection connection = new DefaultHttp2Connection(false);
        DefaultHttp2ConnectionEncoder delegate = newDelegate(connection, mock(Http2FrameWriter.class));
        TestCompressorHttp2ConnectionEncoder encoder = new TestCompressorHttp2ConnectionEncoder(delegate);
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        ChannelPromise promise = newPromise();

        writeHeaders(encoder, ctx, 2, promise, hasPriority);

        assertTrue(promise.isDone());
        assertFalse(promise.isSuccess());
        assertNull(connection.stream(2));
        assertClosed(encoder.compressor);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void compressorIsClosedWhenDelegateThrows(boolean hasPriority) {
        RuntimeException cause = new RuntimeException("write failed");
        Http2Connection connection = new DefaultHttp2Connection(false);
        Http2ConnectionEncoder delegate = mock(Http2ConnectionEncoder.class);
        when(delegate.connection()).thenReturn(connection);
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        ChannelPromise promise = newPromise();
        failHeadersWrite(delegate, ctx, promise, hasPriority, cause);
        TestCompressorHttp2ConnectionEncoder encoder = new TestCompressorHttp2ConnectionEncoder(delegate);

        writeHeaders(encoder, ctx, STREAM_ID, promise, hasPriority);

        assertSame(cause, promise.cause());
        assertClosed(encoder.compressor);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void streamOwnsCompressorWhenHeadersWriteFailsAsynchronously(boolean hasPriority) throws Exception {
        RuntimeException cause = new RuntimeException("write failed");
        Http2Connection connection = new DefaultHttp2Connection(false);
        Http2FrameWriter writer = mock(Http2FrameWriter.class);
        DefaultHttp2ConnectionEncoder delegate = newDelegate(connection, writer);
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        ChannelPromise promise = newPromise();
        returnHeadersPromise(writer, ctx, promise, hasPriority);
        TestCompressorHttp2ConnectionEncoder encoder = new TestCompressorHttp2ConnectionEncoder(delegate);

        writeHeaders(encoder, ctx, STREAM_ID, promise, hasPriority);

        Http2Stream stream = connection.stream(STREAM_ID);
        assertFalse(promise.isDone());
        assertTrue(encoder.compressor.isOpen());

        promise.setFailure(cause);
        assertTrue(encoder.compressor.isOpen());

        stream.close();
        assertClosed(encoder.compressor);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void existingStreamOwnsCompressorWhenHeadersWriteFails(boolean hasPriority) throws Exception {
        Http2Connection connection = new DefaultHttp2Connection(false);
        Http2Stream stream = connection.local().createStream(STREAM_ID, true);
        DefaultHttp2ConnectionEncoder delegate = newDelegate(connection, mock(Http2FrameWriter.class));
        TestCompressorHttp2ConnectionEncoder encoder = new TestCompressorHttp2ConnectionEncoder(delegate);
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        ChannelPromise promise = newPromise();

        writeHeaders(encoder, ctx, STREAM_ID, promise, hasPriority);

        assertTrue(promise.isDone());
        assertFalse(promise.isSuccess());
        assertTrue(encoder.compressor.isOpen());

        stream.close();
        assertClosed(encoder.compressor);
    }

    @Test
    public void compressorIsClosedWhenTargetContentEncodingFails() {
        RuntimeException cause = new RuntimeException("encoding failed");
        Http2ConnectionEncoder delegate = mock(Http2ConnectionEncoder.class);
        when(delegate.connection()).thenReturn(new DefaultHttp2Connection(false));
        TestCompressorHttp2ConnectionEncoder encoder = new TestCompressorHttp2ConnectionEncoder(delegate);
        encoder.targetContentEncodingFailure = cause;
        ChannelPromise promise = newPromise();

        writeHeaders(encoder, mock(ChannelHandlerContext.class), STREAM_ID, promise, false);

        assertSame(cause, promise.cause());
        assertClosed(encoder.compressor);
    }

    @ParameterizedTest
    @CsvSource({ "gzip,false", "gzip,true", "deflate,false", "deflate,true" })
    public void compressedDataIsCompleteWhenTrailersEndStream(String encoding, boolean hasPriority) throws Exception {
        RecordingEncoder delegate = new RecordingEncoder(true);
        CompressorHttp2ConnectionEncoder encoder = new CompressorHttp2ConnectionEncoder(delegate.mock);

        delegate.writeHeaders(encoder, response("200", encoding), false, hasPriority);
        delegate.writeData(encoder, "hello, world", false);
        ChannelPromise promise = delegate.writeHeaders(encoder, trailers(), true, hasPriority);

        assertThat(promise.isSuccess()).isTrue();
        assertThat(delegate.frames).startsWith("HEADERS", "DATA").endsWith("DATA", "HEADERS END_STREAM");
        assertThat(delegate.frames.subList(1, delegate.frames.size() - 1)).containsOnly("DATA");
        // These streams fail if the data ends early
        InputStream in = new ByteArrayInputStream(delegate.data.toByteArray());
        BufferedReader reader = new BufferedReader(new InputStreamReader(
                "gzip".equals(encoding) ? new GZIPInputStream(in) : new InflaterInputStream(in),
                CharsetUtil.US_ASCII));
        assertThat(reader.readLine()).isEqualTo("hello, world");
        assertThat(reader.readLine()).isNull();
    }

    @ParameterizedTest
    @CsvSource({ "200,false", "200,true", "204,false", "304,false" })
    public void noDataIsWrittenWhenTrailersFollowHeaders(String status, boolean hasPriority) throws Exception {
        RecordingEncoder delegate = new RecordingEncoder(true);
        CompressorHttp2ConnectionEncoder encoder = new CompressorHttp2ConnectionEncoder(delegate.mock);

        delegate.writeHeaders(encoder, response(status, "gzip"), false, hasPriority);
        ChannelPromise promise = delegate.writeHeaders(encoder, trailers(), true, hasPriority);

        assertThat(promise.isSuccess()).isTrue();
        assertThat(delegate.frames).containsExactly("HEADERS", "HEADERS END_STREAM");
    }

    @Test
    public void noDataIsWrittenBetweenInformationalAndFinalResponse() throws Exception {
        RecordingEncoder delegate = new RecordingEncoder(true);
        CompressorHttp2ConnectionEncoder encoder = new CompressorHttp2ConnectionEncoder(delegate.mock);

        delegate.writeHeaders(encoder, response("103", "gzip"), false, false);
        delegate.writeHeaders(encoder, response("204", null), true, false);

        assertThat(delegate.frames).containsExactly("HEADERS", "HEADERS END_STREAM");
    }

    @Test
    public void contentEncodingOfInformationalResponseIsNotUsedForFinalResponse() throws Exception {
        RecordingEncoder delegate = new RecordingEncoder(true);
        CompressorHttp2ConnectionEncoder encoder = new CompressorHttp2ConnectionEncoder(delegate.mock);

        delegate.writeHeaders(encoder, response("103", "gzip"), false, false);
        delegate.writeHeaders(encoder, response("200", null), false, false);
        delegate.writeData(encoder, "hello, world", true);

        assertThat(delegate.frames).containsExactly("HEADERS", "HEADERS", "DATA END_STREAM");
        assertThat(delegate.data.toString("US-ASCII")).isEqualTo("hello, world");
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void trailersPromiseFailsWhenRemainingDataCannotBeWritten(boolean hasPriority) throws Exception {
        RecordingEncoder delegate = new RecordingEncoder(true);
        CompressorHttp2ConnectionEncoder encoder = new CompressorHttp2ConnectionEncoder(delegate.mock);

        delegate.writeHeaders(encoder, response("200", "gzip"), false, hasPriority);
        delegate.writeData(encoder, "hello, world", false);
        delegate.dataFailure = new RuntimeException("write failed");
        ChannelPromise promise = delegate.writeHeaders(encoder, trailers(), true, hasPriority);

        assertThat(promise.cause()).isSameAs(delegate.dataFailure);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    public void trailersCanBeWrittenWithVoidPromise(boolean hasPriority) throws Exception {
        RecordingEncoder delegate = new RecordingEncoder(true);
        CompressorHttp2ConnectionEncoder encoder = new CompressorHttp2ConnectionEncoder(delegate.mock);

        delegate.writeHeaders(encoder, response("200", "gzip"), false, hasPriority);
        delegate.writeData(encoder, "hello, world", false);
        delegate.writeHeaders(encoder, trailers(), true, hasPriority, delegate.channel.voidPromise());

        assertThat(delegate.frames).endsWith("DATA", "HEADERS END_STREAM");
        delegate.channel.checkException();
    }

    @ParameterizedTest
    @CsvSource({ "write,false", "write,true", "close,false", "close,true" })
    public void streamIsResetWhenTrailersFollowFailedCompression(final String failOn, boolean hasPriority)
            throws Exception {
        final RuntimeException cause = new RuntimeException("compression failed");
        RecordingEncoder delegate = new RecordingEncoder(true);
        CompressorHttp2ConnectionEncoder encoder = new CompressorHttp2ConnectionEncoder(delegate.mock) {
            @Override
            protected EmbeddedChannel newContentCompressor(ChannelHandlerContext ctx, CharSequence contentEncoding) {
                return new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
                    private int writes;

                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                        if (++writes == 2 && "write".equals(failOn)) {
                            ReferenceCountUtil.release(msg);
                            promise.setFailure(cause);
                        } else {
                            ctx.write(msg, promise);
                        }
                    }

                    @Override
                    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                        if ("close".equals(failOn)) {
                            ctx.fireExceptionCaught(cause);
                        }
                        ctx.close(promise);
                    }
                });
            }
        };

        delegate.writeHeaders(encoder, response("200", "gzip"), false, hasPriority);
        delegate.writeData(encoder, "hello", false);
        if ("write".equals(failOn)) {
            assertThat(delegate.writeData(encoder, "world", false).cause()).isSameAs(cause);
        }
        ChannelPromise promise = delegate.writeHeaders(encoder, trailers(), true, hasPriority);

        assertThat(promise.isDone()).isTrue();
        assertThat(promise.isSuccess()).isFalse();
        assertThat(delegate.frames).containsExactly("HEADERS", "DATA", "RST_STREAM INTERNAL_ERROR");
    }

    @Test
    public void streamIsNotResetWhenPromiseOfBufferedDataWasCancelled() throws Exception {
        RecordingEncoder delegate = new RecordingEncoder(true);
        CompressorHttp2ConnectionEncoder encoder = new CompressorHttp2ConnectionEncoder(delegate.mock);

        delegate.writeHeaders(encoder, response("200", "gzip"), false, false);
        delegate.writeData(encoder, "hello, world", false);
        ChannelPromise cancelled = newPromise();
        cancelled.cancel(false);
        encoder.writeData(delegate.ctx, STREAM_ID, Unpooled.EMPTY_BUFFER, 0, false, cancelled);
        ChannelPromise promise = delegate.writeHeaders(encoder, trailers(), true, false);

        assertThat(promise.isSuccess()).isTrue();
        assertThat(delegate.frames).endsWith("DATA", "HEADERS END_STREAM");
    }

    @Test
    public void trailersAreWrittenWhenClosingUnusedCompressorFails() throws Exception {
        RecordingEncoder delegate = new RecordingEncoder(true);
        CompressorHttp2ConnectionEncoder encoder = new CompressorHttp2ConnectionEncoder(delegate.mock) {
            @Override
            protected EmbeddedChannel newContentCompressor(ChannelHandlerContext ctx, CharSequence contentEncoding) {
                return new EmbeddedChannel(new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
                        ctx.fireExceptionCaught(new RuntimeException("close failed"));
                        ctx.close(promise);
                    }
                });
            }
        };

        delegate.writeHeaders(encoder, response("200", "gzip"), false, false);
        ChannelPromise promise = delegate.writeHeaders(encoder, trailers(), true, false);

        assertThat(promise.isSuccess()).isTrue();
        assertThat(delegate.frames).containsExactly("HEADERS", "HEADERS END_STREAM");
    }

    private static Http2Headers response(String status, String contentEncoding) {
        Http2Headers headers = new DefaultHttp2Headers().status(status);
        return contentEncoding == null ? headers : headers.set(CONTENT_ENCODING, contentEncoding);
    }

    private static Http2Headers trailers() {
        return new DefaultHttp2Headers().set("x-checksum", "1");
    }

    private static void writeHeaders(Http2ConnectionEncoder encoder, ChannelHandlerContext ctx, int streamId,
                                     ChannelPromise promise, boolean hasPriority) {
        Http2Headers headers = new DefaultHttp2Headers().set(CONTENT_ENCODING, GZIP);
        if (hasPriority) {
            encoder.writeHeaders(ctx, streamId, headers, 0, (short) 16, false, 0, false, promise);
        } else {
            encoder.writeHeaders(ctx, streamId, headers, 0, false, promise);
        }
    }

    private static void failHeadersWrite(Http2ConnectionEncoder delegate, ChannelHandlerContext ctx,
                                         ChannelPromise promise, boolean hasPriority, RuntimeException cause) {
        if (hasPriority) {
            doThrow(cause).when(delegate).writeHeaders(eq(ctx), eq(STREAM_ID), any(Http2Headers.class), eq(0),
                    eq((short) 16), eq(false), eq(0), eq(false), eq(promise));
        } else {
            doThrow(cause).when(delegate).writeHeaders(eq(ctx), eq(STREAM_ID), any(Http2Headers.class), eq(0),
                    eq(false), eq(promise));
        }
    }

    private static void returnHeadersPromise(Http2FrameWriter writer, ChannelHandlerContext ctx,
                                             ChannelPromise promise, boolean hasPriority) {
        if (hasPriority) {
            when(writer.writeHeaders(eq(ctx), eq(STREAM_ID), any(Http2Headers.class), eq(0), eq((short) 16),
                    eq(false), eq(0), eq(false), eq(promise))).thenReturn(promise);
        } else {
            when(writer.writeHeaders(eq(ctx), eq(STREAM_ID), any(Http2Headers.class), eq(0), eq(false), eq(promise)))
                    .thenReturn(promise);
        }
    }

    /**
     * A delegate that records the frames written to it. The assertions must be made on the recorded frames, because the
     * encoder catches everything that is thrown by its delegate.
     */
    private static final class RecordingEncoder {
        final Http2ConnectionEncoder mock = mock(Http2ConnectionEncoder.class);
        final EmbeddedChannel channel = new EmbeddedChannel();
        final List<String> frames = new ArrayList<String>();
        final ByteArrayOutputStream data = new ByteArrayOutputStream();
        private final ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        Throwable dataFailure;

        RecordingEncoder(boolean server) throws Exception {
            Http2Connection connection = new DefaultHttp2Connection(server);
            connection.remote().createStream(STREAM_ID, false);
            when(ctx.channel()).thenReturn(channel);
            when(ctx.executor()).thenReturn(ImmediateEventExecutor.INSTANCE);
            when(ctx.newPromise()).then(new Answer<ChannelPromise>() {
                @Override
                public ChannelPromise answer(InvocationOnMock invocation) {
                    return CompressorHttp2ConnectionEncoderTest.newPromise();
                }
            });
            when(mock.connection()).thenReturn(connection);
            when(mock.writeData(any(ChannelHandlerContext.class), eq(STREAM_ID), any(ByteBuf.class), anyInt(),
                    anyBoolean(), any(ChannelPromise.class))).then(new Answer<ChannelFuture>() {
                @Override
                public ChannelFuture answer(InvocationOnMock invocation) throws Throwable {
                    ByteBuf buf = invocation.getArgument(2);
                    buf.readBytes(data, buf.readableBytes());
                    buf.release();
                    boolean endStream = invocation.getArgument(4);
                    ChannelPromise promise = invocation.getArgument(5);
                    return dataFailure == null ? record("DATA", endStream, promise) :
                            promise.setFailure(dataFailure);
                }
            });
            when(mock.writeHeaders(any(ChannelHandlerContext.class), eq(STREAM_ID), any(Http2Headers.class),
                    anyInt(), anyBoolean(), any(ChannelPromise.class))).then(new Answer<ChannelFuture>() {
                @Override
                public ChannelFuture answer(InvocationOnMock invocation) {
                    boolean endStream = invocation.getArgument(4);
                    ChannelPromise promise = invocation.getArgument(5);
                    return record("HEADERS", endStream, promise);
                }
            });
            when(mock.writeHeaders(any(ChannelHandlerContext.class), eq(STREAM_ID), any(Http2Headers.class),
                    anyInt(), anyShort(), anyBoolean(), anyInt(), anyBoolean(), any(ChannelPromise.class)))
                    .then(new Answer<ChannelFuture>() {
                        @Override
                        public ChannelFuture answer(InvocationOnMock invocation) {
                            boolean endStream = invocation.getArgument(7);
                            ChannelPromise promise = invocation.getArgument(8);
                            return record("HEADERS", endStream, promise);
                        }
                    });
            when(mock.writeRstStream(any(ChannelHandlerContext.class), eq(STREAM_ID), anyLong(),
                    any(ChannelPromise.class))).then(new Answer<ChannelFuture>() {
                @Override
                public ChannelFuture answer(InvocationOnMock invocation) {
                    long errorCode = invocation.getArgument(2);
                    ChannelPromise promise = invocation.getArgument(3);
                    return record("RST_STREAM " + Http2Error.valueOf(errorCode), false, promise);
                }
            });
        }

        private ChannelPromise record(String frame, boolean endStream, ChannelPromise promise) {
            frames.add(endStream ? frame + " END_STREAM" : frame);
            return promise.isVoid() ? promise : promise.setSuccess();
        }

        ChannelPromise writeData(Http2ConnectionEncoder encoder, String text, boolean endStream) {
            ChannelPromise promise = CompressorHttp2ConnectionEncoderTest.newPromise();
            encoder.writeData(ctx, STREAM_ID, Unpooled.copiedBuffer(text, CharsetUtil.US_ASCII), 0, endStream, promise);
            return promise;
        }

        ChannelPromise writeHeaders(Http2ConnectionEncoder encoder, Http2Headers headers, boolean endStream,
                                    boolean hasPriority) {
            return writeHeaders(encoder, headers, endStream, hasPriority,
                    CompressorHttp2ConnectionEncoderTest.newPromise());
        }

        ChannelPromise writeHeaders(Http2ConnectionEncoder encoder, Http2Headers headers, boolean endStream,
                                    boolean hasPriority, ChannelPromise promise) {
            if (hasPriority) {
                encoder.writeHeaders(ctx, STREAM_ID, headers, 0, (short) 16, false, 0, endStream, promise);
            } else {
                encoder.writeHeaders(ctx, STREAM_ID, headers, 0, endStream, promise);
            }
            return promise;
        }
    }

    private static ChannelPromise newPromise() {
        return new DefaultChannelPromise(mock(Channel.class), ImmediateEventExecutor.INSTANCE);
    }

    private static DefaultHttp2ConnectionEncoder newDelegate(Http2Connection connection, Http2FrameWriter writer) {
        connection.remote().flowController(mock(Http2RemoteFlowController.class));
        DefaultHttp2ConnectionEncoder delegate = new DefaultHttp2ConnectionEncoder(connection, writer);
        delegate.lifecycleManager(mock(Http2LifecycleManager.class));
        return delegate;
    }

    private static void assertClosed(TestEmbeddedChannel compressor) {
        assertFalse(compressor.isOpen());
        assertEquals(1, compressor.cleanupCalls);
    }

    private static final class TestCompressorHttp2ConnectionEncoder extends CompressorHttp2ConnectionEncoder {
        TestEmbeddedChannel compressor;
        RuntimeException targetContentEncodingFailure;

        TestCompressorHttp2ConnectionEncoder(Http2ConnectionEncoder delegate) {
            super(delegate);
        }

        @Override
        protected EmbeddedChannel newContentCompressor(ChannelHandlerContext ctx, CharSequence contentEncoding) {
            compressor = new TestEmbeddedChannel();
            return compressor;
        }

        @Override
        protected CharSequence getTargetContentEncoding(CharSequence contentEncoding) throws Http2Exception {
            if (targetContentEncodingFailure != null) {
                throw targetContentEncodingFailure;
            }
            return contentEncoding;
        }
    }

    private static final class TestEmbeddedChannel extends EmbeddedChannel {
        int cleanupCalls;

        @Override
        public boolean finishAndReleaseAll() {
            ++cleanupCalls;
            return super.finishAndReleaseAll();
        }
    }
}
