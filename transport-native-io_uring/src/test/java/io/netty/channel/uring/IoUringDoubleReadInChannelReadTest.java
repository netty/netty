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
package io.netty.channel.uring;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Calling {@code read()} more than once while a read completion is handled must not make the channel read again
 * once the user stops calling {@code read()}.
 */
@Timeout(value = 1, unit = TimeUnit.MINUTES)
public class IoUringDoubleReadInChannelReadTest {

    @BeforeAll
    public static void loadJNI() {
        assumeTrue(IoUring.isAvailable());
    }

    @Test
    public void testNoReadWithoutReadRequest() throws Exception {
        MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1, IoUringIoHandler.newFactory());
        BlockingQueue<Integer> received = new LinkedBlockingQueue<>();
        AtomicBoolean requestRead = new AtomicBoolean(true);
        Channel server = null;
        try {
            server = new ServerBootstrap()
                    .group(group)
                    .channel(IoUringServerSocketChannel.class)
                    .childOption(ChannelOption.AUTO_READ, false)
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelActive(ChannelHandlerContext ctx) {
                                    ctx.read();
                                }

                                @Override
                                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                    ByteBuf buf = (ByteBuf) msg;
                                    int value = buf.readUnsignedByte();
                                    buf.release();
                                    if (requestRead.get()) {
                                        // Request the read twice, the second call must be a no-op.
                                        ctx.read();
                                        ctx.read();
                                    }
                                    received.add(value);
                                }
                            });
                        }
                    })
                    .bind(0).sync().channel();

            InetSocketAddress address = (InetSocketAddress) server.localAddress();
            try (Socket sock = new Socket(address.getAddress(), address.getPort())) {
                OutputStream out = sock.getOutputStream();

                out.write(1);
                out.flush();
                assertEquals(1, received.poll(10, TimeUnit.SECONDS));

                // The read that was requested above is pending now, let it complete without asking for more.
                requestRead.set(false);
                out.write(2);
                out.flush();
                assertEquals(2, received.poll(10, TimeUnit.SECONDS));

                // The user did not call read(), so this must not be read.
                out.write(3);
                out.flush();
                assertNull(received.poll(500, TimeUnit.MILLISECONDS));
            }
        } finally {
            if (server != null) {
                server.close().syncUninterruptibly();
            }
            group.shutdownGracefully().syncUninterruptibly();
        }
    }
}
