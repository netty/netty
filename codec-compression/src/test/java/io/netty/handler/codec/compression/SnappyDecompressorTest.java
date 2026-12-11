/*
 * Copyright 2025 The Netty Project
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
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class SnappyDecompressorTest extends AbstractDecompressorTest {
    @Override
    protected ChannelHandler createCompressor() {
        return new SnappyFrameEncoder();
    }

    @Override
    protected Decompressor.AbstractDecompressorBuilder createDecompressor() {
        return SnappyFrameDecompressor.builder();
    }

    @ParameterizedTest
    @CsvSource({
            "false, 0", "false, 1", "false, 2", "false, 3", "false, 4",
            "true, 0", "true, 1", "true, 2", "true, 3", "true, 4"
    })
    public void testCompressedDataWithTooShortChunkLengthThrowsException(
            boolean validateChecksums, int chunkLength) throws Exception {
        assertInvalidChunkLength(validateChecksums, (byte) 0x00, chunkLength);
    }

    @ParameterizedTest
    @CsvSource({
            "false, 0", "false, 1", "false, 2", "false, 3",
            "true, 0", "true, 1", "true, 2", "true, 3"
    })
    public void testUncompressedDataWithTooShortChunkLengthThrowsException(
            boolean validateChecksums, int chunkLength) throws Exception {
        assertInvalidChunkLength(validateChecksums, (byte) 0x01, chunkLength);
    }

    @Test
    public void testInvalidChecksumThrowsException() throws Exception {
        try (Decompressor decompressor = SnappyFrameDecompressor.builder()
                .validateChecksums(true).build(ByteBufAllocator.DEFAULT)) {
            ByteBuf in = uncompressedDataWithChecksum(0, 0, 0, 0);

            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            assertThrows(DecompressionException.class, () -> decompressor.addInput(in));
        }
    }

    @Test
    public void testValidChecksumProducesOutput() throws Exception {
        try (Decompressor decompressor = SnappyFrameDecompressor.builder()
                .validateChecksums(true).build(ByteBufAllocator.DEFAULT)) {
            ByteBuf in = uncompressedDataWithChecksum(0x6f, -0x68, 0x2e, -0x47);

            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            decompressor.addInput(in);
            assertEquals(Decompressor.Status.NEED_OUTPUT, decompressor.status());

            ByteBuf expected = Unpooled.wrappedBuffer(new byte[] { 'n', 'e', 't', 't', 'y' });
            ByteBuf actual = decompressor.takeOutput();
            try {
                assertEquals(expected, actual);
            } finally {
                expected.release();
                actual.release();
            }

            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            decompressor.endOfInput();
            assertEquals(Decompressor.Status.COMPLETE, decompressor.status());
        }
    }

    @Test
    public void testEndOfInputWithPartialFrameHeaderThrowsException() throws Exception {
        assertTruncated(Unpooled.wrappedBuffer(new byte[] { (byte) 0xff, 0x06 }));
    }

    @Test
    public void testEndOfInputWithPartialStreamIdentifierThrowsException() throws Exception {
        assertTruncated(Unpooled.wrappedBuffer(new byte[] { (byte) 0xff, 0x06, 0x00, 0x00, 's', 'N' }));
    }

    @Test
    public void testEndOfInputWithPartialUncompressedDataThrowsException() throws Exception {
        assertTruncated(Unpooled.wrappedBuffer(new byte[] {
                (byte) 0xff, 0x06, 0x00, 0x00, 's', 'N', 'a', 'P', 'p', 'Y',
                0x01, 0x09, 0x00, 0x00, 0x00, 0x00
        }));
    }

    @Test
    public void testEndOfInputWithPartialSkippableChunkThrowsException() throws Exception {
        assertTruncated(Unpooled.wrappedBuffer(new byte[] {
                (byte) 0xff, 0x06, 0x00, 0x00, 's', 'N', 'a', 'P', 'p', 'Y',
                (byte) 0x81, 0x05, 0x00, 0x00, 'n', 'e'
        }));
    }

    @ParameterizedTest
    @CsvSource({
            // preamble declares 5 bytes, chunk has no tag
            "false, 05, ''", "true, 05, ''",
            // preamble declares 5 bytes, literal tag for 5 bytes with only 2 bytes of payload
            "false, 05106e65, ''", "true, 05106e65, ''",
            // preamble declares 1 byte, chunk contains two 1-byte literals
            "false, 0100610062, ab", "true, 0100610062, ab",
            // preamble declares 0 bytes, but the chunk has trailing data
            "false, 00006100, ''", "true, 00006100, ''",
            // preamble declares 1 byte, chunk contains a 1-byte literal followed by an incomplete literal tag
            "false, 01006100, a", "true, 01006100, a",
            // ... followed by a 1-byte-offset copy tag without its offset
            "false, 01006101, a", "true, 01006101, a",
            // ... followed by a literal tag without its length byte
            "false, 010061f0, a", "true, 010061f0, a",
            // preamble is not terminated before the end of the chunk
            "false, 80, ''", "true, 80, ''",
            "false, 85, ''", "true, 85, ''",
            "false, 808080, ''", "true, 808080, ''",
    })
    public void testCompressedDataNotMatchingPreambleThrowsException(
            boolean validateChecksums, String chunkHex, String decodedPrefix) throws Exception {
        byte[] chunk = ByteBufUtil.decodeHexDump(chunkHex);
        // Use a checksum matching what the snappy decoder outputs, so that only the length validation can
        // reject the chunk.
        ByteBuf decoded = Unpooled.copiedBuffer(decodedPrefix, CharsetUtil.US_ASCII);
        int checksum = Snappy.calculateChecksum(decoded);
        decoded.release();

        ByteBuf in = Unpooled.buffer();
        in.writeByte(0xff);
        in.writeMediumLE(6);
        in.writeBytes(new byte[] { 's', 'N', 'a', 'P', 'p', 'Y' });
        in.writeByte(0x00);
        in.writeMediumLE(4 + chunk.length);
        in.writeIntLE(checksum);
        in.writeBytes(chunk);

        try (Decompressor decompressor = SnappyFrameDecompressor.builder()
                .validateChecksums(validateChecksums).build(ByteBufAllocator.DEFAULT)) {
            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            assertThatThrownBy(() -> decompressor.addInput(in)).isInstanceOf(DecompressionException.class);
        }
    }

    private static void assertInvalidChunkLength(boolean validateChecksums, byte chunkType, int chunkLength)
            throws Exception {
        try (Decompressor decompressor = SnappyFrameDecompressor.builder()
                .validateChecksums(validateChecksums).build(ByteBufAllocator.DEFAULT)) {
            final ByteBuf in = ByteBufAllocator.DEFAULT.buffer(14 + chunkLength);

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

            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            assertThrows(DecompressionException.class, () -> decompressor.addInput(in));
        }
    }

    private static ByteBuf uncompressedDataWithChecksum(int checksumByte1, int checksumByte2,
            int checksumByte3, int checksumByte4) {
        ByteBuf in = ByteBufAllocator.DEFAULT.buffer(23);
        in.writeByte(0xff);
        in.writeMediumLE(6);
        in.writeByte('s');
        in.writeByte('N');
        in.writeByte('a');
        in.writeByte('P');
        in.writeByte('p');
        in.writeByte('Y');
        in.writeByte(0x01);
        in.writeMediumLE(9);
        in.writeByte(checksumByte1);
        in.writeByte(checksumByte2);
        in.writeByte(checksumByte3);
        in.writeByte(checksumByte4);
        in.writeByte('n');
        in.writeByte('e');
        in.writeByte('t');
        in.writeByte('t');
        in.writeByte('y');
        return in;
    }

    private static void assertTruncated(ByteBuf in) throws Exception {
        try (Decompressor decompressor = SnappyFrameDecompressor.builder().build(ByteBufAllocator.DEFAULT)) {
            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            decompressor.addInput(in);
            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            assertThrows(DecompressionException.class, decompressor::endOfInput);
        }
    }

    @Test
    public void rejectsCompressedChunkLargerThanAnyValidChunk() throws Exception {
        // Only the chunk header is sent, the declared length alone must be rejected.
        ByteBuf in = Unpooled.wrappedBuffer(new byte[] {
                (byte) 0xff, 0x06, 0x00, 0x00, 0x73, 0x4e, 0x61, 0x50, 0x70, 0x59,
                0x00, 0x0a, 0x00, 0x06 // 4 + 5 + 6 * 65536 + 1
        });

        try (Decompressor decompressor = createDecompressor().build(ByteBufAllocator.DEFAULT)) {
            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            assertThrows(DecompressionException.class, () -> decompressor.addInput(in));
        }
    }

    @Test
    public void decodesLeastEfficientCompressedChunk() throws Exception {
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

        try (Decompressor decompressor = createDecompressor().build(ByteBufAllocator.DEFAULT)) {
            assertEquals(Decompressor.Status.NEED_INPUT, decompressor.status());
            decompressor.addInput(in);
            int total = 0;
            while (decompressor.status() == Decompressor.Status.NEED_OUTPUT) {
                ByteBuf output = decompressor.takeOutput();
                total += output.readableBytes();
                output.release();
            }
            assertEquals(65536, total);
        }
    }
}
