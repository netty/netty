/*
 * Copyright 2020 The Netty Project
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

package io.netty.handler.codec.haproxy;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.EncoderException;
import io.netty.handler.codec.haproxy.HAProxyTLV.Type;
import io.netty.util.ByteProcessor;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static io.netty.handler.codec.haproxy.HAProxyConstants.*;
import static io.netty.handler.codec.haproxy.HAProxyMessageEncoder.*;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class HaProxyMessageEncoderTest {

    private static final int V2_HEADER_BYTES_LENGTH = 16;
    private static final int IPv4_ADDRESS_BYTES_LENGTH = 12;
    private static final int IPv6_ADDRESS_BYTES_LENGTH = 36;

    @Test
    public void testIPV4EncodeProxyV1() {
        EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V1, HAProxyCommand.PROXY, HAProxyProxiedProtocol.TCP4,
                "192.168.0.1", "192.168.0.11", 56324, 443);
        assertTrue(ch.writeOutbound(message));

        ByteBuf byteBuf = ch.readOutbound();

        assertEquals("PROXY TCP4 192.168.0.1 192.168.0.11 56324 443\r\n",
                     byteBuf.toString(CharsetUtil.US_ASCII));

        byteBuf.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testUnknownEncodeProxyV1() {
        EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V1, HAProxyCommand.PROXY, HAProxyProxiedProtocol.UNKNOWN,
                null, null, 0, 0);
        assertTrue(ch.writeOutbound(message));

        ByteBuf byteBuf = ch.readOutbound();

        assertEquals("PROXY UNKNOWN\r\n", byteBuf.toString(CharsetUtil.US_ASCII));

        // the encoded header can be decoded again
        EmbeddedChannel decoder = new EmbeddedChannel(new HAProxyMessageDecoder());
        assertTrue(decoder.writeInbound(byteBuf));
        HAProxyMessage decoded = decoder.readInbound();
        assertEquals(HAProxyProtocolVersion.V1, decoded.protocolVersion());
        assertEquals(HAProxyProxiedProtocol.UNKNOWN, decoded.proxiedProtocol());
        assertTrue(decoded.release());
        assertFalse(decoder.finish());
        assertFalse(ch.finish());
    }

    @Test
    public void testIPV6EncodeProxyV1() {
        EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V1, HAProxyCommand.PROXY, HAProxyProxiedProtocol.TCP6,
                "2001:0db8:85a3:0000:0000:8a2e:0370:7334", "1050:0:0:0:5:600:300c:326b", 56324, 443);
        assertTrue(ch.writeOutbound(message));

        ByteBuf byteBuf = ch.readOutbound();

        assertEquals("PROXY TCP6 2001:0db8:85a3:0000:0000:8a2e:0370:7334 1050:0:0:0:5:600:300c:326b 56324 443\r\n",
                     byteBuf.toString(CharsetUtil.US_ASCII));

        byteBuf.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testIPv4EncodeProxyV2() {
        EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.TCP4,
                "192.168.0.1", "192.168.0.11", 56324, 443);
        assertTrue(ch.writeOutbound(message));

        ByteBuf byteBuf = ch.readOutbound();

        // header
        byte[] headerBytes = ByteBufUtil.getBytes(byteBuf, 0, 12);
        assertArrayEquals(BINARY_PREFIX, headerBytes);

        // command
        byte commandByte = byteBuf.getByte(12);
        assertEquals(0x02, (commandByte & 0xf0) >> 4);
        assertEquals(0x01, commandByte & 0x0f);

        // transport protocol, address family
        byte transportByte = byteBuf.getByte(13);
        assertEquals(0x01, (transportByte & 0xf0) >> 4);
        assertEquals(0x01, transportByte & 0x0f);

        // source address length
        int sourceAddrLength = byteBuf.getUnsignedShort(14);
        assertEquals(12, sourceAddrLength);

        // source address
        byte[] sourceAddr = ByteBufUtil.getBytes(byteBuf, 16, 4);
        assertArrayEquals(new byte[] { (byte) 0xc0, (byte) 0xa8, 0x00, 0x01 }, sourceAddr);

        // destination address
        byte[] destAddr = ByteBufUtil.getBytes(byteBuf, 20, 4);
        assertArrayEquals(new byte[] { (byte) 0xc0, (byte) 0xa8, 0x00, 0x0b }, destAddr);

        // source port
        int sourcePort = byteBuf.getUnsignedShort(24);
        assertEquals(56324, sourcePort);

        // destination port
        int destPort = byteBuf.getUnsignedShort(26);
        assertEquals(443, destPort);

        byteBuf.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testIPv6EncodeProxyV2() {
        EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.TCP6,
                "2001:0db8:85a3:0000:0000:8a2e:0370:7334", "1050:0:0:0:5:600:300c:326b", 56324, 443);
        assertTrue(ch.writeOutbound(message));

        ByteBuf byteBuf = ch.readOutbound();

        // header
        byte[] headerBytes = ByteBufUtil.getBytes(byteBuf, 0, 12);
        assertArrayEquals(BINARY_PREFIX, headerBytes);

        // command
        byte commandByte = byteBuf.getByte(12);
        assertEquals(0x02, (commandByte & 0xf0) >> 4);
        assertEquals(0x01, commandByte & 0x0f);

        // transport protocol, address family
        byte transportByte = byteBuf.getByte(13);
        assertEquals(0x02, (transportByte & 0xf0) >> 4);
        assertEquals(0x01, transportByte & 0x0f);

        // source address length
        int sourceAddrLength = byteBuf.getUnsignedShort(14);
        assertEquals(IPv6_ADDRESS_BYTES_LENGTH, sourceAddrLength);

        // source address
        byte[] sourceAddr = ByteBufUtil.getBytes(byteBuf, 16, 16);
        assertArrayEquals(new byte[] {
                (byte) 0x20, (byte) 0x01, 0x0d, (byte) 0xb8,
                (byte) 0x85, (byte) 0xa3, 0x00, 0x00, 0x00, 0x00, (byte) 0x8a, 0x2e,
                0x03, 0x70, 0x73, 0x34
        }, sourceAddr);

        // destination address
        byte[] destAddr = ByteBufUtil.getBytes(byteBuf, 32, 16);
        assertArrayEquals(new byte[] {
                (byte) 0x10, (byte) 0x50, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                0x00, 0x05, 0x06, 0x00, 0x30, 0x0c, 0x32, 0x6b
        }, destAddr);

        // source port
        int sourcePort = byteBuf.getUnsignedShort(48);
        assertEquals(56324, sourcePort);

        // destination port
        int destPort = byteBuf.getUnsignedShort(50);
        assertEquals(443, destPort);

        byteBuf.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testUnixEncodeProxyV2() {
        EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.UNIX_STREAM,
                "/var/run/src.sock", "/var/run/dst.sock", 0, 0);
        assertTrue(ch.writeOutbound(message));

        ByteBuf byteBuf = ch.readOutbound();

        // header
        byte[] headerBytes = ByteBufUtil.getBytes(byteBuf, 0, 12);
        assertArrayEquals(BINARY_PREFIX, headerBytes);

        // command
        byte commandByte = byteBuf.getByte(12);
        assertEquals(0x02, (commandByte & 0xf0) >> 4);
        assertEquals(0x01, commandByte & 0x0f);

        // transport protocol, address family
        byte transportByte = byteBuf.getByte(13);
        assertEquals(0x03, (transportByte & 0xf0) >> 4);
        assertEquals(0x01, transportByte & 0x0f);

        // address length
        int addrLength = byteBuf.getUnsignedShort(14);
        assertEquals(TOTAL_UNIX_ADDRESS_BYTES_LENGTH, addrLength);

        // source address
        int srcAddrEnd = byteBuf.forEachByte(16, 108, ByteProcessor.FIND_NUL);
        assertEquals("/var/run/src.sock",
                     byteBuf.slice(16, srcAddrEnd - 16).toString(CharsetUtil.US_ASCII));

        // destination address
        int dstAddrEnd = byteBuf.forEachByte(124, 108, ByteProcessor.FIND_NUL);
        assertEquals("/var/run/dst.sock",
                     byteBuf.slice(124, dstAddrEnd - 124).toString(CharsetUtil.US_ASCII));

        byteBuf.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testTLVEncodeProxy() {
        EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        List<HAProxyTLV> tlvs = new ArrayList<HAProxyTLV>();

        ByteBuf helloWorld = Unpooled.copiedBuffer("hello world", CharsetUtil.US_ASCII);
        HAProxyTLV alpnTlv = new HAProxyTLV(Type.PP2_TYPE_ALPN, (byte) 0x01, helloWorld.copy());
        tlvs.add(alpnTlv);

        ByteBuf arbitrary = Unpooled.copiedBuffer("an arbitrary string", CharsetUtil.US_ASCII);
        HAProxyTLV authorityTlv = new HAProxyTLV(Type.PP2_TYPE_AUTHORITY, (byte) 0x01, arbitrary.copy());
        tlvs.add(authorityTlv);

        HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.TCP4,
                "192.168.0.1", "192.168.0.11", 56324, 443, tlvs);
        assertTrue(ch.writeOutbound(message));

        ByteBuf byteBuf = ch.readOutbound();

        // length
        assertEquals(byteBuf.getUnsignedShort(14), byteBuf.readableBytes() - V2_HEADER_BYTES_LENGTH);

        // skip to tlv section
        ByteBuf tlv = byteBuf.skipBytes(V2_HEADER_BYTES_LENGTH + IPv4_ADDRESS_BYTES_LENGTH);

        // alpn tlv
        assertEquals(alpnTlv.typeByteValue(), tlv.readByte());
        short bufLength = tlv.readShort();
        assertEquals(helloWorld.array().length, bufLength);
        assertEquals(helloWorld, tlv.readSlice(bufLength));

        // authority tlv
        assertEquals(authorityTlv.typeByteValue(), tlv.readByte());
        bufLength = tlv.readShort();
        assertEquals(arbitrary.array().length, bufLength);
        assertEquals(arbitrary, tlv.readSlice(bufLength));

        byteBuf.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testTLVEncodeMaxLength() {
        EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        // 12 bytes of addresses and ports + 3 bytes of TLV type and length + content = 65535
        HAProxyTLV tlv = new HAProxyTLV(Type.OTHER, (byte) 0xE0, Unpooled.wrappedBuffer(new byte[65520]));
        HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.TCP4,
                "192.168.0.1", "192.168.0.11", 56324, 443, Collections.singletonList(tlv));
        assertTrue(ch.writeOutbound(message));

        ByteBuf byteBuf = ch.readOutbound();
        assertEquals(65535, byteBuf.getUnsignedShort(14));
        assertEquals(V2_HEADER_BYTES_LENGTH + 65535, byteBuf.readableBytes());
        assertEquals(65520, byteBuf.getUnsignedShort(V2_HEADER_BYTES_LENGTH + IPv4_ADDRESS_BYTES_LENGTH + 1));

        byteBuf.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testTLVEncodeTooLong() {
        final EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        // A TLV length of 65536 would be written as 0 and its content parsed as further TLVs by the receiver.
        HAProxyTLV tlv = new HAProxyTLV(Type.OTHER, (byte) 0xE0, Unpooled.wrappedBuffer(new byte[65536]));
        final HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.TCP4,
                "192.168.0.1", "192.168.0.11", 56324, 443, Collections.singletonList(tlv));
        assertThrows(EncoderException.class, new Executable() {
            @Override
            public void execute() {
                ch.writeOutbound(message);
            }
        });
        assertEquals(0, message.refCnt());
        assertFalse(ch.finish());
    }

    @Test
    public void testTLVsEncodeTooLong() {
        final EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        // Each TLV fits in 16 bits but the address and TLV section does not.
        List<HAProxyTLV> tlvs = new ArrayList<HAProxyTLV>();
        tlvs.add(new HAProxyTLV(Type.OTHER, (byte) 0xE0, Unpooled.wrappedBuffer(new byte[40000])));
        tlvs.add(new HAProxyTLV(Type.OTHER, (byte) 0xE1, Unpooled.wrappedBuffer(new byte[40000])));
        final HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.UNIX_STREAM,
                "/var/run/src.sock", "/var/run/dst.sock", 0, 0, tlvs);
        assertThrows(EncoderException.class, new Executable() {
            @Override
            public void execute() {
                ch.writeOutbound(message);
            }
        });
        assertEquals(0, message.refCnt());
        assertFalse(ch.finish());
    }

    @Test
    public void testSslTLVEncodeProxy() {
        EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        List<HAProxyTLV> tlvs = new ArrayList<HAProxyTLV>();

        ByteBuf helloWorld = Unpooled.copiedBuffer("hello world", CharsetUtil.US_ASCII);
        HAProxyTLV alpnTlv = new HAProxyTLV(Type.PP2_TYPE_ALPN, (byte) 0x01, helloWorld.copy());
        tlvs.add(alpnTlv);

        ByteBuf arbitrary = Unpooled.copiedBuffer("an arbitrary string", CharsetUtil.US_ASCII);
        HAProxyTLV authorityTlv = new HAProxyTLV(Type.PP2_TYPE_AUTHORITY, (byte) 0x01, arbitrary.copy());
        tlvs.add(authorityTlv);

        ByteBuf sslContent = Unpooled.copiedBuffer("some ssl content", CharsetUtil.US_ASCII);
        HAProxySSLTLV haProxySSLTLV = new HAProxySSLTLV(1, (byte) 0x01, tlvs, sslContent.copy());

        HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.TCP4,
                "192.168.0.1", "192.168.0.11", 56324, 443,
                Collections.<HAProxyTLV>singletonList(haProxySSLTLV));
        assertTrue(ch.writeOutbound(message));

        ByteBuf byteBuf = ch.readOutbound();

        assertEquals(byteBuf.getUnsignedShort(14), byteBuf.readableBytes() - V2_HEADER_BYTES_LENGTH);
        ByteBuf tlv = byteBuf.skipBytes(V2_HEADER_BYTES_LENGTH + IPv4_ADDRESS_BYTES_LENGTH);

        // ssl tlv type
        assertEquals(haProxySSLTLV.typeByteValue(), tlv.readByte());

        // length
        int bufLength = tlv.readUnsignedShort();
        assertEquals(bufLength, tlv.readableBytes());

        // client, verify
        assertEquals(0x01, byteBuf.readByte());
        assertEquals(1, byteBuf.readInt());

        // alpn tlv
        assertEquals(alpnTlv.typeByteValue(), tlv.readByte());
        bufLength = tlv.readShort();
        assertEquals(helloWorld.array().length, bufLength);
        assertEquals(helloWorld, tlv.readSlice(bufLength));

        // authority tlv
        assertEquals(authorityTlv.typeByteValue(), tlv.readByte());
        bufLength = tlv.readShort();
        assertEquals(arbitrary.array().length, bufLength);
        assertEquals(arbitrary, tlv.readSlice(bufLength));

        byteBuf.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testReencodeDecodedNestedSslTlvsRoundTrips() {
        // PROXY v2 header with a top-level PP2_TYPE_SSL TLV that itself encapsulates a nested
        // PP2_TYPE_SSL TLV (which in turn encapsulates a PP2_TYPE_SSL_VERSION TLV) and a
        // PP2_TYPE_SSL_CN TLV. HAProxyMessage.readTlvs(...) flattens the two direct children of the
        // top-level SSL TLV into HAProxyMessage.tlvs() alongside the SSL TLV itself.
        byte[] bytes = {
                13, 10, 13, 10, 0, 13, 10, 81, 85, 73, 84, 10,
                33, 17,
                0, 43,
                127, 0, 0, 1, 127, 0, 0, 1, -55, -90, 7, 89,
                32, 0, 28,
                5, 0, 0, 0, 0,
                32, 0, 13,
                1, 0, 0, 0, 0,
                33, 0, 5, 84, 76, 83, 118, 49,
                34, 0, 4, 76, 69, 65, 70
        };
        int originalPayloadLength = ((bytes[14] & 0xff) << 8) | (bytes[15] & 0xff);

        ByteBuf original = Unpooled.wrappedBuffer(bytes);
        HAProxyMessage decoded = HAProxyMessage.decodeHeader(original);
        EmbeddedChannel encoder = new EmbeddedChannel(INSTANCE);
        EmbeddedChannel downstream = new EmbeddedChannel(new HAProxyMessageDecoder());
        try {
            // 3 flattened entries: the top-level SSL TLV, its nested SSL TLV child, and the SSL_CN child.
            assertEquals(3, decoded.tlvs().size());

            assertTrue(encoder.writeOutbound(decoded.retain()));
            ByteBuf encoded = encoder.readOutbound();

            // The declared v2 payload length must equal the number of bytes actually written, and must
            // match the original (valid) input length -- re-encoding a decoded message must not inflate
            // or shrink the frame.
            int declaredLength = encoded.getUnsignedShort(14);
            int actualPayloadBytes = encoded.readableBytes() - V2_HEADER_BYTES_LENGTH;
            assertEquals(originalPayloadLength, declaredLength);
            assertEquals(originalPayloadLength, actualPayloadBytes);

            // Append trailing application data that must never be consumed as PROXY protocol bytes.
            ByteBuf input = encoder.alloc().buffer();
            input.writeBytes(encoded, encoded.readerIndex(), encoded.readableBytes());
            String appDataString = "GET /ok\r\n";
            input.writeCharSequence(appDataString, CharsetUtil.US_ASCII);
            encoded.release();

            assertTrue(downstream.writeInbound(input));
            HAProxyMessage downstreamMsg = downstream.readInbound();
            assertEquals(3, downstreamMsg.tlvs().size());
            downstreamMsg.release();

            ByteBuf forwardedAppData = downstream.readInbound();
            assertEquals(appDataString, forwardedAppData.toString(CharsetUtil.US_ASCII));
            forwardedAppData.release();
            assertNull(downstream.readInbound());
        } finally {
            decoded.release();
            original.release();
            encoder.finishAndReleaseAll();
            downstream.finishAndReleaseAll();
        }
    }

    @Test
    public void testEncodeLocalProxyV2() {
        EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V2, HAProxyCommand.LOCAL, HAProxyProxiedProtocol.UNKNOWN,
                null, null, 0, 0);
        assertTrue(ch.writeOutbound(message));

        ByteBuf byteBuf = ch.readOutbound();

        // header
        byte[] headerBytes = new byte[12];
        byteBuf.readBytes(headerBytes);
        assertArrayEquals(BINARY_PREFIX, headerBytes);

        // command
        byte commandByte = byteBuf.readByte();
        assertEquals(0x02, (commandByte & 0xf0) >> 4);
        assertEquals(0x00, commandByte & 0x0f);

        // transport protocol, address family
        byte transportByte = byteBuf.readByte();
        assertEquals(0x00, transportByte);

        // source address length
        int sourceAddrLength = byteBuf.readUnsignedShort();
        assertEquals(0, sourceAddrLength);

        assertFalse(byteBuf.isReadable());

        byteBuf.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testInvalidIpV4Address() {
        final String invalidIpv4Address = "192.168.0.1234";
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                new HAProxyMessage(
                        HAProxyProtocolVersion.V1, HAProxyCommand.PROXY, HAProxyProxiedProtocol.TCP4,
                        invalidIpv4Address, "192.168.0.11", 56324, 443);
            }
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "2001:0db8:85a3:0000:0000:8a2e:0370:73345",
            "fe80::1%eth0",
            "::1%\r\nPROXY TCP4 10.0.0.1 10.0.0.2 1234 80",
            "::1%a b"
    })
    public void testInvalidIpV6Address(final String invalidIpv6Address) {
        final String fineIpv6Address = "1050:0:0:0:5:600:300c:326b";
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                new HAProxyMessage(
                        HAProxyProtocolVersion.V1, HAProxyCommand.PROXY, HAProxyProxiedProtocol.TCP6,
                        invalidIpv6Address, fineIpv6Address, 56324, 443);
            }
        });
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                new HAProxyMessage(
                        HAProxyProtocolVersion.V1, HAProxyCommand.PROXY, HAProxyProxiedProtocol.TCP6,
                        fineIpv6Address, invalidIpv6Address, 56324, 443);
            }
        });
    }

    @Test
    public void testV1IpV6ZoneIdIsFineInV2() throws Exception {
        String sourceAddress = "fe80::1";
        String destinationAddress = "::1";
        EmbeddedChannel ch = new EmbeddedChannel(INSTANCE);

        HAProxyMessage message = new HAProxyMessage(
                HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.TCP6,
                sourceAddress + "%eth0", destinationAddress + "%\r\nPROXY TCP4 10.0.0.1 10.0.0.2 1234 80",
                56324, 443);
        assertTrue(ch.writeOutbound(message));

        ByteBuf byteBuf = ch.readOutbound();

        // the zone ids are dropped, only the addresses are encoded
        assertEquals(V2_HEADER_BYTES_LENGTH + IPv6_ADDRESS_BYTES_LENGTH, byteBuf.readableBytes());
        assertEquals(IPv6_ADDRESS_BYTES_LENGTH, byteBuf.getUnsignedShort(14));
        assertArrayEquals(InetAddress.getByName(sourceAddress).getAddress(), ByteBufUtil.getBytes(byteBuf, 16, 16));
        assertArrayEquals(InetAddress.getByName(destinationAddress).getAddress(),
                ByteBufUtil.getBytes(byteBuf, 32, 16));
        assertEquals(56324, byteBuf.getUnsignedShort(48));
        assertEquals(443, byteBuf.getUnsignedShort(50));

        byteBuf.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testInvalidUnixAddress() {
        final String invalidUnixAddress = new String(new byte[UNIX_ADDRESS_BYTES_LENGTH + 1]);
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                new HAProxyMessage(
                        HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.UNIX_STREAM,
                        invalidUnixAddress, "/var/run/dst.sock", 0, 0);
            }
        });
    }

    @ParameterizedTest
    @ValueSource(chars = {'\r', '\n', ' '})
    public void testIllegalCharacterInV1UnixAddress(char illegal) {
        final String invalidUnixAddress = "/var/run/dst" + illegal + ".sock";
        final String fineUnixAddress = "/var/run/dst.sock";
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                new HAProxyMessage(
                        HAProxyProtocolVersion.V1, HAProxyCommand.PROXY, HAProxyProxiedProtocol.UNIX_STREAM,
                        invalidUnixAddress, fineUnixAddress, 0, 0);
            }
        });
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                new HAProxyMessage(
                        HAProxyProtocolVersion.V1, HAProxyCommand.PROXY, HAProxyProxiedProtocol.UNIX_STREAM,
                        fineUnixAddress, invalidUnixAddress, 0, 0);
            }
        });
    }

    @ParameterizedTest
    @ValueSource(chars = {'\r', '\n', ' '})
    public void testIllegalV1UnixCharactersAreFineInV2(char illegal) {
        final String suspectUnixAddress = "/var/run/dst" + illegal + ".sock";
        final String fineUnixAddress = "/var/run/dst.sock";
        new HAProxyMessage(
                HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.UNIX_STREAM,
                suspectUnixAddress, fineUnixAddress, 0, 0)
                .release();
        new HAProxyMessage(
                HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.UNIX_STREAM,
                fineUnixAddress, suspectUnixAddress, 0, 0)
                .release();
    }

    @Test
    public void testNullUnixAddress() {
        assertThrows(NullPointerException.class, new Executable() {
            @Override
            public void execute() {
                new HAProxyMessage(
                        HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.UNIX_STREAM,
                        null, null, 0, 0);
            }
        });
    }

    @Test
    public void testLongUnixAddress() {
        final String longUnixAddress = new String(new char[109]).replace("\0", "a");
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                new HAProxyMessage(
                        HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.UNIX_STREAM,
                        "source", longUnixAddress, 0, 0);
            }
        });
    }

    @Test
    public void testInvalidUnixPort() {
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                new HAProxyMessage(
                        HAProxyProtocolVersion.V2, HAProxyCommand.PROXY, HAProxyProxiedProtocol.UNIX_STREAM,
                        "/var/run/src.sock", "/var/run/dst.sock", 80, 443);
            }
        });
    }
}
