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
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.handler.codec.http2.Http2Connection.Endpoint;
import io.netty.handler.codec.http2.Http2Stream.State;
import io.netty.util.concurrent.Promise;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import javax.annotation.Nonnull;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static java.lang.Integer.MAX_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyInt;
import static org.mockito.Mockito.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Tests for {@link DefaultHttp2Connection}.
 */
public class DefaultHttp2ConnectionTest {

    private DefaultHttp2Connection server;
    private DefaultHttp2Connection client;
    private static EventLoopGroup group;

    @Mock
    private Http2Connection.Listener clientListener;

    @Mock
    private Http2Connection.Listener clientListener2;

    @BeforeAll
    public static void beforeClass() {
        group = new MultiThreadIoEventLoopGroup(2, LocalIoHandler.newFactory());
    }

    @AfterAll
    public static void afterClass() {
        group.shutdownGracefully();
    }

    @BeforeEach
    public void setup() {
        MockitoAnnotations.initMocks(this);

        server = new DefaultHttp2Connection(true);
        client = new DefaultHttp2Connection(false);
        client.addListener(clientListener);
        doAnswer(new Answer<Void>() {
            @Override
            public Void answer(InvocationOnMock invocation) throws Throwable {
                assertNotNull(client.stream(((Http2Stream) invocation.getArgument(0)).id()));
                return null;
            }
        }).when(clientListener).onStreamClosed(any(Http2Stream.class));
        doAnswer(new Answer<Void>() {
            @Override
            public Void answer(InvocationOnMock invocation) throws Throwable {
                assertNull(client.stream(((Http2Stream) invocation.getArgument(0)).id()));
                return null;
            }
        }).when(clientListener).onStreamRemoved(any(Http2Stream.class));
    }

    @Test
    public void getStreamWithoutStreamShouldReturnNull() {
        assertNull(server.stream(100));
    }

    @Test
    public void removeAllStreamsWithEmptyStreams() throws InterruptedException {
        testRemoveAllStreams();
    }

    @Test
    public void removeAllStreamsWithJustOneLocalStream() throws Exception {
        client.local().createStream(3, false);
        testRemoveAllStreams();
    }

    @Test
    public void removeAllStreamsWithJustOneRemoveStream() throws Exception {
        client.remote().createStream(2, false);
        testRemoveAllStreams();
    }

    @Test
    public void removeAllStreamsWithManyActiveStreams() throws Exception {
        Endpoint<Http2RemoteFlowController> remote = client.remote();
        Endpoint<Http2LocalFlowController> local = client.local();
        for (int c = 3, s = 2; c < 5000; c += 2, s += 2) {
            local.createStream(c, false);
            remote.createStream(s, false);
        }
        testRemoveAllStreams();
    }

    @Test
    public void removeIndividualStreamsWhileCloseDoesNotNPE() throws Exception {
        final Http2Stream streamA = client.local().createStream(3, false);
        final Http2Stream streamB = client.remote().createStream(2, false);
        doAnswer(new Answer<Void>() {
            @Override
            public Void answer(InvocationOnMock invocation) throws Throwable {
                streamA.close();
                streamB.close();
                return null;
            }
        }).when(clientListener2).onStreamClosed(any(Http2Stream.class));
        try {
            client.addListener(clientListener2);
            testRemoveAllStreams();
        } finally {
            client.removeListener(clientListener2);
        }
    }

    @Test
    public void removeAllStreamsWhileIteratingActiveStreams() throws Exception {
        final Endpoint<Http2RemoteFlowController> remote = client.remote();
        final Endpoint<Http2LocalFlowController> local = client.local();
        for (int c = 3, s = 2; c < 5000; c += 2, s += 2) {
            local.createStream(c, false);
            remote.createStream(s, false);
        }
        final Promise<Void> promise = group.next().newPromise();
        final CountDownLatch latch = new CountDownLatch(client.numActiveStreams());
        client.forEachActiveStream(new Http2StreamVisitor() {
            @Override
            public boolean visit(Http2Stream stream) {
                client.close(promise).addListener(future -> {
                    assertTrue(promise.isDone());
                    latch.countDown();
                });
                return true;
            }
        });
        assertTrue(latch.await(5, TimeUnit.SECONDS));
    }

