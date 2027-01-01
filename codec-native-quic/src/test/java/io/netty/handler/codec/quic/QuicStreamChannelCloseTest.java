/*
 * Copyright 2020 The Netty Project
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
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.ChannelInputShutdownReadComplete;
import io.netty.channel.socket.ChannelOutputShutdownException;
import io.netty.util.ReferenceCountUtil;

import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.channels.ClosedChannelException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class QuicStreamChannelCloseTest extends AbstractQuicTest {

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testCloseUdpChannelFromStreamWriteListener(Executor executor) throws Exception {
        Promise<Integer> received = ImmediateEventExecutor.INSTANCE.newPromise();
        Channel server = null;
        Channel client = null;
        try {
            server = QuicTestUtils.newServer(executor, QuicTestUtils.NOOP_HANDLER,
                    new SimpleChannelInboundHandler<ByteBuf>() {
                        @Override
                        protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                            received.trySuccess((int) msg.readUnsignedByte());
                        }
                    });
            client = QuicTestUtils.newClient(executor);
            QuicChannel connection = QuicTestUtils.newQuicChannelBootstrap(client)
                    .handler(QuicTestUtils.NOOP_HANDLER).streamHandler(QuicTestUtils.NOOP_HANDLER)
                    .remoteAddress(server.localAddress()).connect().get();
            QuicStreamChannel stream = connection.createStream(
                    QuicStreamType.UNIDIRECTIONAL, QuicTestUtils.NOOP_HANDLER).get();
            Channel udp = client;
            // Write outside the read loop and close UDP before the next event-loop task can run.
            stream.eventLoop().submit(() -> {
                ChannelPromise write = stream.newPromise();
                write.addListener(f -> {
                    if (f.isSuccess()) {
                        udp.close();
                    } else {
                        received.tryFailure(f.cause());
                    }
                });
                stream.writeAndFlush(Unpooled.buffer(1).writeByte(42), write);
            }).sync();
            assertThat(received.get(3, TimeUnit.SECONDS)).isEqualTo(42);
        } finally {
            QuicTestUtils.closeIfNotNull(client);
            QuicTestUtils.closeIfNotNull(server);
            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testCloseFromServerWhileInActiveUnidirectional(Executor executor) throws Throwable {
        testCloseFromServerWhileInActive(executor, QuicStreamType.UNIDIRECTIONAL, false);
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testCloseFromServerWhileInActiveBidirectional(Executor executor) throws Throwable {
        testCloseFromServerWhileInActive(executor, QuicStreamType.BIDIRECTIONAL, false);
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testHalfCloseFromServerWhileInActiveUnidirectional(Executor executor) throws Throwable {
        testCloseFromServerWhileInActive(executor, QuicStreamType.UNIDIRECTIONAL, true);
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testHalfCloseFromServerWhileInActiveBidirectional(Executor executor) throws Throwable {
        testCloseFromServerWhileInActive(executor, QuicStreamType.BIDIRECTIONAL, true);
    }

    private static void testCloseFromServerWhileInActive(Executor executor, QuicStreamType type,
                                                         boolean halfClose) throws Throwable {
        Channel server = null;
        Channel channel = null;
        try {
            final Promise<Channel> streamPromise = ImmediateEventExecutor.INSTANCE.newPromise();
            QuicChannelValidationHandler serverHandler = new StreamCreationHandler(type, halfClose, streamPromise);
            server = QuicTestUtils.newServer(executor, serverHandler,
                    new ChannelInboundHandlerAdapter());
            channel = QuicTestUtils.newClient(executor);

            QuicChannelValidationHandler clientHandler = new QuicChannelValidationHandler();

            QuicChannel quicChannel = QuicTestUtils.newQuicChannelBootstrap(channel)
                    .handler(clientHandler)
                    .streamHandler(new StreamHandler())
                    .remoteAddress(server.localAddress())
                    .connect()
                    .get();

            Channel streamChannel = streamPromise.get();

            // Wait for the steam to close. It needs to happen before the 5-second connection idle timeout.
            streamChannel.closeFuture().get(3000, TimeUnit.MILLISECONDS);

            streamChannel.parent().close();

            // Wait till the client was closed
            quicChannel.closeFuture().sync();

            serverHandler.assertState();
            clientHandler.assertState();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);

            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testCloseFromClientWhileInActiveUnidirectional(Executor executor) throws Throwable {
        testCloseFromClientWhileInActive(executor, QuicStreamType.UNIDIRECTIONAL, false);
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testCloseFromClientWhileInActiveBidirectional(Executor executor) throws Throwable {
        testCloseFromClientWhileInActive(executor, QuicStreamType.BIDIRECTIONAL, false);
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testHalfCloseFromClientWhileInActiveUnidirectional(Executor executor) throws Throwable {
        testCloseFromClientWhileInActive(executor, QuicStreamType.UNIDIRECTIONAL, true);
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testHalfCloseFromClientWhileInActiveBidirectional(Executor executor) throws Throwable {
        testCloseFromClientWhileInActive(executor, QuicStreamType.BIDIRECTIONAL, true);
    }

    private static void testCloseFromClientWhileInActive(Executor executor, QuicStreamType type,
                                                         boolean halfClose) throws Throwable {
        Channel server = null;
        Channel channel = null;
        try {
            final Promise<Channel> streamPromise = ImmediateEventExecutor.INSTANCE.newPromise();
            QuicChannelValidationHandler serverHandler = new QuicChannelValidationHandler();
            server = QuicTestUtils.newServer(executor, serverHandler, new StreamHandler());
            channel = QuicTestUtils.newClient(executor);

            StreamCreationHandler creationHandler = new StreamCreationHandler(type, halfClose, streamPromise);
            QuicChannel quicChannel = QuicTestUtils.newQuicChannelBootstrap(channel)
                    .handler(creationHandler)
                    .streamHandler(new ChannelInboundHandlerAdapter())
                    .remoteAddress(server.localAddress())
                    .connect()
                    .get();

            Channel streamChannel = streamPromise.get();

            // Wait for the steam to close. It needs to happen before the 5-second connection idle timeout.
            streamChannel.closeFuture().get(3000, TimeUnit.MILLISECONDS);

            streamChannel.parent().close();

            // Wait till the client was closed
            quicChannel.closeFuture().sync();

            serverHandler.assertState();
            creationHandler.assertState();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);

            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testWriteToUnidirectionalAfterShutdownOutput(Executor executor) throws Throwable {
        testWriteAfterClosedOrShutdown(executor, QuicStreamType.UNIDIRECTIONAL, true);
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testWriteToBidirectionalAfterShutdownOutput(Executor executor) throws Throwable {
        testWriteAfterClosedOrShutdown(executor, QuicStreamType.BIDIRECTIONAL, true);
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testWriteToUnidirectionalAfterClose(Executor executor) throws Throwable {
        testWriteAfterClosedOrShutdown(executor, QuicStreamType.UNIDIRECTIONAL, false);
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testWriteToBidirectionalAfterClose(Executor executor) throws Throwable {
        testWriteAfterClosedOrShutdown(executor, QuicStreamType.BIDIRECTIONAL, false);
    }

    private static void testWriteAfterClosedOrShutdown(Executor executor, QuicStreamType type,
                                                         boolean halfClose) throws Throwable {
        Channel server = null;
        Channel channel = null;
        try {
            final Promise<Channel> streamPromise = ImmediateEventExecutor.INSTANCE.newPromise();
            server = QuicTestUtils.newServer(executor, new ChannelInboundHandlerAdapter(), new StreamHandler());
            channel = QuicTestUtils.newClient(executor);

            StreamCreationAndTearDownHandler creationHandler =
                    new StreamCreationAndTearDownHandler(type, halfClose, streamPromise);
            QuicChannel quicChannel = QuicTestUtils.newQuicChannelBootstrap(channel)
                    .handler(creationHandler)
                    .streamHandler(new ChannelInboundHandlerAdapter())
                    .remoteAddress(server.localAddress())
                    .connect()
                    .get();

            // ChannelOutputShutdownException should only be used when its a BIDIRECTIONAL channel and half-closure
            // is used.
            Class<? extends Throwable> causeClass =
                    halfClose && type != QuicStreamType.UNIDIRECTIONAL ?
                            ChannelOutputShutdownException.class : ClosedChannelException.class;
            assertInstanceOf(causeClass, streamPromise.await().cause());
            quicChannel.close().sync();

            // Wait till the client was closed
            quicChannel.closeFuture().sync();
            creationHandler.assertState();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);

            shutdown(executor);
        }
    }

    private static final class StreamCreationAndTearDownHandler extends QuicChannelValidationHandler {
        private final QuicStreamType type;
        private final boolean halfClose;
        private final Promise<Channel> streamPromise;

        StreamCreationAndTearDownHandler(QuicStreamType type, boolean halfClose, Promise<Channel> streamPromise) {
            this.type = type;
            this.halfClose = halfClose;
            this.streamPromise = streamPromise;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            super.channelActive(ctx);
            QuicChannel channel = (QuicChannel) ctx.channel();
            channel.createStream(type, new ChannelInboundHandlerAdapter() {
                @Override
                public void channelActive(ChannelHandlerContext ctx)  {
                    final ChannelFuture future;
                    if (halfClose) {
                        future = ((QuicStreamChannel) ctx.channel()).shutdownOutput();
                    } else {
                        future = ctx.channel().close();
                    }
                    future.addListener(f -> {
                        ctx.channel().writeAndFlush("Unsupported message").addListener(wf -> {
                            streamPromise.setFailure(wf.cause());
                        });
                    });
                }
            });
        }
    }

    private static final class StreamCreationHandler extends QuicChannelValidationHandler {
        private final QuicStreamType type;
        private final boolean halfClose;
        private final Promise<Channel> streamPromise;

        StreamCreationHandler(QuicStreamType type, boolean halfClose, Promise<Channel> streamPromise) {
            this.type = type;
            this.halfClose = halfClose;
            this.streamPromise = streamPromise;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            super.channelActive(ctx);
            QuicChannel channel = (QuicChannel) ctx.channel();
            channel.createStream(type, new ChannelInboundHandlerAdapter() {
                @Override
                public void channelActive(ChannelHandlerContext ctx)  {
                    streamPromise.trySuccess(ctx.channel());
                    // Do the write and close the channel
                    ctx.writeAndFlush(Unpooled.buffer().writeZero(8))
                            .addListener(halfClose
                                    ? QuicStreamChannel.SHUTDOWN_OUTPUT
                                    : ChannelFutureListener.CLOSE);
                }
            });
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testCloseBeforeEndOfInputReturnsFlowControlCredit(Executor executor) throws Throwable {
        final int window = 64 * 1024;
        // Larger than the windows of the client, so the response can't be received completely before it reads.
        final int responseSize = 2 * window;
        Channel server = null;
        Channel channel = null;
        try {
            server = QuicTestUtils.newServer(executor, QuicTestUtils.NOOP_HANDLER,
                    new ChannelInboundHandlerAdapter() {
                        @Override
                        public boolean isSharable() {
                            return true;
                        }

                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            ReferenceCountUtil.release(msg);
                        }

                        @Override
                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                            if (evt == ChannelInputShutdownReadComplete.INSTANCE) {
                                ctx.writeAndFlush(Unpooled.directBuffer(responseSize).writeZero(responseSize))
                                        .addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
                            }
                            ctx.fireUserEventTriggered(evt);
                        }
                    });
            channel = QuicTestUtils.newClient(QuicTestUtils.newQuicClientBuilder(executor)
                    .initialMaxData(window).initialMaxStreamDataBidirectionalLocal(window));
            QuicChannel quicChannel = QuicTestUtils.newQuicChannelBootstrap(channel)
                    .handler(new ChannelInboundHandlerAdapter())
                    .streamHandler(new ChannelInboundHandlerAdapter())
                    .remoteAddress(server.localAddress())
                    .connect().get();

            // Close the stream once the first bytes of the response were received, the rest is never read by the
            // user.
            QuicStreamChannel cancelled = quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                    new ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            ReferenceCountUtil.release(msg);
                            ctx.close();
                        }
                    }).get();
            cancelled.writeAndFlush(Unpooled.directBuffer().writeZero(8))
                    .addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
            cancelled.closeFuture().sync();

            // The next response must still be received completely.
            AtomicInteger received = new AtomicInteger();
            CountDownLatch endOfInput = new CountDownLatch(1);
            QuicStreamChannel stream = quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                    new ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            received.addAndGet(((ByteBuf) msg).readableBytes());
                            ReferenceCountUtil.release(msg);
                        }

                        @Override
                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                            if (evt == ChannelInputShutdownReadComplete.INSTANCE) {
                                endOfInput.countDown();
                            }
                            ctx.fireUserEventTriggered(evt);
                        }
                    }).get();
            stream.writeAndFlush(Unpooled.directBuffer().writeZero(8))
                    .addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
            assertTrue(endOfInput.await(5, TimeUnit.SECONDS), "received only " + received.get() + " bytes");
            assertEquals(responseSize, received.get());
            stream.closeFuture().sync();
            quicChannel.close().sync();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);

            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testCloseOutsideOfReadBeforeEndOfInputReturnsFlowControlCredit(Executor executor) throws Throwable {
        final int window = 64 * 1024;
        // Larger than the windows of the client, so the response can't be received completely before it reads.
        final int responseSize = 2 * window;
        Semaphore responseWritten = new Semaphore(0);
        Channel server = null;
        Channel channel = null;
        try {
            server = QuicTestUtils.newServer(executor, QuicTestUtils.NOOP_HANDLER,
                    new ChannelInboundHandlerAdapter() {
                        @Override
                        public boolean isSharable() {
                            return true;
                        }

                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            ReferenceCountUtil.release(msg);
                        }

                        @Override
                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                            if (evt == ChannelInputShutdownReadComplete.INSTANCE) {
                                // The write only completes once the client opened its flow control windows far
                                // enough to accept the whole response.
                                ctx.writeAndFlush(Unpooled.directBuffer(responseSize).writeZero(responseSize))
                                        .addListener(future -> {
                                            if (future.isSuccess()) {
                                                responseWritten.release();
                                            }
                                        })
                                        .addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
                            }
                            ctx.fireUserEventTriggered(evt);
                        }
                    });
            channel = QuicTestUtils.newClient(QuicTestUtils.newQuicClientBuilder(executor)
                    .initialMaxData(window).initialMaxStreamDataBidirectionalLocal(window));
            QuicChannel quicChannel = QuicTestUtils.newQuicChannelBootstrap(channel)
                    .handler(new ChannelInboundHandlerAdapter())
                    .streamHandler(new ChannelInboundHandlerAdapter())
                    .remoteAddress(server.localAddress())
                    .connect().get();

            // Read only the first bytes of the response, the rest stays in quiche as the user never asks for it.
            CountDownLatch firstRead = new CountDownLatch(1);
            QuicStreamChannel cancelled = quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                    new ChannelInboundHandlerAdapter() {
                        @Override
                        public void handlerAdded(ChannelHandlerContext ctx) {
                            ctx.channel().config().setAutoRead(false);
                        }

                        @Override
                        public void channelActive(ChannelHandlerContext ctx) {
                            ctx.read();
                            ctx.fireChannelActive();
                        }

                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            ReferenceCountUtil.release(msg);
                            firstRead.countDown();
                        }
                    }).get();
            cancelled.writeAndFlush(Unpooled.directBuffer().writeZero(8))
                    .addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
            assertTrue(firstRead.await(5, TimeUnit.SECONDS));

            // Close the stream outside of a read callback, so it is up to close() to drop what is left and to send
            // the resulting window updates. Nothing else is sent by the client until the response is written.
            cancelled.close().sync();
            assertTrue(responseWritten.tryAcquire(5, TimeUnit.SECONDS),
                    "server could not write the whole response of the closed stream");

            // The next response must be received completely as well.
            AtomicInteger received = new AtomicInteger();
            CountDownLatch endOfInput = new CountDownLatch(1);
            QuicStreamChannel stream = quicChannel.createStream(QuicStreamType.BIDIRECTIONAL,
                    new ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            received.addAndGet(((ByteBuf) msg).readableBytes());
                            ReferenceCountUtil.release(msg);
                        }

                        @Override
                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                            if (evt == ChannelInputShutdownReadComplete.INSTANCE) {
                                endOfInput.countDown();
                            }
                            ctx.fireUserEventTriggered(evt);
                        }
                    }).get();
            stream.writeAndFlush(Unpooled.directBuffer().writeZero(8))
                    .addListener(QuicStreamChannel.SHUTDOWN_OUTPUT);
            assertTrue(endOfInput.await(5, TimeUnit.SECONDS), "received only " + received.get() + " bytes");
            assertEquals(responseSize, received.get());
            stream.closeFuture().sync();
            quicChannel.close().sync();
        } finally {
            QuicTestUtils.closeIfNotNull(channel);
            QuicTestUtils.closeIfNotNull(server);

            shutdown(executor);
        }
    }

    private static final class StreamHandler extends ChannelInboundHandlerAdapter {

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (evt == ChannelInputShutdownReadComplete.INSTANCE) {
                // Received a FIN
                ctx.close();
            }
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ReferenceCountUtil.release(msg);
        }
    }
}
