/*
 * Copyright 2016 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License, version
 * 2.0 (the "License"); you may not use this file except in compliance with the
 * License. You may obtain a copy of the License at:
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package io.netty.handler.flow;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.LineBasedFrameDecoder;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.SocketAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Exchanger;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public class FlowControlHandlerTest {
    private static final long TIMEOUT_SECONDS = 10;

    private static EventLoopGroup GROUP;

    @BeforeAll
    public static void init() {
        GROUP = new MultiThreadIoEventLoopGroup(NioIoHandler.newFactory());
    }

    @AfterAll
    public static void destroy() {
        GROUP.shutdownGracefully();
    }

    /**
     * The {@link OneByteToThreeStringsDecoder} decodes this {@code byte[]} into three messages.
     */
    private static ByteBuf newOneMessage() {
        return Unpooled.wrappedBuffer(new byte[]{ 1 });
    }

    private static Channel newServer(final boolean autoRead, final ChannelHandler... handlers) {
        assertTrue(handlers.length >= 1);

        ServerBootstrap serverBootstrap = new ServerBootstrap();
        serverBootstrap.group(GROUP)
            .channel(NioServerSocketChannel.class)
            .childOption(ChannelOption.AUTO_READ, autoRead)
            .childHandler(new ChannelInitializer<Channel>() {
                @Override
                protected void initChannel(Channel ch) {
                    ChannelPipeline pipeline = ch.pipeline();
                    pipeline.addLast(new OneByteToThreeStringsDecoder());
                    pipeline.addLast(handlers);
                }
            });

        return serverBootstrap.bind(0)
                .syncUninterruptibly()
                .channel();
    }

    private static Channel newClient(SocketAddress server) {
        Bootstrap bootstrap = new Bootstrap();

        bootstrap.group(GROUP)
            .channel(NioSocketChannel.class)
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, (int) SECONDS.toMillis(TIMEOUT_SECONDS))
            .handler(new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    fail("In this test the client is never receiving a message from the server.");
                }
            });

        return bootstrap.connect(server)
                .syncUninterruptibly()
                .channel();
    }

    /**
     * This test demonstrates the default behavior if auto reading
     * is turned on from the get-go and you're trying to turn it off
     * once you've received your first message.
     *
     * NOTE: This test waits for the client to disconnect which is
     * interpreted as the signal that all {@code byte}s have been
     * transferred to the server.
     */
    @Test
    public void testAutoReadingOn() throws Exception {
        final CountDownLatch latch = new CountDownLatch(3);

        ChannelInboundHandlerAdapter handler = new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                ReferenceCountUtil.release(msg);
                // We're turning off auto reading in the hope that no
                // new messages are being sent but that is not true.
                ctx.channel().config().setAutoRead(false);

                latch.countDown();
            }
        };

        Channel server = newServer(true, handler);
        Channel client = newClient(server.localAddress());

        try {
            client.writeAndFlush(newOneMessage())
                .syncUninterruptibly();

            // We received three messages even through auto reading
            // was turned off after we received the first message.
            assertTrue(latch.await(TIMEOUT_SECONDS, SECONDS));
        } finally {
            client.close();
            server.close();
        }
    }

    /**
     * This test demonstrates the default behavior if auto reading
     * is turned off from the get-go and you're calling read() in
     * the hope that only one message will be returned.
     *
     * NOTE: This test waits for the client to disconnect which is
     * interpreted as the signal that all {@code byte}s have been
     * transferred to the server.
     */
    @Test
    public void testAutoReadingOff() throws Exception {
        final Exchanger<Channel> peerRef = new Exchanger<Channel>();
        final CountDownLatch latch = new CountDownLatch(3);

        ChannelInboundHandlerAdapter handler = new ChannelInboundHandlerAdapter() {
            @Override
            public void channelActive(ChannelHandlerContext ctx) throws Exception {
                peerRef.exchange(ctx.channel(), TIMEOUT_SECONDS, SECONDS);
                ctx.fireChannelActive();
            }

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                ReferenceCountUtil.release(msg);
                latch.countDown();
            }
        };

        Channel server = newServer(false, handler);
        Channel client = newClient(server.localAddress());

        try {
            // The client connection on the server side
            Channel peer = peerRef.exchange(null, TIMEOUT_SECONDS, SECONDS);

            // Write the message
            client.writeAndFlush(newOneMessage())
                .syncUninterruptibly();

            // Read the message
            peer.read();

            // We received all three messages but hoped that only one
            // message was read because auto reading was off and we
            // invoked the read() method only once.
            assertTrue(latch.await(TIMEOUT_SECONDS, SECONDS));
        } finally {
            client.close();
            server.close();
        }
    }

    /**
     * The {@link FlowControlHandler} will simply pass-through all messages
     * if auto reading is on and remains on.
     */
    @Test
    public void testFlowAutoReadOn() throws Exception {
        final CountDownLatch latch = new CountDownLatch(3);
        final Exchanger<Channel> peerRef = new Exchanger<Channel>();

        ChannelInboundHandlerAdapter handler = new ChannelDuplexHandler() {

            @Override
            public void channelActive(ChannelHandlerContext ctx) throws Exception {
                peerRef.exchange(ctx.channel(), TIMEOUT_SECONDS, SECONDS);
                super.channelActive(ctx);
            }

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                ReferenceCountUtil.release(msg);
                latch.countDown();
            }
        };

        final FlowControlHandler flow = new FlowControlHandler();
        Channel server = newServer(true, flow, handler);
        Channel client = newClient(server.localAddress());
        try {
            // The client connection on the server side
            Channel peer = peerRef.exchange(null, TIMEOUT_SECONDS, SECONDS);

            // Write the message
            client.writeAndFlush(newOneMessage())
                .syncUninterruptibly();

            // We should receive 3 messages
            assertTrue(latch.await(TIMEOUT_SECONDS, SECONDS));

            assertTrue(peer.eventLoop().submit(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return flow.isQueueEmpty();
                }
            }).get());
        } finally {
            client.close();
            server.close();
        }
    }

    /**
     * The {@link FlowControlHandler} will pass down messages one by one
     * if {@link ChannelConfig#setAutoRead(boolean)} is being toggled.
     */
    @Test
    public void testFlowToggleAutoRead() throws Exception {
        final Exchanger<Channel> peerRef = new Exchanger<Channel>();
        final CountDownLatch msgRcvLatch1 = new CountDownLatch(1);
        final CountDownLatch msgRcvLatch2 = new CountDownLatch(1);
        final CountDownLatch msgRcvLatch3 = new CountDownLatch(1);
        final CountDownLatch setAutoReadLatch1 = new CountDownLatch(1);
        final CountDownLatch setAutoReadLatch2 = new CountDownLatch(1);

        ChannelInboundHandlerAdapter handler = new ChannelInboundHandlerAdapter() {
            private int msgRcvCount;
            private int expectedMsgCount;
            @Override
            public void channelActive(ChannelHandlerContext ctx) throws Exception {
                peerRef.exchange(ctx.channel(), TIMEOUT_SECONDS, SECONDS);
                ctx.fireChannelActive();
            }

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) throws InterruptedException {
                ReferenceCountUtil.release(msg);

                // Disable auto reading after each message
                ctx.channel().config().setAutoRead(false);

                if (msgRcvCount++ != expectedMsgCount) {
                    return;
                }
                switch (msgRcvCount) {
                    case 1:
                        msgRcvLatch1.countDown();
                        if (setAutoReadLatch1.await(TIMEOUT_SECONDS, SECONDS)) {
                            ++expectedMsgCount;
                        }
                        break;
                    case 2:
                        msgRcvLatch2.countDown();
                        if (setAutoReadLatch2.await(TIMEOUT_SECONDS, SECONDS)) {
                            ++expectedMsgCount;
                        }
                        break;
                    default:
                        msgRcvLatch3.countDown();
                        break;
                }
            }
        };

        final FlowControlHandler flow = new FlowControlHandler();
        Channel server = newServer(true, flow, handler);
        Channel client = newClient(server.localAddress());
        try {
            // The client connection on the server side
            Channel peer = peerRef.exchange(null, TIMEOUT_SECONDS, SECONDS);

            client.writeAndFlush(newOneMessage())
                .syncUninterruptibly();

            // channelRead(1)
            assertTrue(msgRcvLatch1.await(TIMEOUT_SECONDS, SECONDS));

            // channelRead(2)
            peer.config().setAutoRead(true);
            setAutoReadLatch1.countDown();
            assertTrue(msgRcvLatch2.await(TIMEOUT_SECONDS, SECONDS));

            // channelRead(3)
            peer.config().setAutoRead(true);
            setAutoReadLatch2.countDown();
            assertTrue(msgRcvLatch3.await(TIMEOUT_SECONDS, SECONDS));

            assertTrue(peer.eventLoop().submit(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return flow.isQueueEmpty();
                }
            }).get());
        } finally {
            client.close();
            server.close();
        }
    }

    /**
     * The {@link FlowControlHandler} will pass down messages one by one
     * if auto reading is off and the user is calling {@code read()} on
     * their own.
     */
    @Test
    public void testFlowAutoReadOff() throws Exception {
        final Exchanger<Channel> peerRef = new Exchanger<Channel>();
        final CountDownLatch msgRcvLatch1 = new CountDownLatch(1);
        final CountDownLatch msgRcvLatch2 = new CountDownLatch(2);
        final CountDownLatch msgRcvLatch3 = new CountDownLatch(3);

        ChannelInboundHandlerAdapter handler = new ChannelDuplexHandler() {
            @Override
            public void channelActive(ChannelHandlerContext ctx) throws Exception {
                ctx.fireChannelActive();
                peerRef.exchange(ctx.channel(), TIMEOUT_SECONDS, SECONDS);
            }

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                msgRcvLatch1.countDown();
                msgRcvLatch2.countDown();
                msgRcvLatch3.countDown();
            }
        };

        final FlowControlHandler flow = new FlowControlHandler();
        Channel server = newServer(false, flow, handler);
        Channel client = newClient(server.localAddress());
        try {
            // The client connection on the server side
            Channel peer = peerRef.exchange(null, TIMEOUT_SECONDS, SECONDS);

            // Write the message
            client.writeAndFlush(newOneMessage())
                .syncUninterruptibly();

            // channelRead(1)
            peer.read();
            assertTrue(msgRcvLatch1.await(TIMEOUT_SECONDS, SECONDS));

            // channelRead(2)
            peer.read();
            assertTrue(msgRcvLatch2.await(TIMEOUT_SECONDS, SECONDS));

            // channelRead(3)
            peer.read();
            assertTrue(msgRcvLatch3.await(TIMEOUT_SECONDS, SECONDS));

            assertTrue(peer.eventLoop().submit(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return flow.isQueueEmpty();
                }
            }).get());
        } finally {
            client.close();
            server.close();
        }
    }

    /**
     * The {@link FlowControlHandler} will not pass read events onto the
     * pipeline when the user is calling {@code read()} on their own if the
     * queue is not empty and auto-reading is turned off for the channel.
     */
    @Test
    public void testFlowAutoReadOffAndQueueNonEmpty() throws Exception {
        final Exchanger<Channel> peerRef = new Exchanger<Channel>();
        final CountDownLatch msgRcvLatch1 = new CountDownLatch(1);
        final CountDownLatch msgRcvLatch2 = new CountDownLatch(2);
        final CountDownLatch msgRcvLatch3 = new CountDownLatch(3);

        ChannelInboundHandlerAdapter handler = new ChannelDuplexHandler() {
            @Override
            public void channelActive(ChannelHandlerContext ctx) throws Exception {
                ctx.fireChannelActive();
                peerRef.exchange(ctx.channel(), TIMEOUT_SECONDS, SECONDS);
            }

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                msgRcvLatch1.countDown();
                msgRcvLatch2.countDown();
                msgRcvLatch3.countDown();
            }
        };

        final FlowControlHandler flow = new FlowControlHandler();
        Channel server = newServer(false, flow, handler);
        Channel client = newClient(server.localAddress());
        try {
            // The client connection on the server side
            Channel peer = peerRef.exchange(null, TIMEOUT_SECONDS, SECONDS);

            // Write the first message
            client.writeAndFlush(newOneMessage())
                .syncUninterruptibly();

            // channelRead(1)
            peer.read();
            assertTrue(msgRcvLatch1.await(TIMEOUT_SECONDS, SECONDS));
            assertFalse(peer.eventLoop().submit(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return flow.isQueueEmpty();
                }
            }).get());

            // Write the second message
            client.writeAndFlush(newOneMessage())
                .syncUninterruptibly();

            // channelRead(2)
            peer.read();
            assertTrue(msgRcvLatch2.await(TIMEOUT_SECONDS, SECONDS));

            // channelRead(3)
            peer.read();
            assertTrue(msgRcvLatch3.await(TIMEOUT_SECONDS, SECONDS));

            assertTrue(peer.eventLoop().submit(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return flow.isQueueEmpty();
                }
            }).get());
        } finally {
            client.close();
            server.close();
        }
    }

    @Test
    public void testReentranceNotCausesNPE() throws Throwable {
        final Exchanger<Channel> peerRef = new Exchanger<Channel>();
        final CountDownLatch latch = new CountDownLatch(3);
        final AtomicReference<Throwable> causeRef = new AtomicReference<Throwable>();
        ChannelInboundHandlerAdapter handler = new ChannelDuplexHandler() {
            @Override
            public void channelActive(ChannelHandlerContext ctx) throws Exception {
                ctx.fireChannelActive();
                peerRef.exchange(ctx.channel(), TIMEOUT_SECONDS, SECONDS);
            }

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                latch.countDown();
                ctx.read();
            }

            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                causeRef.set(cause);
            }
        };

        final FlowControlHandler flow = new FlowControlHandler();
        Channel server = newServer(false, flow, handler);
        Channel client = newClient(server.localAddress());
        try {
            // The client connection on the server side
            Channel peer = peerRef.exchange(null, TIMEOUT_SECONDS, SECONDS);

            // Write the message
            client.writeAndFlush(newOneMessage())
                    .syncUninterruptibly();

            // channelRead(1)
            peer.read();
            assertTrue(latch.await(TIMEOUT_SECONDS, SECONDS));

            assertTrue(peer.eventLoop().submit(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return flow.isQueueEmpty();
                }
            }).get());

            Throwable cause = causeRef.get();
            if (cause != null) {
                throw cause;
            }
        } finally {
            client.close();
            server.close();
        }
    }

    @Test
    public void testSwallowedReadComplete() throws Exception {
        final long delayMillis = 100;
        final Queue<IdleStateEvent> userEvents = new LinkedBlockingQueue<IdleStateEvent>();
        final EmbeddedChannel channel = new EmbeddedChannel(false, false,
            new FlowControlHandler(),
            new IdleStateHandler(delayMillis, 0, 0, MILLISECONDS),
            new ChannelInboundHandlerAdapter() {
                @Override
                public void channelActive(ChannelHandlerContext ctx) {
                    ctx.fireChannelActive();
                    ctx.read();
                }

                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    ctx.fireChannelRead(msg);
                    ctx.read();
                }

                @Override
                public void channelReadComplete(ChannelHandlerContext ctx) {
                    ctx.fireChannelReadComplete();
                    ctx.read();
                }

                @Override
                public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                    if (evt instanceof IdleStateEvent) {
                        userEvents.add((IdleStateEvent) evt);
                    }
                    ctx.fireUserEventTriggered(evt);
                }
            }
        );

        channel.config().setAutoRead(false);
        assertFalse(channel.config().isAutoRead());

        channel.register();

        // Reset read timeout by some message
        assertTrue(channel.writeInbound(Unpooled.EMPTY_BUFFER));
        channel.flushInbound();
        assertEquals(Unpooled.EMPTY_BUFFER, channel.readInbound());

        // Emulate 'no more messages in NIO channel' on the next read attempt.
        channel.flushInbound();
        assertNull(channel.readInbound());

        channel.freezeTime();
        channel.advanceTimeBy(delayMillis + 20L, MILLISECONDS);
        channel.runPendingTasks();
        assertEquals(IdleStateEvent.FIRST_READER_IDLE_STATE_EVENT, userEvents.poll());
        assertFalse(channel.finish());
    }

    @Test
    public void testRemoveFlowControl() throws Exception {
        final Exchanger<Channel> peerRef = new Exchanger<Channel>();

        final CountDownLatch latch = new CountDownLatch(3);

        ChannelInboundHandlerAdapter handler = new ChannelDuplexHandler() {
            @Override
            public void channelActive(ChannelHandlerContext ctx) throws Exception {
                peerRef.exchange(ctx.channel(), TIMEOUT_SECONDS, SECONDS);
                //do the first read
                ctx.read();
                super.channelActive(ctx);
            }
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                latch.countDown();
                super.channelRead(ctx, msg);
            }
        };

        final FlowControlHandler flow = new FlowControlHandler() {
            private int num;
            @Override
            public void channelRead(final ChannelHandlerContext ctx, Object msg) throws Exception {
                super.channelRead(ctx, msg);
                ++num;
                if (num >= 3) {
                    //We have received 3 messages. Remove myself later
                    final ChannelHandler handler = this;
                    ctx.channel().eventLoop().execute(new Runnable() {
                        @Override
                        public void run() {
                            ctx.pipeline().remove(handler);
                        }
                    });
                }
            }
        };
        ChannelInboundHandlerAdapter tail = new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                //consume this msg
                ReferenceCountUtil.release(msg);
            }
        };

        Channel server = newServer(false /* no auto read */, flow, handler, tail);
        Channel client = newClient(server.localAddress());
        try {
            // The client connection on the server side
            Channel peer = peerRef.exchange(null, TIMEOUT_SECONDS, SECONDS);

            // Write one message
            client.writeAndFlush(newOneMessage()).sync();

            // We should receive 3 messages
            assertTrue(latch.await(TIMEOUT_SECONDS, SECONDS));
            assertTrue(peer.eventLoop().submit(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return flow.isQueueEmpty();
                }
            }).get());
        } finally {
            client.close();
            server.close();
        }
    }

    @Test
    public void testCompletingReadWithNonEmptyQueue() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                upstream,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        reads.incrementAndGet();
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });

        channel.config().setAutoRead(false);
        channel.register();

        assertFalse(channel.writeInbound("msg1", "msg2"));
        assertEquals(0, reads.get());
        assertEquals(0, readCompletes.get());

        channel.read();
        assertEquals(1, reads.get());
        assertEquals(1, readCompletes.get());

        channel.read();
        assertEquals(2, reads.get());
        assertEquals(2, readCompletes.get());

        // Every read() was satisfied straight from the queue, so none was forwarded upstream.
        assertEquals(0, upstream.reads.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testSuppressingUpstreamReadCompletes() throws Exception {
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        reads.incrementAndGet();
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });

        channel.config().setAutoRead(false);
        channel.register();

        assertEquals(0, reads.get());
        assertEquals(0, readCompletes.get());

        channel.flushInbound();
        channel.flushInbound();
        channel.flushInbound();

        assertEquals(0, reads.get());
        assertEquals(0, readCompletes.get());

        channel.read();
        channel.writeOneInbound("msg").syncUninterruptibly();
        assertEquals(1, reads.get());
        assertEquals(1, readCompletes.get());

        channel.flushInbound();
        channel.flushInbound();
        assertEquals(1, reads.get());
        assertEquals(1, readCompletes.get());

        channel.read();
        channel.flushInbound();

        // The empty cycle is not completed downstream; the read stays owed and is answered by the next message.
        assertEquals(1, reads.get());
        assertEquals(1, readCompletes.get());

        channel.writeOneInbound("msg2").syncUninterruptibly();
        assertEquals(2, reads.get());
        assertEquals(2, readCompletes.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testEmptyRead() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                upstream,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        reads.incrementAndGet();
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });

        channel.config().setAutoRead(false);
        channel.register();

        // Downstream issues a read() but upstream has no data and only fires channelReadComplete.
        // Nothing was delivered, so nothing is completed downstream and the read stays owed.
        channel.read();
        channel.flushInbound();

        assertEquals(0, reads.get());
        assertEquals(0, readCompletes.get());

        // The read() was forwarded once when issued and once more when the empty cycle ended.
        assertEquals(2, upstream.reads.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testMultipleReadsOnEmptyQueue() throws Exception {
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        reads.incrementAndGet();
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        channel.read();
        channel.read();

        channel.writeOneInbound("msg1");

        assertEquals(1, reads.get());
        assertEquals(0, readCompletes.get());

        channel.flushInbound();

        assertEquals(1, reads.get());
        assertEquals(1, readCompletes.get());

        channel.read();
        channel.read();
        channel.read();

        // empty read: not completed downstream, the reads stay owed
        channel.flushInbound();

        assertEquals(1, reads.get());
        assertEquals(1, readCompletes.get());

        // quick check that internal state is not broken
        channel.writeOneInbound("msg2");
        channel.flushInbound();

        assertEquals(2, reads.get());
        assertEquals(2, readCompletes.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testCompleteReadOnUpstreamCompleteWhenAutoReadOn() throws Exception {
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        reads.incrementAndGet();
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });

        assertTrue(channel.config().isAutoRead());
        channel.register();

        channel.writeOneInbound("msg1").syncUninterruptibly();
        channel.writeOneInbound("msg2").syncUninterruptibly();
        channel.writeOneInbound("msg3").syncUninterruptibly();

        // All three messages must arrive before channelReadComplete signals end-of-batch.
        assertEquals(3, reads.get());
        // As auto-read is on, FlowControlHandler should not fire a channelReadComplete on its own but should wait
        // for upstream to fire it.
        assertEquals(0, readCompletes.get());

        // Upstream now fires channelReadComplete and FlowControlHandler should pass it through.
        channel.flushInbound();

        assertEquals(3, reads.get());
        assertEquals(1, readCompletes.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testSatisfyPendingReadsAfterDisablingAutoRead() throws Exception {
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        reads.incrementAndGet();
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });

        channel.config().setAutoRead(false);
        channel.register();

        // We issue two reads with auto-read off. We expect at least two messages to be delivered, even when we are
        // going to turn off auto-read in a moment.
        channel.read();
        channel.read();
        channel.config().setAutoRead(true);

        // We got the first message with auto-read on. It immediately satisfies the first read.
        channel.writeOneInbound("msg1").syncUninterruptibly();

        assertEquals(1, reads.get());
        assertEquals(0, readCompletes.get());

        channel.config().setAutoRead(false);
        channel.config().setAutoRead(true);
        // In the end auto-read is off, and we have one remaining unsatisfied read.
        channel.config().setAutoRead(false);

        // sanity check: nothing should happen.
        assertEquals(1, reads.get());
        assertEquals(0, readCompletes.get());

        // The second message is delivered right away, satisfying the second read, and completing the batch.
        channel.writeOneInbound("msg2").syncUninterruptibly();

        assertEquals(2, reads.get());
        assertEquals(1, readCompletes.get());

        // The third message is queued but not delivered as autoRead is off, and we have no unsatisfied reads anymore.
        channel.writeOneInbound("msg3").syncUninterruptibly();

        assertEquals(2, reads.get());
        assertEquals(1, readCompletes.get());

        // Upstream fires channelReadComplete.
        channel.flushInbound();

        // As autoRead is off, FlowControlHandler is the one determining the end of the read cycle, not upstream.
        // It ignores the channelReadComplete.
        assertEquals(2, reads.get());
        assertEquals(1, readCompletes.get());

        channel.config().setAutoRead(true);

        // The third message is dequeued and delivered.
        assertEquals(3, reads.get());
        assertEquals(1, readCompletes.get());

        channel.flushInbound();

        assertEquals(3, reads.get());
        assertEquals(2, readCompletes.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testAutoReadDisabledDuringDequeueStopsDelivery() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(false, false,
                upstream,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        reads.incrementAndGet();
                        ctx.channel().config().setAutoRead(false);
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        // Begin with auto-read on while the queue is empty: that forwards a single read upstream and delivers
        // nothing.
        channel.config().setAutoRead(true);
        assertEquals(0, reads.get());
        assertEquals(1, upstream.reads.get());

        // Messages now arrive with auto-read on. The handler disables auto-read while processing the first, so
        // messages 2..5 stay queued: delivery stops after one and the cycle completes once (from channelRead).
        channel.writeInbound("1", "2", "3", "4", "5");
        assertEquals(1, reads.get());
        assertEquals(1, readCompletes.get());
        assertEquals(1, upstream.reads.get());

        // A trailing upstream channelReadComplete (auto-read off, no read outstanding) is dropped.
        channel.flushInbound();
        assertEquals(1, readCompletes.get());

        // Resume: re-enabling auto-read starts draining the four queued messages, but the handler disables it
        // again while processing the first. The dequeue must observe the renewed setAutoRead(false), release
        // exactly one more, and complete once (from read()). The message was served from the queue, so nothing
        // is read further upstream.
        channel.config().setAutoRead(true);
        assertEquals(2, reads.get());
        assertEquals(2, readCompletes.get());
        assertEquals(1, upstream.reads.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testReentrantReadIsSatisfiedFromQueue() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger readCompletes = new AtomicInteger();
        EmbeddedChannel channel = new EmbeddedChannel(false, false,
                upstream,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        if (reads.incrementAndGet() == 1) {
                            ctx.read();
                        }
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();
        channel.writeInbound("1", "2");

        channel.read();

        assertEquals(2, reads.get());
        assertEquals(0, upstream.reads.get());
        assertEquals(1, readCompletes.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testAutoReadEnabledDuringDequeueDrainsRemaining() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final AtomicInteger reads = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(false, false,
                upstream,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        reads.incrementAndGet();
                        // Resume the connection while "processing" each released message.
                        ctx.channel().config().setAutoRead(true);
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        // Auto-read off: all five messages are held in the queue, nothing read upstream.
        channel.writeInbound("1", "2", "3", "4", "5");
        assertEquals(0, reads.get());
        assertEquals(0, upstream.reads.get());

        // A single read() delivers the first message; the handler re-enables auto-read from inside channelRead,
        // which drains the whole remaining queue. With the queue empty and auto-read on, FlowControlHandler
        // then reads further upstream twice: once for the transparent resume, once for the read() that
        // consumed the queued message.
        channel.read();
        assertEquals(5, reads.get());
        assertEquals(2, upstream.reads.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testHandlerRemovedFlushesQueuedMessages() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final List<Object> received = new ArrayList<Object>();
        final AtomicInteger readCompletes = new AtomicInteger();
        final FlowControlHandler flow = new FlowControlHandler();
        final EmbeddedChannel channel = new EmbeddedChannel(false, false,
                upstream,
                flow,
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        received.add(msg);
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        // With auto-read off and no read(), all five messages stay queued in the handler.
        channel.writeInbound("1", "2", "3", "4", "5");
        assertEquals(0, received.size());
        assertEquals(0, readCompletes.get());

        // Removing the handler flushes the whole queue downstream, in order, then completes the batch once.
        channel.pipeline().remove(flow);
        assertEquals(Arrays.asList("1", "2", "3", "4", "5"), received);
        assertEquals(1, readCompletes.get());
        assertTrue(flow.isQueueEmpty());

        // The flush happens locally on removal; nothing is read upstream.
        assertEquals(0, upstream.reads.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testChannelInactiveReleasesQueuedMessages() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final FlowControlHandler flow = new FlowControlHandler();
        final EmbeddedChannel channel = new EmbeddedChannel(false, false,
                upstream, flow, new ChannelInboundHandlerAdapter());
        channel.config().setAutoRead(false);
        channel.register();

        ByteBuf msg1 = Unpooled.buffer().writeByte(1);
        ByteBuf msg2 = Unpooled.buffer().writeByte(2);

        // Auto-read off: the buffers are held in the handler's queue, not delivered downstream.
        channel.writeInbound(msg1, msg2);
        assertFalse(flow.isQueueEmpty());
        assertEquals(1, msg1.refCnt());
        assertEquals(1, msg2.refCnt());

        // Closing fires channelInactive, which destroys the queue and releases the held buffers.
        channel.close().syncUninterruptibly();
        assertEquals(0, msg1.refCnt());
        assertEquals(0, msg2.refCnt());
        assertTrue(flow.isQueueEmpty());

        // Nothing was ever read upstream.
        assertEquals(0, upstream.reads.get());
    }

    @Test
    public void testReleaseMessagesFalseDoesNotReleaseQueuedMessages() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final FlowControlHandler flow = new FlowControlHandler(false);
        final EmbeddedChannel channel = new EmbeddedChannel(false, false,
                upstream, flow, new ChannelInboundHandlerAdapter());
        channel.config().setAutoRead(false);
        channel.register();

        ByteBuf msg1 = Unpooled.buffer().writeByte(1);
        ByteBuf msg2 = Unpooled.buffer().writeByte(2);

        channel.writeInbound(msg1, msg2);
        assertFalse(flow.isQueueEmpty());

        // releaseMessages == false: destroy() discards the queue but must not release the buffers.
        channel.close().syncUninterruptibly();
        assertEquals(1, msg1.refCnt());
        assertEquals(1, msg2.refCnt());
        assertTrue(flow.isQueueEmpty());

        // Nothing was ever read upstream.
        assertEquals(0, upstream.reads.get());

        msg1.release();
        msg2.release();
    }

    @Test
    public void testReadFromLastMessageOfCycleIsKeptAcrossReadComplete() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final List<Object> received = new ArrayList<Object>();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(false, false,
                upstream,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        received.add(msg);
                        if (received.size() == 1) {
                            ctx.read();
                        }
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        assertEquals(1, upstream.reads.get());

        // "a" is the only message of this cycle. While handling it the downstream asks for the next one, which is
        // forwarded at once because the queue is empty.
        channel.writeOneInbound("a");
        assertEquals(Arrays.asList("a"), received);
        assertEquals(2, upstream.reads.get());
        assertEquals(0, readCompletes.get());

        // The cycle ends: the batch holding "a" is completed, the read for "b" stays owed and is not forwarded
        // a second time.
        channel.flushInbound();
        assertEquals(1, readCompletes.get());
        assertEquals(2, upstream.reads.get());

        channel.writeOneInbound("b");
        assertEquals(Arrays.asList("a", "b"), received);
        assertEquals(2, readCompletes.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testCycleWithoutMessageKeepsReadAndReadsUpstreamAgain() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final List<Object> received = new ArrayList<Object>();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(false, false,
                upstream,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        received.add(msg);
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        assertEquals(1, upstream.reads.get());

        // The upstream cycle brings nothing for this handler: nothing is completed downstream and the transport
        // is asked to read again for the read that is still owed.
        channel.flushInbound();
        assertEquals(0, received.size());
        assertEquals(0, readCompletes.get());
        assertEquals(2, upstream.reads.get());

        // A second empty cycle asks once more; the owed read is still exactly one.
        channel.flushInbound();
        assertEquals(3, upstream.reads.get());

        channel.writeInbound("m");
        assertEquals(Arrays.asList("m"), received);
        assertEquals(1, readCompletes.get());
        assertEquals(3, upstream.reads.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testLineSplitAcrossCyclesIsDeliveredToReadFromChannelRead() throws Exception {
        final List<String> lines = new ArrayList<String>();
        final EmbeddedChannel channel = new EmbeddedChannel(false, false,
                new LineBasedFrameDecoder(64),
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        lines.add(((ByteBuf) msg).toString(CharsetUtil.US_ASCII));
                        ReferenceCountUtil.release(msg);
                        if (lines.size() == 1) {
                            ctx.read();
                        }
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        // No line ends in this cycle, so the decoder passes nothing to the handler.
        channel.writeInbound(Unpooled.copiedBuffer("on", CharsetUtil.US_ASCII));
        assertTrue(lines.isEmpty());

        channel.writeInbound(Unpooled.copiedBuffer("e\ntw", CharsetUtil.US_ASCII));
        assertEquals(Arrays.asList("one"), lines);
        channel.writeInbound(Unpooled.copiedBuffer("o\n", CharsetUtil.US_ASCII));
        assertEquals(Arrays.asList("one", "two"), lines);

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testReadFromReadCompleteGetsOneMessagePerReadAcrossEmptyCycle() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final List<Object> received = new ArrayList<Object>();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(false, false,
                upstream,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        received.add(msg);
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                        ctx.read();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        assertEquals(1, upstream.reads.get());

        // An empty cycle must not be completed downstream: the downstream would read again and be owed two
        // messages, which would then arrive without a completion between them.
        channel.flushInbound();
        assertEquals(0, readCompletes.get());
        assertEquals(2, upstream.reads.get());

        channel.writeOneInbound("m1");
        assertEquals(Arrays.asList("m1"), received);
        assertEquals(1, readCompletes.get());

        channel.writeOneInbound("m2");
        assertEquals(Arrays.asList("m1", "m2"), received);
        assertEquals(2, readCompletes.get());

        // The read issued from the last completion was forwarded already; the cycle end does not forward again.
        assertEquals(4, upstream.reads.get());
        channel.flushInbound();
        assertEquals(2, readCompletes.get());
        assertEquals(4, upstream.reads.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testSecondOwedReadIsForwardedAgainWhenCycleBringsOneMessage() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final FlowControlHandler flow = new FlowControlHandler();
        final List<Object> received = new ArrayList<Object>();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(false, false,
                upstream,
                flow,
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        received.add(msg);
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        channel.read();
        assertEquals(2, upstream.reads.get());

        // One message for two reads: the cycle is completed, and the transport is asked again for the second
        // message as the read forwarded earlier has been used up by this cycle.
        channel.writeInbound("m1");
        assertEquals(Arrays.asList("m1"), received);
        assertEquals(1, readCompletes.get());
        assertEquals(3, upstream.reads.get());

        channel.writeInbound("m2");
        assertEquals(Arrays.asList("m1", "m2"), received);
        assertEquals(2, readCompletes.get());
        assertEquals(3, upstream.reads.get());

        // Nothing is owed any more, so a further message is held back.
        channel.writeInbound("m3");
        assertEquals(Arrays.asList("m1", "m2"), received);
        assertFalse(flow.isQueueEmpty());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testUpstreamDeliveringInsideReadDoesNotDuplicateReadCompletes() throws Exception {
        final BufferingUpstream upstream = new BufferingUpstream("m1", "m2", "m3");
        final List<Object> received = new ArrayList<Object>();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(false, false,
                upstream,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        received.add(msg);
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                        ctx.read();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        // Each read() is answered from inside the upstream read() call, so the three cycles nest. Each message
        // gets exactly one completion; the nested upstream completions that carried nothing add none.
        channel.read();
        assertEquals(Arrays.asList("m1", "m2", "m3"), received);
        assertEquals(3, readCompletes.get());

        // The downstream's last read is still owed and answered by the next message.
        channel.writeInbound("m4");
        assertEquals(Arrays.asList("m1", "m2", "m3", "m4"), received);
        assertEquals(4, readCompletes.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    /**
     * This is a fictional message decoder. It decodes each {@code byte}
     * into three strings.
     */
    private static final class OneByteToThreeStringsDecoder extends ByteToMessageDecoder {
        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
            for (int i = 0; i < in.readableBytes(); i++) {
                out.add("1");
                out.add("2");
                out.add("3");
            }
            in.readerIndex(in.readableBytes());
        }
    }

    /**
     * Counts the {@code read()} events {@link FlowControlHandler} forwards upstream. Placed at the head side
     * of the handler.
     */
    private static final class UpstreamReadCounter extends ChannelDuplexHandler {
        final AtomicInteger reads = new AtomicInteger();

        @Override
        public void read(ChannelHandlerContext ctx) throws Exception {
            reads.incrementAndGet();
            super.read(ctx);
        }
    }

    /**
     * Answers {@code read()} the way {@code LocalChannel} does: everything buffered is fired, followed by a
     * {@code channelReadComplete}, inside the {@code read()} call. With nothing buffered the read is left pending.
     */
    private static final class BufferingUpstream extends ChannelDuplexHandler {
        private final Queue<Object> buffered;

        BufferingUpstream(Object... messages) {
            buffered = new ArrayDeque<Object>(Arrays.asList(messages));
        }

        @Override
        public void read(ChannelHandlerContext ctx) {
            if (buffered.isEmpty()) {
                return;
            }
            Object msg;
            while ((msg = buffered.poll()) != null) {
                ctx.fireChannelRead(msg);
            }
            ctx.fireChannelReadComplete();
        }
    }
}
