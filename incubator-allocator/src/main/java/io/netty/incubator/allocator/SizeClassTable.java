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
package io.netty.incubator.allocator;

import java.util.Arrays;

/**
 * The size classes, and per {@link PageStoreConfig} their chunk geometry: a chunk hands out every buffer that fits,
 * and in coloured memory rotates its start only within the bytes left over after the last buffer. Immutable.
 */
final class SizeClassTable {
    /** A size class's chunk holds at least this many slots, unless only the longest chunk fits it. */
    private static final int MIN_CHUNK_SLOTS = 4;
    /** At most this fraction of a chunk, as a right shift, stays unused at its end: an eighth. */
    private static final int MAX_CHUNK_WASTE_SHIFT = 3;
    /** An exact fit of fewer slots than this may take a longer chunk: {@link #slicesPerChunk}. */
    private static final int MIN_EXACT_FIT_SLOTS = 16;
    /** Colours are this many bytes apart, as a shift: one cache line. */
    private static final int COLOUR_SHIFT = 6;

    /**
     * Doublings up to 256, then four sizes a doubling up to 16 KiB and two above; and from 1152 on, one a little above
     * each power of two, for a payload of that size and its header.
     */
    static final int[] SIZES = {
            32,
            64,
            128,
            256,
            320,
            384,
            448,
            512,
            640, // 512 + 128
            768,
            896,
            1024,
            1152, // 1024 + 128
            1280,
            1536,
            1792,
            2048,
            2304, // 2048 + 256
            2560,
            3072,
            3584,
            4096,
            4352, // 4096 + 256
            5120,
            6144,
            7168,
            8192,
            8704, // 8192 + 512
            10240,
            12288,
            14336,
            16384,
            16896, // 16384 + 512
            24576,
            32768,
            33792, // 32768 + 1024
            49152,
            65536,
            67584, // 65536 + 2048
            98304,
            131072,
            135168, // 131072 + 4096
    };

    static final int SIZES_COUNT = SIZES.length;
    private static final byte[] SIZE_INDEXES = new byte[SIZES[SIZES_COUNT - 1] / 32 + 1];

    static {
        int lastStep = 0;
        for (int i = 0; i < SIZES_COUNT; i++) {
            int sizeClass = SIZES[i];
            //noinspection ConstantValue
            assert (sizeClass & 31) == 0 : "Size class must be a multiple of 32";
            int step = sizeStep(sizeClass);
            Arrays.fill(SIZE_INDEXES, lastStep + 1, step + 1, (byte) i);
            lastStep = step;
        }
    }

    private static int sizeStep(final int size) {
        return size + 31 >> 5;
    }

    /** {@link #SIZES_COUNT} above the largest size class. */
    static int sizeClassIndex(int size) {
        int step = sizeStep(size);
        if (step < SIZE_INDEXES.length) {
            return SIZE_INDEXES[step];
        }
        return SIZES_COUNT;
    }

    /**
     * The span lengths in slices a chunk may have, smallest first: 1; the largest divisor of the segment up to half of
     * it; the largest divisor of that up to an eighth of the segment; the segment itself if none holds the largest size
     * class. Each divides the next and the segment, so chunks of one length tile a segment with no tail and a free
     * group of that length is a union of groups of the shorter ones.
     */
    private static int[] chunkLengths(int segmentSlices, int sliceSize) {
        int[] lengths = new int[4];
        int count = 0;
        lengths[count++] = 1;
        int longer = largestDivisorUpTo(segmentSlices, segmentSlices / 2);
        count = addLength(lengths, count, largestDivisorUpTo(longer, segmentSlices / 8));
        count = addLength(lengths, count, longer);
        if ((long) lengths[count - 1] * sliceSize < SIZES[SIZES_COUNT - 1]) {
            count = addLength(lengths, count, segmentSlices);
        }
        return Arrays.copyOf(lengths, count);
    }

    private static int largestDivisorUpTo(int n, int max) {
        for (int d = max; d > 1; d--) {
            if (n % d == 0) {
                return d;
            }
        }
        return 1;
    }

    private static int addLength(int[] lengths, int count, int length) {
        if (length > lengths[count - 1]) {
            lengths[count++] = length;
        }
        return count;
    }

    /** Index of the shortest length with {@link #MIN_CHUNK_SLOTS} slots and at most an eighth unused, else the last. */
    private static int shortestFit(int sizeClass, int[] lengths, int sliceSize) {
        for (int k = 0; k < lengths.length; k++) {
            int chunkSize = lengths[k] * sliceSize;
            int slots = chunkSize / sizeClass;
            if (slots >= MIN_CHUNK_SLOTS
                    && chunkSize - slots * sizeClass <= chunkSize >>> MAX_CHUNK_WASTE_SHIFT) {
                return k;
            }
        }
        return lengths.length - 1;
    }

    /**
     * The length at {@link #shortestFit}, or a longer length while the size class fills the chunk (less than 64 bytes
     * left) with fewer than {@link #MIN_EXACT_FIT_SLOTS} buffers, never the longest length. Fewer spans are claimed,
     * and a longer one is held while any of its buffers is out.
     */
    private static int slicesPerChunk(int sizeClass, int[] lengths, int sliceSize) {
        int k = shortestFit(sizeClass, lengths, sliceSize);
        for (;;) {
            int chunkSize = lengths[k] * sliceSize;
            int slots = chunkSize / sizeClass;
            if (chunkSize - slots * sizeClass >= 1 << COLOUR_SHIFT || slots >= MIN_EXACT_FIT_SLOTS
                    || k + 2 >= lengths.length) {
                return lengths[k];
            }
            k++;
        }
    }

    /**
     * Where the buffers of the {@code sequence}'th chunk or span start: round robin over at most {@code maxColours}
     * offsets 64 bytes apart, within the {@code room} its buffers leave unused. So colour costs no buffer, and with
     * less than 64 bytes left the offset is 0.
     */
    static int colourOffset(int sequence, int room, int maxColours) {
        int colours = Math.min(maxColours, (room >>> COLOUR_SHIFT) + 1);
        return colours == 1 ? 0 : (sequence & Integer.MAX_VALUE) % colours << COLOUR_SHIFT;
    }

    final int[] chunkLengths;
    final int[] chunkSlices;
    /** Per size class: the buffers its chunk hands out, every one that fits. */
    final int[] slots;
    /** Per size class: the room {@link #colourOffset} rotates in, the unused tail of its chunk; 0 if not coloured. */
    final int[] room;

    SizeClassTable(PageStoreConfig config, boolean coloured) {
        chunkLengths = chunkLengths(config.slicesPerSegment(), config.sliceSize);
        chunkSlices = new int[SIZES_COUNT];
        slots = new int[SIZES_COUNT];
        room = new int[SIZES_COUNT];
        for (int i = 0; i < SIZES_COUNT; i++) {
            int sizeClass = SIZES[i];
            int slices = slicesPerChunk(sizeClass, chunkLengths, config.sliceSize);
            int chunkSize = slices * config.sliceSize;
            int classSlots = chunkSize / sizeClass;
            assert classSlots > 0 : "a segment of " + config.segmentSize + " cannot hold a buffer of " + sizeClass;
            chunkSlices[i] = slices;
            slots[i] = classSlots;
            room[i] = coloured ? chunkSize - classSlots * sizeClass : 0;
        }
    }
}
