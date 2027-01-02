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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Splits an input into chunks in many different ways, to test that a decoder produces the same result no matter
 * how its input is fragmented when it arrives. Data received from the network can be split at any byte, so code
 * that waits for more input must work at every possible split point.
 * <p>
 * All fragmentations are deterministic, so a failure can be reproduced from its description alone.
 * <p>
 * Typical usage:
 * <pre>{@code
 * for (Fragmentation fragmentation : Fragmentations.of(encoded)) {
 *     EmbeddedChannel channel = new EmbeddedChannel(newDecoder());
 *     for (byte[] chunk : fragmentation.chunks()) {
 *         channel.writeInbound(Unpooled.wrappedBuffer(chunk));
 *     }
 *     assertThat(decoded(channel)).as(fragmentation.toString()).isEqualTo(expected);
 * }
 * }</pre>
 */
public final class Fragmentations {

    private static final int RANDOM_SPLITS = 16;

    private Fragmentations() {
    }

    /**
     * Returns the input as a single chunk, one byte at a time, split into two chunks at every possible offset,
     * and split at random offsets using a fixed set of seeds.
     * <p>
     * This runs the code under test once for each byte of input, so use it with inputs of up to a few kilobytes.
     */
    public static List<Fragmentation> of(byte[] input) {
        List<Fragmentation> fragmentations = new ArrayList<Fragmentation>();
        fragmentations.add(whole(input));
        fragmentations.add(oneByteAtATime(input));
        fragmentations.addAll(everyTwoWaySplit(input));
        fragmentations.addAll(randomSplits(input, RANDOM_SPLITS));
        return fragmentations;
    }

    /**
     * Returns the input as a single chunk.
     */
    public static Fragmentation whole(byte[] input) {
        return new Fragmentation(input, new int[0], "whole input");
    }

    /**
     * Returns the input split into chunks of one byte each.
     */
    public static Fragmentation oneByteAtATime(byte[] input) {
        int[] boundaries = new int[Math.max(0, input.length - 1)];
        for (int i = 0; i < boundaries.length; i++) {
            boundaries[i] = i + 1;
        }
        return new Fragmentation(input, boundaries, "one byte at a time");
    }

    /**
     * Returns the input split into two non-empty chunks, once for every possible offset.
     */
    public static List<Fragmentation> everyTwoWaySplit(byte[] input) {
        List<Fragmentation> fragmentations = new ArrayList<Fragmentation>();
        for (int offset = 1; offset < input.length; offset++) {
            fragmentations.add(new Fragmentation(input, new int[] { offset }, "split at offset " + offset));
        }
        return fragmentations;
    }

    /**
     * Returns the input split into chunks of random length, once for each seed from {@code 0} to
     * {@code count - 1}.
     */
    public static List<Fragmentation> randomSplits(byte[] input, int count) {
        List<Fragmentation> fragmentations = new ArrayList<Fragmentation>();
        for (int seed = 0; seed < count; seed++) {
            Random random = new Random(seed);
            // Vary the typical chunk size between seeds, so both short and long chunks are covered.
            int maxChunkLength = 1 + random.nextInt(Math.max(1, Math.min(input.length, 64)));
            List<Integer> boundaries = new ArrayList<Integer>();
            int offset = 1 + random.nextInt(maxChunkLength);
            while (offset < input.length) {
                boundaries.add(offset);
                offset += 1 + random.nextInt(maxChunkLength);
            }
            int[] array = new int[boundaries.size()];
            for (int i = 0; i < array.length; i++) {
                array[i] = boundaries.get(i);
            }
            fragmentations.add(new Fragmentation(input, array, "random split (seed " + seed + ')'));
        }
        return fragmentations;
    }

    /**
     * One way of splitting an input into chunks.
     */
    public static final class Fragmentation {
        private final byte[] input;
        private final int[] boundaries;
        private final String description;

        Fragmentation(byte[] input, int[] boundaries, String description) {
            this.input = input;
            this.boundaries = boundaries;
            this.description = description;
        }

        /**
         * Returns the chunks, in order. Each chunk is a new array that is never empty unless the input is empty,
         * in which case a single empty chunk is returned.
         */
        public List<byte[]> chunks() {
            if (boundaries.length == 0) {
                return Collections.singletonList(input.clone());
            }
            List<byte[]> chunks = new ArrayList<byte[]>(boundaries.length + 1);
            int start = 0;
            for (int boundary : boundaries) {
                chunks.add(Arrays.copyOfRange(input, start, boundary));
                start = boundary;
            }
            chunks.add(Arrays.copyOfRange(input, start, input.length));
            return chunks;
        }

        @Override
        public String toString() {
            return description + " of " + input.length + " bytes";
        }
    }
}
