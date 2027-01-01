/*
 * Copyright 2014 The Netty Project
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
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelPromise;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.netty.buffer.Unpooled.EMPTY_BUFFER;
import static io.netty.buffer.Unpooled.wrappedBuffer;
import static io.netty.handler.codec.http2.DefaultHttp2ConnectionEncoder.HEAD_REQUEST_KEY;
import static io.netty.handler.codec.http2.Http2CodecUtil.DEFAULT_PRIORITY_WEIGHT;
import static io.netty.handler.codec.http2.Http2Error.PROTOCOL_ERROR;
import static io.netty.handler.codec.http2.Http2Error.STREAM_CLOSED;
import static io.netty.handler.codec.http2.Http2PromisedRequestVerifier.ALWAYS_VERIFY;
import static io.netty.handler.codec.http2.Http2Stream.State.IDLE;
import static io.netty.handler.codec.http2.Http2Stream.State.OPEN;
import static io.netty.handler.codec.http2.Http2Stream.State.RESERVED_LOCAL;
import static io.netty.handler.codec.http2.Http2Stream.State.RESERVED_REMOTE;
import static io.netty.util.CharsetUtil.UTF_8;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyBoolean;
import static org.mockito.Mockito.anyInt;
import static org.mockito.Mockito.anyLong;
import static org.mockito.Mockito.anyShort;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Tests for {@link DefaultHttp2ConnectionDecoder}.
 */
public class DefaultHttp2ConnectionDecoderTest {
    private static final int STREAM_ID = 3;
    private static final int PUSH_STREAM_ID = 2;
    private static final int STREAM_DEPENDENCY_ID = 5;
    private static final int STATE_RECV_HEADERS = 1;
    private static final int STATE_RECV_TRAILERS = 1 << 1;

    private Http2ConnectionDecoder decoder;
    private ChannelPromise promise;

    @Mock
    private Http2Connection connection;

    @Mock
    private Http2Connection.Endpoint<Http2RemoteFlowController> remote;

    @Mock
    private Http2Connection.Endpoint<Http2LocalFlowController> local;

    @Mock
    private Http2LocalFlowController localFlow;

    @Mock
    private Http2RemoteFlowController remoteFlow;

    @Mock
    private ChannelHandlerContext ctx;

    @Mock
    private Channel channel;

    @Mock
    private ChannelFuture future;

    @Mock
    private Http2Stream stream;

    @Mock
    private Http2Stream pushStream;

    @Mock
    private Http2FrameListener listener;

    @Mock
    private Http2FrameReader reader;

    @Mock
    private Http2FrameWriter writer;

    @Mock
    private Http2ConnectionEncoder encoder;

    @Mock
    private Http2LifecycleManager lifecycleManager;

    @BeforeEach
    public void setup() throws Exception {
        MockitoAnnotations.initMocks(this);

        promise = new DefaultChannelPromise(channel);

        final AtomicInteger headersReceivedState = new AtomicInteger();
        when(channel.isActive()).thenReturn(true);
        when(stream.id()).thenReturn(STREAM_ID);
        when(stream.state()).thenReturn(OPEN);
        when(stream.open(anyBoolean())).thenReturn(stream);

        final Map<Object, Object> properties = new IdentityHashMap<Object, Object>();
        when(stream.getProperty(ArgumentMatchers.<Http2Connection.PropertyKey>any())).thenAnswer(new Answer<Object>() {
            @Override
            public Object answer(InvocationOnMock invocationOnMock) {
                return properties.get(invocationOnMock.getArgument(0));
            }
        });
        when(stream.setProperty(ArgumentMatchers.<Http2Connection.PropertyKey>any(), any())).then(new Answer<Object>() {
            @Override
            public Object answer(InvocationOnMock invocationOnMock) {
                return properties.put(invocationOnMock.getArgument(0), invocationOnMock.getArgument(1));
            }
        });

        when(pushStream.id()).thenReturn(PUSH_STREAM_ID);
        doAnswer(new Answer<Boolean>() {
            @Override
            public Boolean answer(InvocationOnMock in) throws Throwable {
                return (headersReceivedState.get() & STATE_RECV_HEADERS) != 0;
            }
        }).when(stream).isHeadersReceived();
        doAnswer(new Answer<Boolean>() {
            @Override
            public Boolean answer(InvocationOnMock in) throws Throwable {
                return (headersReceivedState.get() & STATE_RECV_TRAILERS) != 0;
            }
        }).when(stream).isTrailersReceived();
        doAnswer(new Answer<Http2Stream>() {
            @Override
            public Http2Stream answer(InvocationOnMock in) throws Throwable {
                boolean isInformational = in.getArgument(0);
                if (isInformational) {
                    return stream;
                }
                for (;;) {
                    int current = headersReceivedState.get();
                    int next = current;
                    if ((current & STATE_RECV_HEADERS) != 0) {
                        if ((current & STATE_RECV_TRAILERS) != 0) {
                            throw new IllegalStateException("already sent headers!");
                        }
                        next |= STATE_RECV_TRAILERS;
                    } else {
                        next |= STATE_RECV_HEADERS;
                    }
                    if (headersReceivedState.compareAndSet(current, next)) {
                        break;
                    }
                }
                return stream;
            }
        }).when(stream).headersReceived(anyBoolean());
        doAnswer(new Answer<Http2Stream>() {
            @Override
            public Http2Stream answer(InvocationOnMock in) throws Throwable {
                Http2StreamVisitor visitor = in.getArgument(0);
                if (!visitor.visit(stream)) {
                    return stream;
                }
                return null;
            }
        }).when(connection).forEachActiveStream(any(Http2StreamVisitor.class));
        when(connection.stream(STREAM_ID)).thenReturn(stream);
        when(connection.streamMayHaveExisted(STREAM_ID)).thenReturn(true);
        when(connection.local()).thenReturn(local);
        when(local.flowController()).thenReturn(localFlow);
        when(encoder.flowController()).thenReturn(remoteFlow);
        when(encoder.frameWriter()).thenReturn(writer);
        when(connection.remote()).thenReturn(remote);
        when(local.reservePushStream(eq(PUSH_STREAM_ID), eq(stream))).thenReturn(pushStream);
        when(remote.reservePushStream(eq(PUSH_STREAM_ID), eq(stream))).thenReturn(pushStream);
        when(ctx.alloc()).thenReturn(UnpooledByteBufAllocator.DEFAULT);
        when(ctx.channel()).thenReturn(channel);
        when(ctx.newSucceededFuture()).thenReturn(future);
        when(ctx.newPromise()).thenReturn(promise);
        when(ctx.write(any())).thenReturn(future);
        when(connection.newKey()).thenAnswer(new Answer<Http2Connection.PropertyKey>() {
            @Override
            public Http2Connection.PropertyKey answer(InvocationOnMock invocation) {
                return new Http2Connection.PropertyKey() { };
            }
        });

        decoder = new DefaultHttp2ConnectionDecoder(connection, encoder, reader);
        setupCodec(ctx, encoder, decoder, listener);
    }

    private void setupCodec(
            ChannelHandlerContext ctx, Http2ConnectionEncoder encoder, Http2ConnectionDecoder decoder,
            Http2FrameListener listener) throws Exception {
        decoder.lifecycleManager(lifecycleManager);
        decoder.frameListener(listener);

        // Simulate receiving the initial settings from the remote endpoint.
        decode(decoder).onSettingsRead(ctx, new Http2Settings());
        verify(listener).onSettingsRead(eq(ctx), eq(new Http2Settings()));
        assertTrue(decoder.prefaceReceived());
        verify(encoder).writeSettingsAck(eq(ctx), eq(promise));

        // Simulate receiving the SETTINGS ACK for the initial settings.
        decode(decoder).onSettingsAckRead(ctx);

        // Disallow any further flushes now that settings ACK has been sent
        when(ctx.flush()).then(new Answer<ChannelHandlerContext>() {
            @Override
            public ChannelHandlerContext answer(InvocationOnMock invocationOnMock) {
                fail();
                return null;
            }
        });
    }

    @Test
    public void dataReadAfterGoAwaySentShouldApplyFlowControl() throws Exception {
        mockGoAwaySent();

        final ByteBuf data = dummyData();
        int padding = 10;
        int processedBytes = data.readableBytes() + padding;
        mockFlowControl(processedBytes);
        try {
            decode().onDataRead(ctx, STREAM_ID, data, padding, true);
            verify(localFlow).receiveFlowControlledFrame(eq(stream), eq(data), eq(padding), eq(true));
            verify(localFlow).consumeBytes(eq(stream), eq(processedBytes));

            // Verify that the event was absorbed and not propagated to the observer.
            verify(listener, never()).onDataRead(eq(ctx), anyInt(), any(ByteBuf.class), anyInt(), anyBoolean());
        } finally {
            data.release();
        }
    }

