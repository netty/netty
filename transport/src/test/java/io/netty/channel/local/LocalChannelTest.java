/*
 * Copyright 2012 The Netty Project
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
package io.netty.channel.local;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.AbstractChannel;
import io.netty.channel.AdaptiveRecvByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.DefaultMaxMessagesRecvByteBufAllocator;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.RecvByteBufAllocator;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.FutureListener;
import io.netty.util.concurrent.Promise;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import java.net.ConnectException;
import java.nio.channels.ClosedChannelException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.ArrayList;
import java.util.List;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class LocalChannelTest {

    private static final InternalLogger logger = InternalLoggerFactory.getInstance(LocalChannelTest.class);

    private static final LocalAddress TEST_ADDRESS = new LocalAddress(LocalChannelTest.class);

    private static EventLoopGroup group1;
    private static EventLoopGroup group2;
    private static EventLoopGroup sharedGroup;

    @BeforeAll
    public static void beforeClass() {
        group1 = new MultiThreadIoEventLoopGroup(2, LocalIoHandler.newFactory());
        group2 = new MultiThreadIoEventLoopGroup(2, LocalIoHandler.newFactory());
        sharedGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    }

    @AfterAll
    public static void afterClass() throws InterruptedException {
        Future<?> group1Future = group1.shutdownGracefully(0, 0, SECONDS);
        Future<?> group2Future = group2.shutdownGracefully(0, 0, SECONDS);
        Future<?> sharedGroupFuture = sharedGroup.shutdownGracefully(0, 0, SECONDS);
        group1Future.await();
        group2Future.await();
        sharedGroupFuture.await();
    }

    @Test
    public void testLocalAddressReuse() throws Exception {
        for (int i = 0; i < 2; i ++) {
            Bootstrap cb = new Bootstrap();
            ServerBootstrap sb = new ServerBootstrap();

            cb.group(group1)
              .channel(LocalChannel.class)
              .handler(new TestHandler());

            sb.group(group2)
              .channel(LocalServerChannel.class)
              .childHandler(new ChannelInitializer<LocalChannel>() {
                  @Override
                  public void initChannel(LocalChannel ch) throws Exception {
                      ch.pipeline().addLast(new TestHandler());
                  }
              });

            Channel sc = null;
            Channel cc = null;
            try {
                // Start server
                sc = sb.bind(TEST_ADDRESS).get();

                final CountDownLatch latch = new CountDownLatch(1);
                // Connect to the server
                cc = cb.connect(sc.localAddress()).get();
                final Channel ccCpy = cc;
                cc.executor().execute(new Runnable() {
                    @Override
                    public void run() {
                        // Send a message event up the pipeline.
                        ccCpy.pipeline().fireChannelRead("Hello, World");
                        latch.countDown();
                    }
                });
                assertTrue(latch.await(5, SECONDS));

                // Close the channel
                closeChannel(cc);
                closeChannel(sc);
                sc.closeFuture().sync();

                assertNull(LocalChannelRegistry.get(TEST_ADDRESS), String.format(
                        "Expected null, got channel '%s' for local address '%s'",
                        LocalChannelRegistry.get(TEST_ADDRESS), TEST_ADDRESS));
            } finally {
                closeChannel(cc);
                closeChannel(sc);
            }
        }
    }

    @Test
    public void testWriteFailsFastOnClosedChannel() throws Exception {
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();

        cb.group(group1)
                .channel(LocalChannel.class)
                .handler(new TestHandler());

        sb.group(group2)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    public void initChannel(LocalChannel ch) throws Exception {
                        ch.pipeline().addLast(new TestHandler());
                    }
                });

        Channel sc = null;
        Channel cc = null;
        try {
            // Start server
            sc = sb.bind(TEST_ADDRESS).get();

            // Connect to the server
            cc = cb.connect(sc.localAddress()).get();

            // Close the channel and write something.
            cc.close().sync();
            final Channel fcc = cc;
            Throwable cause = assertThrows(CompletionException.class, () -> fcc.writeAndFlush(new Object()).sync());

            Throwable e = cause.getCause();
            assertInstanceOf(ClosedChannelException.class, e);
            // Ensure that the actual write attempt on a closed channel was never made by asserting that
            // the ClosedChannelException has been created by AbstractUnsafe rather than transport implementations.
            if (e.getStackTrace().length > 0) {
                assertEquals(AbstractChannel.class.getName() +
                        "$IoTransportImpl", e.getStackTrace()[0].getClassName());
            }
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    public void testServerCloseChannelSameEventLoop() throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        ServerBootstrap sb = new ServerBootstrap()
                .group(group2)
                .channel(LocalServerChannel.class)
                .childHandler(new SimpleChannelInboundHandler<Object>() {
                    @Override
                    protected void channelRead0(ChannelHandlerContext ctx, Object msg) throws Exception {
                        ctx.close();
                        latch.countDown();
                    }
                });
        Channel sc = null;
        Channel cc = null;
        try {
            sc = sb.bind(TEST_ADDRESS).get();

            Bootstrap b = new Bootstrap()
                    .group(group2)
                    .channel(LocalChannel.class)
                    .handler(new SimpleChannelInboundHandler<Object>() {
                        @Override
                        protected void channelRead0(ChannelHandlerContext ctx, Object msg) throws Exception {
                            // discard
                        }
                    });
            cc = b.connect(sc.localAddress()).get();
            cc.writeAndFlush(new Object());
            assertTrue(latch.await(5, SECONDS));
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    /*
    @Test
    public void localChannelRaceCondition() throws Exception {
        final CountDownLatch closeLatch = new CountDownLatch(1);
        final EventLoopGroup clientGroup = new MultithreadEventLoopGroup(1, (ThreadFactory) null) {
            @Override
            protected EventLoop newChild(Executor threadFactory, Object... args)
                    throws Exception {
                return new SingleThreadEventLoop(this, threadFactory, true) {
                    @Override
                    protected void run() {
                        for (;;) {
                            Runnable task = takeTask();
                            if (task != null) {
                                // Only slow down the anonymous class in LocalChannel#doRegister()
                                if (task.getClass().getEnclosingClass() == LocalChannel.class) {
                                    try {
                                        assertTrue(closeLatch.await(60, TimeUnit.SECONDS),
                                                "Timed out waiting for closeLatch");
                                    } catch (InterruptedException e) {
                                        throw new Error(e);
                                    }
                                }
                                task.run();
                                updateLastExecutionTime();
                            }

                            if (confirmShutdown()) {
                                break;
                            }
                        }
                    }
                };
            }
        };
        Channel sc = null;
        Channel cc = null;
        try {
            ServerBootstrap sb = new ServerBootstrap();
            sc = sb.group(group2).
                    channel(LocalServerChannel.class).
                    childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) throws Exception {
                            ch.close();
                            closeLatch.countDown();
                        }
                    }).
                    bind(TEST_ADDRESS).
                    get();
            Bootstrap bootstrap = new Bootstrap();
            bootstrap.group(clientGroup).
                    channel(LocalChannel.class).
                    handler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) throws Exception {
                            // Do nothing
                        }
                    });
            Future<Void> future = bootstrap.connect(sc.localAddress());
            assertTrue(future.await(2000), "Connection should finish, not time out");
            cc = future.channel();
        } finally {
            closeChannel(cc);
            closeChannel(sc);
            clientGroup.shutdownGracefully(0, 0, SECONDS).await();
        }
    }
    */

    @Test
    public void testReRegister() throws Exception {
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();

        cb.group(group1)
                .channel(LocalChannel.class)
                .handler(new TestHandler());

        sb.group(group2)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    public void initChannel(LocalChannel ch) throws Exception {
                        ch.pipeline().addLast(new TestHandler());
                    }
                });

        Channel sc = null;
        Channel cc = null;
        try {
            // Start server
            sc = sb.bind(TEST_ADDRESS).get();

            // Connect to the server
            cc = cb.connect(sc.localAddress()).get();

            cc.deregister().syncUninterruptibly();
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    public void testCloseInWritePromiseCompletePreservesOrder() throws Exception {
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();
        final CountDownLatch messageLatch = new CountDownLatch(2);
        final ByteBuf data = Unpooled.wrappedBuffer(new byte[1024]);

        try {
            cb.group(group1)
            .channel(LocalChannel.class)
            .handler(new TestHandler());

            sb.group(group2)
            .channel(LocalServerChannel.class)
            .childHandler(new ChannelInboundHandler() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                    if (msg.equals(data)) {
                        ReferenceCountUtil.safeRelease(msg);
                        messageLatch.countDown();
                    } else {
                        ctx.fireChannelRead(msg);
                    }
                }
                @Override
                public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                    messageLatch.countDown();
                    ctx.fireChannelInactive();
                }
            });

            Channel sc = null;
            Channel cc = null;
            try {
                // Start server
                sc = sb.bind(TEST_ADDRESS).get();

                // Connect to the server
                cc = cb.connect(sc.localAddress()).get();

                final Channel ccCpy = cc;
                // Make sure a write operation is executed in the eventloop
                cc.pipeline().lastContext().executor().execute(new Runnable() {
                    @Override
                    public void run() {
                        ccCpy.writeAndFlush(data.retainedDuplicate()).addListener(f -> {
                            ccCpy.pipeline().lastContext().close();
                        });
                    }
                });

                assertTrue(messageLatch.await(5, SECONDS));
                assertFalse(cc.isOpen());
            } finally {
                closeChannel(cc);
                closeChannel(sc);
            }
        } finally {
            data.release();
        }
    }

    @Test
    public void testCloseAfterWriteInSameEventLoopPreservesOrder() throws Exception {
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();
        final CountDownLatch messageLatch = new CountDownLatch(3);
        final ByteBuf data = Unpooled.wrappedBuffer(new byte[1024]);

        try {
            cb.group(sharedGroup)
                    .channel(LocalChannel.class)
                    .handler(new ChannelInboundHandler() {
                        @Override
                        public void channelActive(ChannelHandlerContext ctx) throws Exception {
                            ctx.writeAndFlush(data.retainedDuplicate());
                        }

                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                            if (data.equals(msg)) {
                                ReferenceCountUtil.safeRelease(msg);
                                messageLatch.countDown();
                            } else {
                                ctx.fireChannelRead(msg);
                            }
                        }
                    });

            sb.group(sharedGroup)
                    .channel(LocalServerChannel.class)
                    .childHandler(new ChannelInboundHandler() {
                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                            if (data.equals(msg)) {
                                messageLatch.countDown();
                                ctx.writeAndFlush(data.retainedDuplicate());
                                ctx.close();
                            } else {
                                ctx.fireChannelRead(msg);
                            }
                        }

                        @Override
                        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                            messageLatch.countDown();
                            ctx.fireChannelInactive();
                        }
                    });

            Channel sc = null;
            Channel cc = null;
            try {
                // Start server
                sc = sb.bind(TEST_ADDRESS).get();

                // Connect to the server
                cc = cb.connect(sc.localAddress()).get();
                assertTrue(messageLatch.await(5, SECONDS));
                assertFalse(cc.isOpen());
            } finally {
                closeChannel(cc);
                closeChannel(sc);
            }
        } finally {
            data.release();
        }
    }

    @Test
    public void testWriteInWritePromiseCompletePreservesOrder() throws Exception {
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();
        final CountDownLatch messageLatch = new CountDownLatch(2);
        final ByteBuf data = Unpooled.buffer();
        final ByteBuf data2 = Unpooled.buffer();
        data.writeInt(Integer.BYTES).writeInt(2);
        data2.writeInt(Integer.BYTES).writeInt(1);

        try {
            cb.group(group1)
            .channel(LocalChannel.class)
            .handler(new TestHandler());

            sb.group(group2)
            .channel(LocalServerChannel.class)
            .childHandler(new ChannelInboundHandler() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                    if (msg instanceof ByteBuf) {
                        ByteBuf buf = (ByteBuf) msg;
                        while (buf.isReadable()) {
                            int size = buf.readInt();
                            ByteBuf slice = buf.readRetainedSlice(size);
                            try {
                                if (slice.readInt() == messageLatch.getCount()) {
                                    messageLatch.countDown();
                                }
                            } finally {
                                slice.release();
                            }
                        }
                        buf.release();
                    } else {
                        ctx.fireChannelRead(msg);
                    }
                }
            });

            Channel sc = null;
            Channel cc = null;
            try {
                // Start server
                sc = sb.bind(TEST_ADDRESS).get();

                // Connect to the server
                cc = cb.connect(sc.localAddress()).get();

                final Channel ccCpy = cc;
                // Make sure a write operation is executed in the eventloop
                cc.pipeline().lastContext().executor().execute(new Runnable() {
                    @Override
                    public void run() {
                        ccCpy.writeAndFlush(data.retainedDuplicate()).addListener(future ->
                                ccCpy.writeAndFlush(data2.retainedDuplicate()));
                    }
                });

                assertTrue(messageLatch.await(5, SECONDS));
            } finally {
                closeChannel(cc);
                closeChannel(sc);
            }
        } finally {
            data.release();
            data2.release();
        }
    }

    @Test
    public void testPeerWriteInWritePromiseCompleteDifferentEventLoopPreservesOrder() throws Exception {
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();
        final CountDownLatch messageLatch = new CountDownLatch(2);
        final ByteBuf data = Unpooled.wrappedBuffer(new byte[1024]);
        final ByteBuf data2 = Unpooled.wrappedBuffer(new byte[512]);
        final CountDownLatch serverChannelLatch = new CountDownLatch(1);
        final AtomicReference<Channel> serverChannelRef = new AtomicReference<Channel>();

        cb.group(group1)
                .channel(LocalChannel.class)
                .handler(new ChannelInboundHandler() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                        if (data2.equals(msg)) {
                            ReferenceCountUtil.safeRelease(msg);
                            messageLatch.countDown();
                        } else {
                            ctx.fireChannelRead(msg);
                        }
                    }
                });

        sb.group(group2)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    public void initChannel(LocalChannel ch) throws Exception {
                        ch.pipeline().addLast(new ChannelInboundHandler() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                                if (data.equals(msg)) {
                                    ReferenceCountUtil.safeRelease(msg);
                                    messageLatch.countDown();
                                } else {
                                    ctx.fireChannelRead(msg);
                                }
                            }
                        });
                        serverChannelRef.set(ch);
                        serverChannelLatch.countDown();
                    }
                });

        Channel sc = null;
        Channel cc = null;
        try {
            // Start server
            sc = sb.bind(TEST_ADDRESS).get();

            // Connect to the server
            cc = cb.connect(sc.localAddress()).get();
            assertTrue(serverChannelLatch.await(5, SECONDS));

            final Channel ccCpy = cc;
            // Make sure a write operation is executed in the eventloop
            cc.pipeline().lastContext().executor().execute(new Runnable() {
                @Override
                public void run() {
                    ccCpy.writeAndFlush(data.retainedDuplicate()).addListener(future -> {
                        Channel serverChannelCpy = serverChannelRef.get();
                        serverChannelCpy.writeAndFlush(data2.retainedDuplicate());
                    });
                }
            });

            assertTrue(messageLatch.await(5, SECONDS));
        } finally {
            closeChannel(cc);
            closeChannel(sc);
            data.release();
            data2.release();
        }
    }

    @Test
    public void testPeerWriteInWritePromiseCompleteSameEventLoopPreservesOrder() throws Exception {
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();
        final CountDownLatch messageLatch = new CountDownLatch(2);
        final ByteBuf data = Unpooled.wrappedBuffer(new byte[1024]);
        final ByteBuf data2 = Unpooled.wrappedBuffer(new byte[512]);
        final CountDownLatch serverChannelLatch = new CountDownLatch(1);
        final AtomicReference<Channel> serverChannelRef = new AtomicReference<Channel>();

        try {
            cb.group(sharedGroup)
            .channel(LocalChannel.class)
            .handler(new ChannelInboundHandler() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                    if (data2.equals(msg) && messageLatch.getCount() == 1) {
                        ReferenceCountUtil.safeRelease(msg);
                        messageLatch.countDown();
                    } else {
                        ctx.fireChannelRead(msg);
                    }
                }
            });

            sb.group(sharedGroup)
            .channel(LocalServerChannel.class)
            .childHandler(new ChannelInitializer<LocalChannel>() {
                @Override
                public void initChannel(LocalChannel ch) throws Exception {
                    ch.pipeline().addLast(new ChannelInboundHandler() {
                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                            if (data.equals(msg) && messageLatch.getCount() == 2) {
                                ReferenceCountUtil.safeRelease(msg);
                                messageLatch.countDown();
                            } else {
                                ctx.fireChannelRead(msg);
                            }
                        }
                    });
                    serverChannelRef.set(ch);
                    serverChannelLatch.countDown();
                }
            });

            Channel sc = null;
            Channel cc = null;
            try {
                // Start server
                sc = sb.bind(TEST_ADDRESS).get();

                // Connect to the server
                cc = cb.connect(sc.localAddress()).get();
                assertTrue(serverChannelLatch.await(5, SECONDS));

                final Channel ccCpy = cc;
                // Make sure a write operation is executed in the eventloop
                cc.pipeline().lastContext().executor().execute(new Runnable() {
                    @Override
                    public void run() {
                        ccCpy.writeAndFlush(data.retainedDuplicate()).addListener(future -> {
                            Channel serverChannelCpy = serverChannelRef.get();
                            serverChannelCpy.writeAndFlush(
                                    data2.retainedDuplicate());
                        });
                    }
                });

                assertTrue(messageLatch.await(5, SECONDS));
            } finally {
                closeChannel(cc);
                closeChannel(sc);
            }
        } finally {
            data.release();
            data2.release();
        }
    }

    @Test
    public void testWriteWhilePeerIsClosedReleaseObjectAndFailPromise() throws Exception {
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();
        final CountDownLatch serverMessageLatch = new CountDownLatch(1);
        final LatchChannelFutureListener serverChannelCloseLatch = new LatchChannelFutureListener(1);
        final LatchChannelFutureListener clientChannelCloseLatch = new LatchChannelFutureListener(1);
        final CountDownLatch writeFailLatch = new CountDownLatch(1);
        final ByteBuf data = Unpooled.wrappedBuffer(new byte[1024]);
        final ByteBuf data2 = Unpooled.wrappedBuffer(new byte[512]);
        final CountDownLatch serverChannelLatch = new CountDownLatch(1);
        final AtomicReference<Channel> serverChannelRef = new AtomicReference<Channel>();

        try {
            cb.group(group1)
            .channel(LocalChannel.class)
            .handler(new TestHandler());

            sb.group(group2)
            .channel(LocalServerChannel.class)
            .childHandler(new ChannelInitializer<LocalChannel>() {
                @Override
                public void initChannel(LocalChannel ch) throws Exception {
                    ch.pipeline().addLast(new ChannelInboundHandler() {
                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                            if (data.equals(msg)) {
                                ReferenceCountUtil.safeRelease(msg);
                                serverMessageLatch.countDown();
                            } else {
                                ctx.fireChannelRead(msg);
                            }
                        }
                    });
                    serverChannelRef.set(ch);
                    serverChannelLatch.countDown();
                }
            });

            Channel sc = null;
            Channel cc = null;
            try {
                // Start server
                sc = sb.bind(TEST_ADDRESS).get();

                // Connect to the server
                cc = cb.connect(sc.localAddress()).get();
                assertTrue(serverChannelLatch.await(5, SECONDS));

                final Channel ccCpy = cc;
                final Channel serverChannelCpy = serverChannelRef.get();
                serverChannelCpy.closeFuture().addListener(serverChannelCloseLatch);
                ccCpy.closeFuture().addListener(clientChannelCloseLatch);

                // Make sure a write operation is executed in the eventloop
                cc.pipeline().lastContext().executor().execute(new Runnable() {
                    @Override
                    public void run() {
                        ccCpy.writeAndFlush(data.retainedDuplicate())
                        .addListener(future -> {
                            serverChannelCpy.executor().execute(new Runnable() {
                                @Override
                                public void run() {
                                    // The point of this test is to write while the peer is closed, so we should
                                    // ensure the peer is actually closed before we write.
                                    // closeFuture is completed by the event loop of ccCpy (group1), which is
                                    // not this one, so blocking here can not dead-lock. If the wait times out
                                    // we skip the write and writeFailLatch reports the failure.
                                    if (!ccCpy.closeFuture().awaitUninterruptibly(5, SECONDS)) {
                                        return;
                                    }
                                    serverChannelCpy.writeAndFlush(data2.retainedDuplicate())
                                        .addListener(f -> {
                                            if (!f.isSuccess() &&
                                                f.cause() instanceof ClosedChannelException) {
                                                writeFailLatch.countDown();
                                            }
                                        });
                                }
                            });
                            ccCpy.close();
                        });
                    }
                });

                assertTrue(serverMessageLatch.await(5, SECONDS));
                assertTrue(writeFailLatch.await(5, SECONDS));
                assertTrue(serverChannelCloseLatch.await(5, SECONDS));
                assertTrue(clientChannelCloseLatch.await(5, SECONDS));
                assertFalse(ccCpy.isOpen());
                assertFalse(serverChannelCpy.isOpen());
            } finally {
                closeChannel(cc);
                closeChannel(sc);
            }
        } finally {
            data.release();
            data2.release();
        }
    }

    @Test
    @Timeout(value = 3000, unit = TimeUnit.MILLISECONDS)
    public void testConnectFutureBeforeChannelActive() throws Exception {
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();

        cb.group(group1)
                .channel(LocalChannel.class)
                .handler(new ChannelInboundHandler() { });

        sb.group(group2)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    public void initChannel(LocalChannel ch) throws Exception {
                        ch.pipeline().addLast(new TestHandler());
                    }
                });

        Channel sc = null;
        Channel cc = null;
        try {
            // Start server
            sc = sb.bind(TEST_ADDRESS).get();

            cc = cb.register().get();

            final Promise<Void> promise = cc.newPromise();
            final Promise<Void> assertPromise = cc.executor().newPromise();

            cc.pipeline().addLast(new TestHandler() {
                @Override
                public void channelActive(ChannelHandlerContext ctx) throws Exception {
                    // Ensure the promise was done before the handler method is triggered.
                    if (promise.isDone()) {
                        assertPromise.setSuccess(null);
                    } else {
                        assertPromise.setFailure(new AssertionError("connect promise should be done"));
                    }
                }
            });
            // Connect to the server
            cc.connect(sc.localAddress(), promise);
            promise.sync();

            assertPromise.syncUninterruptibly();
            assertTrue(promise.isSuccess());
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    public void testConnectionRefused() {
        final Bootstrap sb = new Bootstrap();
        sb.group(group1)
        .channel(LocalChannel.class)
        .handler(new TestHandler());
        Throwable cause = assertThrows(CompletionException.class, new Executable() {
            @Override
            public void execute() {
                sb.connect(LocalAddress.ANY).syncUninterruptibly();
            }
        });
        assertInstanceOf(ConnectException.class, cause.getCause());
    }

    @Test
    public void testChannelClosedWhenConnectionRefused() throws Exception {
        Channel cc = registerChannel();
        try {
            Future<Void> cf = cc.connect(new LocalAddress("unbound-" + getClass().getName()));

            assertTrue(cf.await(5, SECONDS));
            assertInstanceOf(ConnectException.class, cf.cause());
            // The connect promise is failed before the channel is closed, and await() may return before the close,
            // so wait for it.
            assertTrue(cc.closeFuture().await(5, SECONDS));
            assertFalse(cc.isOpen());
        } finally {
            closeChannel(cc);
        }
    }

    private static final class LatchChannelFutureListener extends CountDownLatch implements FutureListener<Void> {
        private LatchChannelFutureListener(int count) {
            super(count);
        }

        @Override
        public void operationComplete(Future<? extends Void> future) {
            countDown();
        }
    }

    private static void closeChannel(Channel cc) {
        if (cc != null) {
            cc.close().syncUninterruptibly();
        }
    }

    static class TestHandler implements ChannelInboundHandler {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            logger.info(String.format("Received message: %s", msg));
            ReferenceCountUtil.safeRelease(msg);
        }
    }

    @Test
    public void testNotLeakBuffersWhenCloseByRemotePeer() throws Exception {
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();

        cb.group(sharedGroup)
                .channel(LocalChannel.class)
                .handler(new SimpleChannelInboundHandler<ByteBuf>() {
                    @Override
                    public void channelActive(final ChannelHandlerContext ctx) throws Exception {
                        ctx.writeAndFlush(ctx.alloc().buffer().writeZero(100));
                    }

                    @Override
                    public void channelRead0(ChannelHandlerContext ctx, ByteBuf buffer) throws Exception {
                        // Just drop the buffer
                    }
                });

        sb.group(sharedGroup)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    public void initChannel(LocalChannel ch) throws Exception {
                        ch.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {

                            @Override
                            public void channelRead0(ChannelHandlerContext ctx, ByteBuf buffer) throws Exception {
                                while (buffer.isReadable()) {
                                    // Fill the ChannelOutboundBuffer with multiple buffers
                                    ctx.write(buffer.readRetainedSlice(1));
                                }
                                // Flush and so transfer the written buffers to the inboundBuffer of the remote peer.
                                // After this point the remote peer is responsible to release all the buffers.
                                ctx.flush();
                                // This close call will trigger the remote peer close as well.
                                ctx.close();
                            }
                        });
                    }
                });

        Channel sc = null;
        LocalChannel cc = null;
        try {
            // Start server
            sc = sb.bind(TEST_ADDRESS).get();

            // Connect to the server
            cc = (LocalChannel) cb.connect(sc.localAddress()).get();

            // Close the channel
            closeChannel(cc);
            assertTrue(cc.inboundBuffer.isEmpty());
            closeChannel(sc);
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    private static void writeAndFlushReadOnSuccess(final ChannelHandlerContext ctx, Object msg) {
        ctx.writeAndFlush(msg).addListener(future -> {
            if (future.isSuccess()) {
                ctx.read();
            }
        });
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testAutoReadDisabledSharedGroup() throws Exception {
        testAutoReadDisabled(sharedGroup, sharedGroup);
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testAutoReadDisabledDifferentGroup() throws Exception {
        testAutoReadDisabled(group1, group2);
    }

    private static void testAutoReadDisabled(EventLoopGroup serverGroup, EventLoopGroup clientGroup) throws Exception {
        final CountDownLatch latch = new CountDownLatch(100);
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();

        cb.group(serverGroup)
                .channel(LocalChannel.class)
                .option(ChannelOption.AUTO_READ, false)
                .handler(new ChannelInboundHandler() {

                    @Override
                    public void channelActive(final ChannelHandlerContext ctx) throws Exception {
                        writeAndFlushReadOnSuccess(ctx, "test");
                    }

                    @Override
                    public void channelRead(final ChannelHandlerContext ctx, Object msg) throws Exception {
                        writeAndFlushReadOnSuccess(ctx, msg);
                    }
                });

        sb.group(clientGroup)
                .channel(LocalServerChannel.class)
                .childOption(ChannelOption.AUTO_READ, false)
                .childHandler(new ChannelInboundHandler() {
                    @Override
                    public void channelActive(final ChannelHandlerContext ctx) throws Exception {
                        ctx.read();
                    }

                    @Override
                    public void channelRead(final ChannelHandlerContext ctx, Object msg) throws Exception {
                        latch.countDown();
                        if (latch.getCount() > 0) {
                            writeAndFlushReadOnSuccess(ctx, msg);
                        }
                    }
                });

        Channel sc = null;
        Channel cc = null;
        try {
            // Start server
            sc = sb.bind(TEST_ADDRESS).get();
            cc = cb.connect(TEST_ADDRESS).get();

            assertTrue(latch.await(60, TimeUnit.SECONDS), "Timed out waiting for latch");
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testMaxMessagesPerReadRespectedWithAutoReadSharedGroup() throws Exception {
        testMaxMessagesPerReadRespected(sharedGroup, sharedGroup, true);
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testMaxMessagesPerReadRespectedWithoutAutoReadSharedGroup() throws Exception {
        testMaxMessagesPerReadRespected(sharedGroup, sharedGroup, false);
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testMaxMessagesPerReadRespectedWithAutoReadDifferentGroup() throws Exception {
        testMaxMessagesPerReadRespected(group1, group2, true);
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testMaxMessagesPerReadRespectedWithoutAutoReadDifferentGroup() throws Exception {
        testMaxMessagesPerReadRespected(group1, group2, false);
    }

    private static void testMaxMessagesPerReadRespected(
            EventLoopGroup serverGroup, EventLoopGroup clientGroup, final boolean autoRead) throws Exception {
        final CountDownLatch countDownLatch = new CountDownLatch(5);
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();

        cb.group(serverGroup)
                .channel(LocalChannel.class)
                .option(ChannelOption.AUTO_READ, autoRead)
                .option(ChannelOption.MAX_MESSAGES_PER_READ, 1)
                .handler(new ChannelReadHandler(countDownLatch, autoRead));
        sb.group(clientGroup)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInboundHandler() {
                    @Override
                    public void channelActive(final ChannelHandlerContext ctx) {
                        for (int i = 0; i < 10; i++) {
                            ctx.write(i);
                        }
                        ctx.flush();
                    }
                });

        Channel sc = null;
        Channel cc = null;
        try {
            // Start server
            sc = sb.bind(TEST_ADDRESS).get();
            cc = cb.connect(TEST_ADDRESS).get();

            assertTrue(countDownLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for countDownLatch");
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testServerMaxMessagesPerReadRespectedWithAutoReadSharedGroup() throws Exception {
        testServerMaxMessagesPerReadRespected(sharedGroup, sharedGroup, true);
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testServerMaxMessagesPerReadRespectedWithoutAutoReadSharedGroup() throws Exception {
        testServerMaxMessagesPerReadRespected(sharedGroup, sharedGroup, false);
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testServerMaxMessagesPerReadRespectedWithAutoReadDifferentGroup() throws Exception {
        testServerMaxMessagesPerReadRespected(group1, group2, true);
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testServerMaxMessagesPerReadRespectedWithoutAutoReadDifferentGroup() throws Exception {
        testServerMaxMessagesPerReadRespected(group1, group2, false);
    }

    private void testServerMaxMessagesPerReadRespected(
            EventLoopGroup serverGroup, EventLoopGroup clientGroup, final boolean autoRead) throws Exception {
        final CountDownLatch countDownLatch = new CountDownLatch(5);
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();

        cb.group(serverGroup)
                .channel(LocalChannel.class)
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        // NOOP
                    }
                });

        sb.group(clientGroup)
                .channel(LocalServerChannel.class)
                .option(ChannelOption.AUTO_READ, autoRead)
                .option(ChannelOption.MAX_MESSAGES_PER_READ, 1)
                .handler(new ChannelReadHandler(countDownLatch, autoRead))
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        // NOOP
                    }
                });

        Channel sc = null;
        Channel cc = null;
        try {
            // Start server
            sc = sb.bind(TEST_ADDRESS).get();
            for (int i = 0; i < 5; i++) {
                try {
                    cc = cb.connect(TEST_ADDRESS).get();
                } finally {
                    closeChannel(cc);
                }
            }

            assertTrue(countDownLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for countDownLatch");
        } finally {
            closeChannel(sc);
        }
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testServerMaxMessagesPerReadRespectedWithQueuedConnections() throws Exception {
        testServerMaxMessagesPerRead(null);
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testServerMaxMessagesPerReadRespectedWithUserRecvByteBufAllocator() throws Exception {
        testServerMaxMessagesPerRead(new AdaptiveRecvByteBufAllocator());
    }

    private void testServerMaxMessagesPerRead(RecvByteBufAllocator allocator) throws Exception {
        final int maxMessagesPerRead = 2;
        final int connections = 5;
        final CountDownLatch queuedConnections = new CountDownLatch(connections);
        final BlockingQueue<Integer> messagesPerReadComplete = new LinkedBlockingQueue<Integer>();
        final List<Future<Channel>> connectFutures = new ArrayList<>();

        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();

        cb.group(sharedGroup)
                .channel(LocalChannel.class)
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        // NOOP
                    }
                });

        if (allocator != null) {
            // Set before MAX_MESSAGES_PER_READ, which is applied to the allocator.
            sb.option(ChannelOption.RCVBUF_ALLOCATOR, allocator);
        }
        sb.group(sharedGroup)
                .channelFactory((e, g) -> new LocalServerChannel(e, g) {
                    @Override
                    protected LocalChannel newLocalChannel(LocalChannel peer) {
                        LocalChannel child = super.newLocalChannel(peer);
                        queuedConnections.countDown();
                        return child;
                    }
                })
                .option(ChannelOption.AUTO_READ, false)
                .option(ChannelOption.MAX_MESSAGES_PER_READ, maxMessagesPerRead)
                .handler(new ChannelInboundHandler() {
                    private int messagesRead;

                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        messagesRead++;
                        ctx.fireChannelRead(msg);
                    }

                    @Override
                    public void channelReadComplete(ChannelHandlerContext ctx) {
                        messagesPerReadComplete.add(messagesRead);
                        messagesRead = 0;
                        ctx.fireChannelReadComplete();
                    }
                })
                .childHandler(new ChannelInitializer<>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        // NOOP
                    }
                });

        Channel sc = null;
        try {
            sc = sb.bind(TEST_ADDRESS).get();
            for (int i = 0; i < connections; i++) {
                connectFutures.add(cb.connect(TEST_ADDRESS));
            }

            assertTrue(queuedConnections.await(5, SECONDS));

            sc.config().setAutoRead(true);
            assertEquals(maxMessagesPerRead, messagesPerReadComplete.take());
            assertEquals(maxMessagesPerRead, messagesPerReadComplete.take());
            assertEquals(connections - 2 * maxMessagesPerRead, messagesPerReadComplete.take());
            for (Future<Channel> connectFuture : connectFutures) {
                connectFuture.sync();
            }
        } finally {
            for (Future<Channel> connectFuture : connectFutures) {
                closeChannel(connectFuture.get());
            }
            closeChannel(sc);
        }
    }

    @Test
    public void testConnectFailsWhenServerClosedWithQueuedConnection() throws Exception {
        BlockingQueue<LocalChannel> accepted = new LinkedBlockingQueue<>();
        Channel sc = bindServerWithAutoReadDisabled(accepted);
        Channel cc = null;
        try {
            cc = registerChannel();
            Future<Void> cf = cc.connect(TEST_ADDRESS);
            assertNotNull(accepted.poll(5, SECONDS));

            // The connection is queued but was not accepted yet.
            sc.close().sync();

            assertTrue(cf.await(5, SECONDS));
            assertInstanceOf(ConnectException.class, cf.cause());
            // The connect promise is failed before the channel is closed (as for any refused connection), and
            // await() may return before the close, so wait for it.
            assertTrue(cc.closeFuture().await(5, SECONDS));
            assertFalse(cc.isOpen());
            assertTrue(cc.close().await().isSuccess());
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    public void testClientCloseAfterServerClosedWithQueuedConnection() throws Exception {
        BlockingQueue<LocalChannel> accepted = new LinkedBlockingQueue<>();
        Channel sc = bindServerWithAutoReadDisabled(accepted);
        Channel cc = null;
        try {
            cc = registerChannel();
            Future<Void> cf = cc.connect(TEST_ADDRESS);
            assertNotNull(accepted.poll(5, SECONDS));

            // Close the server and then the client in one event loop task, so the client is closed before it
            // learns that the queued connection was closed: closing the server only schedules that notification on
            // the client's event loop. Calling both from this thread would let the event loop run the server's
            // close, and so the notification, before the client's close is submitted.
            Channel client = cc;
            Future<Void> closeFuture = sc.executor().submit(() -> {
                sc.close();
                return client.close();
            }).get(5, SECONDS);

            assertTrue(closeFuture.await(5, SECONDS));
            assertTrue(closeFuture.isSuccess(), () -> String.valueOf(closeFuture.cause()));
            assertTrue(cf.isDone());
            assertInstanceOf(ClosedChannelException.class, cf.cause());
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    @Timeout(30)
    public void testPeerWriteAndCloseWhileWriteInProgressDeliversData() throws Exception {
        final CountDownLatch writeListenerEntered = new CountDownLatch(1);
        final CountDownLatch releaseWriteListener = new CountDownLatch(1);
        final CountDownLatch dataReceived = new CountDownLatch(1);
        final CountDownLatch clientInactive = new CountDownLatch(1);
        final AtomicReference<Boolean> receivedBeforeInactive = new AtomicReference<>();
        final BlockingQueue<LocalChannel> accepted = new LinkedBlockingQueue<>();

        ServerBootstrap sb = new ServerBootstrap()
                .group(group1, group2)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                        accepted.add(ch);
                    }
                });
        Bootstrap cb = new Bootstrap()
                .group(group1)
                .channel(LocalChannel.class)
                .handler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) {
                        ch.pipeline().addLast(new ChannelInboundHandler() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                ReferenceCountUtil.release(msg);
                                dataReceived.countDown();
                            }

                            @Override
                            public void channelInactive(ChannelHandlerContext ctx) {
                                receivedBeforeInactive.set(dataReceived.getCount() == 0);
                                clientInactive.countDown();
                            }
                        });
                    }
                });

        Channel sc = null;
        Channel cc = null;
        try {
            sc = sb.bind(TEST_ADDRESS).get();
            cc = cb.connect(TEST_ADDRESS).get();
            final LocalChannel child = accepted.poll(5, SECONDS);
            assertNotNull(child);
            while (!child.isActive()) {
                Thread.sleep(10);
            }

            // Block the client inside doWrite(...) (the promise listener is run while writeInProgress is true) so
            // that the peer sees the client as writing.
            cc.writeAndFlush(Unpooled.wrappedBuffer(new byte[] { 'X' })).addListener(f -> {
                writeListenerEntered.countDown();
                try {
                    releaseWriteListener.await();
                } catch (InterruptedException ignore) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(writeListenerEntered.await(5, SECONDS));

            // Write and close from the peer while the client is still writing, then unblock the client.
            child.executor().submit(() -> {
                child.writeAndFlush(Unpooled.wrappedBuffer(new byte[] { 'P' }));
                child.close();
            }).sync();
            releaseWriteListener.countDown();

            assertTrue(clientInactive.await(5, SECONDS));
            assertEquals(Boolean.TRUE, receivedBeforeInactive.get(),
                    "Data written by the peer before it closed must not be dropped");
        } finally {
            releaseWriteListener.countDown();
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    @Timeout(30)
    public void testPeerWritesMoreThanOneReadAndClosesDeliversAllData() throws Exception {
        testPeerWritesMoreThanOneReadAndClosesDeliversAllData(group1, group2);
    }

    @Test
    @Timeout(30)
    public void testPeerWritesMoreThanOneReadAndClosesDeliversAllDataSameEventLoop() throws Exception {
        testPeerWritesMoreThanOneReadAndClosesDeliversAllData(group1, group1);
    }

    private static void testPeerWritesMoreThanOneReadAndClosesDeliversAllData(
            EventLoopGroup serverGroup, EventLoopGroup clientGroup) throws Exception {
        final int messages = 100;
        final BlockingQueue<Integer> receivedBeforeInactive = new LinkedBlockingQueue<>();
        final List<Object> received = new ArrayList<>();

        ServerBootstrap sb = new ServerBootstrap()
                .group(serverGroup)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInboundHandler() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        received.add(msg);
                    }

                    @Override
                    public void channelInactive(ChannelHandlerContext ctx) {
                        receivedBeforeInactive.add(received.size());
                    }
                });
        Bootstrap cb = new Bootstrap()
                .group(clientGroup)
                .channel(LocalChannel.class)
                .handler(new ChannelInboundHandler() { });

        Channel sc = null;
        final Channel cc;
        try {
            sc = sb.bind(TEST_ADDRESS).get();
            cc = cb.connect(TEST_ADDRESS).get();
            // Write more messages than the peer reads in one go and close right away.
            cc.executor().submit(new Runnable() {
                @Override
                public void run() {
                    for (int i = 0; i < messages; i++) {
                        cc.write(i);
                    }
                    cc.flush();
                    cc.close();
                }
            }).sync();

            Integer count = receivedBeforeInactive.poll(10, SECONDS);
            assertNotNull(count);
            assertEquals(messages, count.intValue(),
                    "Data written by the peer before it closed must not be dropped");
            for (int i = 0; i < messages; i++) {
                assertEquals(i, received.get(i));
            }
        } finally {
            closeChannel(sc);
        }
    }

    @Test
    @Timeout(30)
    public void testPeerWritesAndClosesDeliversAllBufferedDataWithAutoReadOff() throws Exception {
        final int messages = 100;
        final BlockingQueue<Integer> receivedBeforeInactive = new LinkedBlockingQueue<>();
        final List<Integer> received = new ArrayList<>();

        // The accepted channel never calls read(). Like the epoll and kqueue transports when they see the peer's
        // FIN, it gets the data that is still buffered before it becomes inactive.
        ServerBootstrap sb = new ServerBootstrap()
                .group(group1, group2)
                .channel(LocalServerChannel.class)
                .childOption(ChannelOption.AUTO_READ, false)
                .childHandler(new ChannelInboundHandler() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        ByteBuf buf = (ByteBuf) msg;
                        try {
                            while (buf.isReadable()) {
                                received.add((int) buf.readByte());
                            }
                        } finally {
                            buf.release();
                        }
                    }

                    @Override
                    public void channelInactive(ChannelHandlerContext ctx) {
                        receivedBeforeInactive.add(received.size());
                    }
                });
        Bootstrap cb = new Bootstrap()
                .group(group1)
                .channel(LocalChannel.class)
                .handler(new ChannelInboundHandler() { });

        Channel sc = null;
        final Channel cc;
        try {
            sc = sb.bind(TEST_ADDRESS).get();
            cc = cb.connect(TEST_ADDRESS).get();
            cc.executor().submit(new Runnable() {
                @Override
                public void run() {
                    for (int i = 0; i < messages; i++) {
                        cc.write(Unpooled.directBuffer(1).writeByte(i));
                    }
                    cc.flush();
                    cc.close();
                }
            }).sync();

            Integer count = receivedBeforeInactive.poll(10, SECONDS);
            assertNotNull(count);
            assertEquals(messages, count.intValue(),
                    "Data written by the peer before it closed must not be dropped");
            for (int i = 0; i < messages; i++) {
                assertEquals(i, received.get(i));
            }
        } finally {
            closeChannel(sc);
        }
    }

    @Test
    public void testClientCloseWhileConnectionIsQueued() throws Exception {
        BlockingQueue<LocalChannel> accepted = new LinkedBlockingQueue<>();
        Channel sc = bindServerWithAutoReadDisabled(accepted);
        Channel cc = null;
        try {
            cc = registerChannel();
            Future<Void> cf = cc.connect(TEST_ADDRESS);
            LocalChannel child = accepted.poll(5, SECONDS);
            assertNotNull(child);

            assertTrue(cc.close().await().isSuccess());
            assertInstanceOf(ClosedChannelException.class, cf.cause());

            // Accepting the queued connection now must not reopen or activate the client, and the accepted
            // channel must be closed.
            sc.config().setAutoRead(true);
            assertTrue(child.closeFuture().await(5, SECONDS));
            assertFalse(child.isActive());
            assertFalse(cc.isOpen());
            assertFalse(cc.isActive());
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    public void testConnectFailsWhenServerClosesBeforeConnectionArrives() throws Exception {
        CountDownLatch arrived = new CountDownLatch(1);
        Channel sc = new ServerBootstrap()
                .group(group2)
                .channelFactory((loop, childLoop) -> new LocalServerChannel(loop, childLoop) {
                    @Override
                    protected LocalChannel newLocalChannel(LocalChannel peer) {
                        arrived.countDown();
                        return super.newLocalChannel(peer);
                    }
                })
                .childHandler(new TestHandler())
                .bind(TEST_ADDRESS).get();
        CountDownLatch release = new CountDownLatch(1);
        Channel cc = null;

        try {
            // Block the server's event loop, so the close below is queued and the server stays in the registry.
            sc.executor().execute(() -> {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            Future<Void> closeFuture = sc.close();
            cc = registerChannel();
            Future<Void> cf = cc.connect(TEST_ADDRESS);
            // Wait until the client found the server and handed the connection to the server's event loop, behind
            // the close.
            assertTrue(arrived.await(5, SECONDS));
            cc.executor().submit(() -> { }).sync();
            release.countDown();
            closeFuture.sync();

            assertTrue(cf.await(5, SECONDS));
            assertInstanceOf(ConnectException.class, cf.cause());
            assertTrue(cc.close().await().isSuccess());
        } finally {
            release.countDown();
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    public void testConnectFailsWhenAcceptedChannelCannotBeRegistered() throws Exception {
        // The child group is terminated, so registering the accepted channel fails. This logs a WARN
        // ("Force-closing a channel whose registration task was not accepted by an event loop") and an ERROR
        // (a listener notification that cannot be submitted to the terminated event loop). Both are expected.
        EventLoopGroup childGroup = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
        childGroup.shutdownGracefully(0, 0, SECONDS).sync();
        Channel sc = new ServerBootstrap()
                .group(sharedGroup, childGroup)
                .channel(LocalServerChannel.class)
                .childHandler(new TestHandler())
                .bind(TEST_ADDRESS).get();
        Channel cc = null;
        try {
            cc = registerChannel();
            Future<Void> cf = cc.connect(TEST_ADDRESS);

            assertTrue(cf.await(5, SECONDS));
            assertInstanceOf(ConnectException.class, cf.cause());
            assertTrue(cc.closeFuture().await(5, SECONDS));
            assertFalse(cc.isOpen());
            assertTrue(cc.close().await().isSuccess());
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    // Client and server share the single event loop of sharedGroup, so the connection is queued by the time
    // newLocalChannel(...) returns.
    private static Channel bindServerWithAutoReadDisabled(BlockingQueue<LocalChannel> accepted)
        throws InterruptedException, ExecutionException {
        return new ServerBootstrap()
                .group(sharedGroup)
                .channelFactory((loop, childLoop) -> new LocalServerChannel(loop, childLoop) {
                    @Override
                    protected LocalChannel newLocalChannel(LocalChannel peer) {
                        LocalChannel child = super.newLocalChannel(peer);
                        accepted.add(child);
                        return child;
                    }
                })
                .option(ChannelOption.AUTO_READ, false)
                .childHandler(new TestHandler())
                .bind(TEST_ADDRESS).get();
    }

    private static Channel registerChannel() throws InterruptedException, ExecutionException {
        return new Bootstrap()
                .group(sharedGroup)
                .channel(LocalChannel.class)
                .handler(new TestHandler())
                .register().get();
    }

    private static final class ChannelReadHandler implements ChannelInboundHandler {

        private final CountDownLatch latch;
        private final boolean autoRead;
        private int read;

        ChannelReadHandler(CountDownLatch latch, boolean autoRead) {
            this.latch = latch;
            this.autoRead = autoRead;
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            if (!autoRead) {
                ctx.read();
            }
            ctx.fireChannelActive();
        }

        @Override
        public void channelRead(final ChannelHandlerContext ctx, Object msg) {
            assertEquals(0, read);
            read++;
            ctx.fireChannelRead(msg);
        }

        @Override
        public void channelReadComplete(final ChannelHandlerContext ctx) {
            assertEquals(1, read);
            latch.countDown();
            if (latch.getCount() > 0) {
                if (!autoRead) {
                    // The read will be scheduled 100ms in the future to ensure we not receive any
                    // channelRead calls in the meantime.
                    ctx.executor().schedule(new Runnable() {
                        @Override
                        public void run() {
                            read = 0;
                            ctx.read();
                        }
                    }, 100, TimeUnit.MILLISECONDS);
                } else {
                    read = 0;
                }
            } else {
                read = 0;
            }
            ctx.fireChannelReadComplete();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.fireExceptionCaught(cause);
            ctx.close();
        }
    }

    @Test
    public void testReadCompleteCalledOnHandle() throws Exception {
        Bootstrap cb = new Bootstrap();
        ServerBootstrap sb = new ServerBootstrap();

        cb.group(sharedGroup)
                .channel(LocalChannel.class)
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        // NOOP
                    }
                });

        CountDownLatch serverLatch = new CountDownLatch(1);
        CountDownLatch childLatch = new CountDownLatch(1);

        sb.group(sharedGroup)
                .channel(LocalServerChannel.class)
                .option(ChannelOption.RECVBUF_ALLOCATOR, new ReadCompleteRecvAllocator(serverLatch))
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        // NOOP
                    }
                })
                .childOption(ChannelOption.RECVBUF_ALLOCATOR, new ReadCompleteRecvAllocator(childLatch));

        Channel sc = null;
        Channel cc = null;
        try {
            // Start server
            sc = sb.bind(TEST_ADDRESS).get();
            try {
                cc = cb.connect(TEST_ADDRESS).get();
                cc.writeAndFlush("msg").sync();
            } finally {
                closeChannel(cc);
            }

            assertTrue(serverLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for serverLatch");
            assertTrue(childLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for childLatch");
        } finally {
            closeChannel(sc);
        }
    }

    private static final class ReadCompleteRecvAllocator extends DefaultMaxMessagesRecvByteBufAllocator {
        private final CountDownLatch latch;
        ReadCompleteRecvAllocator(CountDownLatch latch) {
            this.latch = latch;
        }

        @Override
        public Handle newHandle() {
            return new MaxMessageHandle() {
                @Override
                public int guess() {
                    return 128;
                }

                @Override
                public void readComplete() {
                    super.readComplete();
                    latch.countDown();
                }
            };
        }
    }
}
