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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.util.internal.ObjectUtil;
import io.netty.util.internal.UnstableApi;
import net.jpountz.lz4.LZ4Exception;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;
import net.jpountz.xxhash.StreamingXXHash32;
import net.jpountz.xxhash.XXHash32;
import net.jpountz.xxhash.XXHashFactory;

import java.nio.ByteBuffer;

import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.BD_BLOCK_MAX_SIZE_MASK;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.BD_BLOCK_MAX_SIZE_SHIFT;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.BD_RESERVED;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.BLOCK_UNCOMPRESSED_FLAG;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.CONTENT_SIZE_LENGTH;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.END_MARK;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.FLG_BD_LENGTH;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.FLG_BLOCK_CHECKSUM;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.FLG_BLOCK_INDEPENDENCE;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.FLG_CONTENT_CHECKSUM;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.FLG_CONTENT_SIZE;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.FLG_DICT_ID;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.FLG_RESERVED;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.FLG_VERSION;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.FLG_VERSION_MASK;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.INT_FIELD_LENGTH;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.LEGACY_MAGIC_NUMBER;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.LINKED_BLOCK_HISTORY_SIZE;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.MAGIC_NUMBER;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.MAX_BLOCK_MAX_SIZE_ID;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.MAX_BLOCK_SIZE;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.MAX_COMPRESSION_RATIO;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.MIN_BLOCK_MAX_SIZE;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.MIN_BLOCK_MAX_SIZE_ID;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.SKIPPABLE_MAGIC_NUMBER_BASE;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.SKIPPABLE_MAGIC_NUMBER_MASK;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.XXHASH_SEED;
import static io.netty.handler.codec.compression.Lz4StandardFrameConstants.blockMaxSize;

/**
 * Decompresses data in the standard
 * <a href="https://github.com/lz4/lz4/blob/dev/doc/lz4_Frame_format.md">LZ4 frame format</a> (magic number
 * {@code 0x184D2204}), as produced by the {@code lz4} command line tool and {@code LZ4FrameOutputStream}. For the
 * {@code LZ4Block} format of lz4-java's {@code LZ4BlockOutputStream} and {@link Lz4FrameEncoder}, use
 * {@link Lz4BlockStreamDecompressor} instead.
 * <p>
 * Concatenated frames, skippable frames and linked blocks are supported. For a frame with linked blocks (block
 * independence flag not set), the decompressor keeps a copy of the last 64 KiB of decompressed data, in a buffer
 * of up to 128 KiB, until the frame ends. Linked blocks need lz4-java 1.16.0 or newer. The following are not
 * supported and are rejected with a {@link DecompressionException}:
 * <ul>
 *     <li>The legacy frame format (magic number {@code 0x184C2102}).</li>
 *     <li>Frames that require a dictionary (dictionary ID flag set).</li>
 *     <li>Frames whose block maximum size exceeds {@link Builder#maxBlockSize(int)}.</li>
 * </ul>
 * The header checksum is always verified. Block and content checksums, when present, are verified unless disabled
 * with {@link Builder#verifyChecksums(boolean)}. If the frame declares its content size, the decompressed size is
 * checked against it.
 */
@UnstableApi
public final class Lz4FrameDecompressor extends InputBufferingDecompressor {
    private static final XXHash32 XXHASH32 = XXHashFactory.fastestInstance().hash32();
    private static final int CONTENT_CHECKSUM_SCRATCH_SIZE = 8192;
    private static final int HISTORY_CAPACITY = 2 * LINKED_BLOCK_HISTORY_SIZE;
    /**
     * First four bytes of the {@code LZ4Block} format magic number, as read in little endian.
     */
    private static final int BLOCK_STREAM_MAGIC_PREFIX = 'L' | 'Z' << 8 | '4' << 16 | 'B' << 24;