    @Test
    public void dataReadAfterGoAwaySentShouldAllowFramesForStreamCreatedByLocalEndpoint() throws Exception {
        mockGoAwaySentShouldAllowFramesForStreamCreatedByLocalEndpoint();

        final ByteBuf data = dummyData();
        int padding = 10;
        int processedBytes = data.readableBytes() + padding;
        mockFlowControl(processedBytes);
        try {
            decode().onDataRead(ctx, STREAM_ID, data, padding, true);
            verify(localFlow).receiveFlowControlledFrame(eq(stream), eq(data), eq(padding), eq(true));
            verify(localFlow).consumeBytes(eq(stream), eq(processedBytes));

            // Verify that the event was absorbed and not propagated to the observer.
            verify(listener).onDataRead(eq(ctx), anyInt(), any(ByteBuf.class), anyInt(), anyBoolean());
        } finally {
            data.release();
        }
    }

    @Test
    public void dataReadForUnknownStreamShouldApplyFlowControlAndFail() throws Exception {
        when(connection.streamMayHaveExisted(STREAM_ID)).thenReturn(true);
        when(connection.stream(STREAM_ID)).thenReturn(null);
        final ByteBuf data = dummyData();
        final int padding = 10;
        int processedBytes = data.readableBytes() + padding;
        assertThrows(Http2Exception.StreamException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                decode().onDataRead(ctx, STREAM_ID, data, padding, true);
            }
        });
        try {
            verify(localFlow)
                    .receiveFlowControlledFrame(eq((Http2Stream) null), eq(data), eq(padding), eq(true));
            verify(localFlow).consumeBytes(eq((Http2Stream) null), eq(processedBytes));
            verify(localFlow).frameWriter(any(Http2FrameWriter.class));
            verifyNoMoreInteractions(localFlow);
            verify(listener, never()).onDataRead(eq(ctx), anyInt(), any(ByteBuf.class), anyInt(), anyBoolean());
        } finally {
            data.release();
        }
    }

    @Test
    public void dataReadForUnknownStreamThatCouldntExistFail() throws Exception {
        when(connection.streamMayHaveExisted(STREAM_ID)).thenReturn(false);
        when(connection.stream(STREAM_ID)).thenReturn(null);
        final ByteBuf data = dummyData();
        final int padding = 10;
        int processedBytes = data.readableBytes() + padding;
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                try {
                    decode().onDataRead(ctx, STREAM_ID, data, padding, true);
                } catch (Http2Exception ex) {
                    assertThat(ex).isNotInstanceOf(Http2Exception.StreamException.class);
                    throw ex;
                }
            }
        });
        try {
            verify(localFlow)
                    .receiveFlowControlledFrame(eq((Http2Stream) null), eq(data), eq(padding), eq(true));
            verify(localFlow).consumeBytes(eq((Http2Stream) null), eq(processedBytes));
            verify(localFlow).frameWriter(any(Http2FrameWriter.class));
            verifyNoMoreInteractions(localFlow);
            verify(listener, never()).onDataRead(eq(ctx), anyInt(), any(ByteBuf.class), anyInt(), anyBoolean());
        } finally {
            data.release();
        }
    }

    @Test
    public void dataReadForUnknownStreamShouldApplyFlowControl() throws Exception {
        when(connection.stream(STREAM_ID)).thenReturn(null);
        final ByteBuf data = dummyData();
        final int padding = 10;
        int processedBytes = data.readableBytes() + padding;
        try {
            assertThrows(Http2Exception.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    decode().onDataRead(ctx, STREAM_ID, data, padding, true);
                }
            });
            verify(localFlow)
                    .receiveFlowControlledFrame(eq((Http2Stream) null), eq(data), eq(padding), eq(true));
            verify(localFlow).consumeBytes(eq((Http2Stream) null), eq(processedBytes));
            verify(localFlow).frameWriter(any(Http2FrameWriter.class));
            verifyNoMoreInteractions(localFlow);

            // Verify that the event was absorbed and not propagated to the observer.
            verify(listener, never()).onDataRead(eq(ctx), anyInt(), any(ByteBuf.class), anyInt(), anyBoolean());
        } finally {
            data.release();
        }
    }

    @Test
    public void emptyDataFrameShouldApplyFlowControl() throws Exception {
        final ByteBuf data = EMPTY_BUFFER;
        int padding = 0;
        mockFlowControl(0);
        try {
            decode().onDataRead(ctx, STREAM_ID, data, padding, true);
            verify(localFlow).receiveFlowControlledFrame(eq(stream), eq(data), eq(padding), eq(true));

            // Now we ignore the empty bytes inside consumeBytes method, so it will be called once.
            verify(localFlow).consumeBytes(eq(stream), eq(0));

            // Verify that the empty data event was propagated to the observer.
            verify(listener).onDataRead(eq(ctx), eq(STREAM_ID), eq(data), eq(padding), eq(true));
        } finally {
            data.release();
        }
    }

    @Test
    public void dataReadForStreamInInvalidStateShouldThrow() throws Exception {
        // Throw an exception when checking stream state.
        when(stream.state()).thenReturn(Http2Stream.State.CLOSED);
        final ByteBuf data = dummyData();
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                decode().onDataRead(ctx, STREAM_ID, data, 10, true);
            }
        });
        data.release();
    }

    @Test
    public void dataReadForReservedRemoteStreamShouldThrowConnectionError() throws Exception {
        dataReadForReservedStreamShouldThrowConnectionError(RESERVED_REMOTE);
    }

    @Test
    public void dataReadForReservedLocalStreamShouldThrowConnectionError() throws Exception {
        dataReadForReservedStreamShouldThrowConnectionError(RESERVED_LOCAL);
    }

    private void dataReadForReservedStreamShouldThrowConnectionError(Http2Stream.State state) throws Exception {
        when(stream.state()).thenReturn(state);
        final ByteBuf data = dummyData();
        try {
            Http2Exception ex = assertThrows(Http2Exception.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    decode().onDataRead(ctx, STREAM_ID, data, 10, true);
                }
            });
            assertThat(ex).isNotInstanceOf(Http2Exception.StreamException.class);
            assertEquals(PROTOCOL_ERROR, ex.error());
            verify(localFlow).receiveFlowControlledFrame(eq(stream), eq(data), eq(10), eq(true));
            verify(localFlow).consumeBytes(eq(stream), eq(data.readableBytes() + 10));
            verify(listener, never()).onDataRead(eq(ctx), anyInt(), any(ByteBuf.class), anyInt(), anyBoolean());
        } finally {
            data.release();
        }
    }

    @Test
    public void dataReadAfterGoAwaySentForStreamInInvalidStateShouldIgnore() throws Exception {
        // Throw an exception when checking stream state.
        when(stream.state()).thenReturn(Http2Stream.State.CLOSED);
        mockGoAwaySent();
        final ByteBuf data = dummyData();
        try {
            decode().onDataRead(ctx, STREAM_ID, data, 10, true);
            verify(localFlow).receiveFlowControlledFrame(eq(stream), eq(data), eq(10), eq(true));
            verify(listener, never()).onDataRead(eq(ctx), anyInt(), any(ByteBuf.class), anyInt(), anyBoolean());
        } finally {
            data.release();
        }
    }

    @Test
    public void dataReadAfterGoAwaySentOnUnknownStreamShouldIgnore() throws Exception {
        // Throw an exception when checking stream state.
        when(connection.stream(STREAM_ID)).thenReturn(null);
        mockGoAwaySent();
        final ByteBuf data = dummyData();
        try {
            decode().onDataRead(ctx, STREAM_ID, data, 10, true);
            verify(localFlow).receiveFlowControlledFrame((Http2Stream) isNull(), eq(data), eq(10), eq(true));
            verify(listener, never()).onDataRead(eq(ctx), anyInt(), any(ByteBuf.class), anyInt(), anyBoolean());
        } finally {
            data.release();
        }
    }

    @Test
    public void dataReadAfterRstStreamForStreamInInvalidStateShouldIgnore() throws Exception {
        // Throw an exception when checking stream state.
        when(stream.state()).thenReturn(Http2Stream.State.CLOSED);
        when(stream.isResetSent()).thenReturn(true);
        final ByteBuf data = dummyData();
        try {
            decode().onDataRead(ctx, STREAM_ID, data, 10, true);
            verify(localFlow).receiveFlowControlledFrame(eq(stream), eq(data), eq(10), eq(true));
            verify(listener, never()).onDataRead(eq(ctx), anyInt(), any(ByteBuf.class), anyInt(), anyBoolean());
        } finally {
            data.release();
        }
    }

    @Test
    public void dataReadWithEndOfStreamShouldcloseStreamRemote() throws Exception {
        final ByteBuf data = dummyData();
        try {
            decode().onDataRead(ctx, STREAM_ID, data, 10, true);
            verify(localFlow).receiveFlowControlledFrame(eq(stream), eq(data), eq(10), eq(true));
            verify(lifecycleManager).closeStreamRemote(eq(stream), eq(future));
            verify(listener).onDataRead(eq(ctx), eq(STREAM_ID), eq(data), eq(10), eq(true));
        } finally {
            data.release();
        }
    }

    @Test
    public void errorAfterReturningBytesOfEarlierFramesShouldNotReturnNegativeBytes() throws Exception {
        final ByteBuf data = dummyData();
        final int padding = 10;
        // The application still holds 100 bytes of earlier frames.
        final AtomicInteger unconsumed = new AtomicInteger(100 + data.readableBytes() + padding);
        when(localFlow.unconsumedBytes(eq(stream))).thenAnswer(in -> unconsumed.get());
        when(localFlow.consumeBytes(eq(stream), anyInt())).thenAnswer(in -> {
            int numBytes = in.getArgument(1);
            assertThat(numBytes).isNotNegative();
            unconsumed.addAndGet(-numBytes);
            return false;
        });
        final Http2Exception error = Http2Exception.streamError(STREAM_ID, Http2Error.INTERNAL_ERROR, "corrupt");
        when(listener.onDataRead(eq(ctx), eq(STREAM_ID), any(ByteBuf.class), eq(padding), eq(false)))
                .thenAnswer(in -> {
                    // Return everything, including the bytes of the earlier frames, and then fail.
                    localFlow.consumeBytes(stream, unconsumed.get());
                    throw error;
                });
        try {
            assertThatThrownBy(() -> decode().onDataRead(ctx, STREAM_ID, data, padding, false)).isSameAs(error);
            assertThat(unconsumed).hasValue(0);
        } finally {
            data.release();
        }
    }

    @Test
    public void errorDuringDeliveryShouldReturnCorrectNumberOfBytes() throws Exception {
        final ByteBuf data = dummyData();
        final int padding = 10;
        final AtomicInteger unprocessed = new AtomicInteger(data.readableBytes() + padding);
        doAnswer(new Answer<Integer>() {
            @Override
            public Integer answer(InvocationOnMock in) throws Throwable {
                return unprocessed.get();
            }
        }).when(localFlow).unconsumedBytes(eq(stream));
        doAnswer(new Answer<Void>() {
            @Override
            public Void answer(InvocationOnMock in) throws Throwable {
                int delta = (Integer) in.getArguments()[1];
                int newValue = unprocessed.addAndGet(-delta);
                if (newValue < 0) {
                    throw new RuntimeException("Returned too many bytes");
                }
                return null;
            }
        }).when(localFlow).consumeBytes(eq(stream), anyInt());
        // When the listener callback is called, process a few bytes and then throw.
        doAnswer(new Answer<Integer>() {
            @Override
            public Integer answer(InvocationOnMock in) throws Throwable {
                localFlow.consumeBytes(stream, 4);
                throw Http2TestUtil.FAKE_EXCEPTION;
            }
        }).when(listener).onDataRead(eq(ctx), eq(STREAM_ID), any(ByteBuf.class), eq(10), eq(true));
        try {
            assertThrows(RuntimeException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    decode().onDataRead(ctx, STREAM_ID, data, padding, true);
                }
            });
            verify(localFlow)
                    .receiveFlowControlledFrame(eq(stream), eq(data), eq(padding), eq(true));
            verify(listener).onDataRead(eq(ctx), eq(STREAM_ID), eq(data), eq(padding), eq(true));
            assertEquals(0, localFlow.unconsumedBytes(stream));
        } finally {
            data.release();
        }
    }

    @Test
    public void headersReadForUnknownStreamShouldThrow() throws Exception {
        when(connection.stream(STREAM_ID)).thenReturn(null);
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, false);
            }
        });
    }

    @Test
    public void headersReadForStreamThatAlreadySentResetShouldBeIgnored() throws Exception {
        when(stream.isResetSent()).thenReturn(true);
        decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, false);
        verify(remote, never()).createStream(anyInt(), anyBoolean());
        verify(stream, never()).open(anyBoolean());

        // Verify that the event was absorbed and not propagated to the observer.
        verify(listener, never()).onHeadersRead(eq(ctx), anyInt(), any(Http2Headers.class), anyInt(), anyBoolean());
        verify(remote, never()).createStream(anyInt(), anyBoolean());
        verify(stream, never()).open(anyBoolean());
    }

    @Test
    public void headersReadForUnknownStreamAfterGoAwayShouldBeIgnored() throws Exception {
        mockGoAwaySent();
        when(connection.stream(STREAM_ID)).thenReturn(null);
        decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, false);
        verify(remote, never()).createStream(anyInt(), anyBoolean());
        verify(stream, never()).open(anyBoolean());

        // Verify that the event was absorbed and not propagated to the observer.
        verify(listener, never()).onHeadersRead(eq(ctx), anyInt(), any(Http2Headers.class), anyInt(), anyBoolean());
        verify(remote, never()).createStream(anyInt(), anyBoolean());
        verify(stream, never()).open(anyBoolean());
    }

    @Test
    public void headersReadForUnknownStreamShouldCreateStream() throws Exception {
        final int streamId = 5;
        when(remote.createStream(eq(streamId), anyBoolean())).thenReturn(stream);
        decode().onHeadersRead(ctx, streamId, EmptyHttp2Headers.INSTANCE, 0, false);
        verify(remote).createStream(eq(streamId), eq(false));
        verify(listener).onHeadersRead(eq(ctx), eq(streamId), eq(EmptyHttp2Headers.INSTANCE), eq(0),
                eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(false));
    }

    @Test
    public void headersReadForUnknownStreamShouldCreateHalfClosedStream() throws Exception {
        final int streamId = 5;
        when(remote.createStream(eq(streamId), anyBoolean())).thenReturn(stream);
        decode().onHeadersRead(ctx, streamId, EmptyHttp2Headers.INSTANCE, 0, true);
        verify(remote).createStream(eq(streamId), eq(true));
        verify(listener).onHeadersRead(eq(ctx), eq(streamId), eq(EmptyHttp2Headers.INSTANCE), eq(0),
                eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(true));
    }

    @Test
    public void headersReadForPromisedStreamShouldHalfOpenStream() throws Exception {
        when(stream.state()).thenReturn(RESERVED_REMOTE);
        decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, false);
        verify(stream).open(false);
        verify(listener).onHeadersRead(eq(ctx), eq(STREAM_ID), eq(EmptyHttp2Headers.INSTANCE), eq(0),
                eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(false));
    }

    @Test
    public void trailersDoNotEndStreamThrows() throws Exception {
        decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, false);
        // Trailers must end the stream!
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, false);
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {":scheme", ":custom-pseudo-header"})
    public void trailersWithPseudoHeadersThrows(String pseudoHeader) throws Exception {
        decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, false);

        final Http2Headers trailers = new DefaultHttp2Headers(false);
        trailers.add(pseudoHeader, "something");
        Http2Exception ex = assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                decode().onHeadersRead(ctx, STREAM_ID, trailers, 0, true);
            }
        });
        assertEquals(PROTOCOL_ERROR, ex.error());
        assertThat(ex.getMessage()).contains(pseudoHeader);
    }

    // Builds a decoder with validateRequiredPseudoHeaders enabled, primed past the preface.
    private Http2FrameListener strictDecode() throws Exception {
        DefaultHttp2ConnectionDecoder strict = new DefaultHttp2ConnectionDecoder(
                connection, encoder, reader, ALWAYS_VERIFY, true, true, true, true);
        strict.lifecycleManager(lifecycleManager);
        strict.frameListener(listener);
        decode(strict).onSettingsRead(ctx, new Http2Settings());
        return decode(strict);
    }

    private static Http2Headers request() {
        return new DefaultHttp2Headers().method("GET").scheme("https").authority("example.org").path("/");
    }

    private Http2Exception assertHeadersRejected(final Http2FrameListener dec, final Http2Headers headers,
            final boolean endOfStream) throws Http2Exception {
        Http2Exception ex = assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                dec.onHeadersRead(ctx, STREAM_ID, headers, 0, endOfStream);
            }
        });
        assertEquals(PROTOCOL_ERROR, ex.error());
        verify(listener, never()).onHeadersRead(eq(ctx), eq(STREAM_ID), eq(headers), eq(0),
                eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(endOfStream));
        return ex;
    }

    @ParameterizedTest
    @ValueSource(strings = {":method", ":scheme", ":path"})
    public void requestMissingMandatoryPseudoHeaderRejectedWhenEnabled(String missing) throws Exception {
        when(connection.isServer()).thenReturn(true);
        Http2Headers headers = request();
        headers.remove(missing);
        assertThat(assertHeadersRejected(strictDecode(), headers, true).getMessage()).contains(missing);
    }

    @Test
    public void requestEmptyPathRejectedWhenEnabled() throws Exception {
        when(connection.isServer()).thenReturn(true);
        // Disable header-level validation so the empty :path reaches the decoder's own check.
        Http2Headers headers = new DefaultHttp2Headers(false)
                .method("GET").scheme("https").authority("example.org").path("");
        assertThat(assertHeadersRejected(strictDecode(), headers, true).getMessage()).contains(":path");
    }

    @Test
    public void emptyRequestRejectedWhenEnabled() throws Exception {
        when(connection.isServer()).thenReturn(true);
        assertHeadersRejected(strictDecode(), EmptyHttp2Headers.INSTANCE, true);
    }

    @Test
    public void validRequestAcceptedWhenEnabled() throws Exception {
        when(connection.isServer()).thenReturn(true);
        Http2Headers headers = request();
        strictDecode().onHeadersRead(ctx, STREAM_ID, headers, 0, true);
        verify(listener).onHeadersRead(eq(ctx), eq(STREAM_ID), eq(headers), eq(0),
                eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(true));
    }

    @Test
    public void connectRequestWithoutSchemeAndPathAcceptedWhenEnabled() throws Exception {
        when(connection.isServer()).thenReturn(true);
        // A CONNECT request (RFC 9113, 8.5) omits :scheme and :path and only carries :authority.
        Http2Headers headers = new DefaultHttp2Headers().method("CONNECT").authority("example.org:443");
        strictDecode().onHeadersRead(ctx, STREAM_ID, headers, 0, false);
        verify(listener).onHeadersRead(eq(ctx), eq(STREAM_ID), eq(headers), eq(0),
                eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(false));
    }

    @Test
    public void connectRequestMissingAuthorityRejectedWhenEnabled() throws Exception {
        when(connection.isServer()).thenReturn(true);
        Http2Headers headers = new DefaultHttp2Headers().method("CONNECT");
        assertThat(assertHeadersRejected(strictDecode(), headers, false).getMessage()).contains(":authority");
    }

    @Test
    public void extendedConnectRequiresSchemeAndPathWhenEnabled() throws Exception {
        when(connection.isServer()).thenReturn(true);
        // Extended CONNECT (RFC 8441) is identified by :protocol and must include :scheme and :path.
        Http2Headers headers = new DefaultHttp2Headers().method("CONNECT").authority("example.org");
        headers.add(Http2Headers.PseudoHeaderName.PROTOCOL.value(), "websocket");
        assertThat(assertHeadersRejected(strictDecode(), headers, false).getMessage()).contains(":scheme");
    }

    @Test
    public void extendedConnectAcceptedWhenEnabled() throws Exception {
        when(connection.isServer()).thenReturn(true);
        Http2Headers headers = new DefaultHttp2Headers().method("CONNECT").scheme("https")
                .authority("example.org").path("/chat");
        headers.add(Http2Headers.PseudoHeaderName.PROTOCOL.value(), "websocket");
        strictDecode().onHeadersRead(ctx, STREAM_ID, headers, 0, false);
        verify(listener).onHeadersRead(eq(ctx), eq(STREAM_ID), eq(headers), eq(0),
                eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(false));
    }

    @Test
    public void responseMissingStatusRejectedWhenEnabled() throws Exception {
        // isServer() defaults to false, so inbound HEADERS are treated as a response.
        assertThat(assertHeadersRejected(strictDecode(), EmptyHttp2Headers.INSTANCE, true).getMessage())
                .contains(":status");
    }

    @Test
    public void validResponseAcceptedWhenEnabled() throws Exception {
        Http2Headers headers = new DefaultHttp2Headers().status("200");
        strictDecode().onHeadersRead(ctx, STREAM_ID, headers, 0, true);
        verify(listener).onHeadersRead(eq(ctx), eq(STREAM_ID), eq(headers), eq(0),
                eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(true));
    }

    @Test
    public void trailersNotRequiredToCarryPseudoHeadersWhenEnabled() throws Exception {
        when(connection.isServer()).thenReturn(true);
        Http2FrameListener dec = strictDecode();
        // Valid initial request headers.
        dec.onHeadersRead(ctx, STREAM_ID, request(), 0, false);
        // Trailers carry no pseudo-headers and must still be accepted (check applies to initial HEADERS only).
        Http2Headers trailers = new DefaultHttp2Headers().add("x-trailer", "value");
        dec.onHeadersRead(ctx, STREAM_ID, trailers, 0, true);
        verify(listener).onHeadersRead(eq(ctx), eq(STREAM_ID), eq(trailers), eq(0),
                eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(true));
    }

    @Test
    public void defaultDecoderDoesNotValidateMandatoryPseudoHeaders() throws Exception {
        when(connection.isServer()).thenReturn(true);
        // The default decoder has validateRequiredPseudoHeaders disabled, so an empty request is accepted.
        decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, true);
        verify(listener).onHeadersRead(eq(ctx), eq(STREAM_ID), eq(EmptyHttp2Headers.INSTANCE), eq(0),
                eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(true));
    }

    @Test
    public void tooManyHeadersEOSThrows() throws Exception {
        tooManyHeaderThrows(true);
    }

    @Test
    public void tooManyHeadersNoEOSThrows() throws Exception {
        tooManyHeaderThrows(false);
    }

    private void tooManyHeaderThrows(final boolean eos) throws Exception {
        decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, false);
        decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, true);
        // We already received the trailers!
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, eos);
            }
        });
    }

    private static Http2Headers informationalHeaders() {
        Http2Headers headers = new DefaultHttp2Headers();
        headers.status(HttpResponseStatus.CONTINUE.codeAsText());
        return headers;
    }

    @Test
    public void infoHeadersAndTrailersAllowed() throws Exception {
        infoHeadersAndTrailersAllowed(true, 1);
    }

    @Test
    public void multipleInfoHeadersAndTrailersAllowed() throws Exception {
        infoHeadersAndTrailersAllowed(true, 10);
    }

    @Test
    public void infoHeadersAndTrailersNoEOSThrows() throws Exception {
        infoHeadersAndTrailersAllowed(false, 1);
    }

    @Test
    public void multipleInfoHeadersAndTrailersNoEOSThrows() throws Exception {
        infoHeadersAndTrailersAllowed(false, 10);
    }

    private void infoHeadersAndTrailersAllowed(final boolean eos, int infoHeaderCount)
            throws Exception {
        for (int i = 0; i < infoHeaderCount; ++i) {
            decode().onHeadersRead(ctx, STREAM_ID, informationalHeaders(), 0, false);
        }
        decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, false);
        if (eos) {
            decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, eos);
        } else {
            assertThrows(Http2Exception.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, eos);
                }
            });
        }
    }

    @Test
    public void headersReadForPromisedStreamShouldCloseStream() throws Exception {
        when(stream.state()).thenReturn(RESERVED_REMOTE);
        decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, true);
        verify(stream).open(true);
        verify(lifecycleManager).closeStreamRemote(eq(stream), eq(future));
        verify(listener).onHeadersRead(eq(ctx), eq(STREAM_ID), eq(EmptyHttp2Headers.INSTANCE), eq(0),
                eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(true));
    }

    @Test
    public void headersDependencyNotCreatedShouldCreateAndSucceed() throws Exception {
        final short weight = 1;
        decode().onHeadersRead(ctx, STREAM_ID, EmptyHttp2Headers.INSTANCE, STREAM_DEPENDENCY_ID,
                weight, true, 0, true);
        verify(listener).onHeadersRead(eq(ctx), eq(STREAM_ID), eq(EmptyHttp2Headers.INSTANCE), eq(STREAM_DEPENDENCY_ID),
                eq(weight), eq(true), eq(0), eq(true));
        verify(remoteFlow).updateDependencyTree(eq(STREAM_ID), eq(STREAM_DEPENDENCY_ID), eq(weight), eq(true));
        verify(lifecycleManager).closeStreamRemote(eq(stream), any(ChannelFuture.class));
    }

    @Test
    public void pushPromiseReadAfterGoAwaySentShouldBeIgnored() throws Exception {
        mockGoAwaySent();
        decode().onPushPromiseRead(ctx, STREAM_ID, PUSH_STREAM_ID, EmptyHttp2Headers.INSTANCE, 0);
        verify(remote, never()).reservePushStream(anyInt(), any(Http2Stream.class));
        verify(listener, never()).onPushPromiseRead(eq(ctx), anyInt(), anyInt(), any(Http2Headers.class), anyInt());
    }

    @Test
    public void pushPromiseReadAfterGoAwayShouldAllowFramesForStreamCreatedByLocalEndpoint() throws Exception {
        mockGoAwaySentShouldAllowFramesForStreamCreatedByLocalEndpoint();
        decode().onPushPromiseRead(ctx, STREAM_ID, PUSH_STREAM_ID, EmptyHttp2Headers.INSTANCE, 0);
        verify(remote).reservePushStream(anyInt(), any(Http2Stream.class));
        verify(listener).onPushPromiseRead(eq(ctx), anyInt(), anyInt(), any(Http2Headers.class), anyInt());
    }

    @Test
    public void pushPromiseReadForUnknownStreamShouldThrow() throws Exception {
        when(connection.stream(STREAM_ID)).thenReturn(null);
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                decode().onPushPromiseRead(ctx, STREAM_ID, PUSH_STREAM_ID, EmptyHttp2Headers.INSTANCE, 0);
            }
        });
    }

    @Test
    public void pushPromiseReadShouldSucceed() throws Exception {
        decode().onPushPromiseRead(ctx, STREAM_ID, PUSH_STREAM_ID, EmptyHttp2Headers.INSTANCE, 0);
        verify(remote).reservePushStream(eq(PUSH_STREAM_ID), eq(stream));
        verify(listener).onPushPromiseRead(eq(ctx), eq(STREAM_ID), eq(PUSH_STREAM_ID),
                eq(EmptyHttp2Headers.INSTANCE), eq(0));
    }

    // The promised stream must still be reserved (i.e. its existence tracked by the connection) even when the
    // Http2PromisedRequestVerifier subsequently rejects the promised request, so that the stream ID cannot be
    // silently reused or its book keeping lost. A follow-up frame for that stream must then be rejected with a
    // stream error rather than a connection error, since the connection is now aware of the stream.
    @Test
    public void pushPromiseReadRejectedByVerifierShouldStillReserveStream() throws Exception {
        Http2PromisedRequestVerifier verifier = new Http2PromisedRequestVerifier() {
            @Override
            public boolean isAuthoritative(ChannelHandlerContext ctx, Http2Headers headers) {
                return false;
            }

            @Override
            public boolean isCacheable(Http2Headers headers) {
                return true;
            }

            @Override
            public boolean isSafe(Http2Headers headers) {
                return true;
            }
        };
        DefaultHttp2ConnectionDecoder rejecting =
                new DefaultHttp2ConnectionDecoder(connection, encoder, reader, verifier);
        rejecting.lifecycleManager(lifecycleManager);
        rejecting.frameListener(listener);
        // Prime the decoder past the connection preface so PUSH_PROMISE is not treated as an unexpected
        // first frame.
        decode(rejecting).onSettingsRead(ctx, new Http2Settings());
        final Http2FrameListener dec = decode(rejecting);

        Http2Exception ex = assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                dec.onPushPromiseRead(ctx, STREAM_ID, PUSH_STREAM_ID, EmptyHttp2Headers.INSTANCE, 0);
            }
        });
        assertEquals(PROTOCOL_ERROR, ex.error());
        assertEquals(PUSH_STREAM_ID, Http2Exception.streamId(ex));

        verify(remote).reservePushStream(eq(PUSH_STREAM_ID), eq(stream));
        verify(listener, never()).onPushPromiseRead(eq(ctx), anyInt(), anyInt(), any(Http2Headers.class), anyInt());

        // Because the promised stream was reserved despite the rejection, the connection now knows about its
        // existence. A follow-up HEADERS frame for that stream (e.g. once it has been reset and closed) must
        // therefore be rejected with a stream error scoped to that stream, rather than a connection error.
        when(connection.stream(PUSH_STREAM_ID)).thenReturn(pushStream);
        when(pushStream.state()).thenReturn(Http2Stream.State.CLOSED);
        Http2Exception followUpEx = assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                dec.onHeadersRead(ctx, PUSH_STREAM_ID, EmptyHttp2Headers.INSTANCE, 0, true);
            }
        });
        assertEquals(STREAM_CLOSED, followUpEx.error());
        assertEquals(PUSH_STREAM_ID, Http2Exception.streamId(followUpEx));
    }

    // A PUSH_PROMISE field block always carries a request header set (RFC 9113, 8.4.1). When required
    // pseudo-header validation is enabled, an incomplete promised request MUST be rejected with a PROTOCOL_ERROR
    // on the promised stream, not the stream that carried the PUSH_PROMISE frame.
    @Test
    public void pushPromiseIncompleteRequestRejectedWhenEnabled() throws Exception {
        final Http2FrameListener dec = strictDecode();
        Http2Exception ex = assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                dec.onPushPromiseRead(ctx, STREAM_ID, PUSH_STREAM_ID, EmptyHttp2Headers.INSTANCE, 0);
            }
        });
        assertEquals(PROTOCOL_ERROR, ex.error());
        assertEquals(PUSH_STREAM_ID, Http2Exception.streamId(ex));
        verify(remote).reservePushStream(eq(PUSH_STREAM_ID), any(Http2Stream.class));
        verify(listener, never()).onPushPromiseRead(eq(ctx), anyInt(), anyInt(), any(Http2Headers.class), anyInt());
    }

    @Test
    public void pushPromiseCompleteRequestAcceptedWhenEnabled() throws Exception {
        Http2Headers headers = request();
        strictDecode().onPushPromiseRead(ctx, STREAM_ID, PUSH_STREAM_ID, headers, 0);
        verify(remote).reservePushStream(eq(PUSH_STREAM_ID), eq(stream));
        verify(listener).onPushPromiseRead(eq(ctx), eq(STREAM_ID), eq(PUSH_STREAM_ID), eq(headers), eq(0));
    }

    // https://www.rfc-editor.org/rfc/rfc9113.html#name-server-push
    // Promised requests cannot include any content or a trailer section.
    @Test
    public void testPromiseWithContentLength() throws Exception {
        Http2FrameListener dec = strictDecode();
        Http2Headers headers = request().setInt(HttpHeaderNames.CONTENT_LENGTH, 10);
        assertThrows(Http2Exception.class, () ->
            dec.onPushPromiseRead(ctx, STREAM_ID, PUSH_STREAM_ID, headers, 0));
    }

    // https://www.rfc-editor.org/rfc/rfc9113.html#name-server-push
    // Promised requests cannot include any content or a trailer section.
    @Test
    public void testPromiseWithContentLengthOfZero() throws Exception {
        Http2FrameListener dec = strictDecode();
        Http2Headers headers = request().setInt(HttpHeaderNames.CONTENT_LENGTH, 0);
        dec.onPushPromiseRead(ctx, STREAM_ID, PUSH_STREAM_ID, headers, 0);
        verify(remote).reservePushStream(eq(PUSH_STREAM_ID), eq(stream));
        verify(listener).onPushPromiseRead(eq(ctx), eq(STREAM_ID), eq(PUSH_STREAM_ID), eq(headers), eq(0));
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "1,2", "99999999999999999999"})
    public void testPromiseWithInvalidContentLength(String contentLength) throws Exception {
        final Http2FrameListener dec = decode();
        final Http2Headers headers = new DefaultHttp2Headers(false)
                .method("GET").scheme("https").authority("example.org").path("/")
                .set(HttpHeaderNames.CONTENT_LENGTH, contentLength);
        Http2Exception ex = assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                dec.onPushPromiseRead(ctx, STREAM_ID, PUSH_STREAM_ID, headers, 0);
            }
        });
        assertEquals(PROTOCOL_ERROR, ex.error());
        assertEquals(PUSH_STREAM_ID, Http2Exception.streamId(ex));
        verify(listener, never()).onPushPromiseRead(eq(ctx), anyInt(), anyInt(), any(Http2Headers.class), anyInt());
    }

    @Test
    public void priorityReadAfterGoAwaySentShouldAllowFramesForStreamCreatedByLocalEndpoint() throws Exception {
        mockGoAwaySentShouldAllowFramesForStreamCreatedByLocalEndpoint();
        decode().onPriorityRead(ctx, STREAM_ID, 0, (short) 255, true);
        verify(remoteFlow).updateDependencyTree(eq(STREAM_ID), eq(0), eq((short) 255), eq(true));
        verify(listener).onPriorityRead(eq(ctx), anyInt(), anyInt(), anyShort(), anyBoolean());
    }

    @Test
    public void priorityReadForUnknownStreamShouldNotBeIgnored() throws Exception {
        when(connection.stream(STREAM_ID)).thenReturn(null);
        decode().onPriorityRead(ctx, STREAM_ID, 0, (short) 255, true);
        verify(remoteFlow).updateDependencyTree(eq(STREAM_ID), eq(0), eq((short) 255), eq(true));
        verify(listener).onPriorityRead(eq(ctx), eq(STREAM_ID), eq(0), eq((short) 255), eq(true));
    }

    @Test
    public void priorityReadShouldNotCreateNewStream() throws Exception {
        when(connection.streamMayHaveExisted(STREAM_ID)).thenReturn(false);
        when(connection.stream(STREAM_ID)).thenReturn(null);
        decode().onPriorityRead(ctx, STREAM_ID, STREAM_DEPENDENCY_ID, (short) 255, true);
        verify(remoteFlow).updateDependencyTree(eq(STREAM_ID), eq(STREAM_DEPENDENCY_ID), eq((short) 255), eq(true));
        verify(listener).onPriorityRead(eq(ctx), eq(STREAM_ID), eq(STREAM_DEPENDENCY_ID), eq((short) 255), eq(true));
        verify(remote, never()).createStream(eq(STREAM_ID), anyBoolean());
        verify(stream, never()).open(anyBoolean());
    }

    @Test
    public void windowUpdateReadAfterGoAwaySentShouldBeIgnored() throws Exception {
        mockGoAwaySent();
        decode().onWindowUpdateRead(ctx, STREAM_ID, 10);
        verify(remoteFlow, never()).incrementWindowSize(any(Http2Stream.class), anyInt());
        verify(listener, never()).onWindowUpdateRead(eq(ctx), anyInt(), anyInt());
    }

    @Test
    public void windowUpdateReadAfterGoAwaySentShouldAllowFramesForStreamCreatedByLocalEndpoint() throws Exception {
        mockGoAwaySentShouldAllowFramesForStreamCreatedByLocalEndpoint();
        decode().onWindowUpdateRead(ctx, STREAM_ID, 10);
        verify(remoteFlow).incrementWindowSize(any(Http2Stream.class), anyInt());
        verify(listener).onWindowUpdateRead(eq(ctx), anyInt(), anyInt());
    }

    @Test
    public void windowUpdateReadForUnknownStreamShouldThrow() throws Exception {
        when(connection.streamMayHaveExisted(STREAM_ID)).thenReturn(false);
        when(connection.stream(STREAM_ID)).thenReturn(null);
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                decode().onWindowUpdateRead(ctx, STREAM_ID, 10);
            }
        });
    }

    @Test
    public void windowUpdateReadForUnknownStreamShouldBeIgnored() throws Exception {
        when(connection.stream(STREAM_ID)).thenReturn(null);
        decode().onWindowUpdateRead(ctx, STREAM_ID, 10);
        verify(remoteFlow, never()).incrementWindowSize(any(Http2Stream.class), anyInt());
        verify(listener, never()).onWindowUpdateRead(eq(ctx), anyInt(), anyInt());
    }

    @Test
    public void windowUpdateReadShouldSucceed() throws Exception {
        decode().onWindowUpdateRead(ctx, STREAM_ID, 10);
        verify(remoteFlow).incrementWindowSize(eq(stream), eq(10));
        verify(listener).onWindowUpdateRead(eq(ctx), eq(STREAM_ID), eq(10));
    }

    @Test
    public void rstStreamReadAfterGoAwayShouldSucceed() throws Exception {
        when(connection.goAwaySent()).thenReturn(true);
        decode().onRstStreamRead(ctx, STREAM_ID, PROTOCOL_ERROR.code());
        verify(lifecycleManager).closeStream(eq(stream), eq(future));
        verify(listener).onRstStreamRead(eq(ctx), anyInt(), anyLong());
    }

    @Test
    public void rstStreamReadForUnknownStreamShouldThrow() throws Exception {
        when(connection.streamMayHaveExisted(STREAM_ID)).thenReturn(false);
        when(connection.stream(STREAM_ID)).thenReturn(null);
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                decode().onRstStreamRead(ctx, STREAM_ID, PROTOCOL_ERROR.code());
            }
        });
    }

    @Test
    public void rstStreamReadForUnknownStreamShouldBeIgnored() throws Exception {
        when(connection.stream(STREAM_ID)).thenReturn(null);
        decode().onRstStreamRead(ctx, STREAM_ID, PROTOCOL_ERROR.code());
        verify(lifecycleManager, never()).closeStream(eq(stream), eq(future));
        verify(listener, never()).onRstStreamRead(eq(ctx), anyInt(), anyLong());
    }

    @Test
    public void rstStreamReadShouldCloseStream() throws Exception {
        decode().onRstStreamRead(ctx, STREAM_ID, PROTOCOL_ERROR.code());
        verify(lifecycleManager).closeStream(eq(stream), eq(future));
        verify(listener).onRstStreamRead(eq(ctx), eq(STREAM_ID), eq(PROTOCOL_ERROR.code()));
    }

    @Test
    public void rstStreamOnIdleStreamShouldThrow() throws Exception {
        when(stream.state()).thenReturn(IDLE);
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                decode().onRstStreamRead(ctx, STREAM_ID, PROTOCOL_ERROR.code());
            }
        });
        verify(listener, never()).onRstStreamRead(any(ChannelHandlerContext.class), anyInt(), anyLong());
    }

    @Test
    public void pingReadWithAckShouldNotifyListener() throws Exception {
        decode().onPingAckRead(ctx, 0L);
        verify(listener).onPingAckRead(eq(ctx), eq(0L));
    }

    @Test
    public void pingReadShouldReplyWithAck() throws Exception {
        decode().onPingRead(ctx, 0L);
        verify(encoder).writePing(eq(ctx), eq(true), eq(0L), eq(promise));
        verify(listener, never()).onPingAckRead(eq(ctx), any(long.class));
    }

    @Test
    public void pingReadShouldRespectNoAutoAck() throws Exception {
        ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);
        when(ctx.newPromise()).thenReturn(promise);
        Http2ConnectionEncoder encoder = mock(Http2ConnectionEncoder.class);
        Http2ConnectionDecoder decoder = new DefaultHttp2ConnectionDecoder(connection, encoder, reader,
                ALWAYS_VERIFY, true, false);
        Http2FrameListener listener = mock(Http2FrameListener.class);
        setupCodec(ctx, encoder, decoder, listener);
        decode(decoder).onPingRead(ctx, 0L);
        verify(encoder, never()).writePing(eq(ctx), eq(true), eq(0L), eq(promise));
    }

    @Test
    public void settingsReadWithAckShouldNotifyListener() throws Exception {
        decode().onSettingsAckRead(ctx);
        // Take into account the time this was called during setup().
        verify(listener, times(2)).onSettingsAckRead(eq(ctx));
    }

    @Test
    public void settingsReadShouldSetValues() throws Exception {
        Http2Settings settings = new Http2Settings();
        settings.pushEnabled(true);
        settings.initialWindowSize(123);
        settings.maxConcurrentStreams(456);
        settings.headerTableSize(789);
        decode().onSettingsRead(ctx, settings);
        verify(encoder).remoteSettings(settings);
        verify(listener).onSettingsRead(eq(ctx), eq(settings));
    }

    @Test
    public void goAwayShouldReadShouldUpdateConnectionState() throws Exception {
        decode().onGoAwayRead(ctx, 1, 2L, EMPTY_BUFFER);
        verify(connection).goAwayReceived(eq(1), eq(2L), eq(EMPTY_BUFFER));
        verify(listener).onGoAwayRead(eq(ctx), eq(1), eq(2L), eq(EMPTY_BUFFER));
    }

    @Test
    public void dataContentLengthMissmatch() throws Exception {
        dataContentLengthInvalid(false);
    }

    @Test
    public void dataContentLengthInvalid() throws Exception {
        dataContentLengthInvalid(true);
    }

    private void dataContentLengthInvalid(boolean negative) throws Exception {
        final ByteBuf data = dummyData();
        final int padding = 10;
        int processedBytes = data.readableBytes() + padding;
        mockFlowControl(processedBytes);
        try {
            if (negative) {
                assertThrows(Http2Exception.StreamException.class, new Executable() {
                    @Override
                    public void execute() throws Throwable {
                        decode().onHeadersRead(ctx, STREAM_ID, new DefaultHttp2Headers()
                                .setLong(HttpHeaderNames.CONTENT_LENGTH, -1L), padding, false);
                    }
                });
            } else {
                decode().onHeadersRead(ctx, STREAM_ID, new DefaultHttp2Headers()
                        .setLong(HttpHeaderNames.CONTENT_LENGTH, 1L), padding, false);
                assertThrows(Http2Exception.StreamException.class, new Executable() {
                    @Override
                    public void execute() throws Throwable {
                        decode().onDataRead(ctx, STREAM_ID, data, padding, true);
                    }
                });
                verify(localFlow).receiveFlowControlledFrame(eq(stream), eq(data), eq(padding), eq(true));
                verify(localFlow).consumeBytes(eq(stream), eq(processedBytes));

                verify(listener, times(1)).onHeadersRead(eq(ctx), anyInt(),
                        any(Http2Headers.class), eq(0), eq(DEFAULT_PRIORITY_WEIGHT), eq(false),
                        eq(padding), eq(false));
            }
            // Verify that the event was absorbed and not propagated to the observer.
            verify(listener, never()).onDataRead(eq(ctx), anyInt(), any(ByteBuf.class), anyInt(), anyBoolean());
        } finally {
            data.release();
        }
    }

    @Test
    public void headersContentLengthPositiveSign() throws Exception {
        headersContentLengthSign("+1");
    }

    @Test
    public void headersContentLengthNegativeSign() throws Exception {
        headersContentLengthSign("-1");
    }

    private void headersContentLengthSign(final String length) throws Exception {
        final int padding = 10;
        when(connection.isServer()).thenReturn(true);

        assertThrows(Http2Exception.StreamException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                decode().onHeadersRead(ctx, STREAM_ID, new DefaultHttp2Headers()
                        .set(HttpHeaderNames.CONTENT_LENGTH, length), padding, false);
            }
        });

        // Verify that the event was absorbed and not propagated to the observer.
        verify(listener, never()).onHeadersRead(eq(ctx), anyInt(),
                any(Http2Headers.class), anyInt(), anyShort(), anyBoolean(), anyInt(), anyBoolean());
    }

    @Test
    public void headersContentLengthMissmatch() throws Exception {
        headersContentLength(false);
    }

    @Test
    public void headersContentLengthInvalid() throws Exception {
        headersContentLength(true);
    }

    private void headersContentLength(final boolean negative) throws Exception {
        final int padding = 10;
        when(connection.isServer()).thenReturn(true);
        assertThrows(Http2Exception.StreamException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                decode().onHeadersRead(ctx, STREAM_ID, new DefaultHttp2Headers()
                        .setLong(HttpHeaderNames.CONTENT_LENGTH, negative ? -1L : 1L), padding, true);
            }
        });

        // Verify that the event was absorbed and not propagated to the observer.
        verify(listener, never()).onHeadersRead(eq(ctx), anyInt(),
                any(Http2Headers.class), anyInt(), anyShort(), anyBoolean(), anyInt(), anyBoolean());
    }

    @Test
    public void multipleHeadersContentLengthSame() throws Exception {
        multipleHeadersContentLength(true);
    }

    @Test
    public void multipleHeadersContentLengthDifferent() throws Exception {
        multipleHeadersContentLength(false);
    }

    private void multipleHeadersContentLength(boolean same) throws Exception {
        final int padding = 10;
        when(connection.isServer()).thenReturn(true);
        final Http2Headers headers = new DefaultHttp2Headers();
        if (same) {
            headers.addLong(HttpHeaderNames.CONTENT_LENGTH, 0);
            headers.addLong(HttpHeaderNames.CONTENT_LENGTH, 0);
        } else {
            headers.addLong(HttpHeaderNames.CONTENT_LENGTH, 0);
            headers.addLong(HttpHeaderNames.CONTENT_LENGTH, 1);
        }

        if (same) {
            decode().onHeadersRead(ctx, STREAM_ID, headers, padding, true);
            verify(listener, times(1)).onHeadersRead(eq(ctx), anyInt(),
                    any(Http2Headers.class), anyInt(), anyShort(), anyBoolean(), anyInt(), anyBoolean());
            assertEquals(1, headers.getAll(HttpHeaderNames.CONTENT_LENGTH).size());
        } else {
            assertThrows(Http2Exception.StreamException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    decode().onHeadersRead(ctx, STREAM_ID, headers, padding, true);
                }
            });

            // Verify that the event was absorbed and not propagated to the observer.
            verify(listener, never()).onHeadersRead(eq(ctx), anyInt(),
                    any(Http2Headers.class), anyInt(), anyShort(), anyBoolean(), anyInt(), anyBoolean());
        }
    }

    @Test
    public void clientResponseContentLengthZeroDataAllowedFor204() throws Exception {
        verifyNoContentResponseContentLengthAllowed(HttpResponseStatus.NO_CONTENT.codeAsText(), false);
    }

    @Test
    public void clientResponseContentLengthZeroDataAllowedFor304() throws Exception {
        verifyNoContentResponseContentLengthAllowed(HttpResponseStatus.NOT_MODIFIED.codeAsText(), false);
    }

    @Test
    public void clientResponseContentLengthZeroDataAllowedForHeadRequest() throws Exception {
        // Mark stream as a HEAD request via stream property
        when(stream.getProperty(HEAD_REQUEST_KEY)).thenReturn(Boolean.TRUE);
        verifyNoContentResponseContentLengthAllowed(HttpResponseStatus.OK.codeAsText(), false);
    }

    @Test
    public void clientResponseContentLengthZeroDataRejectedForStandard200() throws Exception {
        verifyNoContentResponseContentLengthRejected(HttpResponseStatus.OK.codeAsText());
    }

    @Test
    public void clientResponseContentLengthZeroDataRejectedForStandard404() throws Exception {
        verifyNoContentResponseContentLengthRejected(HttpResponseStatus.NOT_FOUND.codeAsText());
    }

    private void verifyNoContentResponseContentLengthRejected(CharSequence status) throws Exception {
        when(connection.isServer()).thenReturn(false);
        mockFlowControl(0);
        Http2Headers headers = new DefaultHttp2Headers()
                .status(status)
                .setLong(HttpHeaderNames.CONTENT_LENGTH, 5L);
        //Inbound headers with content length 5
        decode().onHeadersRead(ctx, STREAM_ID, headers, 0, false);
        assertThrows(Http2Exception.StreamException.class, () -> {
            decode().onDataRead(ctx, STREAM_ID, EMPTY_BUFFER, 0, true);
        });
        // Verify remote stream was NOT closed cleanly by lifecycleManager
        verify(lifecycleManager, never()).closeStreamRemote(eq(stream), any(ChannelFuture.class));
    }

    private void verifyNoContentResponseContentLengthAllowed(CharSequence status, boolean isServer) throws Exception {
        when(connection.isServer()).thenReturn(isServer);
        mockFlowControl(0);
        Http2Headers headers = new DefaultHttp2Headers()
                .status(status)
                .setLong(HttpHeaderNames.CONTENT_LENGTH, 5L);
        // Inbound headers with content length 5 (end of stream false)
        decode().onHeadersRead(ctx, STREAM_ID, headers, 0, false);
        verify(listener, times(1)).onHeadersRead(eq(ctx), eq(STREAM_ID), eq(headers), eq(0),
                                                 eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(false));

        //Inbound empty DATA frame with END_STREAM true
        decode().onDataRead(ctx, STREAM_ID, EMPTY_BUFFER, 0, true);
        verify(listener, times(1)).onDataRead(eq(ctx), eq(STREAM_ID), eq(EMPTY_BUFFER), eq(0), eq(true));
        verify(lifecycleManager, times(1)).closeStreamRemote(eq(stream), eq(future));
    }

    @Test
    public void clientResponseContentLengthPartialDataRejectedEvenForNoContentResponse() throws Exception {
        // RFC 9113: 204/304/HEAD may carry non-zero content-length ONLY with 0 DATA bytes.
        // If ANY data is received (seen > 0) but seen < expected, it MUST be rejected as PROTOCOL_ERROR.
        final ByteBuf data = Unpooled.copiedBuffer("a", UTF_8);
        final int padding = 0;
        try {
            Http2Headers headers = new DefaultHttp2Headers()
                    .status(HttpResponseStatus.NO_CONTENT.codeAsText())
                    .setLong(HttpHeaderNames.CONTENT_LENGTH, 5L);

            //Receive 204 headers with content-length 5
            decode().onHeadersRead(ctx, STREAM_ID, headers, padding, false);

            assertThrows(Http2Exception.StreamException.class,
                         () -> decode().onDataRead(ctx, STREAM_ID, data, padding, true));
        } finally {
            data.release();
        }
    }

    @Test
    public void clientPushedHeadResponseContentLengthZeroDataAllowed() throws Exception {
        int promisedStreamId = 2;
        Http2Stream pushStream = mock(Http2Stream.class);
        when(connection.stream(promisedStreamId)).thenReturn(pushStream);
        when(pushStream.id()).thenReturn(promisedStreamId);

        //Receive PUSH_PROMISE with :method = HEAD
        Http2Headers promisedHeaders = new DefaultHttp2Headers()
                .method(HttpMethod.HEAD.asciiName())
                .scheme("https")
                .authority("localhost")
                .path("/resource");
        decode().onPushPromiseRead(ctx, STREAM_ID, promisedStreamId, promisedHeaders, 0);
        //Verify HEAD_REQUEST_KEY property was set on promisedStream
        verify(pushStream, times(1)).setProperty(eq(HEAD_REQUEST_KEY), eq(Boolean.TRUE));

        when(pushStream.getProperty(HEAD_REQUEST_KEY)).thenReturn(Boolean.TRUE);
        when(connection.isServer()).thenReturn(false);
        when(pushStream.state()).thenReturn(Http2Stream.State.HALF_CLOSED_LOCAL);
        mockFlowControl(0);
        Http2Headers responseHeaders = new DefaultHttp2Headers()
                .status(HttpResponseStatus.OK.codeAsText())
                .setLong(HttpHeaderNames.CONTENT_LENGTH, 5L);
        decode().onHeadersRead(ctx, promisedStreamId, responseHeaders, 0, false);
        decode().onDataRead(ctx, promisedStreamId, EMPTY_BUFFER, 0, true);

        verify(listener, times(1)).onDataRead(eq(ctx), eq(promisedStreamId), eq(EMPTY_BUFFER), eq(0), eq(true));
        verify(lifecycleManager, times(1)).closeStreamRemote(eq(pushStream), eq(future));
    }

    @Test
    public void clientPushedGetResponseContentLengthZeroDataRejected() throws Exception {
        int promisedStreamId = 2;
        Http2Stream pushStream = mock(Http2Stream.class);
        when(connection.stream(promisedStreamId)).thenReturn(pushStream);
        when(pushStream.id()).thenReturn(promisedStreamId);

        Map<Http2Connection.PropertyKey, Object> properties = new HashMap<>();

        doAnswer(inv -> {
            properties.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(pushStream).setProperty(any(), any());

        when(pushStream.getProperty(any())).thenAnswer(inv -> properties.get(inv.getArgument(0)));
        when(pushStream.removeProperty(any())).thenAnswer(inv -> properties.remove(inv.getArgument(0)));

        Http2Headers promiseHeaders = new DefaultHttp2Headers()
                .method(HttpMethod.GET.asciiName())
                .scheme("https")
                .authority("localhost")
                .path("/resource");
        decode().onPushPromiseRead(ctx, STREAM_ID, promisedStreamId, promiseHeaders, 0);

        verify(pushStream, never()).setProperty(eq(HEAD_REQUEST_KEY), any());
        when(connection.isServer()).thenReturn(false);
        when(pushStream.state()).thenReturn(Http2Stream.State.HALF_CLOSED_LOCAL);
        mockFlowControl(0);

        Http2Headers responseHeaders = new DefaultHttp2Headers()
                .status(HttpResponseStatus.OK.codeAsText())
                .setLong(HttpHeaderNames.CONTENT_LENGTH, 5L);
        decode().onHeadersRead(ctx, promisedStreamId, responseHeaders, 0, false);

        assertThrows(Http2Exception.StreamException.class, () -> {
            decode().onDataRead(ctx, promisedStreamId, EMPTY_BUFFER, 0, true);
        });
        verify(lifecycleManager, never()).closeStreamRemote(eq(pushStream), any(ChannelFuture.class));
    }

    @Test
    public void serverRejectsResponsePseudoHeaderInRequestContext() throws Exception {
        when(connection.isServer()).thenReturn(true);
        Http2Headers headers = new DefaultHttp2Headers().status("200");
        Http2Exception exception =
                assertThrows(Http2Exception.class, () -> decode().onHeadersRead(ctx, STREAM_ID, headers, 0, true));
        assertEquals(PROTOCOL_ERROR, exception.error());
        verify(listener, never()).onHeadersRead(eq(ctx), anyInt(), any(Http2Headers.class), anyInt(), anyShort(),
                                                anyBoolean(), anyInt(), anyBoolean());
    }

    @Test
    public void clientRejectsRequestPseudoHeadersInResponseContext() throws Exception {
        when(connection.isServer()).thenReturn(false);
        Http2Headers headers = request();
        Http2Exception exception =
                assertThrows(Http2Exception.class, () -> decode().onHeadersRead(ctx, STREAM_ID, headers, 0, true));
        assertEquals(PROTOCOL_ERROR, exception.error());
        verify(listener, never()).onHeadersRead(eq(ctx), anyInt(), any(Http2Headers.class), anyInt(), anyShort(),
                                                anyBoolean(), anyInt(), anyBoolean());
    }

    @Test
    public void clientRejectsSingleRequestPseudoHeaderInResponseContext() throws Exception {
        when(connection.isServer()).thenReturn(false);
        //response containing valid :status along with an illegal :method
        Http2Headers headers = new DefaultHttp2Headers().status("200").method("GET");
        Http2Exception exception =
                assertThrows(Http2Exception.class, () -> decode().onHeadersRead(ctx, STREAM_ID, headers, 0, true));
        assertEquals(PROTOCOL_ERROR, exception.error());
        assertTrue(Http2Exception.isStreamError(exception));
        verify(listener, never()).onHeadersRead(eq(ctx), anyInt(), any(Http2Headers.class), anyInt(), anyShort(),
                                                anyBoolean(), anyInt(), anyBoolean());
    }

    @Test
    public void clientRejectsProtocolPseudoHeaderInResponseContext() throws Exception {
        when(connection.isServer()).thenReturn(false);
        // RFC 8441 :protocol is request-only
        Http2Headers headers = new DefaultHttp2Headers().status("200").set(":protocol", "websocket");
        Http2Exception exception =
                assertThrows(Http2Exception.class, () -> decode().onHeadersRead(ctx, STREAM_ID, headers, 0, true));
        assertEquals(PROTOCOL_ERROR, exception.error());
        assertTrue(Http2Exception.isStreamError(exception));
        verify(listener, never()).onHeadersRead(eq(ctx), anyInt(), any(Http2Headers.class), anyInt(), anyShort(),
                                                anyBoolean(), anyInt(), anyBoolean());
    }

    @Test
    public void clientAcceptsValidResponsePseudoHeaders() throws Exception {
        when(connection.isServer()).thenReturn(false);
        Http2Headers headers = new DefaultHttp2Headers().status("200");

        decode().onHeadersRead(ctx, STREAM_ID, headers, 0, true);

        verify(listener).onHeadersRead(eq(ctx), eq(STREAM_ID), eq(headers), eq(0),
                                       eq(DEFAULT_PRIORITY_WEIGHT), eq(false), eq(0), eq(true));
    }

    private static ByteBuf dummyData() {
        // The buffer is purposely 8 bytes so it will even work for a ping frame.
        return wrappedBuffer("abcdefgh".getBytes(UTF_8));
    }

    /**
     * Calls the decode method on the handler and gets back the captured internal listener
     */
    private Http2FrameListener decode() throws Exception {
        return decode(decoder);
    }

    private Http2FrameListener decode(Http2ConnectionDecoder decoder) throws Exception {
        ArgumentCaptor<Http2FrameListener> internalListener = ArgumentCaptor.forClass(Http2FrameListener.class);
        doNothing().when(reader).readFrame(eq(ctx), any(ByteBuf.class), internalListener.capture());
        decoder.decodeFrame(ctx, EMPTY_BUFFER, Collections.emptyList());
        return internalListener.getValue();
    }

    private void mockFlowControl(final int processedBytes) throws Http2Exception {
        doAnswer(new Answer<Integer>() {
            @Override
            public Integer answer(InvocationOnMock invocation) throws Throwable {
                return processedBytes;
            }
        }).when(listener).onDataRead(any(ChannelHandlerContext.class), anyInt(),
                any(ByteBuf.class), anyInt(), anyBoolean());
    }

    private void mockGoAwaySent() {
        when(connection.goAwaySent()).thenReturn(true);
        when(remote.isValidStreamId(STREAM_ID)).thenReturn(true);
        when(remote.lastStreamKnownByPeer()).thenReturn(0);
    }

    private void mockGoAwaySentShouldAllowFramesForStreamCreatedByLocalEndpoint() {
        when(connection.goAwaySent()).thenReturn(true);
        when(remote.isValidStreamId(STREAM_ID)).thenReturn(false);
        when(remote.lastStreamKnownByPeer()).thenReturn(0);
    }
}
