/*
 * Copyright 2025 The Netty Project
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
package io.netty.handler.codec.compression;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;

import static io.netty.handler.codec.compression.Decompressor.Status.COMPLETE;
import static io.netty.handler.codec.compression.Decompressor.Status.NEED_INPUT;
import static io.netty.handler.codec.compression.Decompressor.Status.NEED_OUTPUT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackpressureDecompressionHandlerTest {
    private static final String READ_COMPLETE = "readComplete";

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void maxMessages(boolean autoRead) {
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(4)
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(2))
                        .build(),
                new BufferToNumber()
        );
        channel.config().setAutoRead(autoRead);

        channel.writeInbound(0);

        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(2, channel.<Integer>readInbound());

        if (!autoRead) {
            assertEquals(READ_COMPLETE, channel.readInbound());

            assertNull(channel.readInbound());
            channel.read();
        }

        assertEquals(3, channel.<Integer>readInbound());
        assertEquals(4, channel.<Integer>readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        channel.finish();
    }

    @Test
    public void endOfInput() {
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(1)
                                .needInput()
                                .needOutput(1)
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(2))
                        .build(),
                new BufferToNumber()
        );

        channel.writeInbound(0);
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());

        channel.pipeline().firstContext()
                .fireUserEventTriggered(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE);

        assertEquals(3, channel.<Integer>readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        channel.finish();
    }

    @Test
    public void channelInactiveFailsTruncatedStream() throws Exception {
        byte[] compressed = gzip(new byte[1024]);
        EmbeddedChannel channel = new EmbeddedChannel(
                BackpressureDecompressionHandler.create(JdkZlibDecompressor.builder().wrapper(ZlibWrapper.GZIP)));

        // Cut off the GZIP footer: all content can be decompressed, but the stream is not complete
        channel.writeInbound(Unpooled.wrappedBuffer(compressed, 0, compressed.length - 4));
        assertThrows(DecompressionException.class, channel::finish);
        releaseAll(channel);
        assertNull(channel.readInbound());
    }

    @Test
    public void channelInactiveAfterCompleteStream() throws Exception {
        byte[] compressed = gzip(new byte[1024]);
        EmbeddedChannel channel = new EmbeddedChannel(
                BackpressureDecompressionHandler.create(JdkZlibDecompressor.builder().wrapper(ZlibWrapper.GZIP)));

        channel.writeInbound(Unpooled.wrappedBuffer(compressed));
        assertEquals(1024, releaseAll(channel));
        assertFalse(channel.finish());
    }

    @Test
    public void channelInactiveWithoutInput() {
        EmbeddedChannel channel = new EmbeddedChannel(
                BackpressureDecompressionHandler.create(JdkZlibDecompressor.builder().wrapper(ZlibWrapper.GZIP)));

        assertFalse(channel.finish());
    }

    @Test
    public void forwardsReadWithAutoRead() {
        ReadCounter readCounter = new ReadCounter();
        EmbeddedChannel channel = new EmbeddedChannel(
                readCounter,
                BackpressureDecompressionHandler.create(new MockDecompressor.Builder().needInput()));
        int reads = readCounter.reads;

        channel.read();

        assertEquals(reads + 1, readCounter.reads);
        assertFalse(channel.finish());
    }

    @Test
    public void readsAgainOnReadCompleteWithoutRead() {
        ReadCounter readCounter = new ReadCounter();
        EmbeddedChannel channel = new EmbeddedChannel(
                readCounter,
                BackpressureDecompressionHandler.create(new MockDecompressor.Builder().needInput()),
                new BufferToNumber());
        channel.config().setAutoRead(false);
        readCounter.reads = 0; // ignore the auto-read on registration

        channel.read();
        assertEquals(1, readCounter.reads);

        // e.g. a TLS handshake record that produced no message
        channel.pipeline().fireChannelReadComplete();
        assertEquals(2, readCounter.reads);
        assertNull(channel.readInbound());

        assertFalse(channel.finish());
    }

    @Test
    public void forwardsPendingReadOnRemoval() {
        ReadCounter readCounter = new ReadCounter();
        BackpressureDecompressionHandler handler = BackpressureDecompressionHandler.create(
                new MockDecompressor.Builder().needInput().needOutput(2).complete());
        EmbeddedChannel channel = new EmbeddedChannel(
                readCounter, new NumberToBuffer(), handler, new BufferToNumber(), new ReadAndRemoveOnOne(handler));
        channel.config().setAutoRead(false);
        readCounter.reads = 0; // ignore the auto-read on registration

        channel.writeInbound(0);

        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(1, readCounter.reads);

        channel.finishAndReleaseAll();
    }

    @Test
    public void handlerRemovalWhileReplayingInput() {
        BackpressureDecompressionHandler handler = BackpressureDecompressionHandler.builder(
                        new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(2)
                                .needInput()
                                .needOutput(1)
                                .needInput()
                                .complete())
                .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(2))
                .build();
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(), handler, new BufferToNumber(), new RemoveHandlerOn(handler, 4));
        channel.config().setAutoRead(false);

        channel.writeInbound(0, 3, 5);
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(2, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());

        channel.read();

        // the rest of the held back input is not passed to the removed handler, but forwarded unchanged
        assertEquals(4, channel.<Integer>readInbound());
        assertEquals(5, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.pipeline().context(handler));
        channel.checkException();

        channel.finishAndReleaseAll();
    }

    @Test
    public void forwardsNonByteBufMessages() {
        EmbeddedChannel channel = new EmbeddedChannel(
                BackpressureDecompressionHandler.create(new MockDecompressor.Builder().needInput()));
        Object msg = new Object();

        channel.writeInbound(msg);

        assertSame(msg, channel.readInbound());
        assertFalse(channel.finish());
    }

    @Test
    public void channelInactiveForwardsHeldBackOutputOfOneRead() {
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(3)
                                .needInput()
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(2))
                        .build(),
                new BufferToNumber());
        channel.config().setAutoRead(false);

        channel.writeInbound(0);
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(2, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        // the remaining output fits into one more read, so it is forwarded, followed by the end of the input
        assertTrue(channel.finish());
        assertEquals(3, channel.<Integer>readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
    }

    @Test
    public void channelInactiveBoundsHeldBackOutput() throws Exception {
        byte[] compressed = gzip(new byte[1024 * 1024]);
        EmbeddedChannel channel = new EmbeddedChannel(
                BackpressureDecompressionHandler.builder(JdkZlibDecompressor.builder().wrapper(ZlibWrapper.GZIP))
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1))
                        .build());
        channel.config().setAutoRead(false);

        channel.writeInbound(Unpooled.wrappedBuffer(compressed));
        int beforeClose = releaseAll(channel);
        assertTrue(beforeClose < 1024 * 1024);

        // only one more read worth of output is forwarded, then the decompression fails instead of expanding the
        // rest without downstream asking for it
        assertThrows(DecompressionException.class, channel::finish);
        assertTrue(beforeClose + releaseAll(channel) < 1024 * 1024);
    }

    @Test
    public void channelInactiveForwardsAllOutputWhenUnlimited() throws Exception {
        byte[] compressed = gzip(new byte[1024 * 1024]);
        EmbeddedChannel channel = new EmbeddedChannel(
                BackpressureDecompressionHandler.builder(JdkZlibDecompressor.builder().wrapper(ZlibWrapper.GZIP))
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1))
                        .maxMessagesOnInactive(Integer.MAX_VALUE)
                        .build());
        channel.config().setAutoRead(false);

        channel.writeInbound(Unpooled.wrappedBuffer(compressed));
        int beforeClose = releaseAll(channel);
        assertTrue(beforeClose < 1024 * 1024);

        assertTrue(channel.finish());
        assertEquals(1024 * 1024, beforeClose + releaseAll(channel));
        assertNull(channel.readInbound());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    public void channelInactiveForwardsConfiguredNumberOfMessages(int maxMessages) {
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(5)
                                .needInput()
                                .complete())
                        // the byte limit of the gauge does not apply to the final read
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1).bytesPerRead(1))
                        .maxMessagesOnInactive(maxMessages)
                        .build(),
                new BufferToNumber());
        channel.config().setAutoRead(false);

        channel.writeInbound(0);
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());

        assertThrows(DecompressionException.class, channel::finish);
        for (int i = 0; i < maxMessages; i++) {
            assertEquals(i + 2, channel.<Integer>readInbound());
        }
        if (maxMessages > 0) {
            assertEquals(READ_COMPLETE, channel.readInbound());
        }
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertNull(channel.readInbound());
    }

    @Test
    public void rejectsNegativeMaxMessagesOnInactive() {
        BackpressureDecompressionHandler.Builder builder =
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder());
        assertThrows(IllegalArgumentException.class, () -> builder.maxMessagesOnInactive(-1));
    }

    @Test
    public void channelInactiveIsForwardedWhenTrailingInputFails() throws Exception {
        byte[] compressed = gzip(new byte[64 * 1024]);
        InactiveCounter inactive = new InactiveCounter();
        EmbeddedChannel channel = new EmbeddedChannel(
                BackpressureDecompressionHandler.builder(JdkZlibDecompressor.builder().wrapper(ZlibWrapper.GZIP))
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1))
                        .build(),
                inactive);
        channel.config().setAutoRead(false);

        channel.writeInbound(Unpooled.wrappedBuffer(compressed), Unpooled.wrappedBuffer(new byte[1]));
        releaseAll(channel);

        assertThrows(DecompressionException.class, channel::finish);
        releaseAll(channel);
        assertEquals(1, inactive.count);
    }

    @Test
    public void inputShutdownKeepsBackpressure() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(3)
                                .needInput()
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1))
                        .build(),
                new BufferToNumber(),
                new EventToMessage());
        channel.config().setAutoRead(false);

        channel.writeInbound(0);
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());

        // the event waits for the held back output, which is still only forwarded on read
        channel.pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
        assertNull(channel.readInbound());

        channel.read();
        assertEquals(2, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        channel.read();
        assertEquals(3, channel.<Integer>readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertSame(ChannelInputShutdownEvent.INSTANCE, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        assertFalse(channel.finish());
    }

    @Test
    public void inputShutdownFailsTruncatedStream() throws Exception {
        byte[] compressed = gzip(new byte[1024]);
        EmbeddedChannel channel = new EmbeddedChannel(
                BackpressureDecompressionHandler.create(JdkZlibDecompressor.builder().wrapper(ZlibWrapper.GZIP)));

        channel.writeInbound(Unpooled.wrappedBuffer(compressed, 0, compressed.length - 4));
        channel.pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
        assertThrows(DecompressionException.class, channel::checkException);
        releaseAll(channel);
        assertFalse(channel.finish());
    }

    @Test
    public void channelInactiveAcceptsUnterminatedRawDeflate() {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        deflater.setInput(new byte[1024]);
        byte[] compressed = new byte[2048];
        int length = deflater.deflate(compressed, 0, compressed.length, Deflater.SYNC_FLUSH);
        deflater.end();
        EmbeddedChannel channel = new EmbeddedChannel(
                BackpressureDecompressionHandler.create(JdkZlibDecompressor.builder().wrapper(ZlibWrapper.NONE)));

        channel.writeInbound(Unpooled.wrappedBuffer(compressed, 0, length));
        assertEquals(1024, releaseAll(channel));
        assertFalse(channel.finish());
    }

    @Test
    public void reportsTrailingInputOnce() throws Exception {
        byte[] compressed = gzip(new byte[1024]);
        EmbeddedChannel channel = new EmbeddedChannel(
                BackpressureDecompressionHandler.create(JdkZlibDecompressor.builder().wrapper(ZlibWrapper.GZIP)));

        channel.writeInbound(Unpooled.wrappedBuffer(compressed));
        assertEquals(1024, releaseAll(channel));
        assertThrows(DecompressionException.class, () -> channel.writeInbound(Unpooled.wrappedBuffer(new byte[1])));
        assertFalse(channel.writeInbound(Unpooled.wrappedBuffer(new byte[1])));
        assertFalse(channel.finish());
    }

    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(bytes)) {
            out.write(data);
        }
        return bytes.toByteArray();
    }

    /**
     * Release the leading decompressed buffers and return their total size.
     */
    private static int releaseAll(EmbeddedChannel channel) {
        int size = 0;
        while (channel.inboundMessages().peek() instanceof ByteBuf) {
            ByteBuf buf = channel.readInbound();
            size += buf.readableBytes();
            buf.release();
        }
        return size;
    }

    @Test
    public void replaysHeldMessages() {
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(2)
                                .needInput()
                                .needOutput(1)
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1))
                        .build(),
                new BufferToNumber()
        );
        channel.config().setAutoRead(false);

        channel.writeInbound(0, 3);

        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        channel.read();

        assertEquals(2, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        channel.read();

        assertEquals(4, channel.<Integer>readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        channel.finish();
    }

    @Test
    public void preservesReadFromChannelRead() {
        ReadCounter readCounter = new ReadCounter();
        EmbeddedChannel channel = new EmbeddedChannel(
                readCounter,
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(1)
                                .needInput()
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1))
                        .build(),
                new BufferToNumber(),
                new ReadOnOne()
        );
        channel.config().setAutoRead(false);
        readCounter.reads = 0; // ignore the auto-read on registration

        channel.writeInbound(0);

        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());
        assertEquals(1, readCounter.reads);

        channel.finish();
    }

    @Test
    public void preservesReadAfterCompletion() {
        ReadCounter readCounter = new ReadCounter();
        EmbeddedChannel channel = new EmbeddedChannel(
                readCounter,
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(1)
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1))
                        .build(),
                new BufferToNumber(),
                new ReadOnOne()
        );
        channel.config().setAutoRead(false);
        readCounter.reads = 0; // ignore the auto-read on registration

        channel.writeInbound(0);

        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());
        assertEquals(1, readCounter.reads);

        channel.finish();
    }

    @Test
    public void reentrantReadIsSatisfiedByOutput() {
        ReadCounter readCounter = new ReadCounter();
        EmbeddedChannel channel = new EmbeddedChannel(
                readCounter,
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(2)
                                .needInput()
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(2))
                        .build(),
                new BufferToNumber(),
                new ReadOnOne()
        );
        channel.config().setAutoRead(false);
        readCounter.reads = 0; // ignore the auto-read on registration

        channel.writeInbound(0);

        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(2, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());
        assertEquals(0, readCounter.reads);

        channel.finish();
    }

    @Test
    public void boundsInputBytesWithoutOutput() throws Exception {
        InputOnRead input = new InputOnRead();
        EmbeddedChannel channel = new EmbeddedChannel(false, false,
                input,
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needInput()
                                .needInput()
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder()
                                .messagesPerRead(64)
                                .bytesPerRead(8))
                        .build(),
                new BufferToNumber()
        );
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();

        // the read cycle ends after 8 bytes without output, and because downstream still waits for a message,
        // reading continues from a separate task
        assertEquals(3, input.reads);
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());

        channel.finishAndReleaseAll();
    }

    @Test
    public void boundsEmptyInputWithoutOutput() throws Exception {
        EmptyInputOnRead input = new EmptyInputOnRead();
        EmbeddedChannel channel = new EmbeddedChannel(false, false,
                input,
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder().needInput())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(2))
                        .build(),
                new BufferToNumber()
        );
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();

        // two read cycles of two empty messages each, until the input runs out
        assertEquals(4, input.reads);
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        channel.finish();
    }

    @Test
    public void forwardsReadCompleteWithoutOutputWithAutoRead() {
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(),
                BackpressureDecompressionHandler.create(
                        new MockDecompressor.Builder().needInput().needInput().complete()),
                new BufferToNumber()
        );

        channel.writeInbound(0);

        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        channel.finish();
    }

    @Test
    public void preservesReadAfterEndOfInputWithoutOutput() {
        ReadCounter readCounter = new ReadCounter();
        EmbeddedChannel channel = new EmbeddedChannel(
                readCounter,
                BackpressureDecompressionHandler.create(new MockDecompressor.Builder()
                        .needInput()
                        .complete()),
                new ReadOnEndOfContent()
        );
        channel.config().setAutoRead(false);
        readCounter.reads = 0; // ignore the auto-read on registration

        channel.pipeline().firstContext()
                .fireUserEventTriggered(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE);

        assertEquals(1, readCounter.reads);

        channel.finish();
    }

    @Test
    public void handlerRemovalWhileResumingOutput() {
        BackpressureDecompressionHandler.Builder builder = BackpressureDecompressionHandler.builder(
                new MockDecompressor.Builder().needInput().needOutput(2).complete());
        builder.backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1));
        BackpressureDecompressionHandler handler = builder.build();
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(), handler, new BufferToNumber(), new RemoveHandlerOnTwo(handler));
        channel.config().setAutoRead(false);

        channel.writeInbound(0);
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());

        channel.read();

        assertEquals(2, channel.<Integer>readInbound());
        // the read cycle of the forwarded output still completes
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());
        assertNull(channel.pipeline().context(handler));

        channel.finish();
    }

    @Test
    public void handlerRemovalOnStatusFailureWhileResumingOutput() {
        BackpressureDecompressionHandler.Builder builder = BackpressureDecompressionHandler.builder(
                new MockDecompressor.Builder()
                        .needInput().needOutput(2).needInput().failStatusCall(9));
        builder.backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1));
        BackpressureDecompressionHandler handler = builder.build();
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(), handler, new BufferToNumber(), new RemoveHandlerOnException(handler));
        channel.config().setAutoRead(false);

        channel.writeInbound(0);
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());

        channel.read();

        assertEquals(2, channel.<Integer>readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());
        assertNull(channel.pipeline().context(handler));

        channel.finish();
    }

    @Test
    public void readsAgainAfterEmptyHeldBackOutput() {
        ReadCounter readCounter = new ReadCounter();
        EmbeddedChannel channel = new EmbeddedChannel(
                readCounter,
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(1)
                                .needEmptyOutput()
                                .needInput()
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1))
                        .build(),
                new BufferToNumber());
        channel.config().setAutoRead(false);
        readCounter.reads = 0; // ignore the auto-read on registration

        channel.writeInbound(0);
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());

        // the held back output turns out to be empty, so the read has to go upstream
        channel.read();
        assertNull(channel.readInbound());
        assertEquals(1, readCounter.reads);

        // and the next read cycle is not swallowed
        channel.writeInbound(3);
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertFalse(channel.finish());
    }

    @Test
    public void servesReadFromHeldBackOutputInsteadOfReadingUpstream() {
        ReadCounter readCounter = new ReadCounter();
        EmbeddedChannel channel = new EmbeddedChannel(
                readCounter,
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(2)
                                .needInput()
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1))
                        .build(),
                new BufferToNumber());
        channel.config().setAutoRead(false);
        readCounter.reads = 0; // ignore the auto-read on registration

        channel.writeInbound(0);
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());

        // a read cycle that downstream did not ask for (e.g. started by a TLS handler) only queues its input, and a
        // read during that cycle is served from the held back output
        channel.pipeline().fireChannelRead(3);
        channel.read();
        channel.pipeline().fireChannelReadComplete();

        assertEquals(2, channel.<Integer>readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());
        assertEquals(0, readCounter.reads);
        assertFalse(channel.finish());
    }

    @Test
    public void replayKeepsQueueWhenOutputIsHeldBackAgain() {
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(2)
                                .needInput()
                                .needOutput(1)
                                .needInput()
                                .needOutput(1)
                                .needInput()
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1))
                        .build(),
                new BufferToNumber());
        channel.config().setAutoRead(false);

        channel.writeInbound(0, 3, 5, 7);
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());

        channel.read();
        assertEquals(2, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        channel.read();
        assertEquals(4, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        channel.read();
        assertEquals(6, channel.<Integer>readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());
        assertFalse(channel.finish());
    }

    @Test
    public void replayContinuesAfterFailingMessage() {
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(),
                BackpressureDecompressionHandler.builder(new MockDecompressor.Builder()
                                .needInput()
                                .needOutput(2)
                                .complete())
                        .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1))
                        .build(),
                new BufferToNumber());
        channel.config().setAutoRead(false);

        channel.writeInbound(0, 9, "marker");
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());

        // 9 is input after the end of the compressed stream, which fails, but the message after it is still
        // forwarded, and the read cycle completes
        channel.read();
        assertEquals(2, channel.<Integer>readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertEquals("marker", channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertThrows(DecompressionException.class, channel::checkException);
        assertFalse(channel.finish());
    }

    @Test
    public void handlerRemovalForwardsHeldBackInput() {
        MockDecompressor.Builder decompressorBuilder = new MockDecompressor.Builder()
                .needInput()
                .needOutput(2)
                .needInput()
                .complete();
        BackpressureDecompressionHandler handler = BackpressureDecompressionHandler.builder(decompressorBuilder)
                .backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(1))
                .build();
        EmbeddedChannel channel = new EmbeddedChannel(new NumberToBuffer(), handler, new BufferToNumber());
        channel.config().setAutoRead(false);

        channel.writeInbound(0, 3, "marker");
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());

        channel.pipeline().remove(handler);

        assertTrue(decompressorBuilder.built.get(0).closed);
        assertEquals(3, channel.<Integer>readInbound());
        assertEquals("marker", channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());
        assertFalse(channel.finish());
    }

    @Test
    public void handlerRemovalForwardsDemand() throws Exception {
        InputOnRead input = new InputOnRead();
        BackpressureDecompressionHandler handler = BackpressureDecompressionHandler.builder(
                        new MockDecompressor.Builder()
                                .needInput()
                                .needInput()
                                .needInput()
                                .complete())
                .backpressureGaugeBuilder(BackpressureGauge.builder().bytesPerRead(8))
                .build();
        EmbeddedChannel channel = new EmbeddedChannel(false, false,
                input, handler, new BufferToNumber(), new RemoveHandlerOnReadComplete(handler));
        channel.config().setAutoRead(false);
        channel.register();

        // the read cycle ends after 8 bytes without output, and downstream removes the handler while it still waits
        // for a message, so the read must continue
        channel.read();
        channel.runPendingTasks();

        assertNull(channel.pipeline().context(handler));
        assertEquals(3, input.reads);
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertEquals(2, channel.<Integer>readInbound());
        channel.finishAndReleaseAll();
    }

    @Test
    public void handlerRemovalClosesDecompressorWhenReadFails() {
        FailingRead failingRead = new FailingRead();
        MockDecompressor.Builder decompressorBuilder = new MockDecompressor.Builder().needInput().complete();
        BackpressureDecompressionHandler handler = BackpressureDecompressionHandler.create(decompressorBuilder);
        EmbeddedChannel channel = new EmbeddedChannel(failingRead, handler);
        channel.config().setAutoRead(false);

        channel.read();
        failingRead.fail = true;
        channel.pipeline().remove(handler);

        assertTrue(decompressorBuilder.built.get(0).closed);
        assertThrows(IllegalStateException.class, channel::checkException);
        assertFalse(channel.finish());
    }

    @Test
    public void framingMessageSatisfiesPendingRead() {
        ReadCounter readCounter = new ReadCounter();
        EmbeddedChannel channel = new EmbeddedChannel(
                readCounter,
                new NumberToBuffer(),
                BackpressureDecompressionHandler.create(new MockDecompressor.Builder()
                        .needInput()
                        .needOutput(1)
                        .needInput()
                        .complete()),
                new BufferToNumber(),
                new ReadOnOne());
        channel.config().setAutoRead(false);
        readCounter.reads = 0; // ignore the auto-read on registration

        channel.writeInbound(0, "framing");

        assertEquals(1, channel.<Integer>readInbound());
        assertEquals("framing", channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertEquals(0, readCounter.reads);
        channel.finish();
    }

    @Test
    public void streamsInOneReadShareTheBudget() {
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(),
                new MultiStreamHandler(new MockDecompressor.Builder()
                        .needInput()
                        .needOutput(2)
                        .complete(), 2),
                new BufferToNumber());
        channel.config().setAutoRead(false);

        channel.writeInbound(MultiStreamHandler.BEGIN, 0, MultiStreamHandler.BEGIN, 0);
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(2, channel.<Integer>readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        channel.read();
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(2, channel.<Integer>readInbound());
        assertEquals(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());
        assertFalse(channel.finish());
    }

    @Test
    public void beginDecompressionClosesPreviousDecompressor() {
        MockDecompressor.Builder decompressorBuilder = new MockDecompressor.Builder().needInput().complete();
        EmbeddedChannel channel = new EmbeddedChannel(new MultiStreamHandler(decompressorBuilder, 64));

        channel.writeInbound(MultiStreamHandler.BEGIN, MultiStreamHandler.BEGIN);

        assertTrue(decompressorBuilder.built.get(0).closed);
        assertFalse(decompressorBuilder.built.get(1).closed);
        channel.finish();
    }

    @Test
    public void framingMessageWaitsForHeldBackOutput() {
        EmbeddedChannel channel = new EmbeddedChannel(
                new NumberToBuffer(),
                new MultiStreamHandler(new MockDecompressor.Builder()
                        .needInput()
                        .needOutput(2)
                        .needInput()
                        .complete(), 1),
                new BufferToNumber());
        channel.config().setAutoRead(false);

        channel.writeInbound(MultiStreamHandler.BEGIN, new WithTrailer(numberedBuffer(0)));
        assertEquals(1, channel.<Integer>readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());

        channel.read();
        assertEquals(2, channel.<Integer>readInbound());
        assertEquals(WithTrailer.TRAILER, channel.readInbound());
        assertEquals(READ_COMPLETE, channel.readInbound());
        assertNull(channel.readInbound());
        channel.finish();
    }

    @Test
    public void rejectsTrailingInputInTheSameBuffer() throws Exception {
        byte[] compressed = gzip(new byte[1024]);
        EmbeddedChannel channel = new EmbeddedChannel(
                BackpressureDecompressionHandler.create(JdkZlibDecompressor.builder().wrapper(ZlibWrapper.GZIP)));

        ByteBuf input = Unpooled.buffer().writeBytes(compressed).writeZero(16);
        assertThrows(DecompressionException.class, () -> channel.writeInbound(input));
        assertEquals(1024, releaseAll(channel));
        assertFalse(channel.finish());
    }

    @Test
    public void forwardsLastBzip2BlockBeforeTrailingInputFailure() {
        byte[] data = new byte[200_000];
        new Random(1).nextBytes(data);
        EmbeddedChannel encoder = new EmbeddedChannel(new Bzip2Encoder());
        encoder.writeOutbound(Unpooled.wrappedBuffer(data));
        encoder.finish();
        ByteBuf compressed = Unpooled.buffer();
        ByteBuf part;
        while ((part = encoder.readOutbound()) != null) {
            compressed.writeBytes(part);
            part.release();
        }
        compressed.writeByte(1);

        EmbeddedChannel channel = new EmbeddedChannel(
                BackpressureDecompressionHandler.create(Bzip2Decompressor.builder()));
        assertThrows(DecompressionException.class, () -> channel.writeInbound(compressed));
        assertEquals(data.length, releaseAll(channel));
        assertFalse(channel.finish());
    }

    private static ByteBuf numberedBuffer(int index) {
        ByteBuf buf = ByteBufAllocator.DEFAULT.buffer(4);
        buf.writeInt(index);
        return buf;
    }

    private static final class NumberToBuffer extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            ctx.fireChannelRead(msg instanceof Integer ? numberedBuffer((Integer) msg) : msg);
        }
    }

    private static final class BufferToNumber extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (!(msg instanceof ByteBuf)) {
                ctx.fireChannelRead(msg);
                return;
            }
            ByteBuf buf = (ByteBuf) msg;
            ctx.fireChannelRead(buf.readInt());
            buf.release();
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
            ctx.fireChannelRead(READ_COMPLETE);
            ctx.fireChannelReadComplete();
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt == BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE) {
                ctx.fireChannelRead(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE);
                ctx.fireChannelReadComplete();
            } else {
                ctx.fireUserEventTriggered(evt);
            }
        }
    }

    private static final class RemoveHandlerOnTwo extends ChannelInboundHandlerAdapter {
        private final BackpressureDecompressionHandler handler;

        RemoveHandlerOnTwo(BackpressureDecompressionHandler handler) {
            this.handler = handler;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (Integer.valueOf(2).equals(msg)) {
                ctx.pipeline().remove(handler);
            }
            ctx.fireChannelRead(msg);
        }
    }

    private static final class RemoveHandlerOn extends ChannelInboundHandlerAdapter {
        private final BackpressureDecompressionHandler handler;
        private final int number;

        RemoveHandlerOn(BackpressureDecompressionHandler handler, int number) {
            this.handler = handler;
            this.number = number;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            ctx.fireChannelRead(msg);
            if (Integer.valueOf(number).equals(msg)) {
                ctx.pipeline().remove(handler);
            }
        }
    }

    private static final class ReadAndRemoveOnOne extends ChannelInboundHandlerAdapter {
        private final BackpressureDecompressionHandler handler;

        ReadAndRemoveOnOne(BackpressureDecompressionHandler handler) {
            this.handler = handler;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (Integer.valueOf(1).equals(msg)) {
                ctx.read();
                ctx.pipeline().remove(handler);
            }
            ctx.fireChannelRead(msg);
        }
    }

    private static final class ReadOnOne extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (Integer.valueOf(1).equals(msg)) {
                ctx.read();
            }
            ctx.fireChannelRead(msg);
        }
    }

    private static final class InactiveCounter extends ChannelInboundHandlerAdapter {
        private int count;

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            count++;
            ctx.fireChannelInactive();
        }
    }

    private static final class EventToMessage extends ChannelInboundHandlerAdapter {
        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            ctx.fireChannelRead(evt);
            ctx.fireChannelReadComplete();
        }
    }

    private static final class RemoveHandlerOnReadComplete extends ChannelInboundHandlerAdapter {
        private final BackpressureDecompressionHandler handler;

        RemoveHandlerOnReadComplete(BackpressureDecompressionHandler handler) {
            this.handler = handler;
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
            if (ctx.pipeline().context(handler) != null) {
                ctx.pipeline().remove(handler);
            }
            ctx.fireChannelReadComplete();
        }
    }

    private static final class FailingRead extends ChannelDuplexHandler {
        private boolean fail;

        @Override
        public void read(ChannelHandlerContext ctx) throws Exception {
            if (fail) {
                throw new IllegalStateException("read failed");
            }
            ctx.read();
        }
    }

    private static final class WithTrailer {
        static final String TRAILER = "trailer";

        final ByteBuf content;

        WithTrailer(ByteBuf content) {
            this.content = content;
        }
    }

    /**
     * Decompresses several streams, like the HTTP/1.1 decompressor: each starts with {@link #BEGIN}.
     */
    private static final class MultiStreamHandler extends AbstractBackpressureDecompressionHandler {
        static final String BEGIN = "begin";

        private final MockDecompressor.Builder decompressorBuilder;

        MultiStreamHandler(MockDecompressor.Builder decompressorBuilder, int messagesPerRead) {
            super(new AbstractBackpressureDecompressionHandler.Builder() {
                @Override
                public ChannelDuplexHandler build() {
                    throw new UnsupportedOperationException();
                }
            }.backpressureGaugeBuilder(BackpressureGauge.builder().messagesPerRead(messagesPerRead)));
            this.decompressorBuilder = decompressorBuilder;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
            if (BEGIN.equals(msg)) {
                beginDecompression(ctx, decompressorBuilder);
            } else if (msg instanceof WithTrailer) {
                channelReadBytes(ctx, ((WithTrailer) msg).content);
                fireFramingMessage(ctx, WithTrailer.TRAILER);
            } else if (msg instanceof ByteBuf) {
                channelReadBytes(ctx, (ByteBuf) msg);
            } else {
                fireFramingMessage(ctx, msg);
            }
        }

        @Override
        protected void fireEndOfOutput(ChannelHandlerContext ctx) {
            ctx.fireUserEventTriggered(BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE);
        }
    }

    private static final class ReadCounter extends ChannelDuplexHandler {
        private int reads;

        @Override
        public void read(ChannelHandlerContext ctx) throws Exception {
            reads++;
        }
    }

    private static final class ReadOnEndOfContent extends ChannelInboundHandlerAdapter {
        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt == BackpressureDecompressionHandler.EndOfContentEvent.INSTANCE) {
                ctx.read();
            }
            ctx.fireUserEventTriggered(evt);
        }
    }

    private static final class InputOnRead extends ChannelDuplexHandler {
        private int reads;

        @Override
        public void read(ChannelHandlerContext ctx) throws Exception {
            ctx.fireChannelRead(numberedBuffer(reads++));
            ctx.fireChannelReadComplete();
        }
    }

    private static final class EmptyInputOnRead extends ChannelDuplexHandler {
        private int reads;

        @Override
        public void read(ChannelHandlerContext ctx) throws Exception {
            // stop after a few reads, as no output is ever produced and the handler keeps reading
            if (reads < 4) {
                reads++;
                ctx.fireChannelRead(Unpooled.EMPTY_BUFFER);
                ctx.fireChannelReadComplete();
            }
        }
    }

    private static final class RemoveHandlerOnException extends ChannelInboundHandlerAdapter {
        private final BackpressureDecompressionHandler handler;

        RemoveHandlerOnException(BackpressureDecompressionHandler handler) {
            this.handler = handler;
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
            ctx.pipeline().remove(handler);
        }
    }

    private static final class MockDecompressor implements Decompressor {
        private final List<Status> events;
        private final Set<Integer> emptyOutputs;
        private final int failStatusCall;
        private int index;
        private int statusCalls;
        private boolean closed;

        MockDecompressor(List<Status> events, Set<Integer> emptyOutputs, int failStatusCall) {
            this.events = events;
            this.emptyOutputs = emptyOutputs;
            this.failStatusCall = failStatusCall;
        }

        @Override
        public Status status() throws DecompressionException {
            if (++statusCalls == failStatusCall) {
                throw new DecompressionException("status failure");
            }
            return events.get(index);
        }

        @Override
        public void addInput(ByteBuf buf) throws DecompressionException {
            assertEquals(NEED_INPUT, status());
            assertEquals(index++, buf.readInt());
            buf.release();
        }

        @Override
        public void endOfInput() throws DecompressionException {
            assertEquals(NEED_INPUT, status());
            index++;
        }

        @Override
        public ByteBuf takeOutput() throws DecompressionException {
            assertEquals(NEED_OUTPUT, status());
            if (emptyOutputs.contains(index++)) {
                return Unpooled.EMPTY_BUFFER;
            }
            return numberedBuffer(index - 1);
        }

        @Override
        public void close() throws DecompressionException {
            closed = true;
        }

        static final class Builder extends AbstractDecompressorBuilder {
            private final List<Status> events = new ArrayList<>();
            private final Set<Integer> emptyOutputs = new HashSet<>();
            private final List<MockDecompressor> built = new ArrayList<>();
            private int failStatusCall = -1;

            Builder needInput() {
                events.add(NEED_INPUT);
                return this;
            }

            Builder needOutput(int count) {
                for (int i = 0; i < count; i++) {
                    events.add(NEED_OUTPUT);
                }
                return this;
            }

            Builder needEmptyOutput() {
                emptyOutputs.add(events.size());
                events.add(NEED_OUTPUT);
                return this;
            }

            Builder complete() {
                events.add(COMPLETE);
                return this;
            }

            Builder failStatusCall(int failStatusCall) {
                this.failStatusCall = failStatusCall;
                return this;
            }

            @Override
            public Decompressor build(ByteBufAllocator allocator) throws DecompressionException {
                MockDecompressor decompressor = new MockDecompressor(events, emptyOutputs, failStatusCall);
                built.add(decompressor);
                return new DefensiveDecompressor(decompressor);
            }
        }
    }
}