    private enum State {
        /**
         * Expecting the magic number of the next frame. This is the only state in which the input may end.
         */
        MAGIC,
        /**
         * Expecting the payload size of a skippable frame.
         */
        SKIPPABLE_SIZE,
        /**
         * Skipping the payload of a skippable frame.
         */
        SKIP,
        /**
         * Expecting the frame descriptor (FLG, BD, optional fields and header checksum).
         */
        FRAME_DESCRIPTOR,
        /**
         * Expecting a block size field or the end mark.
         */
        BLOCK_HEADER,
        /**
         * Waiting for the block data (and block checksum) to be available, then decompressing it on demand.
         */
        BLOCK_DATA,
        /**
         * Expecting the content checksum after the end mark.
         */
        CONTENT_CHECKSUM,
    }

    private final LZ4SafeDecompressor decompressor;
    private final boolean verifyChecksums;
    private final int maxBlockSize;

    private State state = State.MAGIC;
    private boolean complete;

    /**
     * Remaining bytes of the current skippable frame.
     */
    private long skipRemaining;

    // Frame descriptor of the current frame.
    private boolean blockChecksumFlag;
    private boolean contentChecksumFlag;
    private boolean contentSizeFlag;
    private long contentSize;
    private int blockMaxSize;
    private boolean linkedBlocks;

    // Current block.
    private boolean blockUncompressed;
    private int blockSize;

    /**
     * Number of decompressed bytes of the current frame.
     */
    private long decompressedSize;

    /**
     * Streaming hash for the content checksum. Created lazily, and only when the checksum is verified.
     */
    private StreamingXXHash32 contentHash;
    /**
     * Whether the content checksum of the current frame is verified.
     */
    private boolean verifyContentChecksum;
    private byte[] contentHashScratch;

    /**
     * For a frame with linked blocks: the readable bytes are the last (up to {@link #LINKED_BLOCK_HISTORY_SIZE})
     * bytes decompressed in the current frame, which the next block may reference. Decompressed data is appended at
     * the writer index, and the buffer grows as needed up to {@link #HISTORY_CAPACITY}. When it is full, the read
     * bytes are discarded, so appending is amortized constant time per byte. Allocated at the first non-empty block
     * of the frame and released at its end.
     */
    private ByteBuf history;

    Lz4FrameDecompressor(Builder builder, ByteBufAllocator allocator) {
        super(allocator);
        this.decompressor = builder.factory.safeDecompressor();
        this.verifyChecksums = builder.verifyChecksums;
        this.maxBlockSize = builder.maxBlockSize;
    }

    @Override
    void processInput(ByteBuf in) throws DecompressionException {
        for (;;) {
            switch (state) {
                case MAGIC:
                    if (in.readableBytes() < INT_FIELD_LENGTH) {
                        return;
                    }
                    readMagic(in.readIntLE());
                    break;
                case SKIPPABLE_SIZE:
                    if (in.readableBytes() < INT_FIELD_LENGTH) {
                        return;
                    }
                    skipRemaining = in.readUnsignedIntLE();
                    state = State.SKIP;
                    break;
                case SKIP:
                    // Skippable frames can be up to 4 GiB, so we discard their payload as it arrives instead of
                    // waiting for all of it.
                    int skip = (int) Math.min(skipRemaining, in.readableBytes());
                    in.skipBytes(skip);
                    skipRemaining -= skip;
                    if (skipRemaining != 0) {
                        return;
                    }
                    state = State.MAGIC;
                    break;
                case FRAME_DESCRIPTOR:
                    if (!readFrameDescriptor(in)) {
                        return;
                    }
                    break;
                case BLOCK_HEADER:
                    if (in.readableBytes() < INT_FIELD_LENGTH) {
                        return;
                    }
                    readBlockHeader(in.readIntLE());
                    break;
                case BLOCK_DATA:
                    // processOutput decompresses the block once the output is requested.
                    return;
                case CONTENT_CHECKSUM:
                    if (in.readableBytes() < INT_FIELD_LENGTH) {
                        return;
                    }
                    int expected = in.readIntLE();
                    if (verifyContentChecksum) {
                        int actual = contentHash.getValue();
                        if (actual != expected) {
                            throw new DecompressionException(String.format(
                                    "stream corrupted: mismatching content checksum: 0x%08x (expected: 0x%08x)",
                                    actual, expected));
                        }
                    }
                    finishFrame();
                    break;
                default:
                    throw new AssertionError("Unexpected state: " + state);
            }
        }
    }

