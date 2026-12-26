/*
 * Copyright 2024 The Netty Project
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
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.IoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.SocketProtocolFamily;
import io.netty.channel.unix.SegmentedDatagramPacket;
import io.netty.testsuite.transport.TestsuitePermutation;
import io.netty.testsuite.transport.socket.DatagramUnicastInetTest;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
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

public class IoUringDatagramUnicastTest extends DatagramUnicastInetTest {

    @BeforeAll
    public static void loadJNI() {
        assumeTrue(IoUring.isAvailable());
    }

    @Override
    protected List<TestsuitePermutation.BootstrapComboFactory<Bootstrap, Bootstrap>> newFactories() {
        return IoUringSocketTestPermutation.INSTANCE.datagram(SocketProtocolFamily.INET);
    }

    @Test
    @Timeout(8)
    public void testRecvMsgDontBlock(TestInfo testInfo) throws Throwable {
        run(testInfo, this::testRecvMsgDontBlock);
    }

    public void testRecvMsgDontBlock(Bootstrap sb, Bootstrap cb) throws Throwable {
        Channel sc = null;
        Channel cc = null;

        try {
            cb.handler(new SimpleChannelInboundHandler<Object>() {
                @Override
                protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
                    // NOOP.
                }
            });
            cc = cb.bind(newSocketAddress()).sync().channel();

            CountDownLatch readLatch = new CountDownLatch(1);
            CountDownLatch readCompleteLatch = new CountDownLatch(1);
            sc = sb.handler(new ChannelInboundHandlerAdapter() {
                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    readLatch.countDown();
                    ReferenceCountUtil.release(msg);
                }

                @Override
                public void channelReadComplete(ChannelHandlerContext ctx) {
                    readCompleteLatch.countDown();
                }
            }).option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(2048))
                    .bind(newSocketAddress()).sync().channel();
            InetSocketAddress addr = convertAnyAddress((InetSocketAddress) sc.localAddress());
            cc.writeAndFlush(new DatagramPacket(cc.alloc().buffer().writeZero(512),  addr)).sync();

            readLatch.await();
            readCompleteLatch.await();
        } finally {
            if (cc != null) {
                cc.close().sync();
            }
            if (sc != null) {
                sc.close().sync();
            }
        }
    }

    private static final int SEGMENT_SIZE = 512;
    private static final int NUM_SEGMENTS = 16;

    @Test
    @Timeout(30)
    public void testSegmentedDatagramPacketWithUdpGro(TestInfo testInfo) throws Throwable {
        run(testInfo, (sb, cb) -> testSegmentedDatagramPacket(sb, cb, true, 0));
    }

    @Test
    @Timeout(30)
    public void testSegmentedDatagramPacketWithoutUdpGro(TestInfo testInfo) throws Throwable {
        run(testInfo, (sb, cb) -> testSegmentedDatagramPacket(sb, cb, false, 0));
    }

    @Test
    @Timeout(30)
    public void testSegmentedDatagramPacketWithShorterLastSegmentWithUdpGro(TestInfo testInfo) throws Throwable {
        run(testInfo, (sb, cb) -> testSegmentedDatagramPacket(sb, cb, true, 100));
    }

    // The client sends a batch of datagrams with UDP_SEGMENT (GSO). With UDP_GRO the server receives them as one,
    // which we must split up again, without UDP_GRO the kernel splits them up. Either way, the server must see each
    // datagram on its own.
    private void testSegmentedDatagramPacket(Bootstrap sb, Bootstrap cb, boolean gro, int lastSegmentSize)
            throws Throwable {
        if (!isIoUring(sb, cb)) {
            return;
        }
        int numDatagrams = lastSegmentSize > 0 ? NUM_SEGMENTS + 1 : NUM_SEGMENTS;
        int length = NUM_SEGMENTS * SEGMENT_SIZE + lastSegmentSize;
        // Make sure we can read everything with one read, as otherwise the kernel drops what does not fit.
        List<Integer> received = sendSegmented(sb, cb, gro, length, length, numDatagrams);
        List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < NUM_SEGMENTS; i++) {
            expected.add(SEGMENT_SIZE);
        }
        if (lastSegmentSize > 0) {
            expected.add(lastSegmentSize);
        }
        assertEquals(expected, received);
    }

    // If the receive buffer is too small for the datagrams the kernel coalesced because of UDP_GRO, it drops what does
    // not fit. We must not pass on the datagram that was cut off.
    @Test
    @Timeout(30)
    public void testSegmentedDatagramPacketWithUdpGroTruncated(TestInfo testInfo) throws Throwable {
        run(testInfo, this::testSegmentedDatagramPacketWithUdpGroTruncated);
    }

    private void testSegmentedDatagramPacketWithUdpGroTruncated(Bootstrap sb, Bootstrap cb) throws Throwable {
        if (!isIoUring(sb, cb)) {
            return;
        }
        // Room for 8.5 datagrams. If the kernel coalesced all of them we get 8, otherwise all 16.
        List<Integer> received = sendSegmented(sb, cb, true, NUM_SEGMENTS * SEGMENT_SIZE,
                8 * SEGMENT_SIZE + SEGMENT_SIZE / 2, 8);
        for (int size : received) {
            assertEquals(SEGMENT_SIZE, size);
        }
    }

    private static boolean isIoUring(Bootstrap sb, Bootstrap cb) {
        // Only supported for the native io_uring transport.
        return sb.config().group() instanceof IoEventLoopGroup &&
                ((IoEventLoopGroup) sb.config().group()).isIoType(IoUringIoHandler.class) &&
                cb.config().group() instanceof IoEventLoopGroup &&
                ((IoEventLoopGroup) cb.config().group()).isIoType(IoUringIoHandler.class);
    }

    // Sends length bytes as one SegmentedDatagramPacket and returns the sizes of the datagrams the server received,
    // once it received at least minDatagrams.
    private List<Integer> sendSegmented(Bootstrap sb, Bootstrap cb, boolean gro, int length, int receiveBufferSize,
                                        int minDatagrams) throws Throwable {
        assumeTrue(IoUringDatagramChannel.isSegmentedDatagramPacketSupported());
        Channel sc = null;
        Channel cc = null;
        try {
            cb.handler(new SimpleChannelInboundHandler<Object>() {
                @Override
                protected void channelRead0(ChannelHandlerContext ctx, Object msg) {
                    // Nothing will be sent.
                }
            });
            cc = cb.bind(newSocketAddress()).sync().channel();

            final CountDownLatch latch = new CountDownLatch(minDatagrams);
            final List<Integer> received = Collections.synchronizedList(new ArrayList<>());
            sb.option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(receiveBufferSize));
            sb.option(IoUringChannelOption.UDP_GRO, gro);
            sc = sb.handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                @Override
                protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
                    received.add(packet.content().readableBytes());
                    latch.countDown();
                }
            }).bind(newSocketAddress()).sync().channel();
            assertEquals(gro, sc.config().getOption(IoUringChannelOption.UDP_GRO));

            InetSocketAddress addr = convertAnyAddress((InetSocketAddress) sc.localAddress());
            ByteBuf buffer = Unpooled.directBuffer(length).writeZero(length);
            cc.writeAndFlush(new SegmentedDatagramPacket(buffer, SEGMENT_SIZE, addr)).sync();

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
        }
    }

    @Override
    protected boolean supportDisconnect() {
        return false;
    }
}
