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
package io.netty.handler.codec.quic;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

public class SockaddrInTest extends AbstractQuicTest {
    // 0xBEEB, the port from https://github.com/netty/netty/issues/18607.
    private static final int PORT = 48875;
    private static final byte PORT_HIGH_BYTE = (byte) (PORT >>> 8);
    private static final byte PORT_LOW_BYTE = (byte) PORT;

    @ParameterizedTest
    @MethodSource("byteOrders")
    public void testIPv4PortIsWrittenInNetworkByteOrder(ByteOrder order) throws Exception {
        ByteBuffer buffer = allocate(Quiche.SIZEOF_SOCKADDR_IN, order);

        assertThat(SockaddrIn.setIPv4(buffer, address("127.0.0.1"), PORT))
                .isEqualTo(Quiche.SIZEOF_SOCKADDR_IN);

        assertPort(buffer, Quiche.SOCKADDR_IN_OFFSETOF_SIN_PORT);
    }

    @ParameterizedTest
    @MethodSource("byteOrders")
    public void testIPv6PortIsWrittenInNetworkByteOrder(ByteOrder order) throws Exception {
        ByteBuffer buffer = allocate(Quiche.SIZEOF_SOCKADDR_IN6, order);

        assertThat(SockaddrIn.setIPv6(buffer, address("2001:db8::1"), PORT))
                .isEqualTo(Quiche.SIZEOF_SOCKADDR_IN6);

        assertPort(buffer, Quiche.SOCKADDR_IN6_OFFSETOF_SIN6_PORT);
    }

    @ParameterizedTest
    @MethodSource("byteOrders")
    public void testIPv4RoundTrip(ByteOrder order) throws Exception {
        ByteBuffer buffer = allocate(Quiche.SIZEOF_SOCKADDR_IN, order);
        InetAddress address = address("127.0.0.1");

        SockaddrIn.setIPv4(buffer, address, PORT);

        InetSocketAddress roundTrip = SockaddrIn.getIPv4(buffer, new byte[SockaddrIn.IPV4_ADDRESS_LENGTH]);
        assertThat(roundTrip).isEqualTo(new InetSocketAddress(address, PORT));
    }

    @ParameterizedTest
    @MethodSource("byteOrders")
    public void testIPv6RoundTrip(ByteOrder order) throws Exception {
        ByteBuffer buffer = allocate(Quiche.SIZEOF_SOCKADDR_IN6, order);
        InetAddress address = address("2001:db8::1");

        SockaddrIn.setIPv6(buffer, address, PORT);

        InetSocketAddress roundTrip = SockaddrIn.getIPv6(buffer,
                new byte[SockaddrIn.IPV6_ADDRESS_LENGTH], new byte[SockaddrIn.IPV4_ADDRESS_LENGTH]);
        assertThat(roundTrip.getPort()).isEqualTo(PORT);
        assertThat(roundTrip.getAddress().getAddress()).isEqualTo(address.getAddress());
    }

    @ParameterizedTest
    @MethodSource("byteOrders")
    public void testIPv4AddressInIPv6SockaddrRoundTrip(ByteOrder order) throws Exception {
        ByteBuffer buffer = allocate(Quiche.SIZEOF_SOCKADDR_IN6, order);

        // An Inet4Address is stored as an IPv4-mapped IPv6 address.
        assertThat(SockaddrIn.setIPv6(buffer, address("127.0.0.1"), PORT))
                .isEqualTo(Quiche.SIZEOF_SOCKADDR_IN6);

        assertPort(buffer, Quiche.SOCKADDR_IN6_OFFSETOF_SIN6_PORT);
        InetSocketAddress roundTrip = SockaddrIn.getIPv6(buffer,
                new byte[SockaddrIn.IPV6_ADDRESS_LENGTH], new byte[SockaddrIn.IPV4_ADDRESS_LENGTH]);
        assertThat(roundTrip.getPort()).isEqualTo(PORT);
        assertThat(roundTrip.getAddress()).isInstanceOf(Inet4Address.class);
        assertThat(roundTrip.getAddress().getHostAddress()).isEqualTo("127.0.0.1");
    }