    private void readMagic(int magic) throws DecompressionException {
        if (magic == MAGIC_NUMBER) {
            state = State.FRAME_DESCRIPTOR;
        } else if ((magic & SKIPPABLE_MAGIC_NUMBER_MASK) == SKIPPABLE_MAGIC_NUMBER_BASE) {
            state = State.SKIPPABLE_SIZE;
        } else if (magic == LEGACY_MAGIC_NUMBER) {
            throw new DecompressionException("legacy LZ4 frame format (magic number 0x184C2102) is not supported");
        } else if (magic == BLOCK_STREAM_MAGIC_PREFIX) {
            throw new DecompressionException("input looks like the LZ4Block format of lz4-java and Lz4FrameEncoder, " +
                    "not the standard LZ4 frame format; use Lz4BlockStreamDecompressor to read it");
        } else {
            throw new DecompressionException(String.format(
                    "unexpected LZ4 frame magic number: 0x%08x (expected: 0x%08x)", magic, MAGIC_NUMBER));
        }
    }

    /**
     * Read the frame descriptor, if it is fully available.
     *
     * @return {@code true} if the descriptor was read, {@code false} if more input is needed
     */
    private boolean readFrameDescriptor(ByteBuf in) throws DecompressionException {
        if (in.readableBytes() < FLG_BD_LENGTH) {
            return false;
        }
        int start = in.readerIndex();
        int flg = in.getUnsignedByte(start);
        int bd = in.getUnsignedByte(start + 1);

        if ((flg & FLG_VERSION_MASK) != FLG_VERSION) {
            throw new DecompressionException(String.format(
                    "unsupported LZ4 frame version: %d (expected: 1)", (flg & FLG_VERSION_MASK) >> 6));
        }
        if ((flg & FLG_RESERVED) != 0) {
            throw new DecompressionException("reserved bit set in LZ4 frame FLG byte");
        }
        if ((bd & BD_RESERVED) != 0) {
            throw new DecompressionException("reserved bit set in LZ4 frame BD byte");
        }
        if ((flg & FLG_DICT_ID) != 0) {
            throw new DecompressionException("LZ4 frames with a dictionary ID are not supported");
        }
        int blockMaxSizeId = (bd & BD_BLOCK_MAX_SIZE_MASK) >> BD_BLOCK_MAX_SIZE_SHIFT;
        if (blockMaxSizeId < MIN_BLOCK_MAX_SIZE_ID) {
            throw new DecompressionException(String.format(
                    "invalid LZ4 frame block maximum size ID: %d (expected: %d-%d)",
                    blockMaxSizeId, MIN_BLOCK_MAX_SIZE_ID, MAX_BLOCK_MAX_SIZE_ID));
        }
        int blockMaxSize = blockMaxSize(blockMaxSizeId);
        if (blockMaxSize > maxBlockSize) {
            throw new DecompressionException(String.format(
                    "LZ4 frame block maximum size too large: %d (expected: at most %d)", blockMaxSize, maxBlockSize));
        }

        boolean contentSizeFlag = (flg & FLG_CONTENT_SIZE) != 0;
        int descriptorLength = FLG_BD_LENGTH + (contentSizeFlag ? CONTENT_SIZE_LENGTH : 0);
        // descriptor followed by the one-byte header checksum
        if (in.readableBytes() < descriptorLength + 1) {
            return false;
        }
        int expectedHeaderChecksum = in.getUnsignedByte(start + descriptorLength);
        int actualHeaderChecksum = (xxhash32(in, start, descriptorLength) >> 8) & 0xFF;
        if (actualHeaderChecksum != expectedHeaderChecksum) {
            throw new DecompressionException(String.format(
                    "stream corrupted: mismatching LZ4 frame header checksum: 0x%02x (expected: 0x%02x)",
                    actualHeaderChecksum, expectedHeaderChecksum));
        }

        this.blockChecksumFlag = (flg & FLG_BLOCK_CHECKSUM) != 0;
        this.contentChecksumFlag = (flg & FLG_CONTENT_CHECKSUM) != 0;
        this.contentSize = contentSizeFlag ? in.getLongLE(start + FLG_BD_LENGTH) : 0;
        // Like the reference implementation, treat a content size of 0 as unknown.
        this.contentSizeFlag = contentSize != 0;
        this.blockMaxSize = blockMaxSize;
        this.linkedBlocks = (flg & FLG_BLOCK_INDEPENDENCE) == 0;
        this.decompressedSize = 0;
        this.verifyContentChecksum = contentChecksumFlag && verifyChecksums;
        if (verifyContentChecksum) {
            if (contentHash == null) {
                contentHash = XXHashFactory.fastestInstance().newStreamingHash32(XXHASH_SEED);
            } else {
                contentHash.reset();
            }
        }
        in.skipBytes(descriptorLength + 1);
        state = State.BLOCK_HEADER;
        return true;
    }

