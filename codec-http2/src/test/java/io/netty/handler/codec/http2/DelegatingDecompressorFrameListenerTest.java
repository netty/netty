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
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class DelegatingDecompressorFrameListenerTest {

    private static final int STREAM_ID = 3;

    private EmbeddedChannel channel;
    private ChannelHandlerContext ctx;
    private DefaultHttp2Connection connection;
    private DelegatingDecompressorFrameListener listener;
    private final StringBuilder received = new StringBuilder();
    private int endOfStreamCount;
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
        listener = new DelegatingDecompressorFrameListener(connection, new Http2FrameAdapter() {
            @Override
            public int onDataRead(ChannelHandlerContext ctx, int streamId, ByteBuf data, int padding,
                                  boolean endOfStream) {
                received.append(data.toString(CharsetUtil.US_ASCII));
                if (endOfStream) {
                    endOfStreamCount++;
                }
                // No flow control window was reserved for these bytes in this test, so don't return any.
                return 0;
            }
        });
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

        assertThrows(Http2Exception.StreamException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                listener.onDataRead(ctx, STREAM_ID, Unpooled.wrappedBuffer(truncated), 0, true);
            }
        });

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

    static List<Arguments> zstdStreamCases() {
        return Arrays.asList(
                Arguments.of(false, true),
                Arguments.of(true, true),
                Arguments.of(true, false));
    }

    @ParameterizedTest(name = "truncated={0}, endOfStream={1}")
    @MethodSource("zstdStreamCases")
    public void zstdStreamHandlesEndOfInputAndCancellation(boolean truncated, boolean endOfStream)
            throws Exception {
        initDecompressor("zstd");
        byte[] compressed;
        ZstdCompressCtx compressor = new ZstdCompressCtx();
        try {
            compressed = compressor.setChecksum(true).compress("hello, world".getBytes(CharsetUtil.US_ASCII));
        } finally {
            compressor.close();
        }
        if (truncated) {
            compressed = Arrays.copyOf(compressed, compressed.length - 1);
        }
        final ByteBuf data = Unpooled.wrappedBuffer(compressed);
        try {
            if (truncated && endOfStream) {
                assertThatThrownBy(new ThrowingCallable() {
                    @Override
                    public void call() throws Throwable {
                        listener.onDataRead(ctx, STREAM_ID, data, 0, true);
                    }
                }).isInstanceOf(Http2Exception.StreamException.class);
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

    private static byte[] gzip(String text) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        GZIPOutputStream out = new GZIPOutputStream(bytes);
        out.write(text.getBytes(CharsetUtil.US_ASCII));
        out.close();
        return bytes.toByteArray();
    }
}