    @Test
    public void removeAllStreamsWhileIteratingActiveStreamsAndExceptionOccurs()
            throws Exception {
        final Endpoint<Http2RemoteFlowController> remote = client.remote();
        final Endpoint<Http2LocalFlowController> local = client.local();
        for (int c = 3, s = 2; c < 5000; c += 2, s += 2) {
            local.createStream(c, false);
            remote.createStream(s, false);
        }
        final Promise<Void> promise = group.next().newPromise();
        final CountDownLatch latch = new CountDownLatch(1);
        try {
            client.forEachActiveStream(new Http2StreamVisitor() {
                @Override
                public boolean visit(Http2Stream stream) throws Http2Exception {
                    // This close call is basically a noop, because the following statement will throw an exception.
                    client.close(promise);
                    // Do an invalid operation while iterating.
                    remote.createStream(3, false);
                    return true;
                }
            });
        } catch (Http2Exception ignored) {
            client.close(promise).addListener(future -> {
                assertTrue(promise.isDone());
                latch.countDown();
            });
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS));
    }

    @Test
    public void goAwayReceivedShouldCloseStreamsGreaterThanLastStream() throws Exception {
        Http2Stream stream1 = client.local().createStream(3, false);
        Http2Stream stream2 = client.local().createStream(5, false);
        Http2Stream remoteStream = client.remote().createStream(4, false);

        assertEquals(State.OPEN, stream1.state());
        assertEquals(State.OPEN, stream2.state());

        client.goAwayReceived(3, 8, null);

        assertEquals(State.OPEN, stream1.state());
        assertEquals(State.CLOSED, stream2.state());
        assertEquals(State.OPEN, remoteStream.state());
        assertEquals(3, client.local().lastStreamKnownByPeer());
        assertEquals(5, client.local().lastStreamCreated());
        // The remote endpoint must not be affected by a received GOAWAY frame.
        assertEquals(-1, client.remote().lastStreamKnownByPeer());
        assertEquals(State.OPEN, remoteStream.state());
    }

    @Test
    public void goAwaySentShouldCloseStreamsGreaterThanLastStream() throws Exception {
        Http2Stream stream1 = server.remote().createStream(3, false);
        Http2Stream stream2 = server.remote().createStream(5, false);
        Http2Stream localStream = server.local().createStream(4, false);

        server.goAwaySent(3, 8, null);

        assertEquals(State.OPEN, stream1.state());
        assertEquals(State.CLOSED, stream2.state());

        assertEquals(3, server.remote().lastStreamKnownByPeer());
        assertEquals(5, server.remote().lastStreamCreated());
        // The local endpoint must not be affected by a sent GOAWAY frame.
        assertEquals(-1, server.local().lastStreamKnownByPeer());
        assertEquals(State.OPEN, localStream.state());
    }

    @Test
    public void serverCreateStreamShouldSucceed() throws Http2Exception {
        Http2Stream stream = server.local().createStream(2, false);
        assertEquals(2, stream.id());
        assertEquals(State.OPEN, stream.state());
        assertEquals(1, server.numActiveStreams());
        assertEquals(2, server.local().lastStreamCreated());

        stream = server.local().createStream(4, true);
        assertEquals(4, stream.id());
        assertEquals(State.HALF_CLOSED_LOCAL, stream.state());
        assertEquals(2, server.numActiveStreams());
        assertEquals(4, server.local().lastStreamCreated());

        stream = server.remote().createStream(3, true);
        assertEquals(3, stream.id());
        assertEquals(State.HALF_CLOSED_REMOTE, stream.state());
        assertEquals(3, server.numActiveStreams());
        assertEquals(3, server.remote().lastStreamCreated());

        stream = server.remote().createStream(5, false);
        assertEquals(5, stream.id());
        assertEquals(State.OPEN, stream.state());
        assertEquals(4, server.numActiveStreams());
        assertEquals(5, server.remote().lastStreamCreated());
    }

    @Test
    public void clientCreateStreamShouldSucceed() throws Http2Exception {
        Http2Stream stream = client.remote().createStream(2, false);
        assertEquals(2, stream.id());
        assertEquals(State.OPEN, stream.state());
        assertEquals(1, client.numActiveStreams());
        assertEquals(2, client.remote().lastStreamCreated());

        stream = client.remote().createStream(4, true);
        assertEquals(4, stream.id());
        assertEquals(State.HALF_CLOSED_REMOTE, stream.state());
        assertEquals(2, client.numActiveStreams());
        assertEquals(4, client.remote().lastStreamCreated());
        assertTrue(stream.isHeadersReceived());

        stream = client.local().createStream(3, true);
        assertEquals(3, stream.id());
        assertEquals(State.HALF_CLOSED_LOCAL, stream.state());
        assertEquals(3, client.numActiveStreams());
        assertEquals(3, client.local().lastStreamCreated());
        assertTrue(stream.isHeadersSent());

        stream = client.local().createStream(5, false);
        assertEquals(5, stream.id());
        assertEquals(State.OPEN, stream.state());
        assertEquals(4, client.numActiveStreams());
        assertEquals(5, client.local().lastStreamCreated());
    }

    @Test
    public void serverReservePushStreamShouldSucceed() throws Http2Exception {
        Http2Stream stream = server.remote().createStream(3, true);
        Http2Stream pushStream = server.local().reservePushStream(2, stream);
        assertEquals(2, pushStream.id());
        assertEquals(State.RESERVED_LOCAL, pushStream.state());
        assertEquals(1, server.numActiveStreams());
        assertEquals(2, server.local().lastStreamCreated());
    }

    @Test
    public void clientReservePushStreamShouldSucceed() throws Http2Exception {
        Http2Stream stream = client.local().createStream(3, true);
        Http2Stream pushStream = client.remote().reservePushStream(4, stream);
        assertEquals(4, pushStream.id());
        assertEquals(State.RESERVED_REMOTE, pushStream.state());
        assertEquals(1, client.numActiveStreams());
        assertEquals(4, client.remote().lastStreamCreated());
    }

    @Test
    public void serverRemoteIncrementAndGetStreamShouldSucceed() throws Http2Exception {
        incrementAndGetStreamShouldSucceed(server.remote());
    }

    @Test
    public void serverLocalIncrementAndGetStreamShouldSucceed() throws Http2Exception {
        incrementAndGetStreamShouldSucceed(server.local());
    }

    @Test
    public void clientRemoteIncrementAndGetStreamShouldSucceed() throws Http2Exception {
        incrementAndGetStreamShouldSucceed(client.remote());
    }

    @Test
    public void clientLocalIncrementAndGetStreamShouldSucceed() throws Http2Exception {
        incrementAndGetStreamShouldSucceed(client.local());
    }

    @Test
    public void serverRemoteIncrementAndGetStreamShouldRespectOverflow() throws Http2Exception {
        incrementAndGetStreamShouldRespectOverflow(server.remote(), MAX_VALUE);
    }

    @Test
    public void serverLocalIncrementAndGetStreamShouldRespectOverflow() throws Http2Exception {
        incrementAndGetStreamShouldRespectOverflow(server.local(), MAX_VALUE - 1);
    }

    @Test
    public void clientRemoteIncrementAndGetStreamShouldRespectOverflow() throws Http2Exception {
        incrementAndGetStreamShouldRespectOverflow(client.remote(), MAX_VALUE - 1);
    }

    @Test
    public void clientLocalIncrementAndGetStreamShouldRespectOverflow() throws Http2Exception {
        incrementAndGetStreamShouldRespectOverflow(client.local(), MAX_VALUE);
    }

    @Test
    public void clientLocalCreateStreamExhaustedSpace() throws Http2Exception {
        client.local().createStream(MAX_VALUE, true);
        Http2Exception expected = assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                client.local().createStream(MAX_VALUE, true);
            }
        });
        assertEquals(Http2Error.REFUSED_STREAM, expected.error());
        assertEquals(Http2Exception.ShutdownHint.GRACEFUL_SHUTDOWN, expected.shutdownHint());
    }

    @Test
    public void newStreamBehindExpectedShouldThrow() throws Http2Exception {
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                server.local().createStream(0, true);
            }
        });
    }

    @Test
    public void newStreamNotForServerShouldThrow() throws Http2Exception {
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                server.local().createStream(11, true);
            }
        });
    }

    @Test
    public void newStreamNotForClientShouldThrow() throws Http2Exception {
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                client.local().createStream(10, true);
            }
        });
    }

    @Test
    public void createShouldThrowWhenMaxAllowedStreamsOpenExceeded() throws Http2Exception {
        server.local().maxActiveStreams(0);
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                server.local().createStream(2, true);
            }
        });
    }

    @Test
    public void serverCreatePushShouldFailOnRemoteEndpointWhenMaxAllowedStreamsExceeded() throws Http2Exception {
        server = new DefaultHttp2Connection(true, 0);
        server.remote().maxActiveStreams(1);
        final Http2Stream requestStream = server.remote().createStream(3, false);
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                server.remote().reservePushStream(2, requestStream);
            }
        });
    }

    @Test
    public void clientCreatePushShouldFailOnRemoteEndpointWhenMaxAllowedStreamsExceeded() throws Http2Exception {
        client = new DefaultHttp2Connection(false, 0);
        client.remote().maxActiveStreams(1);
        final Http2Stream requestStream = client.remote().createStream(2, false);
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                client.remote().reservePushStream(4, requestStream);
            }
        });
    }

    @Test
    public void serverCreatePushShouldSucceedOnLocalEndpointWhenMaxAllowedStreamsExceeded() throws Http2Exception {
        server = new DefaultHttp2Connection(true, 0);
        server.local().maxActiveStreams(1);
        Http2Stream requestStream = server.remote().createStream(3, false);
        assertNotNull(server.local().reservePushStream(2, requestStream));
    }

    @Test
    public void reserveWithPushDisallowedShouldThrow() throws Http2Exception {
        final Http2Stream stream = server.remote().createStream(3, true);
        server.remote().allowPushTo(false);
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                server.local().reservePushStream(2, stream);
            }
        });
    }

    @Test
    public void goAwayReceivedShouldDisallowLocalCreation() throws Http2Exception {
        server.goAwayReceived(0, 1L, Unpooled.EMPTY_BUFFER);
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                server.local().createStream(3, true);
            }
        });
    }

    @Test
    public void goAwayReceivedShouldAllowRemoteCreation() throws Http2Exception {
        server.goAwayReceived(0, 1L, Unpooled.EMPTY_BUFFER);
        server.remote().createStream(3, true);
    }

    @Test
    public void goAwaySentShouldDisallowRemoteCreation() throws Http2Exception {
        server.goAwaySent(0, 1L, Unpooled.EMPTY_BUFFER);
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                server.remote().createStream(3, true);
            }
        });
    }

    @Test
    public void goAwaySentShouldAllowLocalCreation() throws Http2Exception {
        server.goAwaySent(0, 1L, Unpooled.EMPTY_BUFFER);
        server.local().createStream(2, true);
    }

    @Test
    public void closeShouldSucceed() throws Http2Exception {
        Http2Stream stream = server.remote().createStream(3, true);
        stream.close();
        assertEquals(State.CLOSED, stream.state());
        assertEquals(0, server.numActiveStreams());
    }

    @Test
    public void closeLocalWhenOpenShouldSucceed() throws Http2Exception {
        Http2Stream stream = server.remote().createStream(3, false);
        stream.closeLocalSide();
        assertEquals(State.HALF_CLOSED_LOCAL, stream.state());
        assertEquals(1, server.numActiveStreams());
    }

    @Test
    public void closeRemoteWhenOpenShouldSucceed() throws Http2Exception {
        Http2Stream stream = server.remote().createStream(3, false);
        stream.closeRemoteSide();
        assertEquals(State.HALF_CLOSED_REMOTE, stream.state());
        assertEquals(1, server.numActiveStreams());
    }

    @Test
    public void closeOnlyOpenSideShouldClose() throws Http2Exception {
        Http2Stream stream = server.remote().createStream(3, true);
        stream.closeLocalSide();
        assertEquals(State.CLOSED, stream.state());
        assertEquals(0, server.numActiveStreams());
    }

    @SuppressWarnings("NumericOverflow")
    @Test
    public void localStreamInvalidStreamIdShouldThrow() {
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                client.local().createStream(MAX_VALUE + 2, false);
            }
        });
    }

    @SuppressWarnings("NumericOverflow")
    @Test
    public void remoteStreamInvalidStreamIdShouldThrow() {
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                client.remote().createStream(MAX_VALUE + 1, false);
            }
        });
    }

    /**
     * We force {@link #clientListener} methods to all throw a {@link RuntimeException} and verify the following:
     * <ol>
     * <li>all listener methods are called for both {@link #clientListener} and {@link #clientListener2}</li>
     * <li>{@link #clientListener2} is notified after {@link #clientListener}</li>
     * <li>{@link #clientListener2} methods are all still called despite {@link #clientListener}'s
     * method throwing a {@link RuntimeException}</li>
     * </ol>
     */
    @Test
    public void listenerThrowShouldNotPreventOtherListenersFromBeingNotified() throws Http2Exception {
        final boolean[] calledArray = new boolean[128];
        // The following setup will ensure that clientListener throws exceptions, and marks a value in an array
        // such that clientListener2 will verify that is set or fail the test.
        int methodIndex = 0;
        doAnswer(new ListenerExceptionThrower(calledArray, methodIndex))
            .when(clientListener).onStreamAdded(any(Http2Stream.class));
        doAnswer(new ListenerVerifyCallAnswer(calledArray, methodIndex++))
            .when(clientListener2).onStreamAdded(any(Http2Stream.class));

        doAnswer(new ListenerExceptionThrower(calledArray, methodIndex))
            .when(clientListener).onStreamActive(any(Http2Stream.class));
        doAnswer(new ListenerVerifyCallAnswer(calledArray, methodIndex++))
            .when(clientListener2).onStreamActive(any(Http2Stream.class));

        doAnswer(new ListenerExceptionThrower(calledArray, methodIndex))
            .when(clientListener).onStreamHalfClosed(any(Http2Stream.class));
        doAnswer(new ListenerVerifyCallAnswer(calledArray, methodIndex++))
            .when(clientListener2).onStreamHalfClosed(any(Http2Stream.class));

        doAnswer(new ListenerExceptionThrower(calledArray, methodIndex))
            .when(clientListener).onStreamClosed(any(Http2Stream.class));
        doAnswer(new ListenerVerifyCallAnswer(calledArray, methodIndex++))
            .when(clientListener2).onStreamClosed(any(Http2Stream.class));

        doAnswer(new ListenerExceptionThrower(calledArray, methodIndex))
            .when(clientListener).onStreamRemoved(any(Http2Stream.class));
        doAnswer(new ListenerVerifyCallAnswer(calledArray, methodIndex++))
            .when(clientListener2).onStreamRemoved(any(Http2Stream.class));

        doAnswer(new ListenerExceptionThrower(calledArray, methodIndex))
            .when(clientListener).onGoAwaySent(anyInt(), anyLong(), any(ByteBuf.class));
        doAnswer(new ListenerVerifyCallAnswer(calledArray, methodIndex++))
            .when(clientListener2).onGoAwaySent(anyInt(), anyLong(), any(ByteBuf.class));

        doAnswer(new ListenerExceptionThrower(calledArray, methodIndex))
            .when(clientListener).onGoAwayReceived(anyInt(), anyLong(), any(ByteBuf.class));
        doAnswer(new ListenerVerifyCallAnswer(calledArray, methodIndex++))
            .when(clientListener2).onGoAwayReceived(anyInt(), anyLong(), any(ByteBuf.class));

        doAnswer(new ListenerExceptionThrower(calledArray, methodIndex))
            .when(clientListener).onStreamAdded(any(Http2Stream.class));
        doAnswer(new ListenerVerifyCallAnswer(calledArray, methodIndex++))
            .when(clientListener2).onStreamAdded(any(Http2Stream.class));

        // Now we add clientListener2 and exercise all listener functionality
        try {
            client.addListener(clientListener2);
            Http2Stream stream = client.local().createStream(3, false);
            verify(clientListener).onStreamAdded(any(Http2Stream.class));
            verify(clientListener2).onStreamAdded(any(Http2Stream.class));
            verify(clientListener).onStreamActive(any(Http2Stream.class));
            verify(clientListener2).onStreamActive(any(Http2Stream.class));

            Http2Stream reservedStream = client.remote().reservePushStream(2, stream);
            verify(clientListener, never()).onStreamActive(streamEq(reservedStream));
            verify(clientListener2, never()).onStreamActive(streamEq(reservedStream));

            reservedStream.open(false);
            verify(clientListener).onStreamActive(streamEq(reservedStream));
            verify(clientListener2).onStreamActive(streamEq(reservedStream));

            stream.closeLocalSide();
            verify(clientListener).onStreamHalfClosed(any(Http2Stream.class));
            verify(clientListener2).onStreamHalfClosed(any(Http2Stream.class));

            stream.close();
            verify(clientListener).onStreamClosed(any(Http2Stream.class));
            verify(clientListener2).onStreamClosed(any(Http2Stream.class));
            verify(clientListener).onStreamRemoved(any(Http2Stream.class));
            verify(clientListener2).onStreamRemoved(any(Http2Stream.class));

            client.goAwaySent(client.connectionStream().id(), Http2Error.INTERNAL_ERROR.code(), Unpooled.EMPTY_BUFFER);
            verify(clientListener).onGoAwaySent(anyInt(), anyLong(), any(ByteBuf.class));
            verify(clientListener2).onGoAwaySent(anyInt(), anyLong(), any(ByteBuf.class));

            client.goAwayReceived(client.connectionStream().id(),
                    Http2Error.INTERNAL_ERROR.code(), Unpooled.EMPTY_BUFFER);
            verify(clientListener).onGoAwayReceived(anyInt(), anyLong(), any(ByteBuf.class));
            verify(clientListener2).onGoAwayReceived(anyInt(), anyLong(), any(ByteBuf.class));
        } finally {
            client.removeListener(clientListener2);
        }
    }

    @Test
    public void clientLastStreamCreatedWithoutStreamCreated() {
        assertEquals(0, client.local().lastStreamCreated());
    }

    @Test
    public void serverLastStreamCreatedWithoutStreamCreated() {
        assertEquals(0, server.local().lastStreamCreated());
    }

    @Test
    public void clientCreateMaxStreamId() throws Exception {
        int id = MAX_VALUE;
        client.local().createStream(id, false);
        assertTrue(client.streamMayHaveExisted(id));
        assertEquals(id, client.local().lastStreamCreated());
    }

    @Test
    public void serverCreateMaxStreamId() throws Exception {
        int id = MAX_VALUE - 1;
        server.local().createStream(id, false);
        assertTrue(server.streamMayHaveExisted(id));
        assertEquals(id, server.local().lastStreamCreated());
    }

    private void testRemoveAllStreams() throws InterruptedException {
        final CountDownLatch latch = new CountDownLatch(1);
        final Promise<Void> promise = group.next().newPromise();
        client.close(promise).addListener(future -> {
            assertTrue(promise.isDone());
            latch.countDown();
        });
        assertTrue(latch.await(5, TimeUnit.SECONDS));
    }

    private static void incrementAndGetStreamShouldRespectOverflow(final Endpoint<?> endpoint, int streamId) {
        assertTrue(streamId > 0);
        try {
            endpoint.createStream(streamId, true);
            streamId = endpoint.incrementAndGetNextStreamId();
        } catch (Throwable t) {
            fail(t);
        }
        assertTrue(streamId < 0);
        final int finalStreamId = streamId;
        assertThrows(Http2NoMoreStreamIdsException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                endpoint.createStream(finalStreamId, true);
            }
        });
    }

    @Test
    public void defaultSettingsShouldEnforceMaxConcurrentStreamsOnRemoteEndpoint() throws Exception {
        // Build a server handler using default settings (no explicit maxConcurrentStreams override).
        Http2ConnectionHandler handler = new Http2ConnectionHandlerBuilder()
                .frameListener(new Http2FrameAdapter())
                .build();

        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            // Feed the client connection preface.
            assertFalse(channel.writeInbound(Http2CodecUtil.connectionPrefaceBuf()));

            ByteBuf clientSettings = clientSettingsWithoutMaxConcurrentStreams();
            assertFalse(channel.writeInbound(clientSettings));

            Http2Connection connection = handler.connection();

            // The server's default (SMALLEST_MAX_CONCURRENT_STREAMS = 100) must be
            // enforced on the remote endpoint — the one that tracks client-initiated streams.
            assertEquals(Http2CodecUtil.SMALLEST_MAX_CONCURRENT_STREAMS,
                    connection.remote().maxActiveStreams());

            // Create exactly the maximum allowed client-initiated (odd-numbered) streams.
            for (int id = 1; id < Http2CodecUtil.SMALLEST_MAX_CONCURRENT_STREAMS * 2; id += 2) {
                connection.remote().createStream(id, true);
            }
            assertEquals(Http2CodecUtil.SMALLEST_MAX_CONCURRENT_STREAMS,
                    connection.numActiveStreams());

            // The next stream must be refused.
            final int nextStreamId = Http2CodecUtil.SMALLEST_MAX_CONCURRENT_STREAMS * 2 + 1;
            Http2Exception e = assertThrows(Http2Exception.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    handler.connection().remote().createStream(nextStreamId, true);
                }
            });
            assertEquals(Http2Error.REFUSED_STREAM, e.error());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void customMaxConcurrentStreamsShouldBeEnforcedOnRemoteEndpoint() throws Exception {
        final int maxConcurrentStreams = 150;

        Http2ConnectionHandler handler = new Http2ConnectionHandlerBuilder()
                .frameListener(new Http2FrameAdapter())
                .initialSettings(new Http2Settings().maxConcurrentStreams(maxConcurrentStreams))
                .build();

        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            assertFalse(channel.writeInbound(Http2CodecUtil.connectionPrefaceBuf()));

            ByteBuf clientSettings = clientSettingsWithoutMaxConcurrentStreams();
            assertFalse(channel.writeInbound(clientSettings));

            Http2Connection connection = handler.connection();

            assertEquals(maxConcurrentStreams, connection.remote().maxActiveStreams());

            // Create exactly the configured limit of client-initiated streams.
            for (int id = 1; id < maxConcurrentStreams * 2; id += 2) {
                connection.remote().createStream(id, true);
            }
            assertEquals(maxConcurrentStreams, connection.numActiveStreams());

            // The next stream must be refused.
            final int nextStreamId = maxConcurrentStreams * 2 + 1;
            Http2Exception e = assertThrows(Http2Exception.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    handler.connection().remote().createStream(nextStreamId, true);
                }
            });
            assertEquals(Http2Error.REFUSED_STREAM, e.error());
        } finally {
           channel.finishAndReleaseAll();
        }
    }

    @Test
    public void defaultSettingsShouldEnforceMaxConcurrentStreamsOnRemoteEndpointWithCodec()
            throws Exception {
        DefaultHttp2Connection connection = new DefaultHttp2Connection(true);
        DefaultHttp2FrameWriter frameWriter = new DefaultHttp2FrameWriter();
        Http2ConnectionEncoder encoder = new DefaultHttp2ConnectionEncoder(connection, frameWriter);
        Http2ConnectionDecoder decoder =
                new DefaultHttp2ConnectionDecoder(connection, encoder, new DefaultHttp2FrameReader());

        Http2ConnectionHandler handler = new Http2ConnectionHandlerBuilder()
                .frameListener(new Http2FrameAdapter())
                .codec(decoder, encoder)
                .build();

        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            assertFalse(channel.writeInbound(Http2CodecUtil.connectionPrefaceBuf()));
            assertFalse(channel.writeInbound(clientSettingsWithoutMaxConcurrentStreams()));

            assertEquals(Http2CodecUtil.SMALLEST_MAX_CONCURRENT_STREAMS,
                    connection.remote().maxActiveStreams());

            for (int id = 1; id < Http2CodecUtil.SMALLEST_MAX_CONCURRENT_STREAMS * 2; id += 2) {
                connection.remote().createStream(id, true);
            }
            assertEquals(Http2CodecUtil.SMALLEST_MAX_CONCURRENT_STREAMS, connection.numActiveStreams());

            final int nextStreamId = Http2CodecUtil.SMALLEST_MAX_CONCURRENT_STREAMS * 2 + 1;
            Http2Exception e = assertThrows(Http2Exception.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    connection.remote().createStream(nextStreamId, true);
                }
            });
            assertEquals(Http2Error.REFUSED_STREAM, e.error());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void customMaxConcurrentStreamsShouldBeEnforcedOnRemoteEndpointWithCodec()
            throws Exception {
        final int maxConcurrentStreams = 150;

        DefaultHttp2Connection connection = new DefaultHttp2Connection(true);
        DefaultHttp2FrameWriter frameWriter = new DefaultHttp2FrameWriter();
        Http2ConnectionEncoder encoder = new DefaultHttp2ConnectionEncoder(connection, frameWriter);
        Http2ConnectionDecoder decoder =
                new DefaultHttp2ConnectionDecoder(connection, encoder, new DefaultHttp2FrameReader());

        Http2ConnectionHandler handler = new Http2ConnectionHandlerBuilder()
                .frameListener(new Http2FrameAdapter())
                .initialSettings(new Http2Settings().maxConcurrentStreams(maxConcurrentStreams))
                .codec(decoder, encoder)
                .build();

        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            assertFalse(channel.writeInbound(Http2CodecUtil.connectionPrefaceBuf()));
            assertFalse(channel.writeInbound(clientSettingsWithoutMaxConcurrentStreams()));

            assertEquals(maxConcurrentStreams, connection.remote().maxActiveStreams());

            for (int id = 1; id < maxConcurrentStreams * 2; id += 2) {
                connection.remote().createStream(id, true);
            }
            assertEquals(maxConcurrentStreams, connection.numActiveStreams());

            final int nextStreamId = maxConcurrentStreams * 2 + 1;
            Http2Exception e = assertThrows(Http2Exception.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    connection.remote().createStream(nextStreamId, true);
                }
            });
            assertEquals(Http2Error.REFUSED_STREAM, e.error());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void refusedRemoteStreamShouldBeTreatedAsClosed() throws Http2Exception {
        server.remote().maxActiveStreams(1);
        Http2Stream active = server.remote().createStream(1, false);

        Http2Exception e = assertThrows(Http2Exception.class, () -> server.remote().createStream(3, false));
        assertEquals(Http2Error.REFUSED_STREAM, e.error());

        assertTrue(server.streamMayHaveExisted(3));
        assertEquals(1, server.remote().lastStreamCreated());
        assertNull(server.stream(3));
        assertEquals(1, server.numActiveStreams());

        active.close();
        assertThrows(Http2Exception.ClosedStreamCreationException.class,
                () -> server.remote().createStream(3, false));
        assertEquals(5, server.remote().createStream(5, false).id());
    }

    @Test
    public void framesOnRefusedStreamShouldNotSendAnotherReset() throws Exception {
        Http2ConnectionHandler handler = new Http2ConnectionHandlerBuilder()
                .frameListener(new Http2FrameAdapter())
                .initialSettings(new Http2Settings().maxConcurrentStreams(1))
                .build();

        EmbeddedChannel channel = new EmbeddedChannel(handler);
        try {
            assertFalse(channel.writeInbound(Http2CodecUtil.connectionPrefaceBuf()));
            Http2FrameInboundWriter writer = new Http2FrameInboundWriter(channel);
            writer.writeInboundSettings(new Http2Settings());

            Http2Headers headers = new DefaultHttp2Headers()
                    .method("POST").path("/").scheme("https").authority("example.com");
            writer.writeInboundHeaders(1, headers, 0, false);

            // Stream 3 exceeds the limit and is refused, frames the client sent before it saw the
            // RST_STREAM must not close the connection.
            writer.writeInboundHeaders(3, headers, 0, false);
            Http2Connection connection = handler.connection();
            assertNull(connection.stream(3));

            writer.writeInboundRstStream(1, Http2Error.CANCEL.code());
            writer.writeInboundHeaders(5, headers, 0, false);
            assertNotNull(connection.stream(5));

            Http2LocalFlowController flowController = handler.decoder().flowController();
            Http2Stream connectionStream = connection.connectionStream();
            int window = flowController.windowSize(connectionStream);
            byte[] data = { 1, 2, 3 };
            writer.writeInboundData(3, Unpooled.wrappedBuffer(data), 0, false);
            assertEquals(window - data.length, flowController.windowSize(connectionStream));
            assertEquals(0, flowController.unconsumedBytes(connectionStream));

            Http2Headers trailers = new DefaultHttp2Headers().add("x-trailer", "value");
            writer.writeInboundHeaders(3, trailers, 0, true);
            writer.writeInboundWindowUpdate(3, 1024);
            writer.writeInboundRstStream(3, Http2Error.CANCEL.code());

            writer.writeInboundRstStream(5, Http2Error.CANCEL.code());
            // reference the HPACK entry added by the late trailer
            writer.writeInboundHeaders(7, headers.add(trailers), 0, false);

            assertFalse(connection.goAwaySent());
            assertTrue(channel.isActive());
            assertNotNull(connection.stream(7));

            List<Long> resetErrors = new ArrayList<>();
            DefaultHttp2FrameReader reader = new DefaultHttp2FrameReader();
            CompositeByteBuf frames = Unpooled.compositeBuffer();
            try {
                for (ByteBuf buf; (buf = channel.readOutbound()) != null;) {
                    frames.addComponent(true, buf);
                }

                reader.readFrame(channel.pipeline().context(handler), frames, new Http2FrameAdapter() {
                    @Override
                    public void onRstStreamRead(ChannelHandlerContext ctx, int streamId, long errorCode) {
                        assertEquals(3, streamId);
                        resetErrors.add(errorCode);
                    }
                });
                assertFalse(frames.isReadable());
            } finally {
                frames.release();
                reader.close();
            }

            assertThat(resetErrors).containsExactly(Http2Error.REFUSED_STREAM.code());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Nonnull
    private static ByteBuf clientSettingsWithoutMaxConcurrentStreams() {
        ByteBuf clientSettings = Unpooled.buffer();
        clientSettings.writeMedium(6);       // Payload length: one 6-byte setting
        clientSettings.writeByte(0x4);       // Frame type: SETTINGS
        clientSettings.writeByte(0x0);       // Flags
        clientSettings.writeInt(0x0);        // Stream 0
        clientSettings.writeShort(0x4);      // SETTINGS_INITIAL_WINDOW_SIZE
        clientSettings.writeInt(65535);
        return clientSettings;
    }

    private static void incrementAndGetStreamShouldSucceed(Endpoint<?> endpoint) throws Http2Exception {
        Http2Stream streamA = endpoint.createStream(endpoint.incrementAndGetNextStreamId(), true);
        Http2Stream streamB = endpoint.createStream(streamA.id() + 2, true);
        Http2Stream streamC = endpoint.createStream(endpoint.incrementAndGetNextStreamId(), true);
        assertEquals(streamB.id() + 2, streamC.id());
        endpoint.createStream(streamC.id() + 2, true);
    }

    @Test
    public void connectionKeyShouldRejectUseWithOtherConnection() throws Http2Exception {
        Http2Connection.PropertyKey key = client.newKey();
        Http2Stream stream = server.local().createStream(2, false);
        assertThrows(IllegalArgumentException.class, () -> stream.setProperty(key, "foo"));
    }

    @Test
    public void connectionKeyShouldWorkAcrossStreamsOfSameConnection() throws Http2Exception {
        Http2Connection.PropertyKey key = client.newKey();
        Http2Stream streamA = client.local().createStream(3, false);
        Http2Stream streamB = client.local().createStream(5, false);
        assertNull(streamA.setProperty(key, "a"));
        assertNull(streamB.setProperty(key, "b"));
        assertEquals("a", streamA.getProperty(key));
        assertEquals("b", streamB.getProperty(key));
        assertEquals("a", streamA.removeProperty(key));
        assertNull(streamA.getProperty(key));
        assertEquals("b", streamB.getProperty(key));
    }

    @Test
    public void globalKeyShouldWorkWithAnyConnection() throws Http2Exception {
        Http2Connection.PropertyKey key = Http2ConnectionPropertyKeys.newGlobalKey();
        Http2Stream clientStream = client.local().createStream(3, false);
        Http2Stream serverStream = server.local().createStream(2, false);
        assertNull(clientStream.setProperty(key, "client"));
        assertNull(serverStream.setProperty(key, "server"));
        assertEquals("client", clientStream.getProperty(key));
        assertEquals("server", serverStream.getProperty(key));
        assertEquals("client", clientStream.removeProperty(key));
        assertNull(clientStream.getProperty(key));
        assertEquals("server", serverStream.getProperty(key));
    }

    @Test
    public void globalKeysShouldBeIndependent() throws Http2Exception {
        Http2Connection.PropertyKey keyA = Http2ConnectionPropertyKeys.newGlobalKey();
        Http2Connection.PropertyKey keyB = Http2ConnectionPropertyKeys.newGlobalKey();
        Http2Stream stream = client.local().createStream(3, false);
        stream.setProperty(keyA, "a");
        stream.setProperty(keyB, "b");
        assertEquals("a", stream.getProperty(keyA));
        assertEquals("b", stream.getProperty(keyB));
    }

    @Test
    public void unsetPropertyShouldReturnNullForBothKeyKinds() throws Http2Exception {
        Http2Connection.PropertyKey connectionKey = client.newKey();
        Http2Connection.PropertyKey globalKey = Http2ConnectionPropertyKeys.newGlobalKey();
        Http2Stream stream = client.local().createStream(3, false);
        assertNull(stream.getProperty(connectionKey));
        assertNull(stream.getProperty(globalKey));
        assertNull(stream.removeProperty(connectionKey));
        assertNull(stream.removeProperty(globalKey));
    }

    private static final class ListenerExceptionThrower implements Answer<Void> {
        private final boolean[] array;
        private final int index;

        ListenerExceptionThrower(boolean[] array, int index) {
            this.array = array;
            this.index = index;
        }

        @Override
        public Void answer(InvocationOnMock invocation) throws Throwable {
            array[index] = true;
            throw Http2TestUtil.FAKE_EXCEPTION;
        }
    }

    private static final class ListenerVerifyCallAnswer implements Answer<Void> {
        private final boolean[] array;
        private final int index;

        ListenerVerifyCallAnswer(boolean[] array, int index) {
            this.array = array;
            this.index = index;
        }

        @Override
        public Void answer(InvocationOnMock invocation) throws Throwable {
            assertTrue(array[index]);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T streamEq(T stream) {
        return (T) (stream == null ? ArgumentMatchers.<Http2Stream>isNull() : eq(stream));
    }
}
