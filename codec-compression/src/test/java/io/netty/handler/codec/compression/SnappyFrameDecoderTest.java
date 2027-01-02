/*
 * Copyright 2012 The Netty Project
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
package io.netty.handler.codec.compression;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SnappyFrameDecoderTest {
    private EmbeddedChannel channel;

    @BeforeEach
    public void initChannel() {
        channel = new EmbeddedChannel(createDecoder());
    }

    protected ChannelHandler createDecoder() {
        return new SnappyFrameDecoder();
    }

    @AfterEach
    public void tearDown() {
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testReservedUnskippableChunkTypeCausesError() {
        final ByteBuf in = Unpooled.wrappedBuffer(new byte[] {
            0x03, 0x01, 0x00, 0x00, 0x00
        });

        assertThrows(DecompressionException.class, new Executable() {
            @Override
            public void execute() {
                channel.writeInbound(in);
            }
        });
    }

    @Test
    public void testInvalidStreamIdentifierLength() {
        final ByteBuf in = Unpooled.wrappedBuffer(new byte[] {
            -0x80, 0x05, 0x00, 0x00, 'n', 'e', 't', 't', 'y'
        });

        assertThrows(DecompressionException.class, new Executable() {
            @Override
            public void execute() {
                channel.writeInbound(in);
            }
        });
    }

    @Test
    public void testInvalidStreamIdentifierValue() {
        final ByteBuf in = Unpooled.wrappedBuffer(new byte[] {
            (byte) 0xff, 0x06, 0x00, 0x00, 's', 'n', 'e', 't', 't', 'y'
        });

        assertThrows(DecompressionException.class, new Executable() {
            @Override
            public void execute() {
                channel.writeInbound(in);
            }
        });
    }

    @Test
    public void testReservedSkippableBeforeStreamIdentifier() {
        final ByteBuf in = Unpooled.wrappedBuffer(new byte[] {
            -0x7f, 0x06, 0x00, 0x00, 's', 'n', 'e', 't', 't', 'y'
        });

        assertThrows(DecompressionException.class, new Executable() {
            @Override
            public void execute() {
                channel.writeInbound(in);
            }
        });
    }

    @Test
    public void testUncompressedDataBeforeStreamIdentifier() {
        final ByteBuf in = Unpooled.wrappedBuffer(new byte[] {
            0x01, 0x05, 0x00, 0x00, 'n', 'e', 't', 't', 'y'
        });

        assertThrows(DecompressionException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                channel.writeInbound(in);
            }
        });
    }

    @Test
    public void testCompressedDataBeforeStreamIdentifier() {
        final ByteBuf in = Unpooled.wrappedBuffer(new byte[] {
            0x00, 0x05, 0x00, 0x00, 'n', 'e', 't', 't', 'y'
        });

        assertThrows(DecompressionException.class, new Executable() {
            @Override
            public void execute() {
                channel.writeInbound(in);
            }
        });
    }

    @Test
    public void testReservedSkippableSkipsInput() {
        ByteBuf in = Unpooled.wrappedBuffer(new byte[] {
           (byte) 0xff, 0x06, 0x00, 0x00, 0x73, 0x4e, 0x61, 0x50, 0x70, 0x59,
           -0x7f, 0x05, 0x00, 0x00, 'n', 'e', 't', 't', 'y'
        });

        assertFalse(channel.writeInbound(in));
        assertNull(channel.readInbound());

        assertFalse(in.isReadable());
    }

    @Test
    public void testUncompressedDataAppendsToOut() {
        ByteBuf in = Unpooled.wrappedBuffer(new byte[] {
           (byte) 0xff, 0x06, 0x00, 0x00, 0x73, 0x4e, 0x61, 0x50, 0x70, 0x59,
            0x01, 0x09, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 'n', 'e', 't', 't', 'y'
        });

        assertTrue(channel.writeInbound(in));

        ByteBuf expected = Unpooled.wrappedBuffer(new byte[] { 'n', 'e', 't', 't', 'y' });
        ByteBuf actual = channel.readInbound();
        assertEquals(expected, actual);

        expected.release();
        actual.release();
    }

    @Test
    public void testCompressedDataDecodesAndAppendsToOut() {
        ByteBuf in = Unpooled.wrappedBuffer(new byte[] {
           (byte) 0xff, 0x06, 0x00, 0x00, 0x73, 0x4e, 0x61, 0x50, 0x70, 0x59,
            0x00, 0x0B, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
                  0x05, // preamble length
                  0x04 << 2, // literal tag + length
                  0x6e, 0x65, 0x74, 0x74, 0x79 // "netty"
        });

        assertTrue(channel.writeInbound(in));

        ByteBuf expected = Unpooled.wrappedBuffer(new byte[] { 'n', 'e', 't', 't', 'y' });
        ByteBuf actual = channel.readInbound();

        assertEquals(expected, actual);

        expected.release();
        actual.release();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void consecutiveCompressedChunksPreserveInputBoundsAndMarks(boolean validateChecksums) {
        EmbeddedChannel decoder = new EmbeddedChannel(new SnappyFrameDecoder(validateChecksums));
        ByteBuf in = Unpooled.buffer();
        ByteBuf expected = Unpooled.buffer();
        try {
            in.writeByte(0xff).writeMediumLE(6).writeBytes(new byte[] { 's', 'N', 'a', 'P', 'p', 'Y' });
            for (int value = 1; value <= 2; value++) {
                expected.clear();
                for (int i = 0; i < 33; i++) {
                    expected.writeByte(value);
                }
                expected.writeByte(42);
                // One literal, four copies of eight bytes each, then a trailing literal.
                in.writeByte(0).writeMediumLE(4 + 17).writeIntLE(Snappy.calculateChecksum(expected));
                in.writeByte(34).writeByte(0).writeByte(value);
                for (int i = 0; i < 4; i++) {
                    in.writeByte(2 | 7 << 2).writeShortLE(1);
                }
                in.writeByte(0).writeByte(42);
            }
            int end = in.writerIndex();
            in.markReaderIndex().markWriterIndex();
            assertThat(decoder.writeInbound(in.retain())).isTrue();
            assertThat(in.readerIndex()).isEqualTo(end);
            assertThat(in.writerIndex()).isEqualTo(end);
            assertThat(in.resetReaderIndex().readerIndex()).isZero();
            assertThat(in.resetWriterIndex().writerIndex()).isEqualTo(end);
            for (int value = 1; value <= 2; value++) {
                ByteBuf decoded = decoder.readInbound();
                try {
                    assertThat(decoded.readableBytes()).isEqualTo(34);
                    for (int i = 0; i < 33; i++) {
                        assertThat(decoded.readUnsignedByte()).isEqualTo((short) value);
                    }
                    assertThat(decoded.readByte()).isEqualTo((byte) 42);
                } finally {
                    decoded.release();
                }
            }
            assertThat(decoder.inboundMessages()).isEmpty();
        } finally {
            decoder.finishAndReleaseAll();
            expected.release();
            in.release();
        }
    }

    @Test
    public void testCompressedDataLargerThanAnyValidChunkThrowsException() {
        // Only the chunk header is sent, the declared length alone must be rejected.
        final ByteBuf in = Unpooled.wrappedBuffer(new byte[] {
            (byte) 0xff, 0x06, 0x00, 0x00, 0x73, 0x4e, 0x61, 0x50, 0x70, 0x59,
            0x00, 0x0a, 0x00, 0x06 // 4 + 5 + 6 * 65536 + 1
        });

        assertThrows(DecompressionException.class, new Executable() {
            @Override
            public void execute() {
                channel.writeInbound(in);
            }
        });
    }

    @Test
    public void testLeastEfficientCompressedDataDecodes() {
        ByteBuf in = Unpooled.buffer();
        in.writeBytes(new byte[] { (byte) 0xff, 0x06, 0x00, 0x00, 0x73, 0x4e, 0x61, 0x50, 0x70, 0x59 });
        in.writeByte(0x00);
        in.writeMediumLE(4 + 3 + 6 * 65536);
        in.writeInt(0); // checksum, not validated
        in.writeBytes(new byte[] { (byte) 0x80, (byte) 0x80, 0x04 }); // preamble length: 65536
        for (int i = 0; i < 65536; i++) {
            in.writeByte(63 << 2); // literal tag, length in the next 4 bytes
            in.writeIntLE(0); // length - 1
            in.writeByte('a');
        }

        assertTrue(channel.writeInbound(in));

        ByteBuf actual = channel.readInbound();
        assertEquals(65536, actual.readableBytes());
        actual.release();
    }

    @ParameterizedTest
    @CsvSource({
            "false, 0", "false, 1", "false, 2", "false, 3", "false, 4",
            "true, 0", "true, 1", "true, 2", "true, 3", "true, 4"
    })
    public void testCompressedDataWithTooShortChunkLengthThrowsException(
            boolean validateChecksums, int chunkLength) {
        assertInvalidChunkLength(validateChecksums, (byte) 0x00, chunkLength);
    }

    @ParameterizedTest
    @CsvSource({
            "false, 0", "false, 1", "false, 2", "false, 3",
            "true, 0", "true, 1", "true, 2", "true, 3"
    })
    public void testUncompressedDataWithTooShortChunkLengthThrowsException(
            boolean validateChecksums, int chunkLength) {
        assertInvalidChunkLength(validateChecksums, (byte) 0x01, chunkLength);
    }

    // The following two tests differ in only the checksum provided for the literal
    // uncompressed string "netty"

    @Test
    public void testInvalidChecksumThrowsException() {
        final EmbeddedChannel channel = new EmbeddedChannel(createDecoder(true));
        try {
            // checksum here is presented as 0
            final ByteBuf in = Unpooled.wrappedBuffer(new byte[]{
                    (byte) 0xff, 0x06, 0x00, 0x00, 0x73, 0x4e, 0x61, 0x50, 0x70, 0x59,
                    0x01, 0x09, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 'n', 'e', 't', 't', 'y'
            });

            assertThrows(DecompressionException.class, new Executable() {
                @Override
                public void execute() {
                    channel.writeInbound(in);
                }
            });
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void testInvalidChecksumDoesNotThrowException() {
        EmbeddedChannel channel = new EmbeddedChannel(createDecoder(true));
        try {
            // checksum here is presented as a282986f (little endian)
            ByteBuf in = Unpooled.wrappedBuffer(new byte[]{
                    (byte) 0xff, 0x06, 0x00, 0x00, 0x73, 0x4e, 0x61, 0x50, 0x70, 0x59,
                    0x01, 0x09, 0x00, 0x00, 0x6f, -0x68, 0x2e, -0x47, 'n', 'e', 't', 't', 'y'
            });

            assertTrue(channel.writeInbound(in));
            ByteBuf expected = Unpooled.wrappedBuffer(new byte[] { 'n', 'e', 't', 't', 'y' });
            ByteBuf actual = channel.readInbound();
            assertEquals(expected, actual);

            expected.release();
            actual.release();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    protected ChannelHandler createDecoder(boolean validateChecksums) {
        return new SnappyFrameDecoder(validateChecksums);
    }

    private void assertInvalidChunkLength(boolean validateChecksums, byte chunkType, int chunkLength) {
        final EmbeddedChannel channel = new EmbeddedChannel(createDecoder(validateChecksums));
        try {
            final ByteBuf in = channel.alloc().buffer(14 + chunkLength);

            // Snappy stream identifier chunk: type 0xff, 3-byte little-endian length 6, payload "sNaPpY".
            in.writeByte(0xff);
            in.writeMediumLE(6);
            in.writeByte('s');
            in.writeByte('N');
            in.writeByte('a');
            in.writeByte('P');
            in.writeByte('p');
            in.writeByte('Y');

            // Invalid data chunk header: caller-supplied type and too-short 3-byte little-endian length.
            in.writeByte(chunkType);
            in.writeMediumLE(chunkLength);
            in.writeZero(chunkLength);

            assertThrows(DecompressionException.class, new Executable() {
                @Override
                public void execute() {
                    channel.writeInbound(in);
                }
            });
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
