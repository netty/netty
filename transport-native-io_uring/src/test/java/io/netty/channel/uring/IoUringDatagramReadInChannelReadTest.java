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

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.SocketProtocolFamily;
import io.netty.util.NetUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@Timeout(value = 1, unit = TimeUnit.MINUTES)
public class IoUringDatagramReadInChannelReadTest {

    private static final int DATAGRAM_SIZE = 256;
    private static final int BATCH_SIZE = 4;

    @BeforeAll
    public static void loadJNI() {
        assumeTrue(IoUring.isAvailable());
    }

    /**
     * Reads are batched (one recvmsg per datagram slot) if {@link IoUringChannelOption#MAX_DATAGRAM_PAYLOAD_SIZE} is
     * set, and the batch always ends with at least one recvmsg that completes with EAGAIN. A read() issued from
     * channelRead(...) while the batch is handled must not be lost.
     */
    @ParameterizedTest
    @ValueSource(ints = { 1, BATCH_SIZE - 1, BATCH_SIZE })
    public void testReadInChannelRead(int queued) throws Exception {
        MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1, IoUringIoHandler.newFactory());
        BlockingQueue<Byte> received = new LinkedBlockingQueue<>();
        Channel channel = null;
        try (DatagramSocket sender = new DatagramSocket(new InetSocketAddress(NetUtil.LOCALHOST4, 0))) {
            channel = new Bootstrap()
                    .group(group)
                    .channelFactory(() -> new IoUringDatagramChannel(SocketProtocolFamily.INET))
                    .option(ChannelOption.AUTO_READ, false)
                    .option(ChannelOption.RECVBUF_ALLOCATOR,
                            new FixedRecvByteBufAllocator(BATCH_SIZE * DATAGRAM_SIZE))
                    .option(IoUringChannelOption.MAX_DATAGRAM_PAYLOAD_SIZE, DATAGRAM_SIZE)
                    .handler(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelRead(ChannelHandlerContext ctx, Object msg) {
                            ByteBuf content = ((DatagramPacket) msg).content();
                            byte value = content.readByte();
                            content.release();
                            ctx.read();
                            received.add(value);
                        }
                    })
                    .bind(new InetSocketAddress(NetUtil.LOCALHOST4, 0))
                    .sync()
                    .channel();
            InetSocketAddress address = (InetSocketAddress) channel.localAddress();

            // Queue the datagrams before the first read, so they are all received by the same batch of recvmsg ops.
            for (int i = 0; i < queued; i++) {
                send(sender, address, i);
            }
            // Only the first read is requested here, all others are requested in channelRead(...).
            channel.read();
            for (int i = 0; i < queued; i++) {
                assertEquals((byte) i, received.poll(10, TimeUnit.SECONDS));
            }

            // The last recvmsg of the batch completed with EAGAIN or with data. Either way we must still read.
            send(sender, address, queued);
            assertEquals((byte) queued, received.poll(10, TimeUnit.SECONDS));
        } finally {
            if (channel != null) {
                channel.close().syncUninterruptibly();
            }
            group.shutdownGracefully().syncUninterruptibly();
        }
    }

    private static void send(DatagramSocket sender, InetSocketAddress address, int value) throws Exception {
        sender.send(new java.net.DatagramPacket(new byte[] { (byte) value }, 1, address));
    }
}
