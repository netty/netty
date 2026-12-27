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
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.unix.SegmentedDatagramPacket;
import io.netty.testsuite.transport.TestsuitePermutation;
import io.netty.testsuite.transport.socket.DatagramUnicastInetTest;
import io.netty.util.NetUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs the datagram tests with a buffer ring, which uses a multishot {@code IORING_OP_RECVMSG}.
 */
public class IoUringBufferRingDatagramUnicastTest extends DatagramUnicastInetTest {

    @BeforeAll
    public static void loadJNI() {
        assumeTrue(IoUring.isAvailable());
        assumeTrue(IoUring.isRegisterBufferRingSupported());
        assumeTrue(IoUring.isRecvMultishotEnabled());
    }

    @Override
    protected List<TestsuitePermutation.BootstrapComboFactory<Bootstrap, Bootstrap>> newFactories() {
        return IoUringSocketTestPermutation.INSTANCE.datagram(socketProtocolFamily());
    }

    @Override
    protected void configure(Bootstrap sb, Bootstrap cb, ByteBufAllocator allocator) {
        super.configure(sb, cb, allocator);
        sb.option(IoUringChannelOption.IO_URING_BUFFER_GROUP_ID, IoUringSocketTestPermutation.BGID);
        cb.option(IoUringChannelOption.IO_URING_BUFFER_GROUP_ID, IoUringSocketTestPermutation.BGID);
    }

    @Override
    protected boolean supportDisconnect() {
        return false;
    }

    // UDP_GRO with a multishot recvmsg. The buffers are large enough for all the coalesced datagrams.
    @Test
    @Timeout(30)
    public void testUdpGroWithMultishotRecvmsg() throws Throwable {
        List<Integer> received = sendSegmentedWithUdpGro(16 * 1024, 16);
        assertEquals(Collections.nCopies(16, 512), received);
    }

    // UDP_GRO with a multishot recvmsg, where the buffers are too small for all the coalesced datagrams. We must never
    // pass on the datagram that was cut off.
    @Test
    @Timeout(30)
    public void testUdpGroWithMultishotRecvmsgTruncated() throws Throwable {
        // Room for a bit more than 7 datagrams. If the kernel coalesced all of them we get 7, otherwise all 16.
        List<Integer> received = sendSegmentedWithUdpGro(4096, 7);
        for (int size : received) {
            assertEquals(512, size);
        }
    }

    // If the buffers of the buffer ring are too small for the header, sender address and control messages, the kernel
    // fails every multishot recvmsg and puts the buffer back. We must not keep on trying, but receive without the
    // buffer ring instead.
    @Test
    @Timeout(30)
    public void testBufferRingBuffersTooSmall() throws Throwable {
        short bgid = 2;
        IoUringIoHandlerConfig config = new IoUringIoHandlerConfig().setBufferRingConfig(
                IoUringBufferRingConfig.builder()
                        .bufferGroupId(bgid)
                        .bufferRingSize((short) 16)
                        .batchSize(8)
                        // We only use a multishot recvmsg with buffer rings that are not incremental.
                        .incremental(false)
                        .allocator(new IoUringFixedBufferRingAllocator(32))
                        .build());
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, IoUringIoHandler.newFactory(config));
        Channel sc = null;
        Channel cc = null;
        try {
            int numDatagrams = 4;
            CountDownLatch latch = new CountDownLatch(numDatagrams);
            List<Integer> received = Collections.synchronizedList(new ArrayList<>());
            sc = new Bootstrap().group(group).channel(IoUringDatagramChannel.class)
                    .option(IoUringChannelOption.IO_URING_BUFFER_GROUP_ID, bgid)
                    .handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                        @Override
                        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
                            received.add(packet.content().readableBytes());
                            latch.countDown();
                        }
                    }).bind(new InetSocketAddress(NetUtil.LOCALHOST4, 0)).sync().channel();
            cc = new Bootstrap().group(group).channel(IoUringDatagramChannel.class)
                    .handler(new ChannelInboundHandlerAdapter())
                    .bind(new InetSocketAddress(NetUtil.LOCALHOST4, 0)).sync().channel();
            for (int i = 0; i < numDatagrams; i++) {
                cc.writeAndFlush(new DatagramPacket(Unpooled.directBuffer(8).writeLong(i),
                        (InetSocketAddress) sc.localAddress())).sync();
            }
            if (!latch.await(10, TimeUnit.SECONDS)) {
                fail("Received " + received + ", expected " + numDatagrams + " datagrams");
            }
            assertEquals(Collections.nCopies(numDatagrams, 8), received);
        } finally {
            if (cc != null) {
                cc.close().sync();
            }
            if (sc != null) {
                sc.close().sync();
            }
            group.shutdownGracefully().sync();
        }
    }

    // Sends 16 datagrams of 512 bytes as one SegmentedDatagramPacket to a server that uses UDP_GRO and a buffer ring
    // with buffers of the given size, and returns the sizes of the datagrams it received.
    private static List<Integer> sendSegmentedWithUdpGro(int bufferSize, int minDatagrams) throws Throwable {
        assumeTrue(IoUringDatagramChannel.isSegmentedDatagramPacketSupported());
        short bgid = 1;
        IoUringIoHandlerConfig config = new IoUringIoHandlerConfig().setBufferRingConfig(
                IoUringBufferRingConfig.builder()
                        .bufferGroupId(bgid)
                        .bufferRingSize((short) 16)
                        .batchSize(8)
                        // We only use a multishot recvmsg with buffer rings that are not incremental.
                        .incremental(false)
                        .allocator(new IoUringFixedBufferRingAllocator(bufferSize))
                        .build());
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, IoUringIoHandler.newFactory(config));
        Channel sc = null;
        Channel cc = null;
        try {
            CountDownLatch latch = new CountDownLatch(minDatagrams);
            List<Integer> received = Collections.synchronizedList(new ArrayList<>());
            sc = new Bootstrap().group(group).channel(IoUringDatagramChannel.class)
                    .option(IoUringChannelOption.UDP_GRO, true)
                    // Only used if we don't receive with the buffer ring. It is too small for even one datagram, so we
                    // would receive nothing at all and so notice.
                    .option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(256))
                    .option(IoUringChannelOption.IO_URING_BUFFER_GROUP_ID, bgid)
                    .handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                        @Override
                        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
                            received.add(packet.content().readableBytes());
                            latch.countDown();
                        }
                    }).bind(new InetSocketAddress(NetUtil.LOCALHOST4, 0)).sync().channel();
            cc = new Bootstrap().group(group).channel(IoUringDatagramChannel.class)
                    .handler(new ChannelInboundHandlerAdapter())
                    .bind(new InetSocketAddress(NetUtil.LOCALHOST4, 0)).sync().channel();

            ByteBuf buffer = Unpooled.directBuffer(16 * 512).writeZero(16 * 512);
            cc.writeAndFlush(new SegmentedDatagramPacket(buffer, 512, (InetSocketAddress) sc.localAddress())).sync();

            if (!latch.await(10, TimeUnit.SECONDS)) {
                fail("Received " + received + ", expected at least " + minDatagrams + " datagrams");
            }
            // Close the server first, so we see everything it received.
            sc.close().sync();
            synchronized (received) {
                return new ArrayList<>(received);
            }
        } finally {
            if (cc != null) {
                cc.close().sync();
            }
            if (sc != null) {
                sc.close().sync();
            }
            group.shutdownGracefully().sync();
        }
    }
}
