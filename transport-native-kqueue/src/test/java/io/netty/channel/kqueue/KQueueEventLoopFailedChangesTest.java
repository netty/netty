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

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.DefaultSelectStrategyFactory;
import io.netty.channel.EventLoop;
import io.netty.util.concurrent.DefaultThreadFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

public class KQueueEventLoopFailedChangesTest {

    @BeforeEach
    public void setUp() {
        KQueue.ensureAvailability();
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @SuppressWarnings("deprecation")
    public void testMoreFailedChangesThanEventListCapacity() throws Exception {
        // Use a small eventlist that is not allowed to grow on its own.
        final int maxEvents = 2;
        int failingChanges = maxEvents * 8;
        KQueueEventLoopGroup group = new KQueueEventLoopGroup(1,
                new DefaultThreadFactory("testMoreFailedChangesThanEventListCapacity"), maxEvents,
                DefaultSelectStrategyFactory.INSTANCE);
        try {
            EventLoop loop = group.next();

            Channel server = new ServerBootstrap().group(group).channel(KQueueServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            // NOOP
                        }
                    }).bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).syncUninterruptibly()
                    .channel();

            final List<KQueueSocketChannel> failing = new ArrayList<KQueueSocketChannel>();
            for (int i = 0; i < failingChanges; i++) {
                KQueueSocketChannel channel = new KQueueSocketChannel();
                group.register(channel).syncUninterruptibly();
                failing.add(channel);
            }

            // Submit all changes from within the EventLoop so they end up in the same kevent(...) call.
            loop.submit(new Runnable() {
                @Override
                public void run() {
                    for (KQueueSocketChannel channel : failing) {
                        // There was never a read filter added for this fd, so deleting it fails with ENOENT.
                        channel.registration.evSet(Native.EVFILT_READ, Native.EV_DELETE_DISABLE, 0, 0);
                    }
                }
            }).syncUninterruptibly();

            // If the EventLoop got stuck it will never be able to complete the connect.
            ChannelFuture connectFuture = new Bootstrap().group(group).channel(KQueueSocketChannel.class)
                    .handler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            // NOOP
                        }
                    }).connect(server.localAddress());
            assertTrue(connectFuture.await(10, TimeUnit.SECONDS));
            assertTrue(connectFuture.isSuccess());

            connectFuture.channel().close().syncUninterruptibly();
            for (KQueueSocketChannel channel : failing) {
                channel.close().syncUninterruptibly();
            }
            server.close().syncUninterruptibly();
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
