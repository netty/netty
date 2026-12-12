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
package io.netty.testsuite.transport.socket;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.FixedRecvByteBufAllocator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SocketRecvByteBufAllocatorChangeTest extends AbstractSocketTest {

    @Test
    public void testAllocatorChangedAfterFirstReadIsUsed(TestInfo testInfo) throws Throwable {
        run(testInfo, this::testAllocatorChangedAfterFirstReadIsUsed);
    }

    private void testAllocatorChangedAfterFirstReadIsUsed(ServerBootstrap sb, Bootstrap cb) throws Throwable {
        final CountDownLatch firstReadComplete = new CountDownLatch(1);
        // Readable bytes of each buffer read after the RecvByteBufAllocator was changed.
        final BlockingQueue<Integer> readSizes = new LinkedBlockingQueue<Integer>();
        Channel serverChannel = null;
        Channel clientChannel = null;
        try {
            sb.childOption(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(2048))
                    .childHandler(new ChannelInboundHandlerAdapter() {
                        private boolean changed;

                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            ByteBuf buf = (ByteBuf) msg;
                            if (changed) {
                                readSizes.add(buf.readableBytes());
                            } else {
                                ctx.channel().config().setRecvByteBufAllocator(new FixedRecvByteBufAllocator(64));
                                changed = true;
                            }
                            buf.release();
                        }

                        @Override
                        public void channelReadComplete(ChannelHandlerContext ctx) {
                            if (changed) {
                                firstReadComplete.countDown();
                            }
                        }
                    });
            cb.handler(new ChannelInboundHandlerAdapter());

            serverChannel = sb.bind().sync().channel();
            clientChannel = cb.connect(serverChannel.localAddress()).sync().channel();

            clientChannel.writeAndFlush(clientChannel.alloc().buffer().writeZero(1)).sync();
            assertTrue(firstReadComplete.await(5, TimeUnit.SECONDS));

            clientChannel.writeAndFlush(clientChannel.alloc().buffer().writeZero(512)).sync();
            int total = 0;
            while (total < 512) {
                Integer size = readSizes.poll(5, TimeUnit.SECONDS);
                assertNotNull(size);
                assertTrue(size <= 64, "read " + size + " bytes with a FixedRecvByteBufAllocator(64)");
                total += size;
            }
            assertEquals(512, total);
        } finally {
            if (clientChannel != null) {
                clientChannel.close().sync();
            }
            if (serverChannel != null) {
                serverChannel.close().sync();
            }
        }
    }
}
