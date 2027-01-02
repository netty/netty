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

/**
 * Constants of the standard <a href="https://github.com/lz4/lz4/blob/dev/doc/lz4_Frame_format.md">LZ4 frame
 * format</a>. Not to be confused with {@link Lz4Constants}, which describes lz4-java's {@code LZ4Block} format.
 */
final class Lz4StandardFrameConstants {
    /**
     * Magic number of an LZ4 frame, as read in little endian.
     */
    static final int MAGIC_NUMBER = 0x184D2204;

    /**
     * Magic number of the legacy LZ4 frame format, as read in little endian. Not supported.
     */
    static final int LEGACY_MAGIC_NUMBER = 0x184C2102;

    /**
     * Skippable frames use the magic numbers {@code 0x184D2A50} to {@code 0x184D2A5F}.
     */
    static final int SKIPPABLE_MAGIC_NUMBER_BASE = 0x184D2A50;
    static final int SKIPPABLE_MAGIC_NUMBER_MASK = 0xFFFFFFF0;

    /**
     * FLG byte: version number (bits 7-6), which must be {@code 01}.
     */
    static final int FLG_VERSION_MASK = 0xC0;
    static final int FLG_VERSION = 0x40;
    /**
     * FLG byte: block independence flag.
     */
    static final int FLG_BLOCK_INDEPENDENCE = 0x20;
    /**
     * FLG byte: block checksum flag.
     */
    static final int FLG_BLOCK_CHECKSUM = 0x10;
    /**
     * FLG byte: content size flag.
     */
    static final int FLG_CONTENT_SIZE = 0x08;
    /**
     * FLG byte: content checksum flag.
     */
    static final int FLG_CONTENT_CHECKSUM = 0x04;
    /**
     * FLG byte: reserved bit, must be zero.
     */
    static final int FLG_RESERVED = 0x02;
    /**
     * FLG byte: dictionary ID flag.
     */
    static final int FLG_DICT_ID = 0x01;

    /**
     * BD byte: block maximum size (bits 6-4).
     */
    static final int BD_BLOCK_MAX_SIZE_MASK = 0x70;
    static final int BD_BLOCK_MAX_SIZE_SHIFT = 4;
    /**
     * BD byte: reserved bits, must be zero.
     */
    static final int BD_RESERVED = 0x8F;

    /**
     * Smallest and largest valid block maximum size IDs in the BD byte (64 KiB to 4 MiB).
     */
    static final int MIN_BLOCK_MAX_SIZE_ID = 4;
    static final int MAX_BLOCK_MAX_SIZE_ID = 7;

    /**
     * Largest block size the format allows (4 MiB).
     */
    static final int MAX_BLOCK_SIZE = blockMaxSize(MAX_BLOCK_MAX_SIZE_ID);
    /**
     * Smallest block maximum size the format allows (64 KiB).
     */
    static final int MIN_BLOCK_MAX_SIZE = blockMaxSize(MIN_BLOCK_MAX_SIZE_ID);

    /**
     * High bit of the block size field: the block is stored uncompressed.
     */
    static final int BLOCK_UNCOMPRESSED_FLAG = 0x80000000;
    /**
     * Block size field value that marks the end of a frame.
     */
    static final int END_MARK = 0;

    /**
     * Length of the magic number, the block size field, checksums, and the dictionary ID.
     */
    static final int INT_FIELD_LENGTH = 4;
    /**
     * Length of the content size field.
     */
    static final int CONTENT_SIZE_LENGTH = 8;
    /**
     * Length of FLG and BD.
     */
    static final int FLG_BD_LENGTH = 2;

    /**
     * LZ4 matches reach back at most 65535 bytes, so a linked block depends on at most this many bytes of the data
     * decompressed before it.
     */
    static final int LINKED_BLOCK_HISTORY_SIZE = 64 * 1024;

    /**
     * Seed for all xxHash32 checksums of the format.
     */
    static final int XXHASH_SEED = 0;

    /**
     * Upper bound for the compression ratio of an LZ4 block. A literal byte decodes to one byte, and each byte of a
     * match length extension decodes to at most 255 bytes.
     */
    static final int MAX_COMPRESSION_RATIO = 255;

    /**
     * @param id block maximum size ID from the BD byte, between {@link #MIN_BLOCK_MAX_SIZE_ID} and
     *           {@link #MAX_BLOCK_MAX_SIZE_ID}
     * @return the block maximum size in bytes
     */
    static int blockMaxSize(int id) {
        return 1 << 8 + 2 * id;
    }

    private Lz4StandardFrameConstants() { }
}
