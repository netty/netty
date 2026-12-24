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
package io.netty.handler.codec.quic;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutputShutdownException;
import io.netty.channel.ChannelShutdownDirection;
import io.netty.channel.ChannelShutdownType;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.InetSocketAddress;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests that a {@link QuicStreamChannel} is notified when the remote peer sends a STOP_SENDING frame.
 */
public class QuicStreamStopSendingTest extends AbstractQuicTest {

    private static final long ERROR_CODE = 100;

    private static final int WINDOW = 16 * 1024;

    // Recorded when the input of a stream is shut down gracefully, or its output.
    private static final Object INPUT_SHUTDOWN = "INPUT_SHUTDOWN";
    private static final Object OUTPUT_SHUTDOWN = "OUTPUT_SHUTDOWN";

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testStopSendingReceived(Executor executor) throws Throwable {
        Channel server = null;
        Channel channel = null;
        try {
            ServerStreams serverStreams = new ServerStreams();
            server = QuicTestUtils.newServer(executor, QuicTestUtils.NOOP_HANDLER, serverStreams);
            channel = QuicTestUtils.newClient(executor);
            QuicChannel quicChannel = connect(channel, server);

            QuicStreamChannel clientStream = quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                    new ChannelInboundHandler() { }).get(5, TimeUnit.SECONDS);
            QuicStreamChannel serverStream = serverStreams.open(clientStream);
            AtomicInteger writabilityChanges = new AtomicInteger();
            serverStream.pipeline().addLast(new ChannelInboundHandler() {
                @Override
                public void channelWritabilityChanged(ChannelHandlerContext ctx) {
                    writabilityChanges.incrementAndGet();
                    ctx.fireChannelWritabilityChanged();
                }
            });

            clientStream.shutdown(ChannelShutdownType.newInbound((int) ERROR_CODE)).sync();

            // The STOP_SENDING is reported although nothing was written. The output is shut down, but the stream
            // stays open.
            assertStopped(serverStreams.next());
            assertThat(serverStream.isShutdown(ChannelShutdownDirection.Outbound)).isTrue();

            // The stream is not writable any more, like after a shutdown of the output, without a writability change.
            assertThat(serverStream.isWritable()).isFalse();
            assertThat(serverStream.bytesBeforeUnwritable()).isZero();
            assertThat(writabilityChanges.get()).isZero();
            assertThat(serverStream.isActive()).isTrue();
            assertThat(serverStreams.events).isEmpty();

            quicChannel.close().sync();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);

            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testStopSendingBeforeFirstDataIsReported(Executor executor) throws Throwable {
        Channel server = null;
        Channel channel = null;
        try {
            ServerStreams serverStreams = new ServerStreams();
            server = QuicTestUtils.newServer(executor, QuicTestUtils.NOOP_HANDLER, serverStreams);
            channel = QuicTestUtils.newClient(executor);
            QuicChannel quicChannel = connect(channel, server);

            QuicStreamChannel clientStream = quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                    new ChannelInboundHandler() { }).get(5, TimeUnit.SECONDS);
            clientStream.shutdown(ChannelShutdownType.newInbound((int) ERROR_CODE)).sync();
            // The data of a second stream is sent after the STOP_SENDING, so once the server has seen that stream, it
            // has also processed the STOP_SENDING, before any data of the first stream.
            QuicStreamChannel barrier = quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                    new ChannelInboundHandler() { }).get(5, TimeUnit.SECONDS);
            serverStreams.open(barrier);

            // The server stream is created already stopped. The STOP_SENDING is reported once its handler was added.
            QuicStreamChannel serverStream = serverStreams.open(clientStream);
            assertStopped(serverStreams.next());
            assertThat(serverStream.isShutdown(ChannelShutdownDirection.Outbound)).isTrue();
            assertThat(serverStreams.events).isEmpty();

