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
package io.netty.channel.epoll;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.SocketProtocolFamily;
import io.netty.util.NetUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.channels.spi.SelectorProvider;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class EpollDatagramRecvOrigDstAddrTest {

    private EventLoopGroup group;

    @BeforeEach
    public void setUp() {
        group = new MultiThreadIoEventLoopGroup(1, EpollIoHandler.newFactory());
    }

    @AfterEach
    public void tearDown() {
        group.shutdownGracefully();
    }

    private static Stream<Arguments> testCases() {
        return Stream.of(
                Arguments.of("ipv4", SocketProtocolFamily.INET, Native.INET_ANY,
                        NetUtil.LOCALHOST4, NetUtil.LOCALHOST4, false, false, false),
                Arguments.of("ipv6", SocketProtocolFamily.INET6, Native.INET6_ANY,
                        NetUtil.LOCALHOST6, NetUtil.LOCALHOST6, true, true, false),
                Arguments.of("ipv4MappedIpv6", SocketProtocolFamily.INET6, Native.INET6_ANY,
                        NetUtil.LOCALHOST4, NetUtil.LOCALHOST4, true, false, true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("testCases")
    @Timeout(10)
    public void testRecvOrigDstAddr(String name, SocketProtocolFamily serverFamily, InetAddress bindAddress,
                                    InetAddress clientAddress, InetAddress destinationAddress, boolean requireIpv6,
                                    boolean requireIpv6RecvOrigDstAddr, boolean allowUnsupported) throws Exception {
        if (requireIpv6) {
            assumeTrue(isIpv6Supported());
        }
        if (requireIpv6RecvOrigDstAddr) {
            assumeTrue(isIpv6RecvOrigDstAddrSupported(), "IPV6_RECVORIGDSTADDR not supported");
        }
        assertRecipientReported(serverFamily, bindAddress, clientAddress, destinationAddress, allowUnsupported);
    }

    private void assertRecipientReported(SocketProtocolFamily serverFamily, InetAddress bindAddress,
                                         InetAddress clientAddress, InetAddress destinationAddress,
                                         boolean allowUnsupported) throws Exception {
        final AtomicReference<InetSocketAddress> recipient = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        final Channel server = new Bootstrap()
                .group(group)
                .channelFactory(() -> new EpollDatagramChannel(serverFamily))
                .option(EpollChannelOption.IP_RECVORIGDSTADDR, true)
                .handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                    @Override
                    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
                        recipient.set(msg.recipient());
                        latch.countDown();
                    }
                })
                .bind(new InetSocketAddress(bindAddress, 0)).sync().channel();
        try {
            int port = ((InetSocketAddress) server.localAddress()).getPort();
            DatagramSocket client = new DatagramSocket(new InetSocketAddress(clientAddress, 0));
            try {
                client.send(new java.net.DatagramPacket(new byte[] { 1 }, 1,
                        new InetSocketAddress(destinationAddress, port)));
                if (!latch.await(5, TimeUnit.SECONDS)) {
                    assumeTrue(!allowUnsupported, "IPv4 mapped addresses are not supported");
                }
            } finally {
                client.close();
            }
            assertThat(recipient.get()).isEqualTo(new InetSocketAddress(destinationAddress, port));
        } finally {
            server.close().sync();
        }
    }

    private static boolean isIpv6Supported() {
        try {
            java.nio.channels.DatagramChannel channel =
                    SelectorProvider.provider().openDatagramChannel(java.net.StandardProtocolFamily.INET6);
            try {
                channel.bind(new InetSocketAddress(NetUtil.LOCALHOST6, 0));
                return true;
            } finally {
                channel.close();
            }
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isIpv6RecvOrigDstAddrSupported() {
        // IPV6_RECVORIGDSTADDR was added in Linux 4.12.
        String kernelVersion = Native.KERNEL_VERSION;
        int index = kernelVersion.indexOf('-');
        if (index > -1) {
            kernelVersion = kernelVersion.substring(0, index);
        }
        String[] parts = kernelVersion.split("\\.");
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
            return major > 4 || (major == 4 && minor >= 12);
        } catch (NumberFormatException e) {
            return false;
        }
    }
}
