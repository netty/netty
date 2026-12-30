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

import static io.netty.handler.codec.http2.DefaultHttp2LocalFlowController.DEFAULT_WINDOW_UPDATE_RATIO;
import static io.netty.handler.codec.http2.Http2CodecUtil.CONNECTION_STREAM_ID;
import static io.netty.handler.codec.http2.Http2CodecUtil.DEFAULT_WINDOW_SIZE;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http2.Http2Stream.State;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.TimeUnit;

/**
 * Tests for {@link DefaultHttp2LocalFlowController}.
 */
public class DefaultHttp2LocalFlowControllerTest {
    private static final int STREAM_ID = 1;

    private DefaultHttp2LocalFlowController controller;

    @Mock
    private Http2FrameWriter frameWriter;

    @Mock
    private ChannelHandlerContext ctx;

    @Mock
    private EventExecutor executor;

    @Mock
    private ChannelPromise promise;

    private DefaultHttp2Connection connection;

    @BeforeEach
    public void setup() throws Http2Exception {
        MockitoAnnotations.initMocks(this);
        setupChannelHandlerContext(false);
        when(executor.inEventLoop()).thenReturn(true);

        initController(false);
    }

    private void setupChannelHandlerContext(boolean allowFlush) {
        reset(ctx);
        when(ctx.newPromise()).thenReturn(promise);
        if (allowFlush) {
            when(ctx.flush()).then(new Answer<ChannelHandlerContext>() {
                @Override
                public ChannelHandlerContext answer(InvocationOnMock invocationOnMock) {
                    return ctx;
                }
            });
        } else {
            when(ctx.flush()).then(new Answer<ChannelHandlerContext>() {
                @Override
                public ChannelHandlerContext answer(InvocationOnMock invocationOnMock) {
                    fail("forbidden");
                    return null;
                }
            });
        }
        when(ctx.executor()).thenReturn(executor);
    }

    @Test
    public void dataFrameShouldBeAccepted() throws Http2Exception {
        receiveFlowControlledFrame(STREAM_ID, 10, 0, false);
        verifyWindowUpdateNotSent();
    }

    @Test
    public void windowUpdateShouldSendOnceBytesReturned() throws Http2Exception {
        int dataSize = (int) (DEFAULT_WINDOW_SIZE * DEFAULT_WINDOW_UPDATE_RATIO) + 1;
        receiveFlowControlledFrame(STREAM_ID, dataSize, 0, false);

        // Return only a few bytes and verify that the WINDOW_UPDATE hasn't been sent.
        assertFalse(consumeBytes(STREAM_ID, 10));
        verifyWindowUpdateNotSent(STREAM_ID);
        verifyWindowUpdateNotSent(CONNECTION_STREAM_ID);

        // Return the rest and verify the WINDOW_UPDATE is sent.
        assertTrue(consumeBytes(STREAM_ID, dataSize - 10));
        verifyWindowUpdateSent(STREAM_ID, dataSize);
        verifyWindowUpdateSent(CONNECTION_STREAM_ID, dataSize);
        verifyNoMoreInteractions(frameWriter);
    }

    @Test
    public void connectionWindowShouldAutoRefillWhenDataReceived() throws Http2Exception {
        // Reconfigure controller to auto-refill the connection window.
        initController(true);

        int dataSize = (int) (DEFAULT_WINDOW_SIZE * DEFAULT_WINDOW_UPDATE_RATIO) + 1;
        receiveFlowControlledFrame(STREAM_ID, dataSize, 0, false);
        // Verify that we immediately refill the connection window.
        verifyWindowUpdateSent(CONNECTION_STREAM_ID, dataSize);

        // Return only a few bytes and verify that the WINDOW_UPDATE hasn't been sent for the stream.
        assertFalse(consumeBytes(STREAM_ID, 10));
        verifyWindowUpdateNotSent(STREAM_ID);

        // Return the rest and verify the WINDOW_UPDATE is sent for the stream.
        assertTrue(consumeBytes(STREAM_ID, dataSize - 10));
        verifyWindowUpdateSent(STREAM_ID, dataSize);
        verifyNoMoreInteractions(frameWriter);
    }

