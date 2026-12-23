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
import io.netty.util.internal.ObjectUtil;
import io.netty.util.internal.UnstableApi;
import net.jpountz.lz4.LZ4Exception;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;

import java.nio.ByteBuffer;
import java.util.function.Supplier;
import java.util.zip.Checksum;

import static io.netty.handler.codec.compression.Lz4Constants.BLOCK_TYPE_COMPRESSED;
import static io.netty.handler.codec.compression.Lz4Constants.BLOCK_TYPE_NON_COMPRESSED;
import static io.netty.handler.codec.compression.Lz4Constants.COMPRESSION_LEVEL_BASE;
import static io.netty.handler.codec.compression.Lz4Constants.DEFAULT_SEED;
import static io.netty.handler.codec.compression.Lz4Constants.HEADER_LENGTH;
import static io.netty.handler.codec.compression.Lz4Constants.MAGIC_NUMBER;
import static io.netty.handler.codec.compression.Lz4Constants.MAX_BLOCK_SIZE;

/**
 * Uncompresses a {@link ByteBuf} encoded with the LZ4 format.
 *
 * See original <a href="https://github.com/Cyan4973/lz4">LZ4 Github project</a>
 * and <a href="https://fastcompression.blogspot.ru/2011/05/lz4-explained.html">LZ4 block format</a>
 * for full description.
 *
 * Since the original LZ4 block format does not contains size of compressed block and size of original data
 * this encoder uses format like <a href="https://github.com/idelpivnitskiy/lz4-java">LZ4 Java</a> library
 * written by Adrien Grand and approved by Yann Collet (author of original LZ4 library).
 *
 *  * * * * * * * * * * * * * * * * * * * * * * * * * * * * * *     * * * * * * * * * *
 *  * Magic * Token *  Compressed *  Decompressed *  Checksum *  +  *  LZ4 compressed *
 *  *       *       *    length   *     length    *           *     *      block      *
 *  * * * * * * * * * * * * * * * * * * * * * * * * * * * * * *     * * * * * * * * * *
 */
@UnstableApi
public final class Lz4FrameDecompressor extends InputBufferingDecompressor {
    private static final int DEFAULT_MAX_DECOMPRESSED_LENGTH = 256 * 1024;

    /**
     * Current state of stream.
     */
    private enum State {
        INIT_BLOCK,
        DECOMPRESS_DATA,
        FINISHED,
    }

    private State currentState = State.INIT_BLOCK;

    /**
     * Underlying decompressor in use.
     */
    private LZ4SafeDecompressor decompressor;

    /**
     * Underlying checksum calculator in use.
     */
    private ByteBufChecksum checksum;

    private final int maxDecompressedLength;

    /**
     * Type of current block.
     */
    private int blockType;

    /**
     * Compressed length of current incoming block.
     */
    private int compressedLength;

    /**
     * Decompressed length of current incoming block.
     */
    private int decompressedLength;

    /**
     * Checksum value of current incoming block.
     */
    private int currentChecksum;

    Lz4FrameDecompressor(Builder builder, ByteBufAllocator allocator) {
        super(allocator);
        this.decompressor = builder.factory.safeDecompressor();
        Checksum checksum = builder.checksum == null ? null : builder.checksum.get();
        this.checksum = checksum == null ? null : ByteBufChecksum.wrapChecksum(checksum);
        this.maxDecompressedLength = builder.maxDecompressedLength;
    }