    private void readBlockHeader(int blockHeader) throws DecompressionException {
        if (blockHeader == END_MARK) {
            if (contentChecksumFlag) {
                state = State.CONTENT_CHECKSUM;
            } else {
                finishFrame();
            }
            return;
        }
        int size = blockHeader & ~BLOCK_UNCOMPRESSED_FLAG;
        if (size > blockMaxSize) {
            throw new DecompressionException(String.format(
                    "LZ4 block too large: %d (expected: at most %d)", size, blockMaxSize));
        }
        blockUncompressed = (blockHeader & BLOCK_UNCOMPRESSED_FLAG) != 0;
        blockSize = size;
        state = State.BLOCK_DATA;
    }

    private void finishFrame() throws DecompressionException {
        if (contentSizeFlag && decompressedSize != contentSize) {
            throw new DecompressionException(String.format(
                    "stream corrupted: LZ4 frame content size mismatch: %d (expected: %s)",
                    decompressedSize, Long.toUnsignedString(contentSize)));
        }
        // Don't keep the scratch buffers while the decompressor is idle between frames.
        contentHashScratch = null;
        releaseHistory();
        state = State.MAGIC;
    }

    private int blockDataLength() {
        return blockSize + (blockChecksumFlag ? INT_FIELD_LENGTH : 0);
    }

    @Override
    public Status status() throws DecompressionException {
        if (complete) {
            return Status.COMPLETE;
        }
        if (state == State.BLOCK_DATA && available() >= blockDataLength()) {
            return Status.NEED_OUTPUT;
        }
        return Status.NEED_INPUT;
    }

    @Override
    public void endOfInput() throws DecompressionException {
        // The input may only end between frames.
        if (state != State.MAGIC || available() != 0) {
            throw new DecompressionException("truncated LZ4 frame: unexpected end of input");
        }
        complete = true;
    }

