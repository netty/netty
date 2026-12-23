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
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.CharsetUtil;
import io.netty.util.concurrent.ImmediateEventExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStreamReader;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import static io.netty.handler.codec.http.HttpHeaderNames.CONTENT_ENCODING;
import static io.netty.handler.codec.http.HttpHeaderValues.GZIP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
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
    @ValueSource(booleans = { false, true })
    public void compressedDataIsCompleteWhenTrailersEndStream(boolean hasPriority) throws Exception {
        Http2Connection connection = new DefaultHttp2Connection(false);
        connection.local().createStream(STREAM_ID, false);
        final ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        final AtomicInteger trailersCount = new AtomicInteger();
        Http2ConnectionEncoder delegate = mock(Http2ConnectionEncoder.class);
        when(delegate.connection()).thenReturn(connection);
        when(delegate.writeData(any(), eq(STREAM_ID), any(), anyInt(), anyBoolean(), any())).then(invocation -> {
            ByteBuf data = invocation.getArgument(2);
            assertEquals(0, trailersCount.get(), "data after trailers");
            assertFalse(invocation.<Boolean>getArgument(4), "END_STREAM is on the trailers");
            data.readBytes(compressed, data.readableBytes());
            data.release();
            return invocation.<ChannelPromise>getArgument(5).setSuccess();
        });
        when(delegate.writeHeaders(any(), eq(STREAM_ID), any(), anyInt(), eq(true), any()))
                .then(invocation -> {
                    trailersCount.incrementAndGet();
                    return null;
                });
        when(delegate.writeHeaders(any(), eq(STREAM_ID), any(), anyInt(), anyShort(), anyBoolean(), anyInt(),
                eq(true), any())).then(invocation -> {
                    trailersCount.incrementAndGet();
                    return null;
                });
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        EmbeddedChannel channel = new EmbeddedChannel();
        when(ctx.channel()).thenReturn(channel);
        when(ctx.executor()).thenReturn(ImmediateEventExecutor.INSTANCE);
        when(ctx.newPromise()).then(invocation -> newPromise());
        CompressorHttp2ConnectionEncoder encoder = new CompressorHttp2ConnectionEncoder(delegate);

        writeHeaders(encoder, ctx, STREAM_ID, newPromise(), hasPriority);
        encoder.writeData(ctx, STREAM_ID, Unpooled.copiedBuffer("hello, world", CharsetUtil.US_ASCII), 0, false,
                newPromise());
        Http2Headers trailers = new DefaultHttp2Headers().set("x-checksum", "1");
        if (hasPriority) {
            encoder.writeHeaders(ctx, STREAM_ID, trailers, 0, (short) 16, false, 0, true, newPromise());
        } else {
            encoder.writeHeaders(ctx, STREAM_ID, trailers, 0, true, newPromise());
        }

        assertEquals(1, trailersCount.get());
        // GZIPInputStream fails if the stream ends before the footer
        BufferedReader reader = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(new ByteArrayInputStream(compressed.toByteArray())), CharsetUtil.US_ASCII));
        assertEquals("hello, world", reader.readLine());
        assertNull(reader.readLine());
        channel.finishAndReleaseAll();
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
