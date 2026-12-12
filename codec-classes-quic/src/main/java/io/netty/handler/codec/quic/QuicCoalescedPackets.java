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

/**
 * Finds the boundaries of QUIC packets that were coalesced into a single UDP datagram.
 *
 * @see <a href="https://www.rfc-editor.org/rfc/rfc9000#section-12.2">RFC 9000, Section 12.2</a>
 */
final class QuicCoalescedPackets {

    private static final int HEADER_FORM_LONG = 0x80;
    private static final int LONG_PACKET_TYPE_MASK = 0x30;
    // Long packet types of QUIC version 1, see https://www.rfc-editor.org/rfc/rfc9000#section-17.2
    private static final int LONG_PACKET_TYPE_INITIAL = 0x00;
    private static final int LONG_PACKET_TYPE_RETRY = 0x30;
    private static final int QUIC_VERSION_1 = 0x00000001;

    private QuicCoalescedPackets() {
    }

    /**
     * Returns the offset, relative to {@code index}, of a short header (1-RTT) packet that follows one or more
     * long header packets in the datagram that is stored in {@code buf} at {@code index} with {@code length} bytes.
     * <p>
     * The fields that are read are not protected by header protection, so this can be done before the packets are
     * decrypted. Returns {@code -1} if the datagram does not start with a long header packet, contains no short header
     * packet, uses a QUIC version other than 1, or can't be parsed. The datagram is not validated otherwise, that is
     * left to quiche.
     */
    static int shortHeaderPacketOffset(ByteBuf buf, int index, int length) {
        final int end = index + length;
        int offset = index;
        while (offset < end) {
            if ((buf.getUnsignedByte(offset) & HEADER_FORM_LONG) == 0) {
                // A short header packet has no length field, so it is always the last packet of the datagram.
                return offset == index ? -1 : offset - index;
            }
            offset = longHeaderPacketEnd(buf, offset, end);
            if (offset < 0) {
                return -1;
            }
        }
        return -1;
    }

    /**
     * Returns the index right after the long header packet that starts at {@code offset}, or {@code -1} if the
     * packet can't be parsed or does not end within the datagram.
     */
    private static int longHeaderPacketEnd(ByteBuf buf, int offset, int end) {
        // First byte and version.
        if (end - offset < 5) {
            return -1;
        }
        int packetType = buf.getUnsignedByte(offset) & LONG_PACKET_TYPE_MASK;
        if (buf.getInt(offset + 1) != QUIC_VERSION_1 || packetType == LONG_PACKET_TYPE_RETRY) {
            // Version negotiation and retry packets have no length field and are never followed by other packets.
            return -1;
        }
        offset += 5;

        // Destination and source connection ID, each prefixed with a one byte length.
        for (int i = 0; i < 2; i++) {
            if (offset >= end) {
                return -1;
            }
            offset += 1 + buf.getUnsignedByte(offset);
        }

        if (packetType == LONG_PACKET_TYPE_INITIAL) {
            // Token, prefixed with a variable-length integer.
            long tokenLength = readVarInt(buf, offset, end);
            if (tokenLength < 0) {
                return -1;
            }
            offset += varIntLength(buf, offset);
            if (tokenLength > end - offset) {
                return -1;
            }
            offset += (int) tokenLength;
        }

        // Length of the packet number and payload.
        long payloadLength = readVarInt(buf, offset, end);
        if (payloadLength < 0) {
            return -1;
        }
        offset += varIntLength(buf, offset);
        if (payloadLength > end - offset) {
            return -1;
        }
        return offset + (int) payloadLength;
    }

    private static int varIntLength(ByteBuf buf, int offset) {
        return 1 << (buf.getUnsignedByte(offset) >> 6);
    }

    /**
     * Reads a variable-length integer, see <a href="https://www.rfc-editor.org/rfc/rfc9000#section-16">RFC 9000,
     * Section 16</a>. Returns {@code -1} if it does not fit within the datagram.
     */
    private static long readVarInt(ByteBuf buf, int offset, int end) {
        if (offset >= end) {
            return -1;
        }
        int length = varIntLength(buf, offset);
        if (length > end - offset) {
            return -1;
        }
        long value = buf.getUnsignedByte(offset) & 0x3f;
        for (int i = 1; i < length; i++) {
            value = (value << 8) | buf.getUnsignedByte(offset + i);
        }
        return value;
    }
}
