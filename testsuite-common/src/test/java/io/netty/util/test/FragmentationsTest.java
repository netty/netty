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
package io.netty.util.test;

import io.netty.util.test.Fragmentations.Fragmentation;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FragmentationsTest {

    @Test
    void everyFragmentationReassemblesToTheInputWithoutEmptyChunks() {
        for (int length : new int[] { 1, 2, 3, 100 }) {
            assertReassembles(length);
        }
    }

    private static void assertReassembles(int length) {
        byte[] input = new byte[length];
        for (int i = 0; i < length; i++) {
            input[i] = (byte) i;
        }
        List<Fragmentation> fragmentations = Fragmentations.of(input);
        // whole, one byte at a time, every two-way split and the random splits
        assertEquals(2 + (length - 1) + 16, fragmentations.size());

        for (Fragmentation fragmentation : fragmentations) {
            ByteArrayOutputStream reassembled = new ByteArrayOutputStream();
            for (byte[] chunk : fragmentation.chunks()) {
                assertTrue(chunk.length > 0, fragmentation.toString());
                reassembled.write(chunk, 0, chunk.length);
            }
            assertArrayEquals(input, reassembled.toByteArray(), fragmentation.toString());
        }
    }

    @Test
    void oneByteAtATimeAndTwoWaySplits() {
        byte[] input = { 1, 2, 3 };
        assertEquals(3, Fragmentations.oneByteAtATime(input).chunks().size());

        List<Fragmentation> splits = Fragmentations.everyTwoWaySplit(input);
        assertEquals(2, splits.size());
        assertArrayEquals(new byte[] { 1 }, splits.get(0).chunks().get(0));
        assertArrayEquals(new byte[] { 2, 3 }, splits.get(0).chunks().get(1));
        assertArrayEquals(new byte[] { 1, 2 }, splits.get(1).chunks().get(0));
        assertArrayEquals(new byte[] { 3 }, splits.get(1).chunks().get(1));
    }

    @Test
    void randomSplitsAreDeterministicAndVaried() {
        byte[] input = new byte[1000];
        List<Fragmentation> first = Fragmentations.randomSplits(input, 16);
        List<Fragmentation> second = Fragmentations.randomSplits(input, 16);
        Set<Integer> chunkCounts = new HashSet<Integer>();
        for (int i = 0; i < first.size(); i++) {
            List<byte[]> chunks = first.get(i).chunks();
            assertEquals(chunks.size(), second.get(i).chunks().size());
            chunkCounts.add(chunks.size());
        }
        assertTrue(chunkCounts.size() > 1, "random splits should differ between seeds");
    }

    @Test
    void emptyInputIsASingleEmptyChunk() {
        for (Fragmentation fragmentation : Fragmentations.of(new byte[0])) {
            assertEquals(1, fragmentation.chunks().size());
            assertEquals(0, fragmentation.chunks().get(0).length);
        }
    }
}