    @Override
    void processInput(ByteBuf buf) throws DecompressionException {
        if (currentState != State.INIT_BLOCK) {
            return;
        }

        if (buf.readableBytes() < HEADER_LENGTH) {
            return;
        }
        final long magic = buf.readLong();
        if (magic != MAGIC_NUMBER) {
            throw new DecompressionException("unexpected block identifier");
        }

        final int token = buf.readByte();
        final int compressionLevel = (token & 0x0F) + COMPRESSION_LEVEL_BASE;
        int blockType = token & 0xF0;

        int compressedLength = Integer.reverseBytes(buf.readInt());
        if (compressedLength < 0 || compressedLength > MAX_BLOCK_SIZE) {
            throw new DecompressionException(String.format(
                    "invalid compressedLength: %d (expected: 0-%d)",
                    compressedLength, MAX_BLOCK_SIZE));
        }

        int decompressedLength = Integer.reverseBytes(buf.readInt());
        if (decompressedLength > maxDecompressedLength) {
            throw new DecompressionException(String.format(
                    "decompressedLength too large: %d (expected: 0-%d)",
                    decompressedLength, maxDecompressedLength));
        }

        final int maxLocalDecompressedLength = 1 << compressionLevel;
        if (decompressedLength < 0 || decompressedLength > maxLocalDecompressedLength) {
            throw new DecompressionException(String.format(
                    "invalid decompressedLength: %d (expected: 0-%d)",
                    decompressedLength, maxLocalDecompressedLength));
        }
        if (decompressedLength == 0 && compressedLength != 0
                || decompressedLength != 0 && compressedLength == 0
                || blockType == BLOCK_TYPE_NON_COMPRESSED && decompressedLength != compressedLength) {
            throw new DecompressionException(String.format(
                    "stream corrupted: compressedLength(%d) and decompressedLength(%d) mismatch",
                    compressedLength, decompressedLength));
        }

        int currentChecksum = Integer.reverseBytes(buf.readInt());
        if (decompressedLength == 0 && compressedLength == 0) {
            if (currentChecksum != 0) {
                throw new DecompressionException("stream corrupted: checksum error");
            }
            currentState = State.FINISHED;
            decompressor = null;
            checksum = null;
            return;
        }

        this.blockType = blockType;
        this.compressedLength = compressedLength;
        this.decompressedLength = decompressedLength;
        this.currentChecksum = currentChecksum;

        currentState = State.DECOMPRESS_DATA;
    }

    @Override
    Status status0() throws DecompressionException {
        switch (currentState) {
            case INIT_BLOCK:
                return Status.NEED_INPUT;
            case DECOMPRESS_DATA:
                return available() < compressedLength ? Status.NEED_INPUT : Status.NEED_OUTPUT;
            case FINISHED:
                return Status.COMPLETE;
            default:
                throw new AssertionError("Unexpected state: " + currentState);
        }
    }

    @Override
    public void endOfInput() throws DecompressionException {
        throw new DecompressionException("Unexpected end of input");
    }

    @Override
    ByteBuf processOutput(ByteBuf in) throws DecompressionException {
        ByteBuf uncompressed = null;
        try {
            switch (blockType) {
                case BLOCK_TYPE_NON_COMPRESSED:
                    // Just pass through, we not update the readerIndex yet as we do this outside of the
                    // switch statement.
                    uncompressed = in.retainedSlice(in.readerIndex(), decompressedLength);
                    break;
                case BLOCK_TYPE_COMPRESSED:
                    uncompressed = allocator.buffer(decompressedLength, decompressedLength);

                    ByteBuffer inBuffer = CompressionUtil.safeNioBuffer(
                            in, in.readerIndex(), compressedLength);
                    ByteBuffer outBuffer = uncompressed.internalNioBuffer(
                            uncompressed.writerIndex(), decompressedLength);
                    if (inBuffer.remaining() < compressedLength || outBuffer.remaining() < decompressedLength) {
                        throw new DecompressionException(String.format(
                                "buffer lengths too small: compressed(%d/%d), decompressed(%d/%d)",
                                inBuffer.remaining(), compressedLength,
                                outBuffer.remaining(), decompressedLength));
                    }
                    final int actualDecompressedLength;
                    try {
                        actualDecompressedLength = decompressor.decompress(
                                inBuffer, inBuffer.position(), compressedLength,
                                outBuffer, outBuffer.position(), decompressedLength);
                    } catch (LZ4Exception e) {
                        throw new DecompressionException(e);
                    }
                    if (actualDecompressedLength != decompressedLength) {
                        throw new DecompressionException(String.format(
                                "stream corrupted: decompressedLength(%d) and actual length(%d) mismatch",
                                decompressedLength, actualDecompressedLength));
                    }
                    // Update the writerIndex now to reflect what we decompressed.
                    uncompressed.writerIndex(uncompressed.writerIndex() + actualDecompressedLength);
                    break;
                default:
                    throw new DecompressionException(String.format(
                            "unexpected blockType: %d (expected: %d or %d)",
                            blockType, BLOCK_TYPE_NON_COMPRESSED, BLOCK_TYPE_COMPRESSED));
            }
            // Skip inbound bytes after we processed them.
            in.skipBytes(compressedLength);
            if (checksum != null) {
                CompressionUtil.checkChecksum(checksum, uncompressed, currentChecksum);
            }
            currentState = State.INIT_BLOCK;
            return uncompressed;
        } catch (Throwable t) {
            if (uncompressed != null) {
                uncompressed.release();
            }
            throw t;
        }
    }

