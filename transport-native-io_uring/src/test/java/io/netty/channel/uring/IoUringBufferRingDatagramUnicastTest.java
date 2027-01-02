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
        List<Integer> received = sendSegmentedWithUdpGro(nonIncremental(16 * 1024), 1, 16);
        assertEquals(Collections.nCopies(16, 512), received);
    }

    // UDP_GRO with a multishot recvmsg, where the buffers are too small for all the coalesced datagrams. We must never
    // pass on the datagram that was cut off.
    @Test
    @Timeout(30)
    public void testUdpGroWithMultishotRecvmsgTruncated() throws Throwable {
        // Room for a bit more than 7 datagrams. If the kernel coalesced all of them we get 7, otherwise all 16.
        List<Integer> received = sendSegmentedWithUdpGro(nonIncremental(4096), 1, 7);
        for (int size : received) {
            assertEquals(512, size);
        }
    }

    // UDP_GRO with a multishot recvmsg and an incremental buffer ring, where the kernel puts multiple coalesced
    // datagrams into the same buffer. Its minLeft must ensure that all of them fit into what is left of a buffer, so
    // none are dropped.
    @Test
    @Timeout(30)
    public void testUdpGroWithIncrementalBufferRing() throws Throwable {
        assumeTrue(IoUring.isRegisterBufferRingMinLeftSupported());
        // Only a bit larger than the minLeft, so the kernel stops using a buffer once what is left of it is less than
        // the minLeft, which is after the first coalesced datagram.
        int bufferSize = MsgHdrMemory.multishotMetadataLength(true) + IoUringDatagramChannel.MAX_PAYLOAD_SIZE + 4096;
        IoUringBufferRingConfig.Builder ring = IoUringBufferRingConfig.builder()
                .incremental(true)
                .minLeftForDatagram(IoUringDatagramChannel.MAX_PAYLOAD_SIZE)
                .allocator(new IoUringFixedBufferRingAllocator(bufferSize));
        int batches = 10;
        List<Integer> received = sendSegmentedWithUdpGro(ring, batches, batches * 16);
        assertEquals(Collections.nCopies(batches * 16, 512), received);
    }

    // An incremental buffer ring with a minLeft that is large enough, where the kernel puts multiple datagrams into the
    // same buffer. All of them must be passed on completely and unchanged, also while the kernel keeps on using the
    // rest of the buffer.
    @Test
    @Timeout(30)
    public void testIncrementalBufferRing() throws Throwable {
        assumeTrue(IoUring.isRegisterBufferRingMinLeftSupported());
        int payloadSize = 1000;
        IoUringBufferRingConfig.Builder ring = IoUringBufferRingConfig.builder()
                .incremental(true)
                .minLeftForDatagram(payloadSize)
                .allocator(new IoUringFixedBufferRingAllocator(8 * 1024));
        // Only used if we don't receive with the buffer ring. It is too small for even one datagram, so we would only
        // receive truncated datagrams and so notice.
        assertDatagramsReceived(ring, payloadSize, new FixedRecvByteBufAllocator(256));
    }

    // An incremental buffer ring with a minLeft that is too small for the datagrams. We must not use it, as the kernel
    // would truncate the datagrams that end up at the end of a buffer, but receive without it.
    @Test
    @Timeout(30)
    public void testIncrementalBufferRingMinLeftTooSmall() throws Throwable {
        assumeTrue(IoUring.isRegisterBufferRingIncSupported());
        int payloadSize = 1000;
        IoUringBufferRingConfig.Builder ring = IoUringBufferRingConfig.builder()
                .incremental(true)
                .allocator(new IoUringFixedBufferRingAllocator(8 * 1024));
        if (IoUring.isRegisterBufferRingMinLeftSupported()) {
            ring.minLeftForDatagram(payloadSize / 2);
        }
        assertDatagramsReceived(ring, payloadSize, new FixedRecvByteBufAllocator(2048));
    }

    // If the buffers of the buffer ring are too small for the header, sender address and control messages, the kernel
    // fails every multishot recvmsg and puts the buffer back. We must not keep on trying, but receive without the
    // buffer ring instead.
    @Test
    @Timeout(30)
    public void testBufferRingBuffersTooSmall() throws Throwable {
        short bgid = 2;
        IoUringIoHandlerConfig config = new IoUringIoHandlerConfig().setBufferRingConfig(
                nonIncremental(32).bufferGroupId(bgid).bufferRingSize((short) 16).batchSize(8).build());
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

    private static IoUringBufferRingConfig.Builder nonIncremental(int bufferSize) {
        return IoUringBufferRingConfig.builder()
                .incremental(false)
                .allocator(new IoUringFixedBufferRingAllocator(bufferSize));
    }

    // Sends 40 datagrams with the given payload size, each filled with its number, to a server that uses a buffer ring
    // with the given config, and checks that it received all of them completely and unchanged.
    private static void assertDatagramsReceived(IoUringBufferRingConfig.Builder ring, int payloadSize,
                                                FixedRecvByteBufAllocator recvAllocator) throws Throwable {
        short bgid = 3;
        int numDatagrams = 40;
        IoUringIoHandlerConfig config = new IoUringIoHandlerConfig().setBufferRingConfig(
                ring.bufferGroupId(bgid).bufferRingSize((short) 16).batchSize(8).build());
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, IoUringIoHandler.newFactory(config));
        Channel sc = null;
        Channel cc = null;
        // Keep the payloads until all datagrams were received, as the kernel may write the next ones into the same
        // buffer.
        List<ByteBuf> received = Collections.synchronizedList(new ArrayList<>());
        try {
            CountDownLatch latch = new CountDownLatch(numDatagrams);
            sc = new Bootstrap().group(group).channel(IoUringDatagramChannel.class)
                    .option(IoUringChannelOption.MAX_DATAGRAM_PAYLOAD_SIZE, payloadSize)
                    .option(ChannelOption.RECVBUF_ALLOCATOR, recvAllocator)
                    .option(IoUringChannelOption.IO_URING_BUFFER_GROUP_ID, bgid)
                    .handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                        @Override
                        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
                            received.add(packet.content().retain());
                            latch.countDown();
                        }
                    }).bind(new InetSocketAddress(NetUtil.LOCALHOST4, 0)).sync().channel();
            cc = new Bootstrap().group(group).channel(IoUringDatagramChannel.class)
                    .handler(new ChannelInboundHandlerAdapter())
                    .bind(new InetSocketAddress(NetUtil.LOCALHOST4, 0)).sync().channel();
            for (int i = 0; i < numDatagrams; i++) {
                ByteBuf payload = Unpooled.directBuffer(payloadSize);
                for (int j = 0; j < payloadSize; j++) {
                    payload.writeByte(i);
                }
                // Wait for each datagram to be sent, so the receive buffer of the socket does not overflow.
                cc.writeAndFlush(new DatagramPacket(payload, (InetSocketAddress) sc.localAddress())).sync();
            }
            if (!latch.await(10, TimeUnit.SECONDS)) {
                fail("Received " + received.size() + " datagrams, expected " + numDatagrams);
            }
            // Close the server first, so we see everything it received.
            sc.close().sync();
            synchronized (received) {
                assertEquals(numDatagrams, received.size());
                for (int i = 0; i < numDatagrams; i++) {
                    ByteBuf payload = received.get(i);
                    assertEquals(payloadSize, payload.readableBytes());
                    for (int j = 0; j < payloadSize; j++) {
                        assertEquals((byte) i, payload.getByte(payload.readerIndex() + j),
                                "datagram " + i + ", byte " + j);
                    }
                }
            }
        } finally {
            synchronized (received) {
                for (ByteBuf payload : received) {
                    payload.release();
                }
            }
            if (cc != null) {
                cc.close().sync();
            }
            if (sc != null) {
                sc.close().sync();
            }
            group.shutdownGracefully().sync();
        }
    }

    // Sends the given number of batches of 16 datagrams of 512 bytes, each as one SegmentedDatagramPacket, to a server
    // that uses UDP_GRO and a buffer ring with the given config, and returns the sizes of the datagrams it received.
    private static List<Integer> sendSegmentedWithUdpGro(IoUringBufferRingConfig.Builder ring, int batches,
                                                         int minDatagrams) throws Throwable {
        assumeTrue(IoUringDatagramChannel.isSegmentedDatagramPacketSupported());
        short bgid = 1;
        IoUringIoHandlerConfig config = new IoUringIoHandlerConfig().setBufferRingConfig(
                ring.bufferGroupId(bgid).bufferRingSize((short) 16).batchSize(8).build());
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

            for (int i = 0; i < batches; i++) {
                ByteBuf buffer = Unpooled.directBuffer(16 * 512).writeZero(16 * 512);
                cc.writeAndFlush(new SegmentedDatagramPacket(buffer, 512, (InetSocketAddress) sc.localAddress()))
                        .sync();
            }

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