            quicChannel.close().sync();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);

            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testStopSendingReceivedWithQueuedWrites(Executor executor) throws Throwable {
        Channel server = null;
        Channel channel = null;
        try {
            ServerStreams serverStreams = new ServerStreams();
            server = QuicTestUtils.newServer(executor, QuicTestUtils.NOOP_HANDLER, serverStreams);
            channel = QuicTestUtils.newClient(QuicTestUtils.newQuicClientBuilder(executor)
                    .initialMaxStreamDataBidirectionalLocal(WINDOW));
            QuicChannel quicChannel = connect(channel, server);

            // The client does not read, so what the server writes beyond the stream window is queued.
            QuicStreamChannel clientStream = quicChannel.newStreamBootstrap()
                    .type(QuicStreamType.BIDIRECTIONAL)
                    .option(ChannelOption.AUTO_READ, false)
                    .handler(new ChannelInboundHandler() { })
                    .create().get(5, TimeUnit.SECONDS);
            QuicStreamChannel serverStream = serverStreams.open(clientStream);

            ByteBuf first = Unpooled.directBuffer(4 * WINDOW).writeZero(4 * WINDOW);
            ByteBuf second = Unpooled.directBuffer(8).writeZero(8);
            Future<Void> firstWrite = serverStream.write(first);
            Future<Void> secondWrite = serverStream.writeAndFlush(second);
            firstWrite.addListener(f -> serverStreams.events.add(f.isSuccess() ? "written" : f.cause()));
            assertThat(serverStream.executor().submit(serverStream::isWritable).get(5, TimeUnit.SECONDS)).isFalse();

            clientStream.shutdown(ChannelShutdownType.newInbound((int) ERROR_CODE)).sync();

            // The STOP_SENDING is reported before the queued writes fail.
            assertStopped(serverStreams.next());
            assertThat(serverStreams.next()).isInstanceOf(ChannelOutputShutdownException.class);
            assertThat(secondWrite.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(secondWrite.cause()).isInstanceOf(ChannelOutputShutdownException.class);

            // The queued buffers are released.
            assertThat(first.refCnt()).isZero();
            assertThat(second.refCnt()).isZero();

            assertThat(serverStream.isShutdown(ChannelShutdownDirection.Outbound)).isTrue();
            assertThat(serverStream.isActive()).isTrue();

            // A write after the STOP_SENDING fails, and the STOP_SENDING is not reported again.
            ByteBuf third = Unpooled.directBuffer(8).writeZero(8);
            Future<Void> thirdWrite = serverStream.writeAndFlush(third).await();
            assertThat(thirdWrite.cause()).isInstanceOf(ChannelOutputShutdownException.class);
            assertThat(third.refCnt()).isZero();

            // A write of a buffer with several components fails as well, instead of being queued.
            ByteBuf composite = Unpooled.wrappedBuffer(
                    Unpooled.directBuffer(8).writeZero(8), Unpooled.directBuffer(8).writeZero(8));
            Future<Void> fourthWrite = serverStream.executor()
                    .submit(() -> serverStream.writeAndFlush(composite)).get(5, TimeUnit.SECONDS);
            assertThat(fourthWrite.isDone()).isTrue();
            assertThat(fourthWrite.cause()).isInstanceOf(ChannelOutputShutdownException.class);
            assertThat(composite.refCnt()).isZero();

            // An empty write fails as well, instead of succeeding.
            ByteBuf empty = Unpooled.directBuffer(0);
            Future<Void> fifthWrite = serverStream.executor()
                    .submit(() -> serverStream.writeAndFlush(empty)).get(5, TimeUnit.SECONDS);
            assertThat(fifthWrite.isDone()).isTrue();
            assertThat(fifthWrite.cause()).isInstanceOf(ChannelOutputShutdownException.class);
            assertThat(empty.refCnt()).isZero();

            assertThat(serverStreams.events).isEmpty();

            quicChannel.close().sync();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);

            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testFinReceivedIsNotStopSending(Executor executor) throws Throwable {
        Channel server = null;
        Channel channel = null;
        try {
            ServerStreams serverStreams = new ServerStreams();
            server = QuicTestUtils.newServer(executor, QuicTestUtils.NOOP_HANDLER, serverStreams);
            channel = QuicTestUtils.newClient(executor);
            QuicChannel quicChannel = connect(channel, server);

            QuicStreamChannel clientStream = quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                    new ChannelInboundHandler() { }).get(5, TimeUnit.SECONDS);
            QuicStreamChannel serverStream = serverStreams.open(clientStream);

            clientStream.shutdown(ChannelShutdownType.newOutbound()).sync();

            // The end of the input of the server does not stop its output.
            assertThat(serverStreams.next()).isSameAs(INPUT_SHUTDOWN);
            assertThat(serverStream.isShutdown(ChannelShutdownDirection.Outbound)).isFalse();
            serverStream.writeAndFlush(Unpooled.directBuffer().writeZero(8)).sync();
            assertThat(serverStreams.events).isEmpty();

            clientStream.shutdown(ChannelShutdownType.newInbound((int) ERROR_CODE)).sync();
            assertStopped(serverStreams.next());
            assertThat(serverStream.isShutdown(ChannelShutdownDirection.Outbound)).isTrue();

            quicChannel.close().sync();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);

            shutdown(executor);
        }
    }

    /**
     * The server finished a response and closed its stream channel, but the data is not acknowledged yet when the
     * client stops the stream. quiche keeps a stopped stream until the stop is reported to the application, so if
     * netty never asks about a stream it has no channel for, the stream is never collected and the client never gets
     * its stream credit back.
     */
    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    @Timeout(60)
    public void testStopSendingAfterChannelClosedReturnsStreamCredit(Executor executor) throws Throwable {
        Channel server = null;
        Channel channel = null;
        try (DroppingRelay relay = new DroppingRelay()) {
            BlockingQueue<QuicStreamChannel> closed = new LinkedBlockingQueue<>();
            BlockingQueue<QuicStreamChannel> barriers = new LinkedBlockingQueue<>();
            BlockingQueue<Object> limitChanged = new LinkedBlockingQueue<>();
            ChannelInboundHandler responder = new ChannelInboundHandler() {
                @Override
                public boolean isSharable() {
                    return true;
                }

                @Override
                public void handlerAdded(ChannelHandlerContext ctx) {
                    QuicStreamChannel stream = (QuicStreamChannel) ctx.channel();
                    if (stream.type() == QuicStreamType.UNIDIRECTIONAL) {
                        barriers.add(stream);
                    }
                }

                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    ReferenceCountUtil.release(msg);
                }

                @Override
                public void channelShutdown(ChannelHandlerContext ctx, ChannelShutdownType type) {
                    if (type.direction() == ChannelShutdownDirection.Inbound &&
                            ((QuicStreamChannel) ctx.channel()).type() == QuicStreamType.BIDIRECTIONAL) {
                        // The response never reaches the client, so it stays unacknowledged.
                        relay.dropToClient = true;
                        QuicStreamChannel stream = (QuicStreamChannel) ctx.channel();
                        stream.closeFuture().addListener(f -> closed.add(stream));
                        ctx.writeAndFlush(new DefaultQuicStreamFrame(
                                Unpooled.directBuffer(8).writeZero(8), true));
                    }
                    ctx.fireChannelShutdown(type);
                }
            };
            server = QuicTestUtils.newServer(QuicTestUtils.newQuicServerBuilder(executor)
                    .initialMaxStreamsBidirectional(2), InsecureQuicTokenHandler.INSTANCE,
                    QuicTestUtils.NOOP_HANDLER, responder);
            relay.start((InetSocketAddress) server.localAddress());
            channel = QuicTestUtils.newClient(executor);
            QuicChannel quicChannel = QuicTestUtils.newQuicChannelBootstrap(channel)
                    .handler(new ChannelInboundHandler() {
                        @Override
                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                            if (evt == QuicStreamLimitChangedEvent.INSTANCE) {
                                limitChanged.add(evt);
                            }
                            ctx.fireUserEventTriggered(evt);
                        }
                    })
                    .streamHandler(new ChannelInboundHandler() { })
                    .remoteAddress(relay.address())
                    .connect()
                    .get(5, TimeUnit.SECONDS);

            for (int i = 0; i < 3; i++) {
                QuicStreamChannel clientStream = createStreamWithin(quicChannel, limitChanged, 8, i);
                clientStream.writeAndFlush(new DefaultQuicStreamFrame(Unpooled.directBuffer(1).writeZero(1), true))
                        .sync();
                QuicStreamChannel serverStream = closed.poll(5, TimeUnit.SECONDS);
                assertThat(serverStream).as("server stream %d closed", i).isNotNull();

                clientStream.shutdown(ChannelShutdownType.newInbound((int) ERROR_CODE)).sync();
                // The STOP_SENDING must arrive while the response is still unacknowledged. The data of a
                // unidirectional stream is sent after it, so once the server has seen that stream, it has also
                // processed the STOP_SENDING.
                QuicStreamChannel barrier = quicChannel.createStream(QuicStreamType.UNIDIRECTIONAL,
                        new ChannelInboundHandler() { }).get(5, TimeUnit.SECONDS);
                barrier.writeAndFlush(new DefaultQuicStreamFrame(Unpooled.directBuffer(1).writeZero(1), true))
                        .sync();
                assertThat(barriers.poll(5, TimeUnit.SECONDS)).as("barrier stream %d", i).isNotNull();
                relay.dropToClient = false;
            }

            quicChannel.close().sync();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);
            shutdown(executor);
        }
    }

    /**
     * The STOP_SENDING is received together with a MAX_STREAMS, so the {@link QuicStreamLimitChangedEvent} is
     * fired before the stopped stream is reported as writable. A write of a buffer with several components from that
     * event is the first to see the stop.
     */
    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testCompositeWriteFirstToSeeStopSendingFails(Executor executor) throws Throwable {
        Channel server = null;
        Channel channel = null;
        try {
            CompletableFuture<QuicStreamChannel> serverBidiStream = new CompletableFuture<>();
            AtomicReference<QuicStreamChannel> serverStream = new AtomicReference<>();
            ChannelInboundHandler serverHandler = new ChannelInboundHandler() {
                @Override
                public boolean isSharable() {
                    return true;
                }

                @Override
                public void handlerAdded(ChannelHandlerContext ctx) {
                    QuicStreamChannel stream = (QuicStreamChannel) ctx.channel();
                    if (stream.type() == QuicStreamType.BIDIRECTIONAL) {
                        serverBidiStream.complete(stream);
                    }
                }

                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    ReferenceCountUtil.release(msg);
                    QuicStreamChannel stopped;
                    if (((QuicStreamChannel) ctx.channel()).type() == QuicStreamType.UNIDIRECTIONAL &&
                            (stopped = serverStream.getAndSet(null)) != null) {
                        // Reading the whole unidirectional stream gives its credit back: the MAX_STREAMS goes out
                        // together with this STOP_SENDING.
                        stopped.shutdown(ChannelShutdownType.newInbound((int) ERROR_CODE));
                    }
                }
            };
            server = QuicTestUtils.newServer(QuicTestUtils.newQuicServerBuilder(executor)
                    .initialMaxStreamsUnidirectional(1), InsecureQuicTokenHandler.INSTANCE,
                    QuicTestUtils.NOOP_HANDLER, serverHandler);
            channel = QuicTestUtils.newClient(executor);

            AtomicReference<QuicStreamChannel> target = new AtomicReference<>();
            CompletableFuture<Future<Void>> write = new CompletableFuture<>();
            AtomicReference<Boolean> outputShutdownBeforeWrite = new AtomicReference<>();
            AtomicReference<Boolean> doneRightAway = new AtomicReference<>();
            ByteBuf composite = Unpooled.wrappedBuffer(
                    Unpooled.directBuffer(8).writeZero(8), Unpooled.directBuffer(8).writeZero(8));
            QuicChannel quicChannel = QuicTestUtils.newQuicChannelBootstrap(channel)
                    .handler(new ChannelInboundHandler() {
                        @Override
                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                            QuicStreamChannel stream;
                            if (evt == QuicStreamLimitChangedEvent.INSTANCE &&
                                    (stream = target.getAndSet(null)) != null) {
                                // The stop is not known yet, so this write is the first to see it.
                                outputShutdownBeforeWrite.set(stream.isShutdown(ChannelShutdownDirection.Outbound));
                                Future<Void> f = stream.writeAndFlush(composite);
                                doneRightAway.set(f.isDone());
                                write.complete(f);
                            }
                            ctx.fireUserEventTriggered(evt);
                        }
                    })
                    .streamHandler(new ChannelInboundHandler() { })
                    .remoteAddress(server.localAddress())
                    .connect()
                    .get(5, TimeUnit.SECONDS);

            ServerStreams clientEvents = new ServerStreams();
            QuicStreamChannel clientStream = quicChannel.createStream(QuicStreamType.BIDIRECTIONAL, clientEvents)
                    .get(5, TimeUnit.SECONDS);
            clientStream.writeAndFlush(Unpooled.buffer().writeByte(0)).sync();
            serverStream.set(serverBidiStream.get(5, TimeUnit.SECONDS));
            target.set(clientStream);

            // Uses the only unidirectional stream credit.
            QuicStreamChannel uni = quicChannel.createStream(QuicStreamType.UNIDIRECTIONAL,
                    new ChannelInboundHandler() { }).get(5, TimeUnit.SECONDS);
            uni.writeAndFlush(new DefaultQuicStreamFrame(Unpooled.directBuffer(1).writeZero(1), true)).sync();

            Future<Void> future = write.get(5, TimeUnit.SECONDS);
            assertThat(outputShutdownBeforeWrite.get()).as("stop already known before the write").isFalse();
            assertThat(future.await(5, TimeUnit.SECONDS)).as("composite write completed").isTrue();
            assertThat(future.cause()).isInstanceOf(ChannelOutputShutdownException.class);
            assertThat(composite.refCnt()).isZero();
            assertStopped(clientEvents.next());
            assertThat(doneRightAway.get()).as("composite write failed right away").isTrue();

            quicChannel.close().sync();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);

            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testConnectionClosedFromStopSendingEvent(Executor executor) throws Throwable {
        // A handler closes the connection when the STOP_SENDING is reported. The connection is then freed while its
        // writable streams are handled, and the streams left in that pass must not call into quiche any more.
        //
        // Without the check, each of the other open streams leads to a call into quiche with the freed connection.
        // A single run like this one goes through that path but rarely crashes, as the freed memory is usually not
        // reused yet. To reproduce the crash, remove the conn.isFreed() check in handleWritableStreams and:
        // - repeat this scenario 1000 times, with a new connection each time,
        // - while another thread keeps allocating direct buffers of 16 bytes to 64 KiB, fills them and releases them,
        //   so the freed memory of the connection gets reused.
        // The JVM then crashes with a SIGSEGV in quiche_conn_stream_capacity, in 4 out of 5 runs on macOS aarch64.
        Channel server = null;
        Channel channel = null;
        try {
            ServerStreams serverStreams = new ServerStreams();
            server = QuicTestUtils.newServer(executor, QuicTestUtils.NOOP_HANDLER, serverStreams);
            channel = QuicTestUtils.newClient(executor);
            QuicChannel quicChannel = connect(channel, server);

            QuicStreamChannel clientStream = quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                    new ChannelInboundHandler() { }).get(5, TimeUnit.SECONDS);
            QuicStreamChannel serverStream = serverStreams.open(clientStream);
            serverStream.pipeline().addLast(new ChannelInboundHandler() {
                @Override
                public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                    if (evt instanceof QuicStreamStoppedEvent) {
                        ctx.channel().parent().close();
                    }
                    ctx.fireUserEventTriggered(evt);
                }
            });

            // Other open streams, which are writable and handled after the stopped one.
            for (int i = 0; i < 20; i++) {
                serverStreams.open(quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                        new ChannelInboundHandler() { }).get(5, TimeUnit.SECONDS));
            }

            clientStream.shutdown(ChannelShutdownType.newInbound((int) ERROR_CODE)).sync();

            assertStopped(serverStreams.next());
            assertThat(serverStream.parent().closeFuture().await(5, TimeUnit.SECONDS)).isTrue();

            quicChannel.close().sync();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);

            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testStreamClosedWhenStopSendingReceivedAfterFin(Executor executor) throws Throwable {
        testStreamClosedOnceStoppedAndInputEnded(executor, false, false);
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testStreamClosedWhenFinReceivedAfterStopSending(Executor executor) throws Throwable {
        testStreamClosedOnceStoppedAndInputEnded(executor, true, false);
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testStreamClosedWhenStopSendingReceivedAfterReset(Executor executor) throws Throwable {
        testStreamClosedOnceStoppedAndInputEnded(executor, false, true);
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testStreamClosedWhenResetReceivedAfterStopSending(Executor executor) throws Throwable {
        testStreamClosedOnceStoppedAndInputEnded(executor, true, true);
    }

    private static void testStreamClosedOnceStoppedAndInputEnded(Executor executor, boolean stopFirst, boolean reset)
            throws Throwable {
        Channel server = null;
        Channel channel = null;
        try {
            ServerStreams serverStreams = new ServerStreams();
            server = QuicTestUtils.newServer(executor, QuicTestUtils.NOOP_HANDLER, serverStreams);
            channel = QuicTestUtils.newClient(executor);
            QuicChannel quicChannel = connect(channel, server);

            QuicStreamChannel clientStream = quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                    new ChannelInboundHandler() { }).get(5, TimeUnit.SECONDS);
            QuicStreamChannel serverStream = serverStreams.open(clientStream);

            if (stopFirst) {
                stopSending(clientStream, serverStreams);
                endInput(clientStream, serverStreams, reset);
            } else {
                endInput(clientStream, serverStreams, reset);
                stopSending(clientStream, serverStreams);
            }

            // Both directions of the stream are done, so the stream channel is closed, while the connection is still
            // open.
            assertThat(serverStream.closeFuture().await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(serverStream.parent().isActive()).isTrue();
            assertThat(serverStreams.events).isEmpty();

            quicChannel.close().sync();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);

            shutdown(executor);
        }
    }

    private static void stopSending(QuicStreamChannel clientStream, ServerStreams serverStreams) throws Exception {
        clientStream.shutdown(ChannelShutdownType.newInbound((int) ERROR_CODE)).sync();
        assertStopped(serverStreams.next());
    }

    private static void endInput(QuicStreamChannel clientStream, ServerStreams serverStreams, boolean reset)
            throws Exception {
        if (reset) {
            reset(clientStream);
            assertThat(serverStreams.next()).isInstanceOf(QuicStreamResetException.class);
        } else {
            clientStream.shutdown(ChannelShutdownType.newOutbound()).sync();
            assertThat(serverStreams.next()).isSameAs(INPUT_SHUTDOWN);
        }
    }

    /**
     * Creates a stream, waiting for the server to give stream credit back if there is none left.
     */
    private static QuicStreamChannel createStreamWithin(QuicChannel quicChannel, BlockingQueue<Object> limitChanged,
                                                        int seconds, int index) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        Throwable last;
        do {
            // Cleared before the attempt, so a change that comes in while it fails is not missed.
            limitChanged.clear();
            Future<QuicStreamChannel> f = quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                    new ChannelInboundHandler() { }).await();
            if (f.isSuccess()) {
                return f.getNow();
            }
            last = f.cause();
        } while (limitChanged.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) != null);
        throw new AssertionError("could not open stream " + index + " within " + seconds +
                "s: the server did not give the stream credit back", last);
    }

    private static QuicChannel connect(Channel channel, Channel server) throws Exception {
        return QuicTestUtils.newQuicChannelBootstrap(channel)
                .handler(new ChannelInboundHandler() { })
                .streamHandler(new ChannelInboundHandler() { })
                .remoteAddress(server.localAddress())
                .connect()
                .get(5, TimeUnit.SECONDS);
    }

    // Sends a RESET_STREAM for the output of the stream only. Shutting down the output of a stream with an error
    // through the channel first sends a FIN, which the remote peer would see as a graceful end of input.
    private static void reset(QuicStreamChannel stream) throws Exception {
        QuicheQuicChannel parent = (QuicheQuicChannel) stream.parent();
        Promise<Void> promise = parent.executor().newPromise();
        parent.executor().execute(() ->
                parent.streamShutdown(stream.streamId(), false, true, (int) ERROR_CODE, promise));
        promise.sync();
    }

    private static void assertStopped(Object event) {
        assertThat(event).isInstanceOf(QuicStreamStoppedEvent.class);
        assertThat(((QuicStreamStoppedEvent) event).applicationProtocolCode()).isEqualTo(ERROR_CODE);
    }

    /**
     * Keeps the server side of the streams once they are opened, so the tests can act on them, and adds their events
     * to a queue: the exceptions, the {@link QuicStreamStoppedEvent} and the shutdown of the input and the output.
     */
    private static final class ServerStreams implements ChannelInboundHandler {
        private final BlockingQueue<QuicStreamChannel> streams = new LinkedBlockingQueue<>();
        final BlockingQueue<Object> events = new LinkedBlockingQueue<>();

        @Override
        public boolean isSharable() {
            return true;
        }

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            streams.add((QuicStreamChannel) ctx.channel());
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ReferenceCountUtil.release(msg);
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
            if (evt instanceof QuicStreamStoppedEvent) {
                events.add(evt);
            }
            ctx.fireUserEventTriggered(evt);
        }

        @Override
        public void channelShutdown(ChannelHandlerContext ctx, ChannelShutdownType type) {
            events.add(type.direction() == ChannelShutdownDirection.Inbound ? INPUT_SHUTDOWN : OUTPUT_SHUTDOWN);
            ctx.fireChannelShutdown(type);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            events.add(cause);
        }

        /**
         * Opens the stream on the server by writing to it from the client, and returns its server side.
         */
        QuicStreamChannel open(QuicStreamChannel clientStream) throws InterruptedException {
            clientStream.writeAndFlush(Unpooled.buffer().writeByte(0)).sync();
            QuicStreamChannel stream = streams.poll(5, TimeUnit.SECONDS);
            assertThat(stream).isNotNull();
            return stream;
        }

        Object next() throws InterruptedException {
            return events.poll(5, TimeUnit.SECONDS);
        }
    }
}