    @Override
    ByteBuf processOutput(ByteBuf in) throws DecompressionException {
        assert state == State.BLOCK_DATA;
        int start = in.readerIndex();
        // Obtain the NIO view of a compressed block once: for a CompositeByteBuf, it may be a copy.
        ByteBuffer src = blockUncompressed ? null : CompressionUtil.safeNioBuffer(in, start, blockSize);
        if (blockChecksumFlag && verifyChecksums) {
            // The block checksum covers the block data as stored, i.e. before decompression.
            int expected = in.getIntLE(start + blockSize);
            int actual = src == null ? xxhash32(in, start, blockSize) :
                    XXHASH32.hash(src, src.position(), blockSize, XXHASH_SEED);
            if (actual != expected) {
                throw new DecompressionException(String.format(
                        "stream corrupted: mismatching LZ4 block checksum: 0x%08x (expected: 0x%08x)",
                        actual, expected));
            }
        }

        ByteBuf out = blockUncompressed ? in.retainedSlice(start, blockSize) : decompressBlock(src);
        try {
            decompressedSize += out.readableBytes();
            if (contentSizeFlag && Long.compareUnsigned(decompressedSize, contentSize) > 0) {
                throw new DecompressionException(String.format(
                        "stream corrupted: LZ4 frame exceeds its declared content size %s",
                        Long.toUnsignedString(contentSize)));
            }
            if (verifyContentChecksum) {
                updateContentHash(out);
            }
            if (linkedBlocks && blockUncompressed) {
                // decompressBlock already updated the history for a compressed block
                appendHistory(out);
            }
        } catch (Throwable t) {
            out.release();
            throw t;
        }
        in.skipBytes(blockDataLength());
        state = State.BLOCK_HEADER;
        return out;
    }

    private ByteBuf decompressBlock(ByteBuffer src) throws DecompressionException {
        // The decompressed size of a compressed block is not stored in the frame. It is at most the block maximum
        // size, and LZ4 cannot expand data by more than MAX_COMPRESSION_RATIO, so a block that would decompress
        // to more than that is corrupt and fails below without ever allocating more. This bounds the
        // amplification from a small malicious block. If the frame declares its content size, the remaining content
        // size bounds the block as well.
        // We decompress directly into a buffer of that bound instead of into a long-lived scratch buffer, so that
        // the decompressor does not keep a block-sized buffer between blocks (a scratch buffer would pin up to
        // 4 MiB per connection). When the block is much smaller than the buffer (typically only the last block of a
        // frame), we copy it into an exactly sized buffer so downstream handlers don't hold on to the slack.
        int maxDecompressedSize = (int) Math.min(blockMaxSize, (long) blockSize * MAX_COMPRESSION_RATIO);
        boolean boundedByContentSize = false;
        if (contentSizeFlag) {
            // processOutput ensures decompressedSize <= contentSize (unsigned)
            long remaining = contentSize - decompressedSize;
            if (Long.compareUnsigned(remaining, maxDecompressedSize) < 0) {
                maxDecompressedSize = (int) remaining;
                boundedByContentSize = true;
            }
        }
        if (linkedBlocks && maxDecompressedSize <= LINKED_BLOCK_HISTORY_SIZE) {
            return decompressIntoHistory(src, maxDecompressedSize, boundedByContentSize);
        }
        // A linked block may reference the data decompressed before it. The decompressor needs that history right
        // before the block in the same buffer, so we copy it to the start of the output buffer. Small blocks are
        // decompressed into the history instead, so this 64 KiB copy happens only for blocks that may decompress
        // to more than 64 KiB, i.e. for at least 258 bytes of compressed input.
        int prefixLength = linkedBlocks && history != null ? history.readableBytes() : 0;
        int capacity = prefixLength + maxDecompressedSize;
        ByteBuf out = allocator.buffer(capacity, capacity);
        try {
            if (prefixLength != 0) {
                out.setBytes(0, history, history.readerIndex(), prefixLength);
            }
            ByteBuffer dst = out.internalNioBuffer(0, capacity);
            int decompressed = decompress(src, dst, dst.position() + prefixLength, maxDecompressedSize, prefixLength,
                    boundedByContentSize);
            out.setIndex(prefixLength, prefixLength + decompressed);
            if (decompressed < capacity / 2) {
                ByteBuf trimmed = allocator.buffer(decompressed, decompressed);
                try {
                    trimmed.writeBytes(out, prefixLength, decompressed);
                } catch (Throwable t) {
                    trimmed.release();
                    throw t;
                }
                out.release();
                out = trimmed;
            }
            if (linkedBlocks) {
                appendHistory(out);
            }
            return out;
        } catch (Throwable t) {
            out.release();
            throw t;
        }
    }

