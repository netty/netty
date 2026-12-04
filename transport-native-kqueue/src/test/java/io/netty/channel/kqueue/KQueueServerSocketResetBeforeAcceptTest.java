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
package io.netty.channel.kqueue;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A connection that is reset by the peer before it is accepted must not surface as an exception on the server
 * channel (which makes {@code ServerBootstrapAcceptor} stop accepting for a second) and must not leak the fd.
 */
public class KQueueServerSocketResetBeforeAcceptTest {

    @Test
    @Timeout(30)
    public void resetBeforeAcceptDoesNotFailServerChannel() throws Exception {
        final int resets = 10;
        EventLoopGroup group = new KQueueEventLoopGroup(1);
        try {
            final AtomicInteger serverExceptions = new AtomicInteger();
            final CountDownLatch childrenClosed = new CountDownLatch(resets);
            final CountDownLatch echoed = new CountDownLatch(1);
            Channel server = new ServerBootstrap()
                    .group(group)
                    .channel(KQueueServerSocketChannel.class)
                    // Added before ServerBootstrapAcceptor: observes the exception and forwards it.
                    .handler(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                            serverExceptions.incrementAndGet();
                            ctx.fireExceptionCaught(cause);
                        }
                    })
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                    echoed.countDown();
                                    ctx.close();
                                }

                                @Override
                                public void channelInactive(ChannelHandlerContext ctx) {
                                    childrenClosed.countDown();
                                }
                            });
                        }
                    })
                    .bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).sync().channel();
            int port = ((InetSocketAddress) server.localAddress()).getPort();

            // Block the event loop so that all the connections are reset before the server gets to accept them.
            final CountDownLatch release = new CountDownLatch(1);
            server.eventLoop().execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        release.await();
                    } catch (InterruptedException ignore) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            for (int i = 0; i < resets; i++) {
                Socket s = new Socket();
                try {
                    s.setSoLinger(true, 0); // close() sends an RST
                    s.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
                } finally {
                    s.close();
                }
            }
            release.countDown();

            // Every reset connection must end up as a child channel that is closed after noticing the reset.
            assertThat(childrenClosed.await(20, TimeUnit.SECONDS)).isTrue();
            assertThat(serverExceptions.get()).isZero();

            // And a well behaved client is served without having to wait for accepting to be re-enabled.
            Socket client = new Socket();
            try {
                client.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
                client.getOutputStream().write(1);
                client.getOutputStream().flush();
                assertThat(echoed.await(500, TimeUnit.MILLISECONDS)).isTrue();
            } finally {
                client.close();
            }
            server.close().sync();
        } finally {
            group.shutdownGracefully();
        }
    }
}