    @Test
    public void connectionFlowControlExceededShouldThrow() throws Http2Exception {
        // Window exceeded because of the padding.
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                receiveFlowControlledFrame(STREAM_ID, DEFAULT_WINDOW_SIZE, 1, true);
            }
        });
    }

    @Test
    public void streamWindowMustNotWrapAroundAfterInitialWindowSizeDecrease() throws Http2Exception {
        // Auto-refill the connection window so only the stream window is relevant for this test.
        initController(true);

        // Use the largest possible windows for the stream and the connection.
        controller.initialWindowSize(Integer.MAX_VALUE);
        controller.incrementWindowSize(connection.connectionStream(), Integer.MAX_VALUE - DEFAULT_WINDOW_SIZE);
        assertEquals(Integer.MAX_VALUE, window(STREAM_ID));
        assertEquals(Integer.MAX_VALUE, window(CONNECTION_STREAM_ID));

        // The peer uses up the whole stream window. Use padding so we don't need to allocate 2GB of memory.
        receiveFlowControlledFrame(stream(STREAM_ID), 0, Integer.MAX_VALUE, false);
        assertEquals(0, window(STREAM_ID));
        assertEquals(Integer.MAX_VALUE, window(CONNECTION_STREAM_ID));

        // Decreasing the initial window size makes the stream window negative. The lowest legal value is
        // -(2^31 - 1), see https://www.rfc-editor.org/rfc/rfc9113#section-6.9.2
        controller.initialWindowSize(0);
        assertEquals(-Integer.MAX_VALUE, window(STREAM_ID));

        // A frame of length 0 does not exceed the window.
        receiveFlowControlledFrame(STREAM_ID, 0, 0, false);
        assertEquals(-Integer.MAX_VALUE, window(STREAM_ID));

        // Any more data exceeds the window. It must be rejected and the window must not wrap around to a positive
        // value, as that would allow the peer to send an unlimited amount of data.
        Http2Exception.StreamException e = assertThrows(Http2Exception.StreamException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                receiveFlowControlledFrame(STREAM_ID, 16384, 0, false);
            }
        });
        assertEquals(Http2Error.FLOW_CONTROL_ERROR, e.error());
        assertEquals(STREAM_ID, e.streamId());
        assertTrue(window(STREAM_ID) < 0, "window must not wrap around: " + window(STREAM_ID));

        // Same when the frame only barely exceeds the window, which does not need a long to be detected.
        e = assertThrows(Http2Exception.StreamException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                receiveFlowControlledFrame(STREAM_ID, 1, 0, false);
            }
        });
        assertEquals(Http2Error.FLOW_CONTROL_ERROR, e.error());
        assertTrue(window(STREAM_ID) < 0, "window must not wrap around: " + window(STREAM_ID));
    }

    @Test
    public void windowUpdateShouldNotBeSentAfterEndOfStream() throws Http2Exception {
        int dataSize = (int) (DEFAULT_WINDOW_SIZE * DEFAULT_WINDOW_UPDATE_RATIO) + 1;

        // Set end-of-stream on the frame, so no window update will be sent for the stream.
        receiveFlowControlledFrame(STREAM_ID, dataSize, 0, true);
        verifyWindowUpdateNotSent(CONNECTION_STREAM_ID);
        verifyWindowUpdateNotSent(STREAM_ID);

        assertTrue(consumeBytes(STREAM_ID, dataSize));
        verifyWindowUpdateSent(CONNECTION_STREAM_ID, dataSize);
        verifyWindowUpdateNotSent(STREAM_ID);
    }

    @Test
    public void windowUpdateShouldNotBeSentAfterStreamIsClosedForUnconsumedBytes() throws Http2Exception {
        int dataSize = (int) (DEFAULT_WINDOW_SIZE * DEFAULT_WINDOW_UPDATE_RATIO) + 1;

        // Don't set end-of-stream on the frame as we want to verify that we not return the unconsumed bytes in this
        // case once the stream was closed,
        receiveFlowControlledFrame(STREAM_ID, dataSize, 0, false);
        verifyWindowUpdateNotSent(CONNECTION_STREAM_ID);
        verifyWindowUpdateNotSent(STREAM_ID);

        // Close the stream
        Http2Stream stream = connection.stream(STREAM_ID);
        stream.close();
        assertEquals(State.CLOSED, stream.state());
        assertNull(connection.stream(STREAM_ID));

        // The window update for the connection should made it through but not the update for the already closed
        // stream
        verifyWindowUpdateSent(CONNECTION_STREAM_ID, dataSize);
        verifyWindowUpdateNotSent(STREAM_ID);
    }

    @Test
    public void dataFrameOnReservedStreamShouldOnlyApplyConnectionFlowControl() throws Http2Exception {
        int dataSize = (int) (DEFAULT_WINDOW_SIZE * DEFAULT_WINDOW_UPDATE_RATIO) + 1;
        Http2Stream reserved = connection.remote().reservePushStream(2, stream(STREAM_ID));
        assertEquals(State.RESERVED_REMOTE, reserved.state());

        receiveFlowControlledFrame(reserved, dataSize, 0, true);
        // The bytes are consumed immediately for the connection window.
        verifyWindowUpdateSent(CONNECTION_STREAM_ID, dataSize);
        assertEquals(DEFAULT_WINDOW_SIZE, window(CONNECTION_STREAM_ID));
        assertEquals(0, controller.unconsumedBytes(connection.connectionStream()));

        // Returning the bytes for the reserved stream must not return them to the connection window a second time.
        assertFalse(controller.consumeBytes(reserved, dataSize));
        assertEquals(DEFAULT_WINDOW_SIZE, window(CONNECTION_STREAM_ID));
        verifyWindowUpdateNotSent(2);
    }

    @Test
    public void windowUpdateShouldBeWrittenWhenStreamIsClosedAndFlushed() throws Http2Exception {
        int dataSize = (int) (DEFAULT_WINDOW_SIZE * DEFAULT_WINDOW_UPDATE_RATIO) + 1;

        setupChannelHandlerContext(true);

        receiveFlowControlledFrame(STREAM_ID, dataSize, 0, false);
        verifyWindowUpdateNotSent(CONNECTION_STREAM_ID);
        verifyWindowUpdateNotSent(STREAM_ID);

        connection.stream(STREAM_ID).close();

        verifyWindowUpdateSent(CONNECTION_STREAM_ID, dataSize);

        // Verify we saw one flush.
        verify(ctx).flush();
    }

    @Test
    public void halfWindowRemainingShouldUpdateAllWindows() throws Http2Exception {
        int dataSize = (int) (DEFAULT_WINDOW_SIZE * DEFAULT_WINDOW_UPDATE_RATIO) + 1;
        int initialWindowSize = DEFAULT_WINDOW_SIZE;
        int windowDelta = getWindowDelta(initialWindowSize, initialWindowSize, dataSize);

        // Don't set end-of-stream so we'll get a window update for the stream as well.
        receiveFlowControlledFrame(STREAM_ID, dataSize, 0, false);
        assertTrue(consumeBytes(STREAM_ID, dataSize));
        verifyWindowUpdateSent(CONNECTION_STREAM_ID, windowDelta);
        verifyWindowUpdateSent(STREAM_ID, windowDelta);
    }

    @Test
    public void initialWindowUpdateShouldAllowMoreFrames() throws Http2Exception {
        // Send a frame that takes up the entire window.
        int initialWindowSize = DEFAULT_WINDOW_SIZE;
        receiveFlowControlledFrame(STREAM_ID, initialWindowSize, 0, false);
        assertEquals(0, window(STREAM_ID));
        assertEquals(0, window(CONNECTION_STREAM_ID));
        consumeBytes(STREAM_ID, initialWindowSize);
        assertEquals(initialWindowSize, window(STREAM_ID));
        assertEquals(DEFAULT_WINDOW_SIZE, window(CONNECTION_STREAM_ID));

        // Update the initial window size to allow another frame.
        int newInitialWindowSize = 2 * initialWindowSize;
        controller.initialWindowSize(newInitialWindowSize);
        assertEquals(newInitialWindowSize, window(STREAM_ID));
        assertEquals(DEFAULT_WINDOW_SIZE, window(CONNECTION_STREAM_ID));

        // Clear any previous calls to the writer.
        reset(frameWriter);

        // Send the next frame and verify that the expected window updates were sent.
        receiveFlowControlledFrame(STREAM_ID, initialWindowSize, 0, false);
        assertTrue(consumeBytes(STREAM_ID, initialWindowSize));
        int delta = newInitialWindowSize - initialWindowSize;
        verifyWindowUpdateSent(STREAM_ID, delta);
        verifyWindowUpdateSent(CONNECTION_STREAM_ID, delta);
    }

    @Test
    public void connectionWindowShouldAdjustWithMultipleStreams() throws Http2Exception {
        int newStreamId = 3;
        connection.local().createStream(newStreamId, false);

        try {
            assertEquals(DEFAULT_WINDOW_SIZE, window(STREAM_ID));
            assertEquals(DEFAULT_WINDOW_SIZE, window(CONNECTION_STREAM_ID));

            // Test that both stream and connection window are updated (or not updated) together
            int data1 = (int) (DEFAULT_WINDOW_SIZE * DEFAULT_WINDOW_UPDATE_RATIO) + 1;
            receiveFlowControlledFrame(STREAM_ID, data1, 0, false);
            verifyWindowUpdateNotSent(STREAM_ID);
            verifyWindowUpdateNotSent(CONNECTION_STREAM_ID);
            assertEquals(DEFAULT_WINDOW_SIZE - data1, window(STREAM_ID));
            assertEquals(DEFAULT_WINDOW_SIZE - data1, window(CONNECTION_STREAM_ID));
            assertTrue(consumeBytes(STREAM_ID, data1));
            verifyWindowUpdateSent(STREAM_ID, data1);
            verifyWindowUpdateSent(CONNECTION_STREAM_ID, data1);

            reset(frameWriter);

            // Create a scenario where data is depleted from multiple streams, but not enough data
            // to generate a window update on those streams. The amount will be enough to generate
            // a window update for the connection stream.
            --data1;
            int data2 = data1 >> 1;
            receiveFlowControlledFrame(STREAM_ID, data1, 0, false);
            receiveFlowControlledFrame(newStreamId, data1, 0, false);
            verifyWindowUpdateNotSent(STREAM_ID);
            verifyWindowUpdateNotSent(newStreamId);
            verifyWindowUpdateNotSent(CONNECTION_STREAM_ID);
            assertEquals(DEFAULT_WINDOW_SIZE - data1, window(STREAM_ID));
            assertEquals(DEFAULT_WINDOW_SIZE - data1, window(newStreamId));
            assertEquals(DEFAULT_WINDOW_SIZE - (data1 << 1), window(CONNECTION_STREAM_ID));
            assertFalse(consumeBytes(STREAM_ID, data1));
            assertTrue(consumeBytes(newStreamId, data2));
            verifyWindowUpdateNotSent(STREAM_ID);
            verifyWindowUpdateNotSent(newStreamId);
            verifyWindowUpdateSent(CONNECTION_STREAM_ID, data1 + data2);
            assertEquals(DEFAULT_WINDOW_SIZE - data1, window(STREAM_ID));
            assertEquals(DEFAULT_WINDOW_SIZE - data1, window(newStreamId));
            assertEquals(DEFAULT_WINDOW_SIZE - (data1 - data2), window(CONNECTION_STREAM_ID));
        } finally {
            connection.stream(newStreamId).close();
        }
    }

    @Test
    public void closeShouldConsumeBytes() throws Http2Exception {
        receiveFlowControlledFrame(STREAM_ID, 10, 0, false);
        assertEquals(10, controller.unconsumedBytes(connection.connectionStream()));
        stream(STREAM_ID).close();
        assertEquals(0, controller.unconsumedBytes(connection.connectionStream()));
    }

    @Test
    public void closeShouldNotConsumeConnectionWindowWhenAutoRefilled() throws Http2Exception {
        // Reconfigure controller to auto-refill the connection window.
        initController(true);

        receiveFlowControlledFrame(STREAM_ID, 10, 0, false);
        assertEquals(0, controller.unconsumedBytes(connection.connectionStream()));
        stream(STREAM_ID).close();
        assertEquals(0, controller.unconsumedBytes(connection.connectionStream()));
    }

    @Test
    public void dataReceivedForClosedStreamShouldImmediatelyConsumeBytes() throws Http2Exception {
        Http2Stream stream = stream(STREAM_ID);
        stream.close();
        receiveFlowControlledFrame(stream, 10, 0, false);
        assertEquals(0, controller.unconsumedBytes(connection.connectionStream()));
    }

    @Test
    public void dataReceivedForNullStreamShouldImmediatelyConsumeBytes() throws Http2Exception {
        receiveFlowControlledFrame(null, 10, 0, false);
        assertEquals(0, controller.unconsumedBytes(connection.connectionStream()));
    }

    @Test
    public void consumeBytesForNullStreamShouldIgnore() throws Http2Exception {
        controller.consumeBytes(null, 10);
        assertEquals(0, controller.unconsumedBytes(connection.connectionStream()));
    }

    @Test
    public void globalRatioShouldImpactStreams() throws Http2Exception {
        float ratio = 0.6f;
        controller.windowUpdateRatio(ratio);
        testRatio(ratio, DEFAULT_WINDOW_SIZE << 1, 3, false);
    }

    @Test
    public void streamlRatioShouldImpactStreams() throws Http2Exception {
        float ratio = 0.6f;
        testRatio(ratio, DEFAULT_WINDOW_SIZE << 1, 3, true);
    }

    @Test
    public void consumeBytesForZeroNumBytesShouldIgnore() throws Http2Exception {
        assertFalse(controller.consumeBytes(connection.stream(STREAM_ID), 0));
    }

    @Test
    public void consumeBytesForNegativeNumBytesShouldFail() throws Http2Exception {
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                controller.consumeBytes(connection.stream(STREAM_ID), -1);
            }
        });
    }

    @Test
    public void autoTuningGrowsWindowsToFourTimesTheBytesConsumedPerRoundTrip() throws Http2Exception {
        MockTicker ticker = growTo131072();
        verifyWindowUpdateSent(CONNECTION_STREAM_ID, 262144 - 32767);
        verifyWindowUpdateSent(STREAM_ID, 131072 - 32767);

        receiveAndConsume(16384);
        ticker.advance(20, MILLISECONDS);
        // Still within the round trip.
        receiveAndConsume(8192);
        ticker.advance(20, MILLISECONDS);
        // 65536 bytes per round trip; the stream's WINDOW_UPDATE is due and announces the grown window.
        receiveAndConsume(40960);
        assertEquals(262144, controller.initialWindowSize(stream(STREAM_ID)));
        verifyWindowUpdateSent(STREAM_ID, 262144 - 65536);

        // 98304 bytes over three round trips are 32768 per round trip, so no growth.
        ticker.advance(120, MILLISECONDS);
        receiveAndConsume(98304);
        assertEquals(262144, controller.initialWindowSize(stream(STREAM_ID)));
        // The connection window catches up, to twice the stream windows, with its next WINDOW_UPDATE.
        assertEquals(524288, controller.initialWindowSize(connection.connectionStream()));
    }

    @Test
    public void autoTuningKeepsTheShortestRoundTrip() throws Http2Exception {
        MockTicker ticker = growTo131072();
        // The second sample takes 500 ms, but the RTT stays 40 ms.
        ticker.advance(500, MILLISECONDS);
        receiveAndConsume(32768);
        ticker.advance(40, MILLISECONDS);
        receiveAndConsume(65536);
        assertEquals(262144, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningDoesNotGrowWindowsWhenTheApplicationPauses() throws Http2Exception {
        MockTicker ticker = growTo131072();
        ticker.advance(40, MILLISECONDS);
        // The peer fills the stream window while the application pauses for five round trips, then drains it.
        receiveFlowControlledFrame(STREAM_ID, 131072, 0, false);
        ticker.advance(200, MILLISECONDS);
        consumeBytes(STREAM_ID, 131072);
        assertEquals(131072, controller.initialWindowSize(stream(STREAM_ID)));
        assertEquals(262144, controller.initialWindowSize(connection.connectionStream()));
    }

    @Test
    public void autoTuningKeepsTheLargestWindowForNewStreams() throws Http2Exception {
        MockTicker ticker = growTo131072();
        ticker.advance(40, MILLISECONDS);
        // A round trip with few bytes must not lower the windows of streams opened later.
        receiveAndConsume(100);
        connection.local().createStream(3, false);
        receiveFlowControlledFrame(3, 32768, 0, false);
        consumeBytes(3, 32768);
        assertEquals(131072, controller.initialWindowSize(stream(3)));
    }

    @Test
    public void autoTuningSendsNoExtraWindowUpdates() throws Http2Exception {
        MockTicker ticker = growTo131072();
        ticker.advance(40, MILLISECONDS);
        connection.local().createStream(3, false);
        receiveFlowControlledFrame(3, 100, 0, false);
        consumeBytes(3, 100);
        verifyWindowUpdateNotSent(3);
        // The grown window is announced by the WINDOW_UPDATE that is due once half the configured window is consumed.
        receiveFlowControlledFrame(3, 32668, 0, false);
        consumeBytes(3, 32668);
        verifyWindowUpdateSent(3, 131072 - 32767);
    }

    @Test
    public void autoTuningIgnoresBytesConsumedOnTheApplicationsBehalf() throws Http2Exception {
        MockTicker ticker = growTo131072();
        setupChannelHandlerContext(true);
        ticker.advance(40, MILLISECONDS);
        // The peer fills a stream and resets it, so its bytes are consumed without the application...
        Http2Stream stream3 = connection.local().createStream(3, false);
        receiveFlowControlledFrame(3, DEFAULT_WINDOW_SIZE, 0, false);
        stream3.close();
        // ...and sends DATA for the closed stream, which is consumed right away.
        receiveFlowControlledFrame(stream3, 16384, 0, false);
        ticker.advance(120, MILLISECONDS);
        // The application's 65536 bytes over four round trips alone do not grow the windows.
        receiveAndConsume(65536);
        assertEquals(131072, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningRejectsAutoRefillConnectionWindow() throws Http2Exception {
        initController(true);
        assertThrows(IllegalArgumentException.class, () -> controller.autoTuneWindowSize(1024 * 1024));
    }

    @Test
    public void autoTuningScalesWithTheWindowUpdateRatio() throws Http2Exception {
        controller.windowUpdateRatio(0.25f);
        controller.windowUpdateRatio(connection.connectionStream(), 0.25f);
        controller.windowUpdateRatio(stream(STREAM_ID), 0.25f);
        MockTicker ticker = autoTune(16 * 1024 * 1024);
        receiveAndConsume(49152);
        ticker.advance(40, MILLISECONDS);
        receiveAndConsume(49152);
        // A WINDOW_UPDATE is sent once three quarters of a window are consumed, so the windows grow to eight times
        // the bytes consumed per round trip.
        assertEquals(8 * 49152, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningWorksWithNegativeTickerValues() throws Http2Exception {
        MockTicker mockTicker = Ticker.newMockTicker();
        when(executor.ticker()).thenReturn(new Ticker() {
            @Override
            public long initialNanoTime() {
                return mockTicker.initialNanoTime();
            }

            @Override
            public long nanoTime() {
                return mockTicker.nanoTime() - SECONDS.toNanos(10);
            }

            @Override
            public void sleep(long delay, TimeUnit unit) {
                throw new UnsupportedOperationException();
            }
        });
        controller.autoTuneWindowSize(1024 * 1024);
        receiveAndConsume(32768);
        mockTicker.advance(40, MILLISECONDS);
        receiveAndConsume(32768);
        assertEquals(131072, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningContinuesWhenSettingsLowerWindowsBeforeGrowth() throws Http2Exception {
        MockTicker ticker = autoTune(1024 * 1024);
        // For example when the initial SETTINGS are acknowledged.
        controller.initialWindowSize(DEFAULT_WINDOW_SIZE - 1);
        receiveAndConsume(32768);
        ticker.advance(40, MILLISECONDS);
        receiveAndConsume(32768);
        assertEquals(131072, controller.initialWindowSize(stream(STREAM_ID)));
        // The same SETTINGS value applied again.
        controller.initialWindowSize(DEFAULT_WINDOW_SIZE - 1);
        receiveAndConsume(16384);
        ticker.advance(20, MILLISECONDS);
        receiveAndConsume(8192);
        ticker.advance(20, MILLISECONDS);
        receiveAndConsume(40960);
        assertEquals(262144, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningContinuesWhenSettingsLowerWindowsThatDidNotGrow() throws Http2Exception {
        MockTicker ticker = autoTune(16 * 1024 * 1024);
        // Configured larger than auto-tuning grows them below: 1 MiB per stream and 2 MiB for the connection.
        controller.initialWindowSize(1024 * 1024);
        controller.incrementWindowSize(connection.connectionStream(), 2 * 1024 * 1024 - DEFAULT_WINDOW_SIZE);
        receiveAndConsume(512 * 1024);
        ticker.advance(40, MILLISECONDS);
        // Passing the stream's old limit sets the RTT to 40 ms.
        receiveFlowControlledFrame(STREAM_ID, 512 * 1024 + 1, 0, false);
        ticker.advance(160, MILLISECONDS);
        // 104857 bytes per round trip ask for windows smaller than the configured ones.
        consumeBytes(STREAM_ID, 512 * 1024 + 1);
        assertEquals(1024 * 1024, controller.initialWindowSize(stream(STREAM_ID)));
        controller.initialWindowSize(512 * 1024);
        ticker.advance(40, MILLISECONDS);
        receiveAndConsume(256 * 1024);
        assertEquals(1024 * 1024, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningKeepsGrownWindowsWhenSettingsRaiseWindows() throws Http2Exception {
        growTo131072();
        // SETTINGS_INITIAL_WINDOW_SIZE raised by 34465 and acknowledged: the peer adds that to every stream window.
        controller.initialWindowSize(100000);
        assertEquals(131072, controller.initialWindowSize(stream(STREAM_ID)));
        assertEquals(131072 + 100000 - DEFAULT_WINDOW_SIZE, window(STREAM_ID));
        controller.initialWindowSize(200000);
        assertEquals(200000, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningIgnoresSamplesCutShortBySettings() throws Http2Exception {
        MockTicker ticker = autoTune(16 * 1024 * 1024);
        // Like Http2FrameCodec with an initial window of 262144, so the stream window is the bottleneck.
        controller.incrementWindowSize(connection.connectionStream(), 2 * (262144 - DEFAULT_WINDOW_SIZE));
        // Starts a stream sample about 30 ms after SETTINGS raising the initial window to 262144 were sent.
        receiveAndConsume(32768);
        ticker.advance(10, MILLISECONDS);
        // The SETTINGS are acknowledged, and the peer, which applied them first, passes the old limit at once.
        controller.initialWindowSize(262144);
        receiveAndConsume(32768);
        // The next stream sample takes the 40 ms round trip.
        receiveAndConsume(98304);
        ticker.advance(40, MILLISECONDS);
        receiveAndConsume(131073);
        assertEquals(4 * 131073, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningStopsWhenWindowIsLoweredByIncrement() throws Http2Exception {
        MockTicker ticker = growTo131072();
        controller.incrementWindowSize(stream(STREAM_ID), -16384);
        ticker.advance(40, MILLISECONDS);
        // Would grow the windows to 327680 with the WINDOW_UPDATE this sends.
        receiveAndConsume(81920);
        assertEquals(131072 - 16384, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningStopsWhenWindowIsLoweredByIncrementBeforeGrowth() throws Http2Exception {
        MockTicker ticker = autoTune(1024 * 1024);
        // For example an application that slows down a stream.
        controller.incrementWindowSize(stream(STREAM_ID), -16384);
        receiveAndConsume(49152);
        ticker.advance(40, MILLISECONDS);
        receiveAndConsume(32768);
        assertEquals(DEFAULT_WINDOW_SIZE - 16384, controller.initialWindowSize(stream(STREAM_ID)));
        assertEquals(DEFAULT_WINDOW_SIZE, controller.initialWindowSize(connection.connectionStream()));
    }

    @Test
    public void autoTuningContinuesAfterFailedIncrementOfClosedStream() throws Http2Exception {
        MockTicker ticker = growTo131072();
        Http2Stream closed = connection.local().createStream(3, false);
        closed.close();
        assertThrows(UnsupportedOperationException.class, () -> controller.incrementWindowSize(closed, -16384));
        ticker.advance(40, MILLISECONDS);
        receiveAndConsume(81920);
        assertEquals(327680, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningStopsWhenWindowIsLowered() throws Http2Exception {
        MockTicker ticker = growTo131072();
        // SETTINGS_INITIAL_WINDOW_SIZE lowered to 16384 and acknowledged.
        controller.initialWindowSize(16384);
        ticker.advance(40, MILLISECONDS);
        receiveAndConsume(65536);
        assertEquals(131072 - (DEFAULT_WINDOW_SIZE - 16384), controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningStopsAtMaxWindowSize() throws Http2Exception {
        MockTicker ticker = autoTune(196608);
        receiveAndConsume(32768);
        ticker.advance(40, MILLISECONDS);
        receiveAndConsume(32768);
        assertEquals(98304, controller.initialWindowSize(stream(STREAM_ID)));
        assertEquals(196608, controller.initialWindowSize(connection.connectionStream()));
    }

    @Test
    public void autoTuningRoundTripEndsOnlyPastTheOldLimit() throws Http2Exception {
        MockTicker ticker = autoTune(1024 * 1024);
        // Sends a connection WINDOW_UPDATE; the peer may still send 32767 bytes before it arrives.
        receiveAndConsume(32768);
        ticker.advance(1, MILLISECONDS);
        receiveFlowControlledFrame(STREAM_ID, 32767, 0, false);
        ticker.advance(39, MILLISECONDS);
        // The first byte past the old limit sets the RTT to 40 ms.
        receiveFlowControlledFrame(STREAM_ID, 1, 0, false);
        consumeBytes(STREAM_ID, 32768);
        assertEquals(131072, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningTimesStreamWindowUpdates() throws Http2Exception {
        MockTicker ticker = autoTune(1024 * 1024);
        // Like Http2FrameCodec: the connection window is twice the stream window, so the stream is the bottleneck.
        controller.incrementWindowSize(connection.connectionStream(), DEFAULT_WINDOW_SIZE);
        receiveAndConsume(32768);
        ticker.advance(40, MILLISECONDS);
        receiveAndConsume(32768);
        assertEquals(131072, controller.initialWindowSize(stream(STREAM_ID)));
        assertEquals(262144, controller.initialWindowSize(connection.connectionStream()));
    }

    @Test
    public void autoTuningReplacesSamplesThatCannotEnd() throws Http2Exception {
        MockTicker ticker = autoTune(1024 * 1024);
        controller.incrementWindowSize(connection.connectionStream(), DEFAULT_WINDOW_SIZE);
        // The first sample times stream 3, on which the peer then stops sending.
        connection.local().createStream(3, false);
        receiveFlowControlledFrame(3, 32768, 0, false);
        consumeBytes(3, 32768);
        ticker.advance(1, SECONDS);
        // After a second, the next WINDOW_UPDATE starts a new sample.
        receiveAndConsume(32768);
        ticker.advance(40, MILLISECONDS);
        receiveAndConsume(DEFAULT_WINDOW_SIZE);
        assertEquals(4 * DEFAULT_WINDOW_SIZE, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningIgnoresRoundTripsOfOneSecondOrMore() throws Http2Exception {
        MockTicker ticker = autoTune(1024 * 1024);
        // One small upload every 30 s: the next upload, not the WINDOW_UPDATE, ends each sample.
        for (int i = 0; i < 10; i++) {
            receiveAndConsume(40000);
            ticker.advance(30, SECONDS);
        }
        assertEquals(DEFAULT_WINDOW_SIZE, controller.initialWindowSize(stream(STREAM_ID)));
        assertEquals(DEFAULT_WINDOW_SIZE, controller.initialWindowSize(connection.connectionStream()));
    }

    @Test
    public void autoTuningIgnoresWindowUpdatesNotForConsumedBytes() throws Http2Exception {
        MockTicker ticker = autoTune(1024 * 1024);
        // Like Http2FrameCodec with an initial window of 131070: the connection window is doubled at startup.
        controller.initialWindowSize(131070);
        controller.incrementWindowSize(connection.connectionStream(), 131070);
        // The client is idle for less than a second before it uploads.
        ticker.advance(500, MILLISECONDS);
        receiveAndConsume(65536);
        assertEquals(131070, controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningReachesTheLinkRate() throws Http2Exception {
        MockTicker ticker = autoTune(16 * 1024 * 1024);
        // 20 Mbit/s and 40 ms: the bandwidth-delay product of 100000 bytes is larger than the default windows.
        long received = simulateUpload(ticker, 2500, 40, 3, STREAM_ID);
        assertTrue(received >= 2500 * 1000 * 95 / 100, "received: " + received);
        assertTrue(controller.initialWindowSize(stream(STREAM_ID)) <= 4 * 2500 * 41,
                "window: " + controller.initialWindowSize(stream(STREAM_ID)));
    }

    @Test
    public void autoTuningReachesTheLinkRateWhileAnotherStreamStalls() throws Http2Exception {
        MockTicker ticker = autoTune(16 * 1024 * 1024);
        simulateUpload(ticker, 2500, 40, 3, STREAM_ID);
        // Stream 3's first WINDOW_UPDATE announces the grown window, which the peer fills while the application stops
        // reading, so stream 3 holds half the connection window.
        connection.local().createStream(3, false);
        receiveFlowControlledFrame(3, 32768, 0, false);
        consumeBytes(3, 32768);
        ticker.advance(40, MILLISECONDS);
        receiveFlowControlledFrame(3, window(3), 0, false);
        assertEquals(controller.initialWindowSize(stream(STREAM_ID)), controller.initialWindowSize(stream(3)));
        // Stream 1 still reaches the link rate.
        long received = simulateUpload(ticker, 2500, 40, 3, STREAM_ID);
        assertTrue(received >= 2500 * 1000 * 95 / 100, "received: " + received);
    }

    @Test
    public void autoTuningKeepsAHigherConnectionWindowUpdateRatio() throws Http2Exception {
        controller.windowUpdateRatio(connection.connectionStream(), 0.9f);
        autoTune(1024 * 1024);
        assertEquals(0.9f, controller.windowUpdateRatio(connection.connectionStream()));
    }

    @Test
    public void autoTuningDoublesWindowsLargerThanNeededAtMostOnce() throws Http2Exception {
        MockTicker ticker = autoTune(64 * 1024 * 1024);
        // Like Http2FrameCodec with 1 MiB windows, far larger than the bandwidth-delay product of 100000 bytes.
        controller.initialWindowSize(1024 * 1024);
        controller.incrementWindowSize(connection.connectionStream(), 2 * 1024 * 1024 - DEFAULT_WINDOW_SIZE);
        simulateUpload(ticker, 2500, 40, 10, STREAM_ID);
        // Twice the configured windows, plus four times what the simulation's one millisecond steps add to a sample.
        assertTrue(controller.initialWindowSize(stream(STREAM_ID)) <= 2 * 1024 * 1024 + 4 * 2500,
                "window: " + controller.initialWindowSize(stream(STREAM_ID)));
        assertTrue(controller.initialWindowSize(connection.connectionStream()) <= 2 * (2 * 1024 * 1024 + 4 * 2500),
                "window: " + controller.initialWindowSize(connection.connectionStream()));
    }

    @Test
    public void autoTuningGrowsWindowsLargerThanNeededAtMostOnceWithConcurrentUploads() throws Http2Exception {
        MockTicker ticker = autoTune(64 * 1024 * 1024);
        controller.initialWindowSize(1024 * 1024);
        controller.incrementWindowSize(connection.connectionStream(), 2 * 1024 * 1024 - DEFAULT_WINDOW_SIZE);
        for (int streamId = 3; streamId <= 7; streamId += 2) {
            connection.local().createStream(streamId, false);
        }
        simulateUpload(ticker, 2500, 40, 10, STREAM_ID, 3, 5, 7);
        // With four uploads, the connection sample is the shortest: it takes the time to use up three quarters of the
        // connection window, so the stream windows grow to about three times it, plus the simulation's steps.
        assertTrue(controller.initialWindowSize(stream(STREAM_ID)) <= 3 * 2 * 1024 * 1024 + 4 * 2500,
                "window: " + controller.initialWindowSize(stream(STREAM_ID)));
        assertTrue(controller.initialWindowSize(connection.connectionStream()) <= 2 * (3 * 2 * 1024 * 1024 + 4 * 2500),
                "window: " + controller.initialWindowSize(connection.connectionStream()));
    }

    @Test
    public void autoTuningThroughFrameCodecAndMultiplexHandler() {
        Http2FrameCodec codec = Http2FrameCodecBuilder.forServer().autoTuneFlowControlWindow(1024 * 1024).build();
        EmbeddedChannel serverChannel = new EmbeddedChannel();
        serverChannel.freezeTime();
        serverChannel.pipeline().addLast(codec, new Http2MultiplexHandler(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                ReferenceCountUtil.release(msg);
            }
        }));
        Http2FrameInboundWriter peer = new Http2FrameInboundWriter(serverChannel);
        try {
            serverChannel.writeInbound(Http2CodecUtil.connectionPrefaceBuf());
            peer.writeInboundSettings(new Http2Settings());
            peer.writeInboundHeaders(3, new DefaultHttp2Headers().method("POST").path("/").scheme("https"), 0, false);
            // Consuming 32768 bytes sends a connection WINDOW_UPDATE, which starts timing the round trip.
            writeData(peer, 2);
            serverChannel.advanceTimeBy(40, MILLISECONDS);
            // Passes the old limit: RTT = 40 ms.
            writeData(peer, 3);
            serverChannel.advanceTimeBy(40, MILLISECONDS);
            // 49152 bytes consumed within the last 40 ms.
            writeData(peer, 1);
            Http2Connection codecConnection = codec.connection();
            Http2LocalFlowController flowController = codecConnection.local().flowController();
            assertEquals(196608, flowController.initialWindowSize(codecConnection.stream(3)));
            assertEquals(393216, flowController.initialWindowSize(codecConnection.connectionStream()));
        } finally {
            serverChannel.finishAndReleaseAll();
        }
    }

    @Test
    public void autoTuningRequiresDefaultLocalFlowController() {
        DefaultHttp2Connection h2Connection = new DefaultHttp2Connection(true);
        h2Connection.local().flowController(mock(Http2LocalFlowController.class));
        assertThrows(IllegalArgumentException.class, () -> new Http2ConnectionHandlerBuilder()
                .connection(h2Connection)
                .frameListener(new Http2FrameAdapter())
                .autoTuneFlowControlWindow(1024 * 1024)
                .build());
    }

    @Test
    public void autoTuningCannotBeCombinedWithCodec() {
        assertThrows(IllegalStateException.class, () -> new Http2ConnectionHandlerBuilder()
                .autoTuneFlowControlWindow(1024 * 1024)
                .codec(mock(Http2ConnectionDecoder.class), mock(Http2ConnectionEncoder.class)));
    }

    @Test
    public void autoTuningRequiresAtLeastTheDefaultWindowSize() {
        assertThrows(IllegalArgumentException.class, () -> new Http2ConnectionHandlerBuilder()
                .autoTuneFlowControlWindow(DEFAULT_WINDOW_SIZE - 1));
    }

    private MockTicker growTo131072() throws Http2Exception {
        MockTicker ticker = autoTune(1024 * 1024);
        // Sends a connection WINDOW_UPDATE, which starts timing the round trip; the next one passes the old limit.
        receiveAndConsume(32768);
        ticker.advance(40, MILLISECONDS);
        receiveAndConsume(32768);
        assertEquals(131072, controller.initialWindowSize(stream(STREAM_ID)));
        assertEquals(262144, controller.initialWindowSize(connection.connectionStream()));
        return ticker;
    }

    private MockTicker autoTune(int maxWindowSize) {
        MockTicker ticker = Ticker.newMockTicker();
        when(executor.ticker()).thenReturn(ticker);
        controller.autoTuneWindowSize(maxWindowSize);
        return ticker;
    }

    private void receiveAndConsume(int bytes) throws Http2Exception {
        receiveFlowControlledFrame(STREAM_ID, bytes, 0, false);
        consumeBytes(STREAM_ID, bytes);
    }

    /**
     * Simulates a link on which the peer uploads on the given streams as fast as the link and its windows allow,
     * sharing the link fairly between them, and the application consumes every byte when it arrives. Returns the bytes
     * received in the last second.
     */
    private long simulateUpload(MockTicker ticker, int bytesPerMilli, int rttMillis, int seconds, int... streamIds)
            throws Http2Exception {
        long delayNanos = MILLISECONDS.toNanos(rttMillis / 2);
        // The peer's view of the connection and stream windows, which WINDOW_UPDATEs reach half a round trip later.
        Map<Integer, Long> peerWindows = new HashMap<>();
        peerWindows.put(CONNECTION_STREAM_ID, (long) window(CONNECTION_STREAM_ID));
        for (int streamId : streamIds) {
            peerWindows.put(streamId, (long) window(streamId));
        }
        Queue<long[]> windowUpdates = new ArrayDeque<>();
        doAnswer(invocation -> {
            windowUpdates.add(new long[] {ticker.nanoTime() + delayNanos, invocation.<Integer>getArgument(1),
                    invocation.<Integer>getArgument(2)});
            return promise;
        }).when(frameWriter).writeWindowUpdate(eq(ctx), anyInt(), anyInt(), any(ChannelPromise.class));
        Queue<long[]> inFlight = new ArrayDeque<>();
        long received = 0;
        for (int millis = 0; millis < seconds * 1000; millis++) {
            long now = ticker.nanoTime();
            while (!windowUpdates.isEmpty() && windowUpdates.peek()[0] <= now) {
                long[] update = windowUpdates.poll();
                peerWindows.computeIfPresent((int) update[1], (streamId, window) -> window + update[2]);
            }
            long budget = bytesPerMilli;
            for (int i = 0; i < streamIds.length; i++) {
                // Starts with a different stream every millisecond, so that rounding favours none.
                int streamId = streamIds[(millis + i) % streamIds.length];
                long bytes = Math.min(budget / (streamIds.length - i),
                        Math.min(peerWindows.get(CONNECTION_STREAM_ID), peerWindows.get(streamId)));
                if (bytes > 0) {
                    budget -= bytes;
                    peerWindows.merge(CONNECTION_STREAM_ID, -bytes, Long::sum);
                    peerWindows.merge(streamId, -bytes, Long::sum);
                    inFlight.add(new long[] {now + delayNanos, streamId, bytes});
                }
            }
            while (!inFlight.isEmpty() && inFlight.peek()[0] <= now) {
                long[] arrived = inFlight.poll();
                receiveFlowControlledFrame((int) arrived[1], (int) arrived[2], 0, false);
                consumeBytes((int) arrived[1], (int) arrived[2]);
                if (millis >= (seconds - 1) * 1000) {
                    received += arrived[2];
                }
            }
            ticker.advance(1, MILLISECONDS);
        }
        return received;
    }

    private static void writeData(Http2FrameInboundWriter peer, int frames) {
        for (int i = 0; i < frames; i++) {
            peer.writeInboundData(3, Unpooled.wrappedBuffer(new byte[16384]), 0, false);
        }
    }

    private void testRatio(float ratio, int newDefaultWindowSize, int newStreamId, boolean setStreamRatio)
            throws Http2Exception {
        int delta = newDefaultWindowSize - DEFAULT_WINDOW_SIZE;
        controller.incrementWindowSize(stream(0), delta);
        Http2Stream stream = connection.local().createStream(newStreamId, false);
        if (setStreamRatio) {
            controller.windowUpdateRatio(stream, ratio);
        }
        controller.incrementWindowSize(stream, delta);
        reset(frameWriter);
        try {
            int data1 = (int) (newDefaultWindowSize * ratio) + 1;
            int data2 = (int) (DEFAULT_WINDOW_SIZE * DEFAULT_WINDOW_UPDATE_RATIO) >> 1;
            receiveFlowControlledFrame(STREAM_ID, data2, 0, false);
            receiveFlowControlledFrame(newStreamId, data1, 0, false);
            verifyWindowUpdateNotSent(STREAM_ID);
            verifyWindowUpdateNotSent(newStreamId);
            verifyWindowUpdateNotSent(CONNECTION_STREAM_ID);
            assertEquals(DEFAULT_WINDOW_SIZE - data2, window(STREAM_ID));
            assertEquals(newDefaultWindowSize - data1, window(newStreamId));
            assertEquals(newDefaultWindowSize - data2 - data1, window(CONNECTION_STREAM_ID));
            assertFalse(consumeBytes(STREAM_ID, data2));
            assertTrue(consumeBytes(newStreamId, data1));
            verifyWindowUpdateNotSent(STREAM_ID);
            verifyWindowUpdateSent(newStreamId, data1);
            verifyWindowUpdateSent(CONNECTION_STREAM_ID, data1 + data2);
            assertEquals(DEFAULT_WINDOW_SIZE - data2, window(STREAM_ID));
            assertEquals(newDefaultWindowSize, window(newStreamId));
            assertEquals(newDefaultWindowSize, window(CONNECTION_STREAM_ID));
        } finally {
            connection.stream(newStreamId).close();
        }
    }

    private static int getWindowDelta(int initialSize, int windowSize, int dataSize) {
        int newWindowSize = windowSize - dataSize;
        return initialSize - newWindowSize;
    }

    private void receiveFlowControlledFrame(int streamId, int dataSize, int padding,
                                            boolean endOfStream) throws Http2Exception {
        receiveFlowControlledFrame(stream(streamId), dataSize, padding, endOfStream);
    }

    private void receiveFlowControlledFrame(Http2Stream stream, int dataSize, int padding,
                                            boolean endOfStream) throws Http2Exception {
        final ByteBuf buf = dummyData(dataSize);
        try {
            controller.receiveFlowControlledFrame(stream, buf, padding, endOfStream);
        } finally {
            buf.release();
        }
    }

    private static ByteBuf dummyData(int size) {
        final ByteBuf buffer = Unpooled.buffer(size);
        buffer.writerIndex(size);
        return buffer;
    }

    private boolean consumeBytes(int streamId, int numBytes) throws Http2Exception {
        return controller.consumeBytes(stream(streamId), numBytes);
    }

    private void verifyWindowUpdateSent(int streamId, int windowSizeIncrement) {
        verify(frameWriter).writeWindowUpdate(eq(ctx), eq(streamId), eq(windowSizeIncrement), eq(promise));
    }

    private void verifyWindowUpdateNotSent(int streamId) {
        verify(frameWriter, never()).writeWindowUpdate(eq(ctx), eq(streamId), anyInt(), eq(promise));
    }

    private void verifyWindowUpdateNotSent() {
        verify(frameWriter, never()).writeWindowUpdate(any(ChannelHandlerContext.class), anyInt(), anyInt(),
                any(ChannelPromise.class));
    }

    private int window(int streamId) {
        return controller.windowSize(stream(streamId));
    }

    private Http2Stream stream(int streamId) {
        return connection.stream(streamId);
    }

    private void initController(boolean autoRefillConnectionWindow) throws Http2Exception {
        connection = new DefaultHttp2Connection(false);
        controller = new DefaultHttp2LocalFlowController(connection,
                DEFAULT_WINDOW_UPDATE_RATIO, autoRefillConnectionWindow).frameWriter(frameWriter);
        connection.local().flowController(controller);
        connection.local().createStream(STREAM_ID, false);
        controller.channelHandlerContext(ctx);
    }
}
