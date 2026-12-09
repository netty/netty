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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

public class QuicCoalescedPacketsTest {

    private static final int INITIAL = 0x00;
    private static final int ZERO_RTT = 0x10;
    private static final int HANDSHAKE = 0x20;
    private static final int RETRY = 0x30;
    private static final byte[] DCID = { 1, 2, 3, 4, 5, 6, 7, 8 };
    private static final byte[] SCID = { 9, 10, 11, 12 };

    @Test
    public void testHandshakeFollowedByShortHeader() {
        ByteBuf buf = Unpooled.buffer();
        try {
            writeLongHeaderPacket(buf, HANDSHAKE, null, 100, 2);
            int offset = buf.readableBytes();
            writeShortHeaderPacket(buf, 50);
            assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 0, buf.readableBytes())).isEqualTo(offset);
        } finally {
            buf.release();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 2, 4, 8 })
    public void testInitialZeroRttHandshakeFollowedByShortHeader(int varIntLength) {
        ByteBuf buf = Unpooled.buffer();
        try {
            writeLongHeaderPacket(buf, INITIAL, new byte[] { 42, 43, 44 }, 30, varIntLength);
            writeLongHeaderPacket(buf, ZERO_RTT, null, 40, varIntLength);
            writeLongHeaderPacket(buf, HANDSHAKE, null, 50, varIntLength);
            int offset = buf.readableBytes();
            writeShortHeaderPacket(buf, 60);
            assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 0, buf.readableBytes())).isEqualTo(offset);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testOffsetIsRelativeToIndex() {
        ByteBuf buf = Unpooled.buffer();
        try {
            buf.writeZero(7);
            writeLongHeaderPacket(buf, HANDSHAKE, null, 100, 2);
            int offset = buf.readableBytes() - 7;
            writeShortHeaderPacket(buf, 50);
            assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 7, buf.readableBytes() - 7))
                    .isEqualTo(offset);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testOnlyLongHeaderPackets() {
        ByteBuf buf = Unpooled.buffer();
        try {
            writeLongHeaderPacket(buf, INITIAL, new byte[0], 30, 1);
            writeLongHeaderPacket(buf, HANDSHAKE, null, 100, 2);
            assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 0, buf.readableBytes())).isEqualTo(-1);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testOnlyShortHeaderPacket() {
        ByteBuf buf = Unpooled.buffer();
        try {
            writeShortHeaderPacket(buf, 50);
            assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 0, buf.readableBytes())).isEqualTo(-1);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testLengthExceedsDatagram() {
        ByteBuf buf = Unpooled.buffer();
        try {
            writeLongHeaderPacket(buf, HANDSHAKE, null, 100, 2);
            writeShortHeaderPacket(buf, 50);
            // Pretend the datagram ends in the middle of the Handshake packet.
            assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 0, 60)).isEqualTo(-1);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testHugeLength() {
        ByteBuf buf = Unpooled.buffer();
        try {
            writeLongHeaderStart(buf, HANDSHAKE);
            // The largest possible 8 byte variable-length integer.
            buf.writeLong(0xffffffffffffffffL);
            writeShortHeaderPacket(buf, 50);
            assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 0, buf.readableBytes())).isEqualTo(-1);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testHugeTokenLength() {
        ByteBuf buf = Unpooled.buffer();
        try {
            writeLongHeaderStart(buf, INITIAL);
            buf.writeInt(0xbfffffff);
            writeShortHeaderPacket(buf, 50);
            assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 0, buf.readableBytes())).isEqualTo(-1);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testTruncatedHeaders() {
        ByteBuf buf = Unpooled.buffer();
        try {
            writeLongHeaderPacket(buf, INITIAL, new byte[] { 1, 2 }, 100, 4);
            writeShortHeaderPacket(buf, 50);
            // Cut the datagram at every position within the header of the Initial packet.
            int headerLength = 1 + 4 + 1 + DCID.length + 1 + SCID.length + 4 + 2 + 4;
            for (int length = 0; length <= headerLength; length++) {
                assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 0, length))
                        .as("length %d", length).isEqualTo(-1);
            }
        } finally {
            buf.release();
        }
    }

    @Test
    public void testConnectionIdLengthExceedsDatagram() {
        ByteBuf buf = Unpooled.buffer();
        try {
            buf.writeByte(0xc0 | HANDSHAKE);
            buf.writeInt(1);
            buf.writeByte(255);
            buf.writeZero(10);
            assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 0, buf.readableBytes())).isEqualTo(-1);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testUnknownVersion() {
        ByteBuf buf = Unpooled.buffer();
        try {
            writeLongHeaderPacket(buf, HANDSHAKE, null, 100, 2);
            buf.setInt(1, 0x6b3343cf);
            writeShortHeaderPacket(buf, 50);
            assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 0, buf.readableBytes())).isEqualTo(-1);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testVersionNegotiation() {
        ByteBuf buf = Unpooled.buffer();
        try {
            buf.writeByte(0x80);
            buf.writeInt(0);
            buf.writeByte(DCID.length).writeBytes(DCID);
            buf.writeByte(SCID.length).writeBytes(SCID);
            buf.writeInt(1);
            assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 0, buf.readableBytes())).isEqualTo(-1);
        } finally {
            buf.release();
        }
    }

    @Test
    public void testRetry() {
        ByteBuf buf = Unpooled.buffer();
        try {
            writeLongHeaderStart(buf, RETRY);
            buf.writeZero(16);
            writeShortHeaderPacket(buf, 50);
            assertThat(QuicCoalescedPackets.shortHeaderPacketOffset(buf, 0, buf.readableBytes())).isEqualTo(-1);
        } finally {
            buf.release();
        }
    }

    private static void writeLongHeaderStart(ByteBuf buf, int type) {
        buf.writeByte(0xc0 | type);
        buf.writeInt(1);
        buf.writeByte(DCID.length).writeBytes(DCID);
        buf.writeByte(SCID.length).writeBytes(SCID);
    }

    private static void writeLongHeaderPacket(ByteBuf buf, int type, byte[] token, int payloadLength,
                                              int varIntLength) {
        writeLongHeaderStart(buf, type);
        if (type == INITIAL) {
            writeVarInt(buf, token.length, varIntLength);
            buf.writeBytes(token);
        }
        writeVarInt(buf, payloadLength, varIntLength);
        // Packet number and payload, these are opaque for the parser.
        for (int i = 0; i < payloadLength; i++) {
            buf.writeByte(0xff);
        }
    }

    private static void writeShortHeaderPacket(ByteBuf buf, int length) {
        buf.writeByte(0x40);
        buf.writeBytes(DCID);
        buf.writeZero(length);
    }

    private static void writeVarInt(ByteBuf buf, long value, int length) {
        switch (length) {
            case 1:
                buf.writeByte((int) value);
                break;
            case 2:
                buf.writeShort((int) (0x4000 | value));
                break;
            case 4:
                buf.writeInt((int) (0x80000000L | value));
                break;
            case 8:
                buf.writeLong(0xc000000000000000L | value);
                break;
            default:
                throw new IllegalArgumentException();
        }
    }
}