    /**
     * Decompress a block of a frame with linked blocks that decompresses to at most 64 KiB directly after the
     * history, then copy it into an exactly sized output buffer.
     */
    private ByteBuf decompressIntoHistory(ByteBuffer src, int maxDecompressedSize, boolean boundedByContentSize)
            throws DecompressionException {
        prepareHistoryAppend(maxDecompressedSize);
        int prefixLength = history.readableBytes();
        ByteBuffer dst = history.internalNioBuffer(history.readerIndex(), prefixLength + maxDecompressedSize);
        int decompressed = decompress(src, dst, dst.position() + prefixLength, maxDecompressedSize, prefixLength,
                boundedByContentSize);
        ByteBuf out = allocator.buffer(decompressed, decompressed);
        try {
            out.writeBytes(history, history.writerIndex(), decompressed);
        } catch (Throwable t) {
            out.release();
            throw t;
        }
        history.writerIndex(history.writerIndex() + decompressed);
        trimHistory();
        return out;
    }

    private int decompress(ByteBuffer src, ByteBuffer dst, int dstOffset, int maxDecompressedSize, int prefixLength,
                           boolean boundedByContentSize) throws DecompressionException {
        try {
            // decompressWithPrefix needs lz4-java 1.16.0. lz4-java is an optional dependency, so only use it when
            // the block may reference a prefix.
            return prefixLength == 0 ?
                    decompressor.decompress(src, src.position(), blockSize, dst, dstOffset, maxDecompressedSize) :
                    decompressor.decompressWithPrefix(src, src.position(), blockSize,
                            dst, dstOffset, maxDecompressedSize, prefixLength);
        } catch (LZ4Exception e) {
            throw new DecompressionException(boundedByContentSize ?
                    "stream corrupted: invalid LZ4 block, or block exceeds the declared content size" :
                    "stream corrupted: invalid LZ4 block", e);
        } catch (NoSuchMethodError e) {
            throw new DecompressionException("LZ4 frames with linked blocks need lz4-java 1.16.0 or newer", e);
        }
    }

    /**
     * Make room in {@link #history} for appending {@code length} bytes at its writer index, allocating it if needed.
     *
     * @param length at most {@link #LINKED_BLOCK_HISTORY_SIZE}
     */
    private void prepareHistoryAppend(int length) {
        assert length <= LINKED_BLOCK_HISTORY_SIZE;
        if (history == null) {
            history = allocator.buffer(length, HISTORY_CAPACITY);
            return;
        }
        if (history.maxWritableBytes() < length) {
            // The history has at most 64 KiB readable bytes, so this leaves at least 64 KiB of room, and the copy
            // happens at most once per 64 KiB appended.
            history.discardReadBytes();
        }
        history.ensureWritable(length);
    }

    /**
     * Append the decompressed data of a block to the history of a frame with linked blocks.
     */
    private void appendHistory(ByteBuf buf) {
        int index = buf.readerIndex();
        int length = buf.readableBytes();
        if (length > LINKED_BLOCK_HISTORY_SIZE) {
            // Only the last 64 KiB of the block are needed.
            index += length - LINKED_BLOCK_HISTORY_SIZE;
            length = LINKED_BLOCK_HISTORY_SIZE;
            if (history != null) {
                history.clear();
            }
        }
        if (length == 0) {
            return;
        }
        prepareHistoryAppend(length);
        history.writeBytes(buf, index, length);
        trimHistory();
    }

    /**
     * Mark the data that is too far back for any match to reference as read.
     */
    private void trimHistory() {
        int excess = history.readableBytes() - LINKED_BLOCK_HISTORY_SIZE;
        if (excess > 0) {
            history.skipBytes(excess);
        }
    }

