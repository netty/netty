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
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The shared tests only reach buffers at the start of their chunk: these are pushed off it, and match the base. */
class PageStoreIndexOfTest {
    private static final byte[] NEEDLES = {0, 1, (byte) 0x80, (byte) 0xFF};
    /** Words and a shorter tail. */
    private static final int CAPACITY = 43;
    /** Where each needle is, else a byte that is none: at the first and the last byte of words and tails below. */
    private static final int[][] PLACES = {{CAPACITY - 1}, {5, 20}, {11, 16}, {0, 33}};
    private static final int[][] RANGES = {
            {0, CAPACITY}, {3, CAPACITY}, {1, 12}, {9, 17}, {CAPACITY - 2, CAPACITY}, {5, 5}, {-1, 20},
            {CAPACITY, 0}, {30, 2}, {CAPACITY - 1, CAPACITY - 4},
            {0, CAPACITY + 1}, {CAPACITY + 1, 0}, {-2, -1}, {CAPACITY, CAPACITY + 2}, {CAPACITY + 1, CAPACITY + 2}};

    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();

    @ParameterizedTest(name = "direct: {0}")
    @ValueSource(booleans = {true, false})
    void sameAnswerAsTheBaseImplementation(boolean direct) {
        AdaptiveByteBufAllocator allocator = closer.add(new AdaptiveByteBufAllocator(direct, false));
        List<ByteBuf> held = new ArrayList<ByteBuf>();
        try {
            // the first buffers push the next one off the start of its chunk
            for (int i = 0; i < 3; i++) {
                held.add(allocator.buffer(40));
            }
            ByteBuf buf = allocator.buffer(CAPACITY, CAPACITY);
            held.add(buf);
            byte[] bytes = new byte[CAPACITY];
            Arrays.fill(bytes, (byte) 2);
            for (int n = 0; n < NEEDLES.length; n++) {
                for (int place : PLACES[n]) {
                    bytes[place] = NEEDLES[n];
                }
            }
            buf.setBytes(0, bytes);
            ByteBuf expected = Unpooled.wrappedBuffer(bytes);
            for (int[] range : RANGES) {
                for (byte needle : NEEDLES) {
                    assertEquals(indexOf(expected, range[0], range[1], needle),
                            indexOf(buf, range[0], range[1], needle),
                            "from " + range[0] + " to " + range[1] + " needle " + needle);
                }
            }
        } finally {
            for (ByteBuf buf : held) {
                buf.release();
            }
        }
    }

    /** The index, or the class of the exception thrown. */
    private static Object indexOf(ByteBuf buf, int from, int to, byte needle) {
        try {
            return buf.indexOf(from, to, needle);
        } catch (RuntimeException e) {
            return e.getClass();
        }
    }
}
