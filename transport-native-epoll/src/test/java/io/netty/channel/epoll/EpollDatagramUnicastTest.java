/*
 * Copyright 2014 The Netty Project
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
package io.netty.channel.epoll;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelException;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.IoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.SocketProtocolFamily;
import io.netty.channel.unix.IntegerUnixChannelOption;
import io.netty.testsuite.transport.TestsuitePermutation;
import io.netty.testsuite.transport.socket.DatagramUnicastInetTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class EpollDatagramUnicastTest extends DatagramUnicastInetTest {
    @Override
    protected List<TestsuitePermutation.BootstrapComboFactory<Bootstrap, Bootstrap>> newFactories() {
        return EpollSocketTestPermutation.INSTANCE.datagram(SocketProtocolFamily.INET);
    }

    public void testSimpleSendWithConnect(Bootstrap sb, Bootstrap cb) throws Throwable {
        // Run this test with IP_RECVORIGDSTADDR option enabled
        sb.option(EpollChannelOption.IP_RECVORIGDSTADDR, true);
        super.testSimpleSendWithConnect(sb, cb);
        sb.option(EpollChannelOption.IP_RECVORIGDSTADDR, false);
    }

    @Test
    public void testSendSegmentedDatagramPacket(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSendSegmentedDatagramPacket(bootstrap, bootstrap2);
            }
        });
    }

    public void testSendSegmentedDatagramPacket(Bootstrap sb, Bootstrap cb) throws Throwable {
        testSegmentedDatagramPacket(sb, cb, false, false, false);
    }

    @Test
    public void testSendSegmentedDatagramPacketComposite(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSendSegmentedDatagramPacketComposite(bootstrap, bootstrap2);
            }
        });
    }

    public void testSendSegmentedDatagramPacketComposite(Bootstrap sb, Bootstrap cb) throws Throwable {
        testSegmentedDatagramPacket(sb, cb, true, false, false);
    }

    @Test
    public void testSendAndReceiveSegmentedDatagramPacket(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSendAndReceiveSegmentedDatagramPacket(bootstrap, bootstrap2);
            }
        });
    }

    public void testSendAndReceiveSegmentedDatagramPacket(Bootstrap sb, Bootstrap cb) throws Throwable {
        testSegmentedDatagramPacket(sb, cb, false, true, false);
    }

    @Test
    public void testSendAndReceiveSegmentedDatagramPacketComposite(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSendAndReceiveSegmentedDatagramPacketComposite(bootstrap, bootstrap2);
            }
        });
    }

    public void testSendAndReceiveSegmentedDatagramPacketComposite(Bootstrap sb, Bootstrap cb) throws Throwable {
        testSegmentedDatagramPacket(sb, cb, true, true, false);
    }

    @Test
    public void testSendAndReceiveSegmentedDatagramPacketWithScatteringRead(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSendAndReceiveSegmentedDatagramPacketWithScatteringRead(bootstrap, bootstrap2);
            }
        });
    }

    public void testSendAndReceiveSegmentedDatagramPacketWithScatteringRead(Bootstrap sb, Bootstrap cb)
            throws Throwable {
        testSegmentedDatagramPacket(sb, cb, false, true, true);
    }

    @Test
    public void testReceiveTruncatedSegmentedDatagramPacket(TestInfo testInfo) throws Throwable {
        run(testInfo, (bootstrap, bootstrap2) -> testReceiveTruncatedSegmentedDatagramPacket(
                bootstrap, bootstrap2, false));
    }

    @Test
    public void testReceiveTruncatedSegmentedDatagramPacketWithScatteringRead(TestInfo testInfo) throws Throwable {
        run(testInfo, (bootstrap, bootstrap2) -> testReceiveTruncatedSegmentedDatagramPacket(
                bootstrap, bootstrap2, true));
    }

    private void testReceiveTruncatedSegmentedDatagramPacket(Bootstrap sb, Bootstrap cb, boolean scatteringRead)
            throws Throwable {
        if (!(cb.group() instanceof IoEventLoopGroup &&
                ((IoEventLoopGroup) cb.group()).isIoType(EpollIoHandler.class)) ||
                !(sb.group() instanceof IoEventLoopGroup &&
                        ((IoEventLoopGroup) sb.group()).isIoType(EpollIoHandler.class))) {
            // Only supported for the native epoll transport.
            return;
        }
        assumeTrue(EpollDatagramChannel.isSegmentedDatagramPacketSupported());
        Channel sc = null;
        Channel cc = null;

        try {
            cb.handler(new SimpleChannelInboundHandler<Object>() {
                @Override
                public void channelRead0(ChannelHandlerContext ctx, Object msgs) {
                    // Nothing will be sent.
                }
            });

            cc = cb.bind(newSocketAddress()).sync().channel();

            final int numBuffers = 16;
            final int segmentSize = 512;
            final int completeSegments = 4;
            // The receive buffer is too small for the whole UDP_GRO batch and ends in the middle of a segment, so the
            // kernel truncates the data.
            final int receiveBufferSize = completeSegments * segmentSize + 100;
            final BlockingQueue<Integer> received = new LinkedBlockingQueue<>();
            final CountDownLatch readCompleteLatch = new CountDownLatch(1);

            sb.option(EpollChannelOption.UDP_GRO, true);
            if (scatteringRead) {
                // Room for two batches, so the batch is read with recvmmsg instead of recvmsg.
                sb.option(EpollChannelOption.MAX_DATAGRAM_PAYLOAD_SIZE, receiveBufferSize);
                sb.option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(2 * receiveBufferSize));
            } else {
                sb.option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(receiveBufferSize));
            }
            sc = sb.handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                @Override
                public void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
                    received.add(packet.content().readableBytes());
                }

                @Override
                public void channelReadComplete(ChannelHandlerContext ctx) {
                    if (!received.isEmpty()) {
                        readCompleteLatch.countDown();
                    }
                }
            }).bind(newSocketAddress()).sync().channel();

            InetSocketAddress addr = convertAnyAddress((InetSocketAddress) sc.localAddress());
            ByteBuf buffer = Unpooled.directBuffer(numBuffers * segmentSize).writeZero(numBuffers * segmentSize);
            cc.writeAndFlush(new io.netty.channel.unix.SegmentedDatagramPacket(buffer, segmentSize, addr)).sync();

            assertTrue(readCompleteLatch.await(10, TimeUnit.SECONDS));
            // Only the segments that were received completely must be delivered, the truncated one must be dropped
            // (and the rest of the batch was discarded by the kernel).
            List<Integer> sizes = new ArrayList<>(received);
            assertEquals(Collections.nCopies(completeSegments, segmentSize), sizes);
        } finally {
            if (cc != null) {
                cc.close().sync();
            }
            if (sc != null) {
                sc.close().sync();
            }
        }
    }

    @Test
    public void testReceiveSegmentedDatagramPacketLargerThanBuffer(TestInfo testInfo) throws Throwable {
        run(testInfo, (bootstrap, bootstrap2) -> testReceiveSegmentedDatagramPacketLargerThanBuffer(
                bootstrap, bootstrap2, false));
    }

    @Test
    public void testReceiveSegmentedDatagramPacketLargerThanBufferWithScatteringRead(TestInfo testInfo)
            throws Throwable {
        run(testInfo, (bootstrap, bootstrap2) -> testReceiveSegmentedDatagramPacketLargerThanBuffer(
                bootstrap, bootstrap2, true));
    }

    private void testReceiveSegmentedDatagramPacketLargerThanBuffer(Bootstrap sb, Bootstrap cb,
                                                                    boolean scatteringRead) throws Throwable {
        if (!isNativeEpoll(sb, cb)) {
            return;
        }
        assumeTrue(EpollDatagramChannel.isSegmentedDatagramPacketSupported());
        Channel sc = null;
        Channel cc = null;

        try {
            cb.handler(new SimpleChannelInboundHandler<Object>() {
                @Override
                public void channelRead0(ChannelHandlerContext ctx, Object msgs) {
                    // Nothing will be sent.
                }
            });
            cc = cb.bind(newSocketAddress()).sync().channel();

            final int segmentSize = 4000;
            // Not even the first segment of the UDP_GRO batch fits into the receive buffer.
            final int receiveBufferSize = 2048;
            final BlockingQueue<Integer> received = new LinkedBlockingQueue<>();

            sb.option(EpollChannelOption.UDP_GRO, true);
            if (scatteringRead) {
                sb.option(EpollChannelOption.MAX_DATAGRAM_PAYLOAD_SIZE, receiveBufferSize);
                sb.option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(2 * receiveBufferSize));
            } else {
                sb.option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(receiveBufferSize));
            }
            sc = sb.handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                @Override
                public void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
                    received.add(packet.content().readableBytes());
                }
            }).bind(newSocketAddress()).sync().channel();

            InetSocketAddress addr = convertAnyAddress((InetSocketAddress) sc.localAddress());
            ByteBuf batch = Unpooled.directBuffer(2 * segmentSize).writeZero(2 * segmentSize);
            cc.writeAndFlush(new io.netty.channel.unix.SegmentedDatagramPacket(batch, segmentSize, addr)).sync();

            // The first segment is truncated, so deliver it truncated the same way as a datagram that was not merged
            // by UDP_GRO.
            assertEquals(Integer.valueOf(receiveBufferSize), received.poll(10, TimeUnit.SECONDS));

            // The channel must still be usable.
            cc.writeAndFlush(new DatagramPacket(Unpooled.wrappedBuffer(new byte[100]), addr)).sync();
            assertEquals(Integer.valueOf(100), received.poll(10, TimeUnit.SECONDS));
        } finally {
            if (cc != null) {
                cc.close().sync();
            }
            if (sc != null) {
                sc.close().sync();
            }
        }
    }

    @Test
    public void testReceiveDroppedDatagramDoesNotStallManualRead(TestInfo testInfo) throws Throwable {
        run(testInfo, this::testReceiveDroppedDatagramDoesNotStallManualRead);
    }

    private void testReceiveDroppedDatagramDoesNotStallManualRead(Bootstrap sb, Bootstrap cb) throws Throwable {
        if (!isNativeEpoll(sb, cb)) {
            return;
        }
        assumeTrue(EpollDatagramChannel.isSegmentedDatagramPacketSupported());
        Channel sc = null;
        Channel cc = null;

        try {
            cb.handler(new SimpleChannelInboundHandler<Object>() {
                @Override
                public void channelRead0(ChannelHandlerContext ctx, Object msgs) {
                    // Nothing will be sent.
                }
            });
            cc = cb.bind(newSocketAddress()).sync().channel();

            // Either "read:<bytes>" for each received datagram, or "complete" for each channelReadComplete.
            final BlockingQueue<String> events = new LinkedBlockingQueue<>();

            sb.option(EpollChannelOption.UDP_GRO, true);
            sb.option(ChannelOption.AUTO_READ, false);
            sc = sb.handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                @Override
                public void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
                    events.add("read:" + packet.content().readableBytes());
                    // Only request the next read from here, so a read request that is consumed without a call to
                    // channelRead(...) will stall the channel.
                    ctx.read();
                }

                @Override
                public void channelReadComplete(ChannelHandlerContext ctx) {
                    events.add("complete");
                }
            }).bind(newSocketAddress()).sync().channel();

            // Ask for more ancillary data than fits into the control buffer, so the kernel sets MSG_CTRUNC.
            List<IntegerUnixChannelOption> ancillaryOptions = new ArrayList<>();
            ancillaryOptions.add(new IntegerUnixChannelOption("SO_TIMESTAMPNS", 1, 35));
            ancillaryOptions.add(new IntegerUnixChannelOption("SO_TIMESTAMPING", 1, 37));
            ancillaryOptions.add(new IntegerUnixChannelOption("SO_RCVMARK", 1, 75));
            ancillaryOptions.add(new IntegerUnixChannelOption("IP_PKTINFO", 0, 8));
            ancillaryOptions.add(new IntegerUnixChannelOption("IP_RECVTTL", 0, 12));
            ancillaryOptions.add(new IntegerUnixChannelOption("IP_RECVTOS", 0, 13));
            List<IntegerUnixChannelOption> enabledOptions = new ArrayList<>();
            sc.config().setOption(EpollChannelOption.IP_RECVORIGDSTADDR, true);
            for (IntegerUnixChannelOption option : ancillaryOptions) {
                try {
                    // 24 == SOF_TIMESTAMPING_RX_SOFTWARE | SOF_TIMESTAMPING_SOFTWARE
                    sc.config().setOption(option, option.name().equals("SO_TIMESTAMPING") ? 24 : 1);
                    enabledOptions.add(option);
                } catch (ChannelException ignore) {
                    // Not supported by this kernel, so just use the others.
                }
            }

            InetSocketAddress addr = convertAnyAddress((InetSocketAddress) sc.localAddress());

            // Request a single read, the handler will request the next one once it received a datagram.
            sc.read();
            cc.writeAndFlush(new DatagramPacket(Unpooled.wrappedBuffer(new byte[100]), addr)).sync();

            String event = events.poll(10, TimeUnit.SECONDS);
            assertNotNull(event);
            assumeTrue(event.equals("complete"),
                    "Could not force MSG_CTRUNC on this kernel, the datagram was delivered: " + event);

            // The datagram was dropped as the control data was truncated. Make sure the next one is not truncated.
            sc.config().setOption(EpollChannelOption.IP_RECVORIGDSTADDR, false);
            for (IntegerUnixChannelOption option : enabledOptions) {
                sc.config().setOption(option, 0);
            }
            cc.writeAndFlush(new DatagramPacket(Unpooled.wrappedBuffer(new byte[200]), addr)).sync();

            // The read request must not have been consumed by the dropped datagram.
            String next;
            do {
                next = events.poll(10, TimeUnit.SECONDS);
            } while ("complete".equals(next));
            assertEquals("read:200", next);
        } finally {
            if (cc != null) {
                cc.close().sync();
            }
            if (sc != null) {
                sc.close().sync();
            }
        }
    }

    private static boolean isNativeEpoll(Bootstrap sb, Bootstrap cb) {
        return cb.group() instanceof IoEventLoopGroup &&
                ((IoEventLoopGroup) cb.group()).isIoType(EpollIoHandler.class) &&
                sb.group() instanceof IoEventLoopGroup &&
                ((IoEventLoopGroup) sb.group()).isIoType(EpollIoHandler.class);
    }

    private void testSegmentedDatagramPacket(Bootstrap sb, Bootstrap cb, boolean composite, boolean gro,
            boolean scatteringRead) throws Throwable {
        if (!(cb.group() instanceof IoEventLoopGroup &&
                ((IoEventLoopGroup) cb.group()).isIoType(EpollIoHandler.class))) {
            // Only supported for the native epoll transport.
            return;
        }

        if (gro && !(sb.group() instanceof IoEventLoopGroup) &&
                ((IoEventLoopGroup) sb.group()).isIoType(EpollIoHandler.class)) {
            // Only supported for the native epoll transport.
            return;
        }
        assumeTrue(EpollDatagramChannel.isSegmentedDatagramPacketSupported());
        Channel sc = null;
        Channel cc = null;

        try {
            cb.handler(new SimpleChannelInboundHandler<Object>() {
                @Override
                public void channelRead0(ChannelHandlerContext ctx, Object msgs) {
                    // Nothing will be sent.
                }
            });

            cc = cb.bind(newSocketAddress()).sync().channel();

            final int numBuffers = 16;
            final int segmentSize = 512;
            int bufferCapacity = numBuffers * segmentSize;
            final CountDownLatch latch = new CountDownLatch(numBuffers);
            AtomicReference<Throwable> errorRef = new AtomicReference<Throwable>();
            if (gro) {
                // Enable GRO and also ensure we can read everything with one read as otherwise
                // we will drop things on the floor.
                sb.option(EpollChannelOption.UDP_GRO, true);
                if (scatteringRead) {
                    // Room for two batches, so the batch is read with recvmmsg instead of recvmsg.
                    sb.option(EpollChannelOption.MAX_DATAGRAM_PAYLOAD_SIZE, bufferCapacity);
                    sb.option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(2 * bufferCapacity));
                } else {
                    sb.option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(bufferCapacity));
                }
            }
            sc = sb.handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                @Override
                public void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
                    if (packet.content().readableBytes() == segmentSize) {
                        latch.countDown();
                    }
                }
            }).bind(newSocketAddress()).sync().channel();

            if (sc instanceof EpollDatagramChannel) {
                assertEquals(gro, sc.config().getOption(EpollChannelOption.UDP_GRO));
            }
            InetSocketAddress addr = convertAnyAddress((InetSocketAddress) sc.localAddress());
            final ByteBuf buffer;
            if (composite) {
                CompositeByteBuf compositeBuffer = Unpooled.compositeBuffer();
                for (int i = 0; i < numBuffers; i++) {
                    compositeBuffer.addComponent(true,
                            Unpooled.directBuffer(segmentSize).writeZero(segmentSize));
                }
                buffer = compositeBuffer;
            } else {
                buffer = Unpooled.directBuffer(bufferCapacity).writeZero(bufferCapacity);
            }
            cc.writeAndFlush(new io.netty.channel.unix.SegmentedDatagramPacket(buffer, segmentSize, addr)).sync();

            if (!latch.await(10, TimeUnit.SECONDS)) {
                Throwable error = errorRef.get();
                if (error != null) {
                    throw error;
                }
                fail();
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
}
