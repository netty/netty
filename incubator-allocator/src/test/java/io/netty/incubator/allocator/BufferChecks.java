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

import io.netty.buffer.ByteBuf;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Content and disjointness checks through the {@link ByteBuf} API alone, every byte a piece at a time. */
final class BufferChecks {
    /** The most bytes one access copies: under paranoid leak detection each access captures a stack trace. */
    private static final int PIECE_BYTES = 64 * 1024;

    private BufferChecks() {
    }

    /** The value of byte {@code index} of the pattern of {@code seed}: a byte of a mix of both, 8 bytes per long. */
    private static long word(long seed, long wordIndex) {
        long x = seed * 0x9E3779B97F4A7C15L + wordIndex * 0xC2B2AE3D27D4EB4FL;
        x ^= x >>> 29;
        x *= 0xBF58476D1CE4E5B9L;
        return x ^ x >>> 32;
    }

    /** {@code length} bytes of the pattern of {@code seed} from {@code from}, as {@link ByteBuf#setLong} lays them. */
    private static void pattern(long seed, int from, byte[] bytes, int length) {
        long w = 0;
        for (int j = from; j < from + length; j++) {
            if (j == from || (j & 7) == 0) {
                w = word(seed, j >>> 3);
            }
            bytes[j - from] = (byte) (w >>> (7 - (j & 7)) * 8);
        }
    }

    /** Sets bytes {@code from} to {@code to} of {@code buf} to the pattern of {@code seed}; the indices are kept. */
    static void stamp(ByteBuf buf, long seed, int from, int to) {
        byte[] piece = new byte[Math.min(to - from, PIECE_BYTES)];
        for (int at = from; at < to; at += piece.length) {
            int length = Math.min(piece.length, to - at);
            pattern(seed, at, piece, length);
            buf.setBytes(at, piece, 0, length);
        }
    }

    static void stamp(ByteBuf buf, long seed) {
        stamp(buf, seed, 0, buf.capacity());
    }

    /** Asserts that bytes 0 to {@code to} of {@code buf} are the pattern of {@code seed}. */
    static void verify(ByteBuf buf, long seed, int to) {
        byte[] actual = new byte[Math.min(to, PIECE_BYTES)];
        byte[] expected = new byte[actual.length];
        for (int at = 0; at < to; at += actual.length) {
            int length = Math.min(actual.length, to - at);
            buf.getBytes(at, actual, 0, length);
            pattern(seed, at, expected, length);
            for (int j = 0; j < length; j++) {
                if (expected[j] != actual[j]) {
                    assertEquals(expected[j], actual[j], "byte " + (at + j) + " of a buffer of " + buf.capacity()
                            + " bytes with the pattern " + seed);
                }
            }
        }
    }

    static void verify(ByteBuf buf, long seed) {
        verify(buf, seed, buf.capacity());
    }

    /** The bytes {@code buf} may be written to without moving: what it has, and what it can grow into in place. */
    static int slotLength(ByteBuf buf) {
        return buf.writerIndex() + buf.maxFastWritableBytes();
    }

    /**
     * Asserts that no two of {@code live} share a byte of the memory they may write: from their address or their
     * array offset for {@link #slotLength}, a buffer's capacity or the fast growth it has. A direct buffer without an
     * address is not compared.
     */
    static void assertDisjoint(List<? extends ByteBuf> live) {
        Map<Object, List<long[]>> byMemory = new IdentityHashMap<Object, List<long[]>>();
        List<long[]> direct = new ArrayList<long[]>();
        for (ByteBuf buf : live) {
            if (buf.hasArray()) {
                byMemory.computeIfAbsent(buf.array(), k -> new ArrayList<long[]>())
                        .add(new long[] {buf.arrayOffset(), slotLength(buf)});
            } else if (buf.hasMemoryAddress()) {
                direct.add(new long[] {buf.memoryAddress(), slotLength(buf)});
            }
        }
        assertDisjointRanges(direct);
        for (List<long[]> ranges : byMemory.values()) {
            assertDisjointRanges(ranges);
        }
    }

    private static void assertDisjointRanges(List<long[]> ranges) {
        long[][] sorted = ranges.toArray(new long[0][]);
        Arrays.sort(sorted, Comparator.comparingLong(r -> r[0]));
        for (int i = 1; i < sorted.length; i++) {
            long previousEnd = sorted[i - 1][0] + sorted[i - 1][1];
            assertTrue(previousEnd <= sorted[i][0], "two buffers share memory: 0x" + Long.toHexString(sorted[i - 1][0])
                    + " + " + sorted[i - 1][1] + " reaches 0x" + Long.toHexString(sorted[i][0]));
        }
    }

    /** Releases every buffer of {@code buffers} and empties the list. */
    static void releaseAll(List<? extends ByteBuf> buffers) {
        for (ByteBuf buf : buffers) {
            buf.release();
        }
        buffers.clear();
    }

    /** Whether the range from {@code start} of {@code length} shares a byte with the one of the other. */
    static boolean overlaps(long start, long length, long otherStart, long otherLength) {
        return start < otherStart + otherLength && otherStart < start + length;
    }
}