    @ParameterizedTest
    @MethodSource("byteOrders")
    public void testIPv4MappedIPv6RoundTrip(ByteOrder order) throws Exception {
        ByteBuffer buffer = allocate(Quiche.SIZEOF_SOCKADDR_IN6, order);
        byte[] mapped = new byte[SockaddrIn.IPV6_ADDRESS_LENGTH];
        System.arraycopy(SockaddrIn.IPV4_MAPPED_IPV6_PREFIX, 0, mapped, 0,
                SockaddrIn.IPV4_MAPPED_IPV6_PREFIX.length);
        mapped[12] = 127;
        mapped[15] = 1;
        // InetAddress.getByAddress() collapses IPv4-mapped bytes to an Inet4Address, so create the
        // Inet6Address explicitly.
        InetAddress address = Inet6Address.getByAddress(null, mapped, 0);

        SockaddrIn.setIPv6(buffer, address, PORT);

        InetSocketAddress roundTrip = SockaddrIn.getIPv6(buffer,
                new byte[SockaddrIn.IPV6_ADDRESS_LENGTH], new byte[SockaddrIn.IPV4_ADDRESS_LENGTH]);
        assertThat(roundTrip.getPort()).isEqualTo(PORT);
        assertThat(roundTrip.getAddress()).isInstanceOf(Inet4Address.class);
        assertThat(roundTrip.getAddress().getHostAddress()).isEqualTo("127.0.0.1");
    }

    @ParameterizedTest
    @MethodSource("byteOrders")
    public void testGetIPv4ReadsPortInNetworkByteOrder(ByteOrder order) throws Exception {
        ByteBuffer buffer = allocate(Quiche.SIZEOF_SOCKADDR_IN, order);
        putPort(buffer, Quiche.SOCKADDR_IN_OFFSETOF_SIN_PORT);
        buffer.position(Quiche.SOCKADDR_IN_OFFSETOF_SIN_ADDR + Quiche.IN_ADDRESS_OFFSETOF_S_ADDR);
        buffer.put(new byte[] { 127, 0, 0, 1 });
        buffer.position(0);

        InetSocketAddress address = SockaddrIn.getIPv4(buffer, new byte[SockaddrIn.IPV4_ADDRESS_LENGTH]);
        assertThat(address).isEqualTo(new InetSocketAddress(InetAddress.getByAddress(new byte[] { 127, 0, 0, 1 }),
                PORT));
    }

    @ParameterizedTest
    @MethodSource("byteOrders")
    public void testGetIPv6ReadsPortInNetworkByteOrder(ByteOrder order) throws Exception {
        ByteBuffer buffer = allocate(Quiche.SIZEOF_SOCKADDR_IN6, order);
        putPort(buffer, Quiche.SOCKADDR_IN6_OFFSETOF_SIN6_PORT);
        buffer.position(Quiche.SOCKADDR_IN6_OFFSETOF_SIN6_ADDR + Quiche.IN6_ADDRESS_OFFSETOF_S6_ADDR);
        buffer.put(address("2001:db8::1").getAddress());
        buffer.position(0);

        InetSocketAddress address = SockaddrIn.getIPv6(buffer,
                new byte[SockaddrIn.IPV6_ADDRESS_LENGTH], new byte[SockaddrIn.IPV4_ADDRESS_LENGTH]);
        assertThat(address.getPort()).isEqualTo(PORT);
        assertThat(address.getAddress().getAddress()).isEqualTo(SockaddrInTest.address("2001:db8::1").getAddress());
    }

    static Stream<ByteOrder> byteOrders() {
        return Stream.of(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN);
    }

    private static ByteBuffer allocate(int size, ByteOrder order) {
        return ByteBuffer.allocateDirect(size).order(order);
    }

    private static void putPort(ByteBuffer buffer, int offset) {
        buffer.put(offset, PORT_HIGH_BYTE);
        buffer.put(offset + 1, PORT_LOW_BYTE);
    }

    private static void assertPort(ByteBuffer buffer, int offset) {
        assertThat(buffer.get(offset)).isEqualTo(PORT_HIGH_BYTE);
        assertThat(buffer.get(offset + 1)).isEqualTo(PORT_LOW_BYTE);
    }

    private static InetAddress address(String literal) throws Exception {
        return InetAddress.getByName(literal);
    }
}
