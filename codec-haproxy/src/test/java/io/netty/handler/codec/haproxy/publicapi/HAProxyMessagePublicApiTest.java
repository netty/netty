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
package io.netty.handler.codec.haproxy.publicapi;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.haproxy.HAProxyCommand;
import io.netty.handler.codec.haproxy.HAProxyMessage;
import io.netty.handler.codec.haproxy.HAProxyProtocolException;
import io.netty.handler.codec.haproxy.HAProxyProtocolVersion;
import io.netty.handler.codec.haproxy.HAProxyProxiedProtocol;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Exercises {@link HAProxyMessage#decodeHeader(ByteBuf)} and
 * {@link HAProxyMessage#decodeHeader(String)} from outside
 * {@code io.netty.handler.codec.haproxy}, so the methods must be public.
 */
public class HAProxyMessagePublicApiTest {

    @Test
    public void testDecodeV1FromOutsidePackage() {
        HAProxyMessage message = HAProxyMessage.decodeHeader(
                "PROXY TCP4 192.168.0.1 192.168.0.11 56324 443");
        try {
            assertThat(message.protocolVersion()).isEqualTo(HAProxyProtocolVersion.V1);
            assertThat(message.sourceAddress()).isEqualTo("192.168.0.1");
            assertThat(message.destinationAddress()).isEqualTo("192.168.0.11");
            assertThat(message.sourcePort()).isEqualTo(56324);
            assertThat(message.destinationPort()).isEqualTo(443);
        } finally {
            message.release();
        }
    }

    @Test
    public void testDecodeV2FromOutsidePackage() {
        byte[] header = v2Ipv4Header();
        ByteBuf buffer = Unpooled.wrappedBuffer(header);
        try {
            HAProxyMessage message = HAProxyMessage.decodeHeader(buffer);
            try {
                assertThat(message.protocolVersion()).isEqualTo(HAProxyProtocolVersion.V2);
                assertThat(message.sourceAddress()).isEqualTo("192.168.0.1");
                assertThat(message.destinationAddress()).isEqualTo("192.168.0.11");
                assertThat(message.sourcePort()).isEqualTo(56324);
                assertThat(message.destinationPort()).isEqualTo(443);
            } finally {
                message.release();
            }
            assertThat(buffer.readerIndex()).isEqualTo(header.length);
        } finally {
            buffer.release();
        }
    }

    @Test
    public void testRejectsInvalidBinaryPrefix() {
        byte[] header = v2Ipv4Header();
        header[0] = 0x00;
        ByteBuf buffer = Unpooled.wrappedBuffer(header);
        try {
            assertThatThrownBy(() -> HAProxyMessage.decodeHeader(buffer))
                    .isInstanceOf(HAProxyProtocolException.class)
                    .hasMessageContaining("binary prefix");
        } finally {
            buffer.release();
        }
    }

    @Test
    public void testRejectsTruncatedHeader() {
        byte[] header = v2Ipv4Header();
        header[14] = 0x00;
        header[15] = (byte) 0xff; // Address information length of 255, but the buffer is only 28 bytes.
        ByteBuf buffer = Unpooled.wrappedBuffer(header);
        try {
            assertThatThrownBy(() -> HAProxyMessage.decodeHeader(buffer))
                    .isInstanceOf(HAProxyProtocolException.class)
                    .hasMessageContaining("incomplete header");
        } finally {
            buffer.release();
        }
    }

    @Test
    public void testLeavesPayloadAfterHeaderUnread() {
        byte[] header = v2Ipv4Header();
        ByteBuf buffer = Unpooled.buffer(header.length + 4);
        try {
            buffer.writeBytes(header);
            buffer.writeBytes(new byte[] { 0x01, 0x02, 0x03, 0x04 });

            HAProxyMessage message = HAProxyMessage.decodeHeader(buffer);
            try {
                assertThat(message.sourceAddress()).isEqualTo("192.168.0.1");
                assertThat(buffer.readerIndex()).isEqualTo(header.length);
                assertThat(buffer.readableBytes()).isEqualTo(4);
                assertThat(buffer.readByte()).isEqualTo((byte) 0x01);
            } finally {
                message.release();
            }
        } finally {
            buffer.release();
        }
    }

    @Test
    public void testLocalCommandAdvancesReaderIndex() {
        byte[] header = v2LocalHeader();
        ByteBuf buffer = Unpooled.wrappedBuffer(header);
        try {
            HAProxyMessage message = HAProxyMessage.decodeHeader(buffer);
            try {
                assertThat(message.command()).isEqualTo(HAProxyCommand.LOCAL);
                assertThat(message.proxiedProtocol()).isEqualTo(HAProxyProxiedProtocol.UNKNOWN);
                assertThat(buffer.readerIndex()).isEqualTo(header.length);
            } finally {
                message.release();
            }
        } finally {
            buffer.release();
        }
    }

    @Test
    public void testUnknownProtocolAdvancesReaderIndex() {
        byte[] header = v2UnknownHeader();
        ByteBuf buffer = Unpooled.wrappedBuffer(header);
        try {
            HAProxyMessage message = HAProxyMessage.decodeHeader(buffer);
            try {
                assertThat(message.command()).isEqualTo(HAProxyCommand.PROXY);
                assertThat(message.proxiedProtocol()).isEqualTo(HAProxyProxiedProtocol.UNKNOWN);
                assertThat(buffer.readerIndex()).isEqualTo(header.length);
            } finally {
                message.release();
            }
        } finally {
            buffer.release();
        }
    }

    private static byte[] v2Ipv4Header() {
        byte[] header = new byte[28];
        header[0] = 0x0D;
        header[1] = 0x0A;
        header[2] = 0x0D;
        header[3] = 0x0A;
        header[4] = 0x00;
        header[5] = 0x0D;
        header[6] = 0x0A;
        header[7] = 0x51;
        header[8] = 0x55;
        header[9] = 0x49;
        header[10] = 0x54;
        header[11] = 0x0A;

        header[12] = 0x21; // v2, cmd=PROXY
        header[13] = 0x11; // TCP over IPv4

        header[14] = 0x00; // Remaining bytes
        header[15] = 0x0c;

        header[16] = (byte) 0xc0; // Source address
        header[17] = (byte) 0xa8;
        header[18] = 0x00;
        header[19] = 0x01;

        header[20] = (byte) 0xc0; // Destination address
        header[21] = (byte) 0xa8;
        header[22] = 0x00;
        header[23] = 0x0b;

        header[24] = (byte) 0xdc; // Source port
        header[25] = 0x04;

        header[26] = 0x01; // Destination port
        header[27] = (byte) 0xbb;
        return header;
    }

    private static byte[] v2LocalHeader() {
        byte[] header = v2BinaryPrefix();
        header[12] = 0x20; // v2, cmd=LOCAL
        header[13] = 0x00; // UNSPEC
        return header;
    }

    private static byte[] v2UnknownHeader() {
        byte[] header = v2BinaryPrefix();
        header[12] = 0x21; // v2, cmd=PROXY
        header[13] = 0x00; // UNKNOWN
        return header;
    }

    private static byte[] v2BinaryPrefix() {
        byte[] header = new byte[16];
        header[0] = 0x0D;
        header[1] = 0x0A;
        header[2] = 0x0D;
        header[3] = 0x0A;
        header[4] = 0x00;
        header[5] = 0x0D;
        header[6] = 0x0A;
        header[7] = 0x51;
        header[8] = 0x55;
        header[9] = 0x49;
        header[10] = 0x54;
        header[11] = 0x0A;
        return header;
    }
}
