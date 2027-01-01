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
package io.netty.handler.codec.http2;

import com.github.luben.zstd.ZstdCompressCtx;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class DelegatingDecompressorFrameListenerTest {

    private static final int STREAM_ID = 3;
    private static final int OTHER_STREAM_ID = STREAM_ID + 2;
    // Content encoding of a decompressor that only emits data when it is closed.
    private static final String DATA_ON_CLOSE = "data-on-close";

    private EmbeddedChannel channel;
    private ChannelHandlerContext ctx;
    private DefaultHttp2Connection connection;
    private Http2FrameListener delegate;
    private DelegatingDecompressorFrameListener listener;
    private final StringBuilder received = new StringBuilder();
    private int endOfStreamCount;
    private Http2Headers receivedTrailers;
    private Runnable onData;
    private Throwable removalFailure;

    @BeforeEach
    public void setUp() throws Exception {
        channel = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
        ctx = channel.pipeline().firstContext();
        connection = new DefaultHttp2Connection(true) {
            @Override
            public void addListener(final Listener l) {
                if (l.getClass().getEnclosingClass() != DelegatingDecompressorFrameListener.class) {
                    super.addListener(l);
                    return;
                }
                // DefaultHttp2Connection logs and swallows exceptions of listeners, record them instead.
                super.addListener(new Http2ConnectionAdapter() {
                    @Override
                    public void onStreamRemoved(Http2Stream stream) {
                        try {
                            l.onStreamRemoved(stream);
                        } catch (Throwable cause) {
                            removalFailure = cause;
                        }
                    }
                });
            }
        };
        connection.local().flowController(new DefaultHttp2LocalFlowController(connection));
        // The flow controller requires the context to be set before bytes can be returned to it.
        connection.local().flowController().channelHandlerContext(ctx);
        delegate = new Http2FrameAdapter() {
            @Override
            public int onDataRead(ChannelHandlerContext ctx, int streamId, ByteBuf data, int padding,
                                  boolean endOfStream) {
                received.append(data.toString(CharsetUtil.US_ASCII));
                if (onData != null) {
                    onData.run();
                }
                if (endOfStream) {
                    endOfStreamCount++;
                }
                // No flow control window was reserved for these bytes in this test, so don't return any.
                return 0;
            }

            @Override
            public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers, int padding,
                                      boolean endStream) {
                if (endStream) {
                    endOfStreamCount++;
                    receivedTrailers = headers;
                }
            }

            @Override
            public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers,
                                      int streamDependency, short weight, boolean exclusive, int padding,
                                      boolean endStream) {
                onHeadersRead(ctx, streamId, headers, padding, endStream);
            }
        };
        listener = new DelegatingDecompressorFrameListener(connection, delegate) {
            @Override
            protected EmbeddedChannel newContentDecompressor(ChannelHandlerContext ctx, CharSequence contentEncoding)
                    throws Http2Exception {
                if (DATA_ON_CLOSE.contentEquals(contentEncoding)) {
                    return new EmbeddedChannel(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelInactive(ChannelHandlerContext ctx) {
                            ctx.fireChannelRead(Unpooled.copiedBuffer("late", CharsetUtil.US_ASCII));
                            ctx.fireChannelInactive();
                        }
                    });
                }
                return super.newContentDecompressor(ctx, contentEncoding);
            }
        };
        connection.remote().createStream(STREAM_ID, false);
    }

    @AfterEach
    public void tearDown() {
        channel.finishAndReleaseAll();
    }

    @Test
    public void completeGzipStreamIsReportedAsEndOfStream() throws Exception {
        initDecompressor("gzip");
        byte[] gz = gzip("hello, world");

        listener.onDataRead(ctx, STREAM_ID, Unpooled.wrappedBuffer(gz), 0, true);

        assertThat(received.toString()).isEqualTo("hello, world");
        assertThat(endOfStreamCount).isEqualTo(1);
    }

    @Test
    public void truncatedGzipStreamIsNotReportedAsEndOfStream() throws Exception {
        initDecompressor("gzip");
        byte[] gz = gzip("hello, world");
        // drop the CRC32 and ISIZE footer
        final byte[] truncated = Arrays.copyOf(gz, gz.length - 8);

        assertThatThrownBy(() -> listener.onDataRead(ctx, STREAM_ID, Unpooled.wrappedBuffer(truncated), 0, true))
                .isInstanceOf(Http2Exception.StreamException.class);

        // The data that could be decoded was delivered, but the application must never see the end of the stream.
        assertThat(received.toString()).isEqualTo("hello, world");
        assertThat(endOfStreamCount).isZero();
    }

    @Test
    public void removingStreamWithTruncatedGzipStreamDoesNotFail() throws Exception {
        initDecompressor("gzip");
        byte[] gz = gzip("hello, world");
        // drop the CRC32 and ISIZE footer, the stream is then reset before the data was complete
        byte[] truncated = Arrays.copyOf(gz, gz.length - 8);

        listener.onDataRead(ctx, STREAM_ID, Unpooled.wrappedBuffer(truncated), 0, false);
        connection.stream(STREAM_ID).close();

        assertThat(connection.stream(STREAM_ID)).isNull();
        assertThat(removalFailure).isNull();
        assertThat(endOfStreamCount).isZero();
    }

    static Stream<Arguments> zstdStreamCases() {
        return Stream.of(
                Arguments.of(false, true),
                Arguments.of(true, true),
                Arguments.of(true, false));
    }

    @ParameterizedTest(name = "truncated={0}, endOfStream={1}")
    @MethodSource("zstdStreamCases")
    public void zstdStreamHandlesEndOfInputAndCancellation(boolean truncated, boolean endOfStream) throws Exception {
        initDecompressor("zstd");
        byte[] compressed;
        try (ZstdCompressCtx compressor = new ZstdCompressCtx()) {
            compressed = compressor.setChecksum(true).compress("hello, world".getBytes(CharsetUtil.US_ASCII));
        }
        if (truncated) {
            compressed = Arrays.copyOf(compressed, compressed.length - 1);
        }
        final ByteBuf data = Unpooled.wrappedBuffer(compressed);
        try {
            if (truncated && endOfStream) {
                assertThatThrownBy(() -> listener.onDataRead(ctx, STREAM_ID, data, 0, true))
                        .isInstanceOf(Http2Exception.StreamException.class);
            } else {
                listener.onDataRead(ctx, STREAM_ID, data, 0, endOfStream);
            }
            assertThat(received.toString()).isEqualTo("hello, world");
        } finally {
            data.release();
            connection.stream(STREAM_ID).close();
        }
        assertThat(endOfStreamCount).isEqualTo(!truncated && endOfStream ? 1 : 0);
        assertThat(removalFailure).isNull();
    }

    private void initDecompressor(String contentEncoding) throws Http2Exception {
        Http2Headers headers = new DefaultHttp2Headers().set("content-encoding", contentEncoding);
        listener.onHeadersRead(ctx, STREAM_ID, headers, 0, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void completeGzipStreamEndedByTrailersIsReportedAsEndOfStream(boolean priority) throws Exception {
        initDecompressor("gzip");
        listener.onDataRead(ctx, STREAM_ID, Unpooled.wrappedBuffer(gzip("hello, world")), 0, false);
        readTrailers(priority);

        assertThat(received.toString()).isEqualTo("hello, world");
        assertThat(endOfStreamCount).isEqualTo(1);
        assertThat(receivedTrailers.get("x-checksum")).hasToString("1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void truncatedGzipStreamEndedByTrailersIsNotReportedAsEndOfStream(final boolean priority) throws Exception {
        initDecompressor("gzip");
        byte[] gz = gzip("hello, world");
        // drop the CRC32 and ISIZE footer
        byte[] truncated = Arrays.copyOf(gz, gz.length - 8);

        listener.onDataRead(ctx, STREAM_ID, Unpooled.wrappedBuffer(truncated), 0, false);
        assertThatThrownBy(() -> readTrailers(priority)).isInstanceOf(Http2Exception.StreamException.class);

        assertThat(received.toString()).isEqualTo("hello, world");
        assertThat(endOfStreamCount).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"gzip", "deflate", "br", "zstd", "snappy"})
    public void trailersWithoutDataAreReportedAsEndOfStream(String contentEncoding) throws Exception {
        initDecompressor(contentEncoding);
        readTrailers(false);

        assertThat(received.toString()).isEmpty();
        assertThat(endOfStreamCount).isEqualTo(1);
    }

    @Test
    public void completeDeflateStreamEndedByTrailersIsReportedAsEndOfStream() throws Exception {
        openStream(OTHER_STREAM_ID, "deflate");
        listener.onDataRead(ctx, OTHER_STREAM_ID, Unpooled.wrappedBuffer(zlib("hello, world")), 0, false);
        readTrailers(OTHER_STREAM_ID, false);

        assertThat(received.toString()).isEqualTo("hello, world");
        assertThat(endOfStreamCount).isEqualTo(1);
        assertThat(receivedTrailers.get("x-checksum")).hasToString("1");
    }

    @Test
    public void truncatedDeflateStreamEndedByTrailersIsNotReportedAsEndOfStream() throws Exception {
        byte[] zlib = zlib("hello, world");
        // drop the ADLER32 checksum
        byte[] truncated = Arrays.copyOf(zlib, zlib.length - 4);

        openStream(OTHER_STREAM_ID, "deflate");
        listener.onDataRead(ctx, OTHER_STREAM_ID, Unpooled.wrappedBuffer(truncated), 0, false);
        assertThatThrownBy(() -> readTrailers(OTHER_STREAM_ID, false))
                .isInstanceOf(Http2Exception.StreamException.class);

        assertThat(received.toString()).isEqualTo("hello, world");
        assertThat(endOfStreamCount).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void zstdStreamEndedByTrailersIsOnlyReportedAsEndOfStreamIfComplete(boolean truncated) throws Exception {
        byte[] compressed;
        try (ZstdCompressCtx compressor = new ZstdCompressCtx()) {
            compressed = compressor.setChecksum(true).compress("hello, world".getBytes(CharsetUtil.US_ASCII));
        }
        if (truncated) {
            compressed = Arrays.copyOf(compressed, compressed.length - 1);
        }

        initDecompressor("zstd");
        listener.onDataRead(ctx, STREAM_ID, Unpooled.wrappedBuffer(compressed), 0, false);
        if (truncated) {
            assertThatThrownBy(() -> readTrailers(false)).isInstanceOf(Http2Exception.StreamException.class);
        } else {
            readTrailers(false);
        }

        assertThat(received.toString()).isEqualTo("hello, world");
        assertThat(endOfStreamCount).isEqualTo(truncated ? 0 : 1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void trailersAfterChecksumErrorAreNotReportedAsEndOfStream(final boolean priority) throws Exception {
        initDecompressor("gzip");
        final byte[] corrupt = gzip("hello, world");
        // first byte of the CRC32
        corrupt[corrupt.length - 8] ^= 1;

        assertThatThrownBy(() -> listener.onDataRead(ctx, STREAM_ID, Unpooled.wrappedBuffer(corrupt), 0, false))
                .isInstanceOf(Http2Exception.StreamException.class);
        assertThatThrownBy(() -> readTrailers(priority)).isInstanceOf(Http2Exception.StreamException.class);

        assertThat(endOfStreamCount).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void dataAfterChecksumErrorIsNotReportedAsEndOfStream(boolean empty) throws Exception {
        initDecompressor("gzip");
        final byte[] corrupt = gzip("hello, world");
        // first byte of the CRC32
        corrupt[corrupt.length - 8] ^= 1;
        final byte[] last = empty ? new byte[0] : gzip("more");

        assertThatThrownBy(() -> listener.onDataRead(ctx, STREAM_ID, Unpooled.wrappedBuffer(corrupt), 0, false))
                .isInstanceOf(Http2Exception.StreamException.class);
        assertThatThrownBy(() -> listener.onDataRead(ctx, STREAM_ID, Unpooled.wrappedBuffer(last), 0, true))
                .isInstanceOf(Http2Exception.StreamException.class);

        assertThat(received.toString()).doesNotContain("more");
        assertThat(endOfStreamCount).isZero();
    }

    @Test
    public void contentEncodingOfInformationalResponseIsNotUsedForFinalResponse() throws Exception {
        openClientStream();
        readResponse("103", "gzip");
        readResponse("200", null);
        listener.onDataRead(ctx, STREAM_ID, Unpooled.copiedBuffer("hello, world", CharsetUtil.US_ASCII), 0, true);

        assertThat(received.toString()).isEqualTo("hello, world");
        assertThat(endOfStreamCount).isEqualTo(1);
    }

    @Test
    public void finalResponseIsDecompressedAfterInformationalResponse() throws Exception {
        openClientStream();
        readResponse("103", "deflate");
        readResponse("200", "gzip");
        listener.onDataRead(ctx, STREAM_ID, Unpooled.wrappedBuffer(gzip("hello, world")), 0, true);

        assertThat(received.toString()).isEqualTo("hello, world");
        assertThat(endOfStreamCount).isEqualTo(1);
    }

    @Test
    public void inputLeftAfterDecodingErrorIsNotDecodedWhenTrailersAreRead() throws Exception {
        initDecompressor("gzip");
        byte[] gz = gzip("hello, world");
        final byte[] invalid = new byte[gz.length + 2];
        System.arraycopy(gz, 0, invalid, 2, gz.length);

        assertThatThrownBy(() -> listener.onDataRead(ctx, STREAM_ID, Unpooled.wrappedBuffer(invalid), 0, false))
                .isInstanceOf(Http2Exception.StreamException.class);
        assertThatThrownBy(() -> readTrailers(false)).isInstanceOf(Http2Exception.StreamException.class);

        assertThat(received.toString()).isEmpty();
        assertThat(endOfStreamCount).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void trailersAreDroppedWhenStreamIsClosedWhileFinishing(boolean priority) throws Exception {
        openStream(OTHER_STREAM_ID, DATA_ON_CLOSE);
        onData = () -> connection.stream(OTHER_STREAM_ID).close();
        readTrailers(OTHER_STREAM_ID, priority);

        assertThat(received.toString()).isEqualTo("late");
        assertThat(connection.stream(OTHER_STREAM_ID)).isNull();
        assertThat(endOfStreamCount).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void trailersAreDroppedWhenStreamIsResetWhileFinishing(boolean priority) throws Exception {
        openStream(OTHER_STREAM_ID, DATA_ON_CLOSE);
        onData = () -> connection.stream(OTHER_STREAM_ID).resetSent();
        readTrailers(OTHER_STREAM_ID, priority);

        assertThat(received.toString()).isEqualTo("late");
        assertThat(endOfStreamCount).isZero();
    }

    @Test
    public void dataDeliveredWhileFinishingIsFollowedByTrailers() throws Exception {
        final AtomicBoolean trailersBeforeData = new AtomicBoolean();
        openStream(OTHER_STREAM_ID, DATA_ON_CLOSE);
        onData = () -> trailersBeforeData.set(receivedTrailers != null);
        readTrailers(OTHER_STREAM_ID, false);

        assertThat(trailersBeforeData).isFalse();
        assertThat(received.toString()).isEqualTo("late");
        assertThat(endOfStreamCount).isEqualTo(1);
    }

    /**
     * Replace the server connection with one of a client that waits for the response of a request.
     */
    private void openClientStream() throws Http2Exception {
        connection = new DefaultHttp2Connection(false);
        connection.local().flowController(new DefaultHttp2LocalFlowController(connection));
        connection.local().flowController().channelHandlerContext(ctx);
        listener = new DelegatingDecompressorFrameListener(connection, delegate, false, 0);
        connection.local().createStream(STREAM_ID, false);
    }

    private void readResponse(String status, String contentEncoding) throws Http2Exception {
        Http2Headers headers = new DefaultHttp2Headers().status(status);
        if (contentEncoding != null) {
            headers.set("content-encoding", contentEncoding);
        }
        listener.onHeadersRead(ctx, STREAM_ID, headers, 0, false);
    }

    private void openStream(int streamId, String contentEncoding) throws Http2Exception {
        connection.remote().createStream(streamId, false);
        listener.onHeadersRead(ctx, streamId, new DefaultHttp2Headers().set("content-encoding", contentEncoding), 0,
                false);
    }

    private void readTrailers(boolean priority) throws Http2Exception {
        readTrailers(STREAM_ID, priority);
    }

    private void readTrailers(int streamId, boolean priority) throws Http2Exception {
        Http2Headers trailers = new DefaultHttp2Headers().set("x-checksum", "1");
        if (priority) {
            listener.onHeadersRead(ctx, streamId, trailers, 0, Http2CodecUtil.DEFAULT_PRIORITY_WEIGHT, false, 0, true);
        } else {
            listener.onHeadersRead(ctx, streamId, trailers, 0, true);
        }
    }

    private static byte[] zlib(String text) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DeflaterOutputStream out = new DeflaterOutputStream(bytes);
        out.write(text.getBytes(CharsetUtil.US_ASCII));
        out.close();
        return bytes.toByteArray();
    }

    private static byte[] gzip(String text) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        GZIPOutputStream out = new GZIPOutputStream(bytes);
        out.write(text.getBytes(CharsetUtil.US_ASCII));
        out.close();
        return bytes.toByteArray();
    }
}
