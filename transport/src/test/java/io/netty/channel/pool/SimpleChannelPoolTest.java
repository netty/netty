/*
 * Copyright 2015 The Netty Project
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
package io.netty.channel.pool;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.netty.channel.pool.ChannelPoolTestUtils.getLocalAddrId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SimpleChannelPoolTest {
    @Test
    public void testAcquire() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(LocalIoHandler.newFactory());
        LocalAddress addr = new LocalAddress(getLocalAddrId());
        Bootstrap cb = new Bootstrap();
        cb.remoteAddress(addr);
        cb.group(group)
          .channel(LocalChannel.class);

        ServerBootstrap sb = new ServerBootstrap();
        sb.group(group)
          .channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
              @Override
              public void initChannel(LocalChannel ch) throws Exception {
                  ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
              }
          });

        // Start server
        Channel sc = sb.bind(addr).sync().channel();
        CountingChannelPoolHandler handler = new CountingChannelPoolHandler();

        final ChannelPool pool = new SimpleChannelPool(cb, handler);

        Channel channel = pool.acquire().sync().getNow();

        pool.release(channel).syncUninterruptibly();

        final Channel channel2 = pool.acquire().sync().getNow();
        assertSame(channel, channel2);
        assertEquals(1, handler.channelCount());
        pool.release(channel2).syncUninterruptibly();

        // Should fail on multiple release calls.
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                pool.release(channel2).syncUninterruptibly();
            }
        });
        assertFalse(channel.isActive());

        assertEquals(2, handler.acquiredCount());
        assertEquals(2, handler.releasedCount());

        sc.close().sync();
        pool.close();
        group.shutdownGracefully();
    }

    @Test
    public void testBoundedChannelPoolSegment() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(LocalIoHandler.newFactory());
        LocalAddress addr = new LocalAddress(getLocalAddrId());
        Bootstrap cb = new Bootstrap();
        cb.remoteAddress(addr);
        cb.group(group)
          .channel(LocalChannel.class);

        ServerBootstrap sb = new ServerBootstrap();
        sb.group(group)
          .channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
              @Override
              public void initChannel(LocalChannel ch) throws Exception {
                  ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
              }
          });

        // Start server
        Channel sc = sb.bind(addr).sync().channel();
        CountingChannelPoolHandler handler = new CountingChannelPoolHandler();

        final ChannelPool pool = new SimpleChannelPool(cb, handler, ChannelHealthChecker.ACTIVE) {
            private final Queue<Channel> queue = new LinkedBlockingQueue<Channel>(1);

            @Override
            protected Channel pollChannel() {
                return queue.poll();
            }

            @Override
            protected boolean offerChannel(Channel ch) {
                return queue.offer(ch);
            }
        };

        Channel channel = pool.acquire().sync().getNow();
        final Channel channel2 = pool.acquire().sync().getNow();

        pool.release(channel).syncUninterruptibly().getNow();
        assertThrows(IllegalStateException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                pool.release(channel2).syncUninterruptibly();
            }
        });
        channel2.close().sync();

        assertEquals(2, handler.channelCount());
        assertEquals(2, handler.acquiredCount());
        assertEquals(1, handler.releasedCount());
        sc.close().sync();
        channel.close().sync();
        channel2.close().sync();
        pool.close();
        group.shutdownGracefully();
    }

    /**
     * Tests that if channel was unhealthy it is not offered back to the pool.
     *
     * @throws Exception
     */
    @Test
    public void testUnhealthyChannelIsNotOffered() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(LocalIoHandler.newFactory());
        LocalAddress addr = new LocalAddress(getLocalAddrId());
        Bootstrap cb = new Bootstrap();
        cb.remoteAddress(addr);
        cb.group(group)
          .channel(LocalChannel.class);

        ServerBootstrap sb = new ServerBootstrap();
        sb.group(group)
          .channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
              @Override
              public void initChannel(LocalChannel ch) throws Exception {
                  ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
              }
          });

        // Start server
        Channel sc = sb.bind(addr).syncUninterruptibly().channel();
        ChannelPoolHandler handler = new CountingChannelPoolHandler();
        ChannelPool pool = new SimpleChannelPool(cb, handler);
        Channel channel1 = pool.acquire().syncUninterruptibly().getNow();
        pool.release(channel1).syncUninterruptibly();
        Channel channel2 = pool.acquire().syncUninterruptibly().getNow();
        //first check that when returned healthy then it actually offered back to the pool.
        assertSame(channel1, channel2);

        channel1.close().syncUninterruptibly();

        pool.release(channel1).syncUninterruptibly();
        Channel channel3 = pool.acquire().syncUninterruptibly().getNow();
        //channel1 was not healthy anymore so it should not get acquired anymore.
        assertNotSame(channel1, channel3);
        sc.close().syncUninterruptibly();
        channel3.close().syncUninterruptibly();
        pool.close();
        group.shutdownGracefully();
    }

    @Test
    public void testActiveUnhealthyChannelIsClosedOnRelease() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(LocalIoHandler.newFactory());
        LocalAddress addr = new LocalAddress(getLocalAddrId());
        ServerBootstrap sb = new ServerBootstrap()
                .group(group)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInboundHandlerAdapter());
        Channel sc = sb.bind(addr).syncUninterruptibly().channel();

        AtomicBoolean channelReleased = new AtomicBoolean();
        ChannelPoolHandler handler = new ChannelPoolHandler() {
            @Override
            public void channelReleased(Channel ch) {
                assertTrue(ch.isActive());
                channelReleased.set(true);
            }

            @Override
            public void channelAcquired(Channel ch) {
                // NOOP
            }

            @Override
            public void channelCreated(Channel ch) {
                // NOOP
            }
        };
        Bootstrap cb = new Bootstrap()
                .group(group)
                .channel(LocalChannel.class)
                .remoteAddress(addr);
        ChannelHealthChecker healthChecker = channel ->
                channel.eventLoop().newSucceededFuture(Boolean.FALSE);
        SimpleChannelPool pool = new SimpleChannelPool(cb, handler, healthChecker);
        Channel channel = null;
        try {
            channel = pool.acquire().syncUninterruptibly().getNow();
            assertTrue(channel.isActive());

            Future<Void> releaseFuture = pool.release(channel).syncUninterruptibly();

            assertTrue(releaseFuture.isSuccess());
            assertTrue(channelReleased.get());
            assertTrue(channel.closeFuture().awaitUninterruptibly(1, TimeUnit.SECONDS));
            assertFalse(channel.isActive());
        } finally {
            if (channel != null) {
                channel.close().syncUninterruptibly();
            }
            pool.close();
            sc.close().syncUninterruptibly();
            group.shutdownGracefully();
        }
    }

    /**
     * Tests that if channel was unhealthy it is was offered back to the pool because
     * it was requested not to validate channel health on release.
     *
     * @throws Exception
     */
    @Test
    public void testUnhealthyChannelIsOfferedWhenNoHealthCheckRequested() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(LocalIoHandler.newFactory());
        LocalAddress addr = new LocalAddress(getLocalAddrId());
        Bootstrap cb = new Bootstrap();
        cb.remoteAddress(addr);
        cb.group(group)
          .channel(LocalChannel.class);

        ServerBootstrap sb = new ServerBootstrap();
        sb.group(group)
          .channel(LocalServerChannel.class)
          .childHandler(new ChannelInitializer<LocalChannel>() {
              @Override
              public void initChannel(LocalChannel ch) throws Exception {
                  ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
              }
          });

        // Start server
        Channel sc = sb.bind(addr).syncUninterruptibly().channel();
        ChannelPoolHandler handler = new CountingChannelPoolHandler();
        ChannelPool pool = new SimpleChannelPool(cb, handler, ChannelHealthChecker.ACTIVE, false);
        Channel channel1 = pool.acquire().syncUninterruptibly().getNow();
        channel1.close().syncUninterruptibly();
        Future<Void> releaseFuture =
                pool.release(channel1, channel1.eventLoop().<Void>newPromise()).syncUninterruptibly();
        assertTrue(releaseFuture.isSuccess());

        Channel channel2 = pool.acquire().syncUninterruptibly().getNow();
        //verifying that in fact the channel2 is different that means is not pulled from the pool
        assertNotSame(channel1, channel2);
        sc.close().syncUninterruptibly();
        channel2.close().syncUninterruptibly();
        pool.close();
        group.shutdownGracefully();
    }

    @Test
    public void testBootstrap() {
        final SimpleChannelPool pool = new SimpleChannelPool(new Bootstrap(), new CountingChannelPoolHandler());

        try {
            // Checking for the actual bootstrap object doesn't make sense here, since the pool uses a copy with a
            // modified channel handler.
            assertNotNull(pool.bootstrap());
        } finally {
            pool.close();
        }
    }

    @Test
    public void testHandler() {
        final ChannelPoolHandler handler = new CountingChannelPoolHandler();
        final SimpleChannelPool pool = new SimpleChannelPool(new Bootstrap(), handler);

        try {
            assertSame(handler, pool.handler());
        } finally {
            pool.close();
        }
    }

    @Test
    public void testHealthChecker() {
        final ChannelHealthChecker healthChecker = ChannelHealthChecker.ACTIVE;
        final SimpleChannelPool pool = new SimpleChannelPool(
                new Bootstrap(),
                new CountingChannelPoolHandler(),
                healthChecker);

        try {
            assertSame(healthChecker, pool.healthChecker());
        } finally {
            pool.close();
        }
    }

    @Test
    public void testReleaseHealthCheck() {
        final SimpleChannelPool healthCheckOnReleasePool = new SimpleChannelPool(
                new Bootstrap(),
                new CountingChannelPoolHandler(),
                ChannelHealthChecker.ACTIVE,
                true);

        try {
            assertTrue(healthCheckOnReleasePool.releaseHealthCheck());
        } finally {
            healthCheckOnReleasePool.close();
        }

        final SimpleChannelPool noHealthCheckOnReleasePool = new SimpleChannelPool(
                new Bootstrap(),
                new CountingChannelPoolHandler(),
                ChannelHealthChecker.ACTIVE,
                false);

        try {
            assertFalse(noHealthCheckOnReleasePool.releaseHealthCheck());
        } finally {
            noHealthCheckOnReleasePool.close();
        }
    }

    @Test
    public void testCloseAsync() throws Exception {
        final LocalAddress addr = new LocalAddress(getLocalAddrId());
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(LocalIoHandler.newFactory());

        // Start server
        final ServerBootstrap sb = new ServerBootstrap()
                .group(group)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    protected void initChannel(LocalChannel ch) throws Exception {
                        ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    }
                });
        final Channel sc = sb.bind(addr).syncUninterruptibly().channel();

        // Create pool, acquire and return channels
        final Bootstrap bootstrap = new Bootstrap()
                .channel(LocalChannel.class).group(group).remoteAddress(addr);
        final SimpleChannelPool pool = new SimpleChannelPool(bootstrap, new CountingChannelPoolHandler());
        Channel ch1 = pool.acquire().syncUninterruptibly().getNow();
        Channel ch2 = pool.acquire().syncUninterruptibly().getNow();
        pool.release(ch1).get(1, TimeUnit.SECONDS);
        pool.release(ch2).get(1, TimeUnit.SECONDS);

        // Assert that returned channels are open before close
        assertTrue(ch1.isOpen());
        assertTrue(ch2.isOpen());

        // Close asynchronously with timeout
        pool.closeAsync().get(1, TimeUnit.SECONDS);

        // Assert channels were indeed closed
        assertFalse(ch1.isOpen());
        assertFalse(ch2.isOpen());

        sc.close().sync();
        pool.close();
        group.shutdownGracefully();
    }

    @Test
    public void testChannelAcquiredException() throws InterruptedException {
        final LocalAddress addr = new LocalAddress(getLocalAddrId());
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(LocalIoHandler.newFactory());

        // Start server
        final ServerBootstrap sb = new ServerBootstrap()
              .group(group)
              .channel(LocalServerChannel.class)
              .childHandler(new ChannelInitializer<LocalChannel>() {
                  @Override
                  protected void initChannel(LocalChannel ch) throws Exception {
                      ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                  }
              });
        final Channel sc = sb.bind(addr).syncUninterruptibly().channel();

        // Create pool, acquire and return channels
        final Bootstrap bootstrap = new Bootstrap()
              .channel(LocalChannel.class).group(group).remoteAddress(addr);
        final NullPointerException exception = new NullPointerException();
        final SimpleChannelPool pool = new SimpleChannelPool(bootstrap, new ChannelPoolHandler() {
            @Override
            public void channelReleased(Channel ch) {
            }
            @Override
            public void channelAcquired(Channel ch) {
                throw exception;
            }
            @Override
            public void channelCreated(Channel ch) {
            }
        });

        try {
            pool.acquire().sync();
        } catch (NullPointerException e) {
            assertSame(e, exception);
        }

        sc.close().sync();
        pool.close();
        group.shutdownGracefully();
    }

    @Test
    public void testAcquireCancelledDuringHealthCheckOffersChannelBack() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(LocalIoHandler.newFactory());
        LocalAddress addr = new LocalAddress(getLocalAddrId());
        Bootstrap cb = new Bootstrap()
                .group(group)
                .channel(LocalChannel.class)
                .remoteAddress(addr);
        ServerBootstrap sb = new ServerBootstrap()
                .group(group)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    public void initChannel(LocalChannel ch) throws Exception {
                        ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    }
                });
        Channel sc = sb.bind(addr).sync().channel();
        CountingChannelPoolHandler handler = new CountingChannelPoolHandler();

        // Hand out health checks that we complete ourselves, so the acquire Promise can be cancelled while the
        // health check of an already pooled Channel is still pending.
        final BlockingQueue<Promise<Boolean>> healthChecks = new LinkedBlockingQueue<Promise<Boolean>>();
        ChannelHealthChecker healthChecker = channel -> {
            Promise<Boolean> healthCheck = channel.eventLoop().newPromise();
            healthChecks.add(healthCheck);
            return healthCheck;
        };
        // Health checks on release are turned off, so releasing does not need a hand-completed health check as well.
        SimpleChannelPool pool = new SimpleChannelPool(cb, handler, healthChecker, false);

        Channel channel = null;
        try {
            // Nothing is pooled yet, so this connects a new Channel and does not run a health check at all.
            channel = pool.acquire().sync().getNow();
            pool.release(channel).sync();
            assertTrue(healthChecks.isEmpty());
            assertEquals(1, handler.acquiredCount());
            assertEquals(1, handler.releasedCount());

            // This acquire reuses the pooled Channel, so it has to pass the health check first.
            Promise<Channel> acquirePromise = group.next().newPromise();
            pool.acquire(acquirePromise);
            Promise<Boolean> healthCheck = healthChecks.poll(5, TimeUnit.SECONDS);
            assertNotNull(healthCheck);

            assertTrue(acquirePromise.cancel(false));
            healthCheck.setSuccess(Boolean.TRUE);

            // Let the health check listener run on the EventLoop of the Channel.
            channel.eventLoop().submit(() -> { }).sync();

            assertTrue(acquirePromise.isCancelled());
            assertEquals(2, handler.acquiredCount());
            assertEquals(2, handler.releasedCount());
            assertTrue(channel.isActive());

            // The Channel went back into the pool, so the next acquire hands out the very same Channel.
            Promise<Channel> secondAcquirePromise = group.next().newPromise();
            pool.acquire(secondAcquirePromise);
            Promise<Boolean> secondHealthCheck = healthChecks.poll(5, TimeUnit.SECONDS);
            assertNotNull(secondHealthCheck);
            secondHealthCheck.setSuccess(Boolean.TRUE);
            assertSame(channel, secondAcquirePromise.sync().getNow());
        } finally {
            if (channel != null) {
                channel.close().sync();
            }
            sc.close().sync();
            pool.close();
            group.shutdownGracefully();
        }
    }

    @Test
    public void testReleaseAfterCloseClosesChannel() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(LocalIoHandler.newFactory());
        LocalAddress addr = new LocalAddress(getLocalAddrId());
        Channel sc = startServer(group, addr);
        CountingChannelPoolHandler handler = new CountingChannelPoolHandler();
        SimpleChannelPool pool = new SimpleChannelPool(newBootstrap(group, addr), handler);
        try {
            Channel channel = pool.acquire().sync().getNow();
            pool.close();

            Future<Void> release = pool.release(channel).await();

            assertThat(release.cause()).isInstanceOf(IllegalStateException.class);
            assertThat(channel.closeFuture().await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(pool.pollChannel()).isNull();
            assertThat(handler.releasedCount()).isEqualTo(1);
        } finally {
            sc.close().sync();
            group.shutdownGracefully();
        }
    }

    @Test
    public void testAcquireAfterCloseFails() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(LocalIoHandler.newFactory());
        LocalAddress addr = new LocalAddress(getLocalAddrId());
        Channel sc = startServer(group, addr);
        CountingChannelPoolHandler handler = new CountingChannelPoolHandler();
        SimpleChannelPool pool = new SimpleChannelPool(newBootstrap(group, addr), handler);
        try {
            pool.close();

            Future<Channel> acquire = pool.acquire().await();

            assertThat(acquire.cause()).isInstanceOf(IllegalStateException.class);
            assertThat(handler.channelCount()).isZero();
        } finally {
            sc.close().sync();
            group.shutdownGracefully();
        }
    }

    @Test
    public void testConnectCompletingAfterCloseClosesChannel() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(LocalIoHandler.newFactory());
        LocalAddress addr = new LocalAddress(getLocalAddrId());
        Channel sc = startServer(group, addr);
        CountingChannelPoolHandler handler = new CountingChannelPoolHandler();
        final BlockingQueue<ChannelFuture> connects = new LinkedBlockingQueue<ChannelFuture>();
        final Promise<Void> connectGate = group.next().newPromise();
        SimpleChannelPool pool = new SimpleChannelPool(newBootstrap(group, addr), handler) {
            @Override
            protected ChannelFuture connectChannel(Bootstrap bs) {
                // Hold the connect result back until the test lets it through, so the pool can be closed while
                // the connect is still in progress.
                ChannelFuture connect = bs.connect();
                ChannelPromise delayed = connect.channel().newPromise();
                connectGate.addListener(gate -> connect.addListener(f -> {
                    if (f.isSuccess()) {
                        delayed.setSuccess();
                    } else {
                        delayed.setFailure(f.cause());
                    }
                }));
                connects.add(connect);
                return delayed;
            }
        };
        try {
            Future<Channel> acquire = pool.acquire();
            ChannelFuture connect = connects.poll(5, TimeUnit.SECONDS);
            assertThat(connect).isNotNull();
            pool.close();
            connectGate.setSuccess(null);

            assertThat(acquire.await().cause()).isInstanceOf(IllegalStateException.class);
            assertThat(connect.channel().closeFuture().await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(handler.acquiredCount()).isZero();
        } finally {
            sc.close().sync();
            group.shutdownGracefully();
        }
    }

    @Test
    public void testHealthCheckCompletingAfterCloseClosesChannel() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(LocalIoHandler.newFactory());
        LocalAddress addr = new LocalAddress(getLocalAddrId());
        Channel sc = startServer(group, addr);
        CountingChannelPoolHandler handler = new CountingChannelPoolHandler();
        final BlockingQueue<Promise<Boolean>> healthChecks = new LinkedBlockingQueue<Promise<Boolean>>();
        ChannelHealthChecker healthChecker = channel -> {
            Promise<Boolean> healthCheck = channel.eventLoop().newPromise();
            healthChecks.add(healthCheck);
            return healthCheck;
        };
        SimpleChannelPool pool = new SimpleChannelPool(newBootstrap(group, addr), handler, healthChecker, false);
        try {
            Channel channel = pool.acquire().sync().getNow();
            pool.release(channel).sync();

            // The pooled Channel is taken out of the pool for its health check, so close() can not see it.
            Future<Channel> acquire = pool.acquire();
            Promise<Boolean> healthCheck = healthChecks.poll(5, TimeUnit.SECONDS);
            assertThat(healthCheck).isNotNull();
            pool.close();
            healthCheck.setSuccess(Boolean.TRUE);

            assertThat(acquire.await().cause()).isInstanceOf(IllegalStateException.class);
            assertThat(channel.closeFuture().await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(handler.acquiredCount()).isEqualTo(1);
        } finally {
            sc.close().sync();
            group.shutdownGracefully();
        }
    }

    private static Channel startServer(EventLoopGroup group, LocalAddress addr) throws InterruptedException {
        return new ServerBootstrap()
                .group(group)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    public void initChannel(LocalChannel ch) {
                        ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                    }
                })
                .bind(addr).sync().channel();
    }

    private static Bootstrap newBootstrap(EventLoopGroup group, LocalAddress addr) {
        return new Bootstrap().group(group).channel(LocalChannel.class).remoteAddress(addr);
    }
}
