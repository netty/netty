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
import java.util.Arrays;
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
            List<IntegerUnixChannelOption> enabledOptions = enableAncillaryData(sc);

            InetSocketAddress addr = convertAnyAddress((InetSocketAddress) sc.localAddress());

            // Request a single read, the handler will request the next one once it received a datagram.
            sc.read();
            cc.writeAndFlush(new DatagramPacket(Unpooled.wrappedBuffer(new byte[100]), addr)).sync();

            // The datagram was not merged by UDP_GRO, so there is no segment size and it can not be told if the data
            // is complete. As the control data was truncated, it must be dropped. This is not skipped if it is not,
            // as this would hide that the drop is gone.
            assertEquals("complete", events.poll(10, TimeUnit.SECONDS));

            // Make sure the next datagram is not truncated.
            disableAncillaryData(sc, enabledOptions);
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

    private static final IntegerUnixChannelOption SO_RCVMARK = new IntegerUnixChannelOption("SO_RCVMARK", 1, 75);
    private static final List<IntegerUnixChannelOption> ANCILLARY_OPTIONS = Arrays.asList(
            new IntegerUnixChannelOption("SO_TIMESTAMPNS", 1, 35),
            new IntegerUnixChannelOption("SO_TIMESTAMPING", 1, 37),
            SO_RCVMARK,
            new IntegerUnixChannelOption("IP_PKTINFO", 0, 8),
            new IntegerUnixChannelOption("IP_RECVTTL", 0, 12),
            new IntegerUnixChannelOption("IP_RECVTOS", 0, 13));

    /**
     * Enables so much ancillary data that it does not fit into the control buffer of the datagram channel anymore, so
     * the kernel sets {@code MSG_CTRUNC} for every received datagram. The control data of {@code UDP_GRO} is still
     * received if it fits in front of the data that is truncated, which is the case for the options that are enabled.
     * <p>
     * Skips the test if this kernel does not support the options that are needed to be sure that {@code MSG_CTRUNC}
     * is set. {@code SO_RCVMARK} needs Linux 6.1 and is not needed, as the other options already fill the buffer.
     */
    private static List<IntegerUnixChannelOption> enableAncillaryData(Channel channel) {
        List<IntegerUnixChannelOption> enabledOptions = new ArrayList<>();
        channel.config().setOption(EpollChannelOption.IP_RECVORIGDSTADDR, true);
        for (IntegerUnixChannelOption option : ANCILLARY_OPTIONS) {
            try {
                // 24 == SOF_TIMESTAMPING_RX_SOFTWARE | SOF_TIMESTAMPING_SOFTWARE
                channel.config().setOption(option, option.name().equals("SO_TIMESTAMPING") ? 24 : 1);
                enabledOptions.add(option);
            } catch (ChannelException ignore) {
                // Not supported by this kernel.
            }
        }
        List<IntegerUnixChannelOption> unsupported = new ArrayList<>(ANCILLARY_OPTIONS);
        unsupported.removeAll(enabledOptions);
        unsupported.remove(SO_RCVMARK);
        assumeTrue(unsupported.isEmpty(),
                "Could not force MSG_CTRUNC on this kernel, these options are not supported: " + unsupported);
        return enabledOptions;
    }

    private static void disableAncillaryData(Channel channel, List<IntegerUnixChannelOption> enabledOptions) {
        channel.config().setOption(EpollChannelOption.IP_RECVORIGDSTADDR, false);
        for (IntegerUnixChannelOption option : enabledOptions) {
            channel.config().setOption(option, 0);
        }
    }

    @Test
    public void testReceiveSegmentedDatagramPacketWithTruncatedControlData(TestInfo testInfo) throws Throwable {
        run(testInfo, (bootstrap, bootstrap2) -> testReceiveSegmentedDatagramPacketWithTruncatedControlData(
                bootstrap, bootstrap2, false));
    }

    @Test
    public void testReceiveSegmentedDatagramPacketWithTruncatedControlDataWithScatteringRead(TestInfo testInfo)
            throws Throwable {
        run(testInfo, (bootstrap, bootstrap2) -> testReceiveSegmentedDatagramPacketWithTruncatedControlData(
                bootstrap, bootstrap2, true));
    }

    /**
     * A {@code UDP_GRO} batch whose segment size was received intact must be split and delivered, even if other
     * control data was truncated. A datagram that was not merged does not have a segment size, so it is dropped.
     * Both are received by the same {@code recvmmsg} call if {@code scatteringRead} is used, so the dropped one must
     * not affect the other.
     */
    private void testReceiveSegmentedDatagramPacketWithTruncatedControlData(Bootstrap sb, Bootstrap cb,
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

            final int segmentSize = 512;
            final int segments = 3;
            final int bufferSize = 4 * segmentSize;
            final BlockingQueue<Integer> received = new LinkedBlockingQueue<>();

            sb.option(EpollChannelOption.UDP_GRO, true);
            // Read once both datagrams were sent, so they can be read at the same time.
            sb.option(ChannelOption.AUTO_READ, false);
            if (scatteringRead) {
                sb.option(EpollChannelOption.MAX_DATAGRAM_PAYLOAD_SIZE, bufferSize);
                sb.option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(2 * bufferSize));
            } else {
                sb.option(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(bufferSize));
            }
            sc = sb.handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                @Override
                public void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
                    received.add(packet.content().readableBytes());
                    ctx.read();
                }
            }).bind(newSocketAddress()).sync().channel();
            enableAncillaryData(sc);

            InetSocketAddress addr = convertAnyAddress((InetSocketAddress) sc.localAddress());
            // Not merged, so it has no segment size and is dropped. It is received first.
            cc.writeAndFlush(new DatagramPacket(Unpooled.wrappedBuffer(new byte[100]), addr)).sync();
            ByteBuf batch = Unpooled.directBuffer(segments * segmentSize).writeZero(segments * segmentSize);
            cc.writeAndFlush(new io.netty.channel.unix.SegmentedDatagramPacket(batch, segmentSize, addr)).sync();
            sc.read();

            // The datagram that was dropped was received first, so it would be the first one if it was delivered.
            for (int i = 0; i < segments; i++) {
                assertEquals(Integer.valueOf(segmentSize), received.poll(10, TimeUnit.SECONDS));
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