    @UnstableApi
    public static Builder builder() {
        return new Builder();
    }

    @UnstableApi
    public static final class Builder extends AbstractDecompressorBuilder {
        private LZ4Factory factory = LZ4Factory.fastestInstance();
        private Supplier<? extends Checksum> checksum;
        private int maxDecompressedLength = DEFAULT_MAX_DECOMPRESSED_LENGTH;

        Builder() {
        }

        /**
         * User customizable {@link LZ4Factory} instance
         * which may be JNI bindings to the original C implementation, a pure Java implementation
         * or a Java implementation that uses the {@link sun.misc.Unsafe}.
         *
         * @param factory The factory to use
         * @return This builder
         */
        public Builder factory(LZ4Factory factory) {
            this.factory = ObjectUtil.checkNotNull(factory, "factory");
            return this;
        }

        /**
         * The {@link Checksum} to use to check data for integrity. Each decompressor this builder builds gets its own
         * checksum instance from the supplier. By default, or if {@code null}, no checksum validation is performed.
         *
         * @param checksum Creates the checksum for each decompressor
         * @return This builder
         */
        public Builder checksum(Supplier<? extends Checksum> checksum) {
            this.checksum = checksum;
            return this;
        }

        /**
         * A checksum to use to validate each block. The given instance is shared by all decompressors this builder
         * builds, so the builder must not be used for more than one decompressor at a time.
         *
         * @param checksum The checksum to use for validation, or {@code null} for no checksum validation
         * @return This builder
         * @deprecated Use {@link #checksum(Supplier)} instead, so that each decompressor gets its own checksum.
         */
        @Deprecated
        public Builder checksum(Checksum checksum) {
            return checksum(checksum == null ? (Supplier<Checksum>) null : () -> checksum);
        }

        /**
         * Enable checksum validation using the default checksum, xxhash.
         *
         * @return This builder
         */
        public Builder defaultChecksum() {
            return checksum(() -> new Lz4XXHash32(DEFAULT_SEED));
        }

        /**
         * Set the maximum allowed decompressed block length. The default is 256 KiB. Use {@code 0} to allow the
         * LZ4 format maximum of 32 MiB.
         *
         * @param maxDecompressedLength maximum decompressed block length
         * @return This builder
         */
        public Builder maxDecompressedLength(int maxDecompressedLength) {
            this.maxDecompressedLength = maxDecompressedLength == 0 ? MAX_BLOCK_SIZE :
                    ObjectUtil.checkInRange(maxDecompressedLength, 0, MAX_BLOCK_SIZE, "maxDecompressedLength");
            return this;
        }

        @Override
        public Decompressor build(ByteBufAllocator allocator) throws DecompressionException {
            return new DefensiveDecompressor(new Lz4FrameDecompressor(this, allocator));
        }
    }
}
