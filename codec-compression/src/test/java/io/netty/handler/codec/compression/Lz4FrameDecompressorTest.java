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
package io.netty.handler.codec.compression;

import io.netty.buffer.AbstractByteBufAllocator;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToByteEncoder;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4FrameOutputStream;
import net.jpountz.xxhash.XXHashFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static io.netty.handler.codec.compression.Decompressor.Status.COMPLETE;
import static io.netty.handler.codec.compression.Decompressor.Status.NEED_INPUT;
import static io.netty.handler.codec.compression.Decompressor.Status.NEED_OUTPUT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class Lz4FrameDecompressorTest extends AbstractDecompressorTest {
    private static final int MAGIC = 0x184D2204;
    /**
     * FLG of a frame with version 01 and independent blocks, without optional fields.
     */
    private static final int FLG_BASE = 0x60;
    /**
     * FLG of a frame with version 01 and linked blocks, without optional fields.
     */
    private static final int FLG_LINKED = 0x40;
    private static final int BD_64K = 0x40;
    private static final int BD_4M = 0x70;

    private static final byte[] TEXT = text();
    private static final byte[] BIG = big();
    private static final byte[] RANDOM = resource("random.bin");
    private static final byte[] RANDOM_REPEAT = randomRepeat();

    private RecordingAllocator allocator;

    @BeforeEach
    public void setUp() {
        // AbstractDecompressorTest uses a per-class test instance lifecycle, so reset the allocator for each test.
        allocator = new RecordingAllocator();
    }

    @AfterEach
    public void checkLeaks() {
        allocator.assertAllReleased();
    }

    @Override
    protected ChannelHandler createCompressor() {
        return new StandardFrameEncoder();
    }

    @Override
    protected Decompressor.AbstractDecompressorBuilder createDecompressor() {
        return Lz4FrameDecompressor.builder();
    }

    /**
     * Same as {@code text.txt} in {@code generate.sh}.
     */
    private static byte[] text() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 3000; i++) {
            sb.append(i).append(" netty lz4 frame test line\n");
        }
        return sb.toString().getBytes(StandardCharsets.US_ASCII);
    }

    /**
     * Same as {@code big.txt} in {@code generate.sh}.
     */
    private static byte[] big() {
        byte[][] copies = new byte[40][];
        Arrays.fill(copies, Arrays.copyOf(TEXT, indexOfLine(TEXT, 1000)));
        return concat(copies);
    }

    /**
     * Same as {@code random-repeat.bin} in {@code generate.sh}.
     */
    private static byte[] randomRepeat() {
        byte[][] copies = new byte[300][];
        Arrays.fill(copies, RANDOM);
        return concat(copies);
    }

    private static int indexOfLine(byte[] text, int line) {
        int lines = 0;
        for (int i = 0; i < text.length; i++) {
            if (text[i] == '\n' && ++lines == line) {
                return i + 1;
            }
        }
        throw new IllegalArgumentException();
    }

    private static byte[] resource(String name) {
        try (InputStream in = Lz4FrameDecompressorTest.class.getResourceAsStream("/lz4-frame/" + name)) {
            assertThat(in).as(name).isNotNull();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }

    static Stream<Arguments> vectors() {
        return Stream.of(
                Arguments.of("text-B4.lz4", TEXT),
                Arguments.of("big-B5.lz4", BIG),
                Arguments.of("big-B6.lz4", BIG),
                Arguments.of("big-B7.lz4", BIG),
                Arguments.of("text-B4-content-size.lz4", TEXT),
                Arguments.of("text-B4-block-checksum.lz4", TEXT),
                Arguments.of("text-B4-no-frame-crc.lz4", TEXT),
                Arguments.of("text-B4-block-checksum-content-size.lz4", TEXT),
                Arguments.of("random.lz4", RANDOM),
                Arguments.of("empty.lz4", new byte[0]),
                Arguments.of("concatenated.lz4", concat(TEXT, RANDOM)),
                Arguments.of("skippable.lz4", RANDOM),
                Arguments.of("text-B4-linked.lz4", TEXT),
                Arguments.of("random-repeat-B4-linked.lz4", RANDOM_REPEAT));
    }

    @ParameterizedTest
    @MethodSource("vectors")
    public void testInteropVector(String name, byte[] expected) throws Exception {
        byte[] input = resource(name);
        for (boolean direct : new boolean[] {false, true}) {
            for (int chunkSize : new int[] {Integer.MAX_VALUE, 1000, 7, 1}) {
                assertThat(decompress(Lz4FrameDecompressor.builder(), input, chunkSize, direct))
                        .as("%s, direct=%s, chunkSize=%d", name, direct, chunkSize)
                        .isEqualTo(expected);
            }
            assertThat(decompress(Lz4FrameDecompressor.builder().verifyChecksums(false), input,
                    Integer.MAX_VALUE, direct)).isEqualTo(expected);
        }
    }

    @Test
    public void testEmptyInput() throws Exception {
        assertThat(decompress(Lz4FrameDecompressor.builder(), new byte[0], 1, false)).isEmpty();
    }

    @Test
    public void testLinkedVectorsReferencePreviousBlocks() {
        // Make sure the linked vectors test the history: decoded as independent blocks, they fail.
        byte[] text = resource("text-B4-linked.lz4");
        text[4] |= 0x20;
        fixHeaderChecksum(text, 4, 2);
        assertRejected(text, "invalid LZ4 block");
        byte[] random = resource("random-repeat-B4-linked.lz4");
        random[4] |= 0x20;
        fixHeaderChecksum(random, 4, 10);
        assertRejected(random, "invalid LZ4 block");
    }

    @Test
    public void testLinkedBlocksWithJavaDecompressors() throws Exception {
        // The default factory uses liblz4; also check the Java implementations of the prefix support.
        for (LZ4Factory factory : new LZ4Factory[] {LZ4Factory.safeInstance(), LZ4Factory.fastestJavaInstance()}) {
            for (boolean direct : new boolean[] {false, true}) {
                assertThat(decompress(Lz4FrameDecompressor.builder().factory(factory),
                        resource("text-B4-linked.lz4"), 1000, direct)).isEqualTo(TEXT);
                assertThat(decompress(Lz4FrameDecompressor.builder().factory(factory),
                        resource("random-repeat-B4-linked.lz4"), Integer.MAX_VALUE, direct))
                        .isEqualTo(RANDOM_REPEAT);
            }
        }
    }

    @Test
    public void testLinkedBlockReferencesSeveralPreviousBlocks() throws Exception {
        byte[] first = "abcdefghijklmnopqrst".getBytes(StandardCharsets.US_ASCII);
        byte[] second = "0123456789".getBytes(StandardCharsets.US_ASCII);
        // The match starts 30 bytes back, at the start of the first block.
        byte[] frame = frame(FLG_LINKED, BD_64K, new byte[0],
                uncompressedBlock(first), uncompressedBlock(second), compressedBlock(matchBlock(30)), endMark());
        byte[] expected = concat(first, second, first, VWXYZ);
        for (boolean direct : new boolean[] {false, true}) {
            for (int chunkSize : new int[] {Integer.MAX_VALUE, 1}) {
                assertThat(decompress(Lz4FrameDecompressor.builder(), frame, chunkSize, direct))
                        .isEqualTo(expected);
            }
        }
        // The output buffer of the compressed block holds the history and at most 255 bytes per compressed byte.
        assertThat(allocator.maxCapacity).isLessThanOrEqualTo(30 + 10 * 255);
    }

    @Test
    public void testLinkedBlockReferencesLast64KiB() throws Exception {
        byte[] first = new byte[70000];
        for (int i = 0; i < first.length; i++) {
            first[i] = (byte) (i * 31 + (i >> 8));
        }
        // 65535 is the largest match offset: the match starts at the oldest byte of the history.
        byte[] frame = frame(FLG_LINKED, BD_4M, new byte[0],
                uncompressedBlock(first), compressedBlock(matchBlock(65535)), endMark());
        byte[] expected = concat(first, Arrays.copyOfRange(first, first.length - 65535, first.length - 65535 + 20),
                VWXYZ);
        for (boolean direct : new boolean[] {false, true}) {
            assertThat(decompress(Lz4FrameDecompressor.builder(), frame, Integer.MAX_VALUE, direct))
                    .isEqualTo(expected);
        }
    }

    @Test
    public void testManySmallLinkedBlocks() throws Exception {
        // Enough small blocks for the history to grow and to be compacted several times, each followed by a block
        // that references data up to 64 KiB back.
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        List<byte[]> blocks = new ArrayList<>();
        for (int i = 0; i < 400; i++) {
            byte[] data = Arrays.copyOf(RANDOM, 100 + i % 900);
            data[0] = (byte) i;
            blocks.add(uncompressedBlock(data));
            expected.write(data);
            byte[] soFar = expected.toByteArray();
            int offset = Math.min(soFar.length, 20 + i * 7919 % 65535);
            blocks.add(compressedBlock(matchBlock(offset)));
            expected.write(soFar, soFar.length - offset, 20);
            expected.write(VWXYZ);
            // an empty block does not change the history
            blocks.add(uncompressedBlock(new byte[0]));
        }
        blocks.add(endMark());
        byte[] frame = frame(FLG_LINKED, BD_64K, new byte[0], blocks.toArray(new byte[0][]));
        for (boolean direct : new boolean[] {false, true}) {
            assertThat(decompress(Lz4FrameDecompressor.builder(), frame, 1000, direct))
                    .isEqualTo(expected.toByteArray());
        }
        // Small linked blocks are decompressed into the history and then copied into exactly sized buffers, and the
        // history starts small.
        assertThat(allocator.maxCapacity).isLessThanOrEqualTo(1000);
    }

    @Test
    public void testIndependentBlockCannotReferencePreviousBlock() {
        byte[] first = "abcdefghijklmnopqrst".getBytes(StandardCharsets.US_ASCII);
        byte[] frame = frame(FLG_BASE, BD_64K, new byte[0],
                uncompressedBlock(first), compressedBlock(matchBlock(20)), endMark());
        assertRejected(frame, "invalid LZ4 block");
    }

    @Test
    public void testLinkedMatchBeforeFrameStartRejected() {
        byte[] first = "abcdefghijklmnopqrst".getBytes(StandardCharsets.US_ASCII);
        // The match reaches one byte before the start of the frame.
        assertRejected(frame(FLG_LINKED, BD_64K, new byte[0],
                uncompressedBlock(first), compressedBlock(matchBlock(21)), endMark()), "invalid LZ4 block");
        // The history of a frame is not visible to the next frame.
        byte[] previousFrame = frame(FLG_LINKED, BD_64K, new byte[0], uncompressedBlock(first), endMark());
        assertRejected(concat(previousFrame, frame(FLG_LINKED, BD_64K, new byte[0],
                compressedBlock(matchBlock(20)), endMark())), "invalid LZ4 block");
    }

    @Test
    public void testLegacyFormatRejected() {
        assertRejected(resource("text-legacy.lz4"), "legacy");
    }

    @Test
    public void testBlockStreamFormatRejected() {
        // lz4-java's LZ4Block format, as written by Lz4FrameEncoder
        assertRejected("LZ4Block".getBytes(StandardCharsets.US_ASCII), "use Lz4BlockStreamDecompressor");
    }

    @Test
    public void testDictionaryIdRejected() {
        byte[] frame = frame(FLG_BASE | 0x01, BD_64K, new byte[] {1, 2, 3, 4}, endMark());
        assertRejected(frame, "dictionary");
    }

    @Test
    public void testHeaderChecksumMismatch() {
        byte[] frame = resource("text-B4.lz4");
        frame[6] ^= 1;
        assertRejected(frame, "header checksum");
    }

    @Test
    public void testHeaderChecksumMismatchWithChecksumVerificationDisabled() {
        byte[] frame = resource("text-B4.lz4");
        frame[6] ^= 1;
        assertRejected(Lz4FrameDecompressor.builder().verifyChecksums(false), frame, "header checksum");
    }

    @Test
    public void testBlockChecksumMismatch() throws Exception {
        byte[] frame = resource("text-B4-block-checksum.lz4");
        // first block: 7 byte header, 4 byte block size, data, 4 byte checksum
        int blockSize = readIntLE(frame, 7) & 0x7FFFFFFF;
        frame[7 + 4 + blockSize] ^= 1;
        assertRejected(frame, "block checksum");
        // without verification, the corrupt checksum is ignored
        assertThat(decompress(Lz4FrameDecompressor.builder().verifyChecksums(false), frame, Integer.MAX_VALUE, false))
                .isEqualTo(TEXT);
    }

    @Test
    public void testBlockDataCorruptionDetectedByBlockChecksum() {
        byte[] frame = resource("text-B4-block-checksum.lz4");
        frame[7 + 4 + 100] ^= 1;
        assertRejected(frame, "block checksum");
    }

    @Test
    public void testContentChecksumMismatch() throws Exception {
        byte[] frame = resource("text-B4.lz4");
        frame[frame.length - 1] ^= 1;
        assertRejected(frame, "content checksum");
        assertThat(decompress(Lz4FrameDecompressor.builder().verifyChecksums(false), frame, Integer.MAX_VALUE, false))
                .isEqualTo(TEXT);
    }

    @Test
    public void testUncompressedBlockCorruptionDetectedByContentChecksum() {
        byte[] frame = resource("text-B4-no-frame-crc.lz4");
        // random.lz4 has block and content checksums; corrupt the data of its uncompressed block and fix up the
        // block checksum so that only the content checksum catches it.
        byte[] random = resource("random.lz4");
        int dataStart = 15 + 4;
        random[dataStart] ^= 1;
        writeIntLE(random, dataStart + RANDOM.length, xxhash32(random, dataStart, RANDOM.length));
        assertRejected(concat(frame, random), "content checksum");
    }

    @Test
    public void testContentSizeTooSmall() {
        byte[] frame = resource("text-B4-content-size.lz4");
        writeLongLE(frame, 6, TEXT.length - 1);
        fixHeaderChecksum(frame, 4, 10);
        assertRejected(frame, "content size");
    }

    @Test
    public void testContentSizeTooLarge() {
        byte[] frame = resource("text-B4-content-size.lz4");
        writeLongLE(frame, 6, TEXT.length + 1);
        fixHeaderChecksum(frame, 4, 10);
        assertRejected(frame, "content size");
    }

    @Test
    public void testContentSizeMismatchOnEmptyFrame() {
        byte[] frame = frame(FLG_BASE | 0x08, BD_64K, longLE(1), endMark());
        assertRejected(frame, "content size");
    }

    @Test
    public void testContentSizeZeroMeansUnknown() throws Exception {
        // The reference implementation treats a stored content size of 0 as unknown.
        byte[] frame = frame(FLG_BASE | 0x08, BD_64K, longLE(0), uncompressedBlock(new byte[] {1, 2, 3}), endMark());
        assertThat(decompress(Lz4FrameDecompressor.builder(), frame, 1, false)).containsExactly(1, 2, 3);
    }

    @Test
    public void testOutputAllocationBoundedByContentSize() throws Exception {
        byte[] data = new byte[1000];
        byte[] compressed = LZ4Factory.fastestInstance().fastCompressor().compress(data);
        byte[] frame = frame(FLG_BASE | 0x08, BD_4M, longLE(data.length), compressedBlock(compressed), endMark());
        assertThat(decompress(Lz4FrameDecompressor.builder(), frame, Integer.MAX_VALUE, false)).isEqualTo(data);
        assertThat(allocator.maxCapacity).isLessThanOrEqualTo(data.length);

        // The same block in a frame that declares less content fails without allocating the whole block.
        allocator = new RecordingAllocator();
        byte[] tooSmall = frame(FLG_BASE | 0x08, BD_4M, longLE(10), compressedBlock(compressed), endMark());
        assertRejected(tooSmall, "content size");
        assertThat(allocator.maxCapacity).isLessThan(data.length);
    }

    @Test
    public void testContentSizeMatchesWithCraftedFrame() throws Exception {
        byte[] frame = frame(FLG_BASE | 0x08, BD_64K, longLE(3), uncompressedBlock(new byte[] {1, 2, 3}), endMark());
        assertThat(decompress(Lz4FrameDecompressor.builder(), frame, 1, false)).containsExactly(1, 2, 3);
    }

    @Test
    public void testFlgReservedBit() {
        assertRejected(frame(FLG_BASE | 0x02, BD_64K, new byte[0], endMark()), "reserved bit");
    }

    @ParameterizedTest
    @ValueSource(ints = {0x80, 0x01, 0x02, 0x04, 0x08})
    public void testBdReservedBit(int bit) {
        assertRejected(frame(FLG_BASE, BD_64K | bit, new byte[0], endMark()), "reserved bit");
    }

    @ParameterizedTest
    @ValueSource(ints = {0x00, 0x80, 0xC0})
    public void testUnsupportedVersion(int version) {
        assertRejected(frame((FLG_BASE & ~0xC0) | version, BD_64K, new byte[0], endMark()), "version");
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3})
    public void testInvalidBlockMaxSizeId(int id) {
        assertRejected(frame(FLG_BASE, id << 4, new byte[0], endMark()), "block maximum size ID");
    }

    @Test
    public void testMaxBlockSize() throws Exception {
        Lz4FrameDecompressor.Builder builder = Lz4FrameDecompressor.builder().maxBlockSize(64 * 1024);
        assertThat(decompress(builder, resource("text-B4.lz4"), Integer.MAX_VALUE, false)).isEqualTo(TEXT);
        assertRejected(builder, resource("big-B5.lz4"), "block maximum size too large");
        builder.maxBlockSize(1024 * 1024);
        assertThat(decompress(builder, resource("big-B6.lz4"), Integer.MAX_VALUE, false)).isEqualTo(BIG);
        assertRejected(builder, resource("big-B7.lz4"), "block maximum size too large");
    }

    @Test
    public void testInvalidBuilderArguments() {
        assertThatThrownBy(() -> Lz4FrameDecompressor.builder().factory(null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> Lz4FrameDecompressor.builder().maxBlockSize(64 * 1024 - 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Lz4FrameDecompressor.builder().maxBlockSize(4 * 1024 * 1024 + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void testBlockLargerThanBlockMaxSize() {
        // block size field 64 KiB + 1, for a 64 KiB block maximum size; rejected before the data arrives
        assertRejected(frame(FLG_BASE, BD_64K, new byte[0], intLE(64 * 1024 + 1)), "block too large");
        assertRejected(frame(FLG_BASE, BD_64K, new byte[0], intLE(0x80000000 | 64 * 1024 + 1)), "block too large");
    }

    @Test
    public void testBlockOfBlockMaxSize() throws Exception {
        byte[] data = new byte[64 * 1024];
        Arrays.fill(data, (byte) 'x');
        byte[] frame = frame(FLG_BASE, BD_64K, new byte[0], uncompressedBlock(data), endMark());
        assertThat(decompress(Lz4FrameDecompressor.builder(), frame, 1000, true)).isEqualTo(data);
    }

    @Test
    public void testEmptyUncompressedBlock() throws Exception {
        byte[] frame = frame(FLG_BASE, BD_64K, new byte[0], intLE(0x80000000), endMark());
        assertThat(decompress(Lz4FrameDecompressor.builder(), frame, 1, false)).isEmpty();
    }

    @Test
    public void testCorruptCompressedBlock() {
        // One literal, then a match with offset 2, which points before the start of the output.
        byte[] block = {0x10, 'a', 2, 0, 0x50, 'b', 'c', 'd', 'e', 'f'};
        assertRejected(frame(FLG_BASE, BD_64K, new byte[0], compressedBlock(block), endMark()),
                "invalid LZ4 block");
    }

    @Test
    public void testUnknownMagicNumber() {
        assertRejected(new byte[] {1, 2, 3, 4}, "magic number");
    }

    @Test
    public void testMaximumRatioBlock() throws Exception {
        // 4 MiB of zeros compress close to the maximum LZ4 ratio of 255:1 and must still be accepted.
        byte[] data = new byte[4 * 1024 * 1024];
        LZ4Compressor compressor = LZ4Factory.fastestInstance().fastCompressor();
        byte[] compressed = compressor.compress(data);
        assertThat((long) compressed.length * 255).isGreaterThanOrEqualTo(data.length);
        assertThat(compressed.length * 254).isLessThan(data.length);
        byte[] frame = frame(FLG_BASE, BD_4M, new byte[0], compressedBlock(compressed), endMark());
        assertThat(decompress(Lz4FrameDecompressor.builder(), frame, Integer.MAX_VALUE, true)).isEqualTo(data);
    }

    @Test
    public void testOutputAllocationBoundedByCompressionRatio() throws Exception {
        // A 2 byte block in a frame with a 4 MiB block maximum size. The decompressor must not allocate 4 MiB for
        // the output, but at most 255 times the compressed size.
        byte[] frame = frame(FLG_BASE, BD_4M, new byte[0], compressedBlock(new byte[] {0x10, 'a'}), endMark());
        assertThat(decompress(Lz4FrameDecompressor.builder(), frame, Integer.MAX_VALUE, false)).containsExactly('a');
        assertThat(allocator.maxCapacity).isLessThanOrEqualTo(2 * 255);
    }

    @Test
    public void testBlockDecompressingBeyondBlockMaxSizeRejected() {
        // The block is small enough for a 64 KiB frame, but decompresses to more than 64 KiB.
        byte[] compressed = LZ4Factory.fastestInstance().fastCompressor().compress(new byte[64 * 1024 + 1]);
        byte[] frame = frame(FLG_BASE, BD_64K, new byte[0], compressedBlock(compressed), endMark());
        assertRejected(frame, "invalid LZ4 block");
        assertThat(allocator.maxCapacity).isLessThanOrEqualTo(64 * 1024);
    }

    @Test
    public void testTruncatedInput() throws Exception {
        byte[] full = resource("text-B4-block-checksum-content-size.lz4");
        int firstBlockSize = readIntLE(full, 15) & 0x7FFFFFFF;
        int[] lengths = {
                2, // in the magic number
                4, // after the magic number
                5, // in FLG/BD
                10, // in the content size
                14, // before the header checksum
                15, // after the header checksum
                17, // in the first block size
                19 + 10, // in the first block
                19 + firstBlockSize + 2, // in the block checksum
                full.length - 4, // before the end mark
                full.length - 2, // in the end mark
        };
        for (int length : lengths) {
            byte[] truncated = Arrays.copyOf(full, length);
            assertThatThrownBy(() -> decompress(Lz4FrameDecompressor.builder(), truncated, Integer.MAX_VALUE, false))
                    .as("length %d", length)
                    .isInstanceOf(DecompressionException.class)
                    .hasMessageContaining("unexpected end of input");
        }
        byte[] withContentChecksum = resource("text-B4.lz4");
        assertThatThrownBy(() -> decompress(Lz4FrameDecompressor.builder(),
                Arrays.copyOf(withContentChecksum, withContentChecksum.length - 1), Integer.MAX_VALUE, false))
                .isInstanceOf(DecompressionException.class)
                .hasMessageContaining("unexpected end of input");
    }

    @Test
    public void testTruncatedSkippableFrame() {
        byte[] skippable = resource("skippable.lz4");
        for (int length : new int[] {6, 10}) {
            byte[] truncated = Arrays.copyOf(skippable, length);
            assertThatThrownBy(() -> decompress(Lz4FrameDecompressor.builder(), truncated, 3, false))
                    .isInstanceOf(DecompressionException.class)
                    .hasMessageContaining("unexpected end of input");
        }
    }

    @Test
    public void testLargeSkippableFrameIsNotBuffered() throws Exception {
        // A skippable frame that announces 4 GiB - 1 bytes. Its payload must be discarded as it arrives.
        try (Decompressor decompressor = Lz4FrameDecompressor.builder().build(allocator)) {
            assertThat(decompressor.status()).isEqualTo(NEED_INPUT);
            decompressor.addInput(Unpooled.wrappedBuffer(concat(intLE(0x184D2A53), intLE(0xFFFFFFFF))));
            for (int i = 0; i < 100; i++) {
                assertThat(decompressor.status()).isEqualTo(NEED_INPUT);
                decompressor.addInput(Unpooled.wrappedBuffer(new byte[64 * 1024]));
            }
            assertThat(decompressor.status()).isEqualTo(NEED_INPUT);
            assertThatThrownBy(decompressor::endOfInput).isInstanceOf(DecompressionException.class);
        }
        assertThat(allocator.maxCapacity).isZero();
    }

    @Test
    public void testInputReleasedOnFailure() throws Exception {
        byte[] frame = resource("text-B4-block-checksum.lz4");
        frame[7 + 4 + 100] ^= 1;
        ByteBuf input = Unpooled.wrappedBuffer(frame);
        try (Decompressor decompressor = Lz4FrameDecompressor.builder().build(allocator)) {
            assertThat(decompressor.status()).isEqualTo(NEED_INPUT);
            decompressor.addInput(input);
            assertThat(decompressor.status()).isEqualTo(NEED_OUTPUT);
            assertThatThrownBy(decompressor::takeOutput).isInstanceOf(DecompressionException.class);
        }
        assertThat(input.refCnt()).isZero();
    }

    @Test
    public void testInputReleasedOnClose() throws Exception {
        ByteBuf input = Unpooled.wrappedBuffer(resource("text-B4.lz4"));
        try (Decompressor decompressor = Lz4FrameDecompressor.builder().build(allocator)) {
            assertThat(decompressor.status()).isEqualTo(NEED_INPUT);
            decompressor.addInput(input);
            assertThat(decompressor.status()).isEqualTo(NEED_OUTPUT);
            decompressor.takeOutput().release();
        }
        assertThat(input.refCnt()).isZero();
    }

    private void assertRejected(byte[] input, String message) {
        assertRejected(Lz4FrameDecompressor.builder(), input, message);
    }

    private void assertRejected(Lz4FrameDecompressor.Builder builder, byte[] input, String message) {
        for (int chunkSize : new int[] {Integer.MAX_VALUE, 1}) {
            assertThatThrownBy(() -> decompress(builder, input, chunkSize, false))
                    .isInstanceOf(DecompressionException.class)
                    .hasMessageContaining(message);
        }
    }

    private byte[] decompress(Decompressor.AbstractDecompressorBuilder builder, byte[] input, int chunkSize,
                              boolean direct) throws DecompressionException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Decompressor decompressor = builder.build(allocator)) {
            int offset = 0;
            boolean endOfInput = false;
            while (true) {
                Decompressor.Status status = decompressor.status();
                if (status == COMPLETE) {
                    break;
                }
                if (status == NEED_OUTPUT) {
                    ByteBuf output = decompressor.takeOutput();
                    try {
                        byte[] bytes = new byte[output.readableBytes()];
                        output.readBytes(bytes);
                        out.write(bytes, 0, bytes.length);
                    } finally {
                        output.release();
                    }
                } else if (offset < input.length) {
                    int n = Math.min(chunkSize, input.length - offset);
                    ByteBuf buf = direct ? allocator.directBuffer(n) : allocator.heapBuffer(n);
                    buf.writeBytes(input, offset, n);
                    offset += n;
                    decompressor.addInput(buf);
                } else {
                    assertThat(endOfInput).isFalse();
                    endOfInput = true;
                    decompressor.endOfInput();
                }
            }
        }
        return out.toByteArray();
    }

    private static byte[] frame(int flg, int bd, byte[] optionalFields, byte[]... blocks) {
        byte[] descriptor = concat(new byte[] {(byte) flg, (byte) bd}, optionalFields);
        byte[] header = concat(intLE(MAGIC), descriptor,
                new byte[] {(byte) (xxhash32(descriptor, 0, descriptor.length) >> 8)});
        return concat(header, concat(blocks));
    }

    private static byte[] compressedBlock(byte[] data) {
        return concat(intLE(data.length), data);
    }

    private static final byte[] VWXYZ = "VWXYZ".getBytes(StandardCharsets.US_ASCII);

    /**
     * An LZ4 block that copies 20 bytes from {@code offset} bytes back, followed by the literals "VWXYZ".
     */
    private static byte[] matchBlock(int offset) {
        return new byte[] {
                // no literals, the offset, then match length 4 + 15 + 1
                0x0F, (byte) offset, (byte) (offset >> 8), 0x01,
                // last sequence: 5 literals
                0x50, 'V', 'W', 'X', 'Y', 'Z'
        };
    }

    private static byte[] uncompressedBlock(byte[] data) {
        return concat(intLE(0x80000000 | data.length), data);
    }

    private static byte[] endMark() {
        return intLE(0);
    }

    private static byte[] intLE(int value) {
        byte[] b = new byte[4];
        writeIntLE(b, 0, value);
        return b;
    }

    private static byte[] longLE(long value) {
        byte[] b = new byte[8];
        writeLongLE(b, 0, value);
        return b;
    }

    private static void writeIntLE(byte[] b, int offset, int value) {
        for (int i = 0; i < 4; i++) {
            b[offset + i] = (byte) (value >>> 8 * i);
        }
    }

    private static void writeLongLE(byte[] b, int offset, long value) {
        for (int i = 0; i < 8; i++) {
            b[offset + i] = (byte) (value >>> 8 * i);
        }
    }

    private static int readIntLE(byte[] b, int offset) {
        return b[offset] & 0xFF | (b[offset + 1] & 0xFF) << 8 | (b[offset + 2] & 0xFF) << 16 | b[offset + 3] << 24;
    }

    private static int xxhash32(byte[] b, int offset, int length) {
        return XXHashFactory.safeInstance().hash32().hash(b, offset, length, 0);
    }

    private static void fixHeaderChecksum(byte[] frame, int descriptorOffset, int descriptorLength) {
        frame[descriptorOffset + descriptorLength] =
                (byte) (xxhash32(frame, descriptorOffset, descriptorLength) >> 8);
    }

    /**
     * Writes each message as one standard LZ4 frame, using lz4-java's {@link LZ4FrameOutputStream}.
     */
    private static final class StandardFrameEncoder extends MessageToByteEncoder<ByteBuf> {
        @Override
        protected void encode(ChannelHandlerContext ctx, ByteBuf msg, ByteBuf out) throws Exception {
            try (LZ4FrameOutputStream stream = new LZ4FrameOutputStream(new ByteBufOutputStream(out),
                    LZ4FrameOutputStream.BLOCKSIZE.SIZE_64KB, LZ4FrameOutputStream.FLG.Bits.BLOCK_INDEPENDENCE,
                    LZ4FrameOutputStream.FLG.Bits.CONTENT_CHECKSUM, LZ4FrameOutputStream.FLG.Bits.BLOCK_CHECKSUM)) {
                msg.readBytes(stream, msg.readableBytes());
            }
        }
    }

    /**
     * Unpooled allocator that remembers its buffers, to check that they are all released, and the largest
     * allocation.
     */
    private static final class RecordingAllocator extends AbstractByteBufAllocator {
        private final List<ByteBuf> buffers = new ArrayList<>();
        int maxCapacity;

        RecordingAllocator() {
            super(false);
        }

        @Override
        protected ByteBuf newHeapBuffer(int initialCapacity, int maxCapacity) {
            return record(Unpooled.buffer(initialCapacity, maxCapacity));
        }

        @Override
        protected ByteBuf newDirectBuffer(int initialCapacity, int maxCapacity) {
            return record(Unpooled.directBuffer(initialCapacity, maxCapacity));
        }

        private ByteBuf record(ByteBuf buf) {
            buffers.add(buf);
            this.maxCapacity = Math.max(this.maxCapacity, buf.capacity());
            return buf;
        }

        @Override
        public boolean isDirectBufferPooled() {
            return false;
        }

        void assertAllReleased() {
            for (ByteBuf buf : buffers) {
                assertThat(buf.refCnt()).as("leaked buffer %s", buf).isZero();
            }
        }
    }
}