    private void releaseHistory() {
        if (history != null) {
            history.release();
            history = null;
        }
    }

    private void updateContentHash(ByteBuf buf) {
        int index = buf.readerIndex();
        int length = buf.readableBytes();
        if (buf.hasArray()) {
            contentHash.update(buf.array(), buf.arrayOffset() + index, length);
            return;
        }
        // StreamingXXHash32 only accepts byte arrays.
        if (contentHashScratch == null) {
            contentHashScratch = new byte[CONTENT_CHECKSUM_SCRATCH_SIZE];
        }
        while (length > 0) {
            int n = Math.min(length, contentHashScratch.length);
            buf.getBytes(index, contentHashScratch, 0, n);
            contentHash.update(contentHashScratch, 0, n);
            index += n;
            length -= n;
        }
    }

    /**
     * Full 32-bit xxHash32 with seed 0, as used by the LZ4 frame format. {@link Lz4XXHash32} cannot be used here
     * because it truncates the hash to 28 bits for compatibility with the {@code LZ4Block} format.
     */
    private static int xxhash32(ByteBuf buf, int index, int length) {
        if (buf.hasArray()) {
            return XXHASH32.hash(buf.array(), buf.arrayOffset() + index, length, XXHASH_SEED);
        }
        return XXHASH32.hash(CompressionUtil.safeNioBuffer(buf, index, length), XXHASH_SEED);
    }

    @Override
    public void close() {
        super.close();
        if (contentHash != null) {
            contentHash.close();
            contentHash = null;
        }
        releaseHistory();
    }

    /**
     * Create a new builder for an LZ4 frame decompressor.
     *
     * @return The builder
     */
    @UnstableApi
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Builder for {@link Lz4FrameDecompressor}.
     */
    @UnstableApi
    public static final class Builder extends AbstractDecompressorBuilder {
        private LZ4Factory factory = LZ4Factory.fastestInstance();
        private boolean verifyChecksums = true;
        private int maxBlockSize = MAX_BLOCK_SIZE;

        Builder() {
        }

        /**
         * User customizable {@link LZ4Factory} instance
         * which may be JNI bindings to the original C implementation, a pure Java implementation
         * or a Java implementation that uses the {@link sun.misc.Unsafe}. The factory is used for block
         * decompression only: checksums always use {@link XXHashFactory#fastestInstance()}.
         *
         * @param factory The factory to use
         * @return This builder
         */
        public Builder factory(LZ4Factory factory) {
            this.factory = ObjectUtil.checkNotNull(factory, "factory");
            return this;
        }

        /**
         * Whether to verify the block and content checksums that are present in the frame. Enabled by default. The
         * frame header checksum is always verified.
         *
         * @param verifyChecksums {@code true} to verify checksums
         * @return This builder
         */
        public Builder verifyChecksums(boolean verifyChecksums) {
            this.verifyChecksums = verifyChecksums;
            return this;
        }

        /**
         * The largest block maximum size to accept. Frames that declare a larger block maximum size are rejected.
         * The default is 4 MiB, the largest block maximum size of the format. Decompressing a block may need a
         * buffer of this size, plus 64 KiB for linked blocks.
         *
         * @param maxBlockSize largest accepted block maximum size, between 64 KiB and 4 MiB
         * @return This builder
         */
        public Builder maxBlockSize(int maxBlockSize) {
            this.maxBlockSize = ObjectUtil.checkInRange(
                    maxBlockSize, MIN_BLOCK_MAX_SIZE, MAX_BLOCK_SIZE, "maxBlockSize");
            return this;
        }

        @Override
        public Decompressor build(ByteBufAllocator allocator) throws DecompressionException {
            return new DefensiveDecompressor(new Lz4FrameDecompressor(this, allocator));
        }
    }
}
