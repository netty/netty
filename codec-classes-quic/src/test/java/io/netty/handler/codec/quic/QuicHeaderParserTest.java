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

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public class QuicHeaderParserTest {

    private static final InetSocketAddress SENDER = new InetSocketAddress("127.0.0.1", 9999);
    private static final InetSocketAddress RECIPIENT = new InetSocketAddress("127.0.0.1", 8888);

    private static final QuicHeaderParser.QuicHeaderProcessor FAILING_PROCESSOR =
            (sender, recipient, packet, type, version, scid, dcid, token) ->
                    fail("Should not be able to parse the header out of a truncated packet");

    // Long header packet with header form (1) + fixed bit (1) + INITIAL packet type (00), version 1, but the
    // buffer stops right before the "Destination Connection ID Length" byte is present.
    //
    // The buffer capacity exactly matches what is written (no spare capacity), so that a read which is not
    // correctly bounds-checked reads past the backing array and fails with a raw IndexOutOfBoundsException
    // rather than the expected QuicException.
    private static ByteBuf truncatedBeforeDestinationConnectionIdLength() {
        ByteBuf buffer = Unpooled.buffer(5, 5);
        buffer.writeByte(0x80); // header form = 1, fixed bit = 0, type-specific bits = 0 (INITIAL)
        buffer.writeInt(1); // version
        return buffer;
    }

    // Same as above but includes a (zero-length) destination connection id, and stops right before the
    // "Source Connection ID Length" byte is present.
    private static ByteBuf truncatedBeforeSourceConnectionIdLength() {
        ByteBuf buffer = Unpooled.buffer(6, 6);
        buffer.writeByte(0x80);
        buffer.writeInt(1);
        buffer.writeByte(0); // destination connection id length == 0
        return buffer;
    }

    @Test
    public void testThrowsOnTruncatedDestinationConnectionIdLength() throws Exception {
        ByteBuf packet = truncatedBeforeDestinationConnectionIdLength();
        try (QuicHeaderParser parser = new QuicHeaderParser(20)) {
            assertThrows(QuicException.class, () ->
                    parser.parse(SENDER, RECIPIENT, packet, FAILING_PROCESSOR));
        } finally {
            packet.release();
        }
    }

    @Test
    public void testThrowsOnTruncatedSourceConnectionIdLength() throws Exception {
        ByteBuf packet = truncatedBeforeSourceConnectionIdLength();
        try (QuicHeaderParser parser = new QuicHeaderParser(20)) {
            assertThrows(QuicException.class, () ->
                    parser.parse(SENDER, RECIPIENT, packet, FAILING_PROCESSOR));
        } finally {
            packet.release();
        }
    }

    @Test
    public void testParseShortHeaderWithNonZeroReaderIndex() throws Exception {
        ByteBuf packet = Unpooled.buffer();
        try {
            // Prefix bytes that should be ignored because readerIndex > 0.
            packet.writeBytes(new byte[] { (byte) 0xfe, (byte) 0xed, (byte) 0xfa, (byte) 0xce });
            int startIndex = packet.writerIndex();
            packet.writeByte(0x40); // short header (header form = 0, fixed bit = 1)
            byte[] expectedDcid = { 0x11, 0x22, 0x33, 0x44 };
            packet.writeBytes(expectedDcid);
            packet.readerIndex(startIndex);

            AtomicBoolean called = new AtomicBoolean();
            try (QuicHeaderParser parser = new QuicHeaderParser(expectedDcid.length)) {
                parser.parse(SENDER, RECIPIENT, packet,
                        (sender, recipient, p, type, version, scid, dcid, token) -> {
                            called.set(true);
                            assertEquals(QuicPacketType.SHORT, type);
                            assertEquals(0L, version);
                            assertEquals(0, scid.readableBytes());
                            assertEquals(0, token.readableBytes());
                            assertEquals(expectedDcid.length, dcid.readableBytes());
                            for (int i = 0; i < expectedDcid.length; i++) {
                                assertEquals(expectedDcid[i], dcid.getByte(dcid.readerIndex() + i));
                            }
                        });
            }
            assertTrue(called.get());

            // Also verify QuicCodecDispatcher.getDestinationConnectionId with readerIndex > 0.
            ByteBuf dcid = QuicCodecDispatcher.getDestinationConnectionId(packet, expectedDcid.length);
            assertNotNull(dcid);
            assertEquals(expectedDcid.length, dcid.readableBytes());
            for (int i = 0; i < expectedDcid.length; i++) {
                assertEquals(expectedDcid[i], dcid.getByte(dcid.readerIndex() + i));
            }
        } finally {
            packet.release();
        }
    }

    @Test
    public void testParseLongHeaderInitialWithNonZeroReaderIndex() throws Exception {
        ByteBuf packet = Unpooled.buffer();
        try {
            packet.writeBytes(new byte[] { 0x01, 0x02, 0x03, 0x04, 0x05 });
            int startIndex = packet.writerIndex();
            packet.writeByte(0xc0); // long header INITIAL
            packet.writeInt(1); // version 1
            packet.writeByte(2).writeShort(0x0a0b); // dcid
            packet.writeByte(3).writeMedium(0x0c0d0e); // scid
            packet.writeByte(2).writeShort(0x1122); // token (varint len = 2)
            packet.readerIndex(startIndex);

            AtomicBoolean called = new AtomicBoolean();
            try (QuicHeaderParser parser = new QuicHeaderParser(2)) {
                parser.parse(SENDER, RECIPIENT, packet,
                        (sender, recipient, p, type, version, scid, dcid, token) -> {
                            called.set(true);
                            assertEquals(QuicPacketType.INITIAL, type);
                            assertEquals(1L, version);
                            assertEquals(2, dcid.readableBytes());
                            assertEquals((short) 0x0a0b, dcid.getShort(dcid.readerIndex()));
                            assertEquals(3, scid.readableBytes());
                            assertEquals(0x0c0d0e, scid.getUnsignedMedium(scid.readerIndex()));
                            assertEquals(2, token.readableBytes());
                            assertEquals((short) 0x1122, token.getShort(token.readerIndex()));
                        });
            }
            assertTrue(called.get());
        } finally {
            packet.release();
        }
    }

    @Test
    public void testParseRetryWithNonZeroReaderIndex() throws Exception {
        ByteBuf packet = Unpooled.buffer();
        try {
            packet.writeBytes(new byte[] { 0x01, 0x02, 0x03 });
            int startIndex = packet.writerIndex();
            packet.writeByte(0xf0); // long header RETRY (type bits 0x30)
            packet.writeInt(1); // version 1
            packet.writeByte(1).writeByte(0x42); // dcid
            packet.writeByte(1).writeByte(0x24); // scid
            packet.writeBytes(new byte[] { 0x55, 0x66, 0x77 }); // 3-byte retry token
            packet.writeZero(16); // 16-byte AES-128-GCM integrity tag
            packet.readerIndex(startIndex);

            AtomicBoolean called = new AtomicBoolean();
            try (QuicHeaderParser parser = new QuicHeaderParser(1)) {
                parser.parse(SENDER, RECIPIENT, packet,
                        (sender, recipient, p, type, version, scid, dcid, token) -> {
                            called.set(true);
                            assertEquals(QuicPacketType.RETRY, type);
                            assertEquals(3, token.readableBytes());
                            assertEquals(0x55, token.getByte(token.readerIndex()));
                            assertEquals(0x66, token.getByte(token.readerIndex() + 1));
                            assertEquals(0x77, token.getByte(token.readerIndex() + 2));
                        });
            }
            assertTrue(called.get());
        } finally {
            packet.release();
        }
    }

    @Test
    public void testSliceCidThrowsWhenNotEnoughBytesAfterNonZeroReaderIndex() {
        ByteBuf packet = Unpooled.buffer();
        try {
            packet.writeZero(4);
            int startIndex = packet.writerIndex();
            packet.writeByte(0x40);
            packet.writeZero(3); // only 3 bytes of CID
            packet.readerIndex(startIndex);

            assertThrows(QuicException.class, () -> QuicHeaderParser.sliceCid(packet, startIndex + 1, 4));
        } finally {
            packet.release();
        }
    }
}
