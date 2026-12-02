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
import io.netty.handler.codec.FixedLengthFrameDecoder;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.SocketAddress;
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
            .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 1000)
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
            assertTrue(latch.await(1L, SECONDS));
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
                peerRef.exchange(ctx.channel(), 1L, SECONDS);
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
            Channel peer = peerRef.exchange(null, 1L, SECONDS);

            // Write the message
            client.writeAndFlush(newOneMessage())
                .syncUninterruptibly();

            // Read the message
            peer.read();

            // We received all three messages but hoped that only one
            // message was read because auto reading was off and we
            // invoked the read() method only once.
            assertTrue(latch.await(1L, SECONDS));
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
                peerRef.exchange(ctx.channel(), 1L, SECONDS);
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
            Channel peer = peerRef.exchange(null, 1L, SECONDS);

            // Write the message
            client.writeAndFlush(newOneMessage())
                .syncUninterruptibly();

            // We should receive 3 messages
            assertTrue(latch.await(1L, SECONDS));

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
                peerRef.exchange(ctx.channel(), 1L, SECONDS);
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
                        if (setAutoReadLatch1.await(1L, SECONDS)) {
                            ++expectedMsgCount;
                        }
                        break;
                    case 2:
                        msgRcvLatch2.countDown();
                        if (setAutoReadLatch2.await(1L, SECONDS)) {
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
            Channel peer = peerRef.exchange(null, 1L, SECONDS);

            client.writeAndFlush(newOneMessage())
                .syncUninterruptibly();

            // channelRead(1)
            assertTrue(msgRcvLatch1.await(1L, SECONDS));

            // channelRead(2)
            peer.config().setAutoRead(true);
            setAutoReadLatch1.countDown();
            assertTrue(msgRcvLatch1.await(1L, SECONDS));

            // channelRead(3)
            peer.config().setAutoRead(true);
            setAutoReadLatch2.countDown();
            assertTrue(msgRcvLatch3.await(1L, SECONDS));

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
                peerRef.exchange(ctx.channel(), 1L, SECONDS);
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
            Channel peer = peerRef.exchange(null, 1L, SECONDS);

            // Write the message
            client.writeAndFlush(newOneMessage())
                .syncUninterruptibly();

            // channelRead(1)
            peer.read();
            assertTrue(msgRcvLatch1.await(1L, SECONDS));

            // channelRead(2)
            peer.read();
            assertTrue(msgRcvLatch2.await(1L, SECONDS));

            // channelRead(3)
            peer.read();
            assertTrue(msgRcvLatch3.await(1L, SECONDS));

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
                peerRef.exchange(ctx.channel(), 1L, SECONDS);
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
            Channel peer = peerRef.exchange(null, 1L, SECONDS);

            // Write the first message
            client.writeAndFlush(newOneMessage())
                .syncUninterruptibly();

            // channelRead(1)
            peer.read();
            assertTrue(msgRcvLatch1.await(1L, SECONDS));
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
            assertTrue(msgRcvLatch2.await(1L, SECONDS));

            // channelRead(3)
            peer.read();
            assertTrue(msgRcvLatch3.await(1L, SECONDS));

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
                peerRef.exchange(ctx.channel(), 1L, SECONDS);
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
            Channel peer = peerRef.exchange(null, 1L, SECONDS);

            // Write the message
            client.writeAndFlush(newOneMessage())
                    .syncUninterruptibly();

            // channelRead(1)
            peer.read();
            assertTrue(latch.await(1L, SECONDS));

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

        Thread.sleep(delayMillis + 20L);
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
                peerRef.exchange(ctx.channel(), 1L, SECONDS);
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
            Channel peer = peerRef.exchange(null, 1L, SECONDS);

            // Write one message
            client.writeAndFlush(newOneMessage()).sync();

            // We should receive 3 messages
            assertTrue(latch.await(1L, SECONDS));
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

        // No message since the last completion, so the upstream completion is not relayed; the read stays
        // outstanding.
        assertEquals(1, reads.get());
        assertEquals(1, readCompletes.get());

        channel.writeOneInbound("msg2");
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
        // The read stays outstanding: FlowControlHandler does not complete it downstream but reads upstream again.
        channel.read();
        channel.flushInbound();

        assertEquals(0, reads.get());
        assertEquals(0, readCompletes.get());
        assertEquals(2, upstream.reads.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testReadSurvivesUpstreamCycleWithoutMessage() throws Exception {
        final List<String> received = new ArrayList<String>();
        EmbeddedChannel channel = new EmbeddedChannel(false, false, new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        received.add((String) msg);
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        channel.flushInbound();
        channel.writeInbound("msg");

        assertEquals(Arrays.asList("msg"), received);
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testReadInChannelReadSurvivesFrameSplitAcrossReads() throws Exception {
        final List<String> received = new ArrayList<String>();
        EmbeddedChannel channel = new EmbeddedChannel(false, false, new FixedLengthFrameDecoder(4),
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        ByteBuf buffer = (ByteBuf) msg;
                        received.add(buffer.toString(CharsetUtil.US_ASCII));
                        ReferenceCountUtil.release(msg);
                        ctx.read();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        channel.writeInbound(Unpooled.copiedBuffer("m1..", CharsetUtil.US_ASCII));
        channel.writeInbound(Unpooled.copiedBuffer("m2", CharsetUtil.US_ASCII));
        channel.writeInbound(Unpooled.copiedBuffer("..", CharsetUtil.US_ASCII));

        assertEquals(Arrays.asList("m1..", "m2.."), received);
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

        // empty read: the outstanding reads are kept and not completed downstream
        channel.flushInbound();

        assertEquals(1, reads.get());
        assertEquals(1, readCompletes.get());

        // quick check that internal state is not broken
        channel.writeOneInbound("msg2");
        channel.flushInbound();

        assertEquals(2, reads.get());
        assertEquals(2, readCompletes.get());

        channel.read();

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

        // No message was fired since the last downstream completion, so the upstream channelReadComplete is ignored.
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

        // The batch was already completed from channelRead, so the trailing upstream channelReadComplete is dropped.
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
    public void testReadIssuedAfterMessageSurvivesSameReadComplete() throws Exception {
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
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

        channel.read();
        channel.writeOneInbound("first");
        assertEquals(1, reads.get());
        assertEquals(0, readCompletes.get());

        // This completes the upstream read which delivered "first". It must not cancel the new read requested
        // by the downstream handler while processing that message, but it does complete the batch "first" was in.
        channel.flushInbound();
        assertEquals(1, readCompletes.get());

        channel.writeOneInbound("second");

        assertEquals(2, reads.get());
        assertEquals(2, readCompletes.get());
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testReadFromReadCompleteDeliversOneMessageAtATime() throws Exception {
        final List<String> events = new ArrayList<String>();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        events.add((String) msg);
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        events.add("complete");
                        ctx.read();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        channel.writeOneInbound("msg1");
        channel.writeOneInbound("msg2");
        channel.flushInbound();

        // Each message completes the read that requested it. The upstream channelReadComplete is not relayed, as
        // no message was fired since the last downstream channelReadComplete.
        assertEquals(Arrays.asList("msg1", "complete", "msg2", "complete"), events);

        // An empty read cycle does not complete that read either.
        channel.flushInbound();
        assertEquals(Arrays.asList("msg1", "complete", "msg2", "complete"), events);

        channel.writeOneInbound("msg3");
        channel.writeOneInbound("msg4");
        channel.flushInbound();

        assertEquals(Arrays.asList("msg1", "complete", "msg2", "complete", "msg3", "complete", "msg4", "complete"),
                events);
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testOutstandingReadIsRequestedUpstreamAfterReadComplete() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final AtomicInteger reads = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                upstream,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        reads.incrementAndGet();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        channel.read();
        assertEquals(2, upstream.reads.get());

        // The read cycle delivers one of the two requested messages. With auto-read off the transport does not read
        // again by itself, so the remaining read must be requested upstream.
        channel.writeInbound("msg1");
        assertEquals(1, reads.get());
        assertEquals(3, upstream.reads.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testReadForwardedDuringReadCycleIsNotForwardedAgain() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                upstream,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        ctx.read();
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        assertEquals(1, upstream.reads.get());

        // The read() issued while handling msg1 is forwarded upstream at once, so the end of the read cycle must not
        // forward it again: an upstream that counts reads, such as another FlowControlHandler, would count it twice.
        channel.writeInbound("msg1");
        assertEquals(2, upstream.reads.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testReadForwardedWithAutoReadOnIsForwardedAgainAfterAutoReadIsTurnedOff() throws Exception {
        final UpstreamReadCounter upstream = new UpstreamReadCounter();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                upstream,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        ctx.channel().config().setAutoRead(true);
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        ctx.channel().config().setAutoRead(false);
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        channel.read();
        assertEquals(2, upstream.reads.get());

        // Turning auto-read on forwards a read; turning it off again cancels that read on a real transport. One read
        // is still owed, so the end of the read cycle must forward it again.
        channel.writeInbound("m1");
        assertEquals(4, upstream.reads.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testReentrantUpstreamReadCompleteIsNotDuplicated() throws Exception {
        final List<String> events = new ArrayList<String>();
        final Queue<String> upstreamMessages = new LinkedBlockingQueue<String>(Arrays.asList("m1", "m2"));
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                new ChannelDuplexHandler() {
                    @Override
                    public void read(ChannelHandlerContext ctx) {
                        // Like LocalChannel, deliver a buffered message and complete the read cycle from read().
                        String msg = upstreamMessages.poll();
                        if (msg != null) {
                            ctx.fireChannelRead(msg);
                            ctx.fireChannelReadComplete();
                        }
                    }
                },
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        events.add((String) msg);
                        if ("m1".equals(msg)) {
                            ctx.read();
                        }
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        events.add("complete");
                    }
                });
        channel.config().setAutoRead(false);
        channel.register();

        channel.read();
        assertEquals(Arrays.asList("m1", "m2", "complete"), events);

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testUpstreamCompletingEmptyReadSynchronouslyDoesNotRecurse() throws Exception {
        final AtomicInteger upstreamReads = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                new ChannelDuplexHandler() {
                    @Override
                    public void read(ChannelHandlerContext ctx) {
                        // An upstream with nothing buffered that reports the empty read at once.
                        upstreamReads.incrementAndGet();
                        ctx.fireChannelReadComplete();
                    }
                },
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter());
        channel.config().setAutoRead(false);
        channel.register();

        // The empty cycle answering the first read makes the handler ask once more for the read it is still owed.
        // The empty cycle answering that second read must not make it ask again, or the two would recurse.
        channel.read();
        assertEquals(2, upstreamReads.get());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testReadCompleteIsRelayedAfterAutoReadIsTurnedOff() throws Exception {
        final AtomicInteger readCompletes = new AtomicInteger();
        final EmbeddedChannel channel = new EmbeddedChannel(
                false, false,
                new FlowControlHandler(),
                new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        readCompletes.incrementAndGet();
                    }
                });
        channel.register();

        // Auto-read is turned off after the message arrives but before its read cycle ends. The message still gets
        // its channelReadComplete.
        channel.writeOneInbound("msg");
        channel.config().setAutoRead(false);
        channel.flushInbound();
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
}
