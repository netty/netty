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
package io.netty.util.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class AdaptiveCalculatorTest {

    @ParameterizedTest
    @CsvSource({ "81, 95, 95", "81, 81, 81", "513, 1023, 1023", "2049, 4095, 4095", "80, 80, 80",
            "81, 85, 95", "81, 90, 95", "513, 700, 1023", "2049, 3000, 4095",
            "1, 1, 1", "1, 1, 15", "1, 1, 64", "15, 15, 15", "16, 16, 16",
            "1073741824, 1073741824, 1073741824", "1073741825, 1073741825, 2147483647",
            "2147483647, 2147483647, 2147483647" })
    void growthStaysWithinBounds(int minimum, int initial, int maximum) {
        AdaptiveCalculator calculator = new AdaptiveCalculator(minimum, initial, maximum);
        assertThat(calculator.nextSize()).isBetween(minimum, maximum);
        for (int i = 0; i < 10; i++) {
            calculator.record(calculator.nextSize());
            assertThat(calculator.nextSize()).isBetween(minimum, maximum);
        }
    }

    @ParameterizedTest
    @CsvSource({ "81, 95, 95", "81, 81, 81", "513, 1023, 1023", "2049, 4095, 4095", "80, 80, 80",
            "81, 85, 95", "81, 90, 95", "513, 700, 1023", "2049, 3000, 4095",
            "1, 1, 1", "1, 1, 15", "1, 1, 64", "15, 15, 15", "16, 16, 16",
            "1073741824, 1073741824, 1073741824", "1073741825, 1073741825, 2147483647",
            "2147483647, 2147483647, 2147483647" })
    void shrinkingStaysWithinBounds(int minimum, int initial, int maximum) {
        AdaptiveCalculator calculator = new AdaptiveCalculator(minimum, initial, maximum);
        assertThat(calculator.nextSize()).isBetween(minimum, maximum);
        for (int i = 0; i < 10; i++) {
            calculator.record(0);
            assertThat(calculator.nextSize()).isBetween(minimum, maximum);
        }
    }

    @Test
    void largeReadWithMaximumBelowSizeTable() {
        AdaptiveCalculator calculator = new AdaptiveCalculator(1, 15, 15);
        calculator.record(Integer.MAX_VALUE);
        assertThat(calculator.nextSize()).isEqualTo(15);
    }

    @Test
    void fullReadAtSmallestSizeTableEntryGrows() {
        AdaptiveCalculator calculator = new AdaptiveCalculator(16, 16, 128);
        calculator.record(16);
        assertThat(calculator.nextSize()).isEqualTo(80);
    }

    @Test
    void keepsCapacityWhenReadWouldFillNextSmallerBuffer() {
        AdaptiveCalculator calculator = new AdaptiveCalculator(64, 4096, 65536);
        for (int i = 0; i < 16; i++) {
            calculator.record(2048);
            assertThat(calculator.nextSize()).isEqualTo(4096);
        }
    }

    @ParameterizedTest
    @CsvSource({ "64, 4096, 2047, 2047, 2048", "64, 4096, 1700, 1700, 2048", "64, 4096, 1500, 2048, 2048",
            "64, 1024, 500, 500, 512", "64, 512, 492, 492, 496", "16, 48, 27, 27, 32" })
    void mixedReadsDoNotTriggerShrinkAndGrow(int minimum, int initial, int first, int second, int third) {
        AdaptiveCalculator calculator = new AdaptiveCalculator(minimum, initial, 65536);
        int[] reads = { first, second, third };
        for (int i = 0; i < 16; i++) {
            for (int size : reads) {
                calculator.record(size);
                assertThat(calculator.nextSize()).isEqualTo(initial);
            }
        }
    }

    @Test
    void shrinksAfterTwoConsecutiveReadsAtThresholdAndStillGrowsOnFullRead() {
        AdaptiveCalculator calculator = new AdaptiveCalculator(64, 4096, 65536);
        calculator.record(1536);
        assertThat(calculator.nextSize()).isEqualTo(4096);
        calculator.record(1537);
        calculator.record(1536);
        assertThat(calculator.nextSize()).isEqualTo(4096);
        calculator.record(1536);
        assertThat(calculator.nextSize()).isEqualTo(2048);
        calculator.record(2048);
        assertThat(calculator.nextSize()).isEqualTo(32768);
    }

    @ParameterizedTest
    @CsvSource({ "32, 16, 12", "48, 32, 16", "64, 48, 32", "128, 112, 96",
            "496, 480, 464", "512, 496, 480", "1024, 512, 496",
            "2048, 1024, 768", "4096, 2048, 1536" })
    void shrinksOnlyAfterConsecutiveReadsAtThreshold(int initial, int target, int threshold) {
        AdaptiveCalculator calculator = new AdaptiveCalculator(16, initial, 65536);
        // Reads just above the threshold must not trigger shrinking.
        calculator.record(threshold + 1);
        calculator.record(threshold + 1);
        assertThat(calculator.nextSize()).isEqualTo(initial);

        // An intervening larger read must reset the pending decrease.
        calculator.record(threshold);
        calculator.record(threshold + 1);
        calculator.record(threshold);
        assertThat(calculator.nextSize()).isEqualTo(initial);
        calculator.record(threshold);
        assertThat(calculator.nextSize()).isEqualTo(target);
    }

    @Test
    void doesNotShrinkToMinimumWhenReadMatchesMinimum() {
        AdaptiveCalculator calculator = new AdaptiveCalculator(16, 32, 65536);
        calculator.record(16);
        calculator.record(16);
        assertThat(calculator.nextSize()).isEqualTo(32);
    }

    @ParameterizedTest
    @CsvSource({ "512", "1024" })
    void steadyReadsConvergeAcrossSmallSizeBoundary(int initial) {
        AdaptiveCalculator calculator = new AdaptiveCalculator(64, initial, 65536);
        // Both starting capacities should converge to 480 for steady 450-byte reads.
        for (int i = 0; i < 8; i++) {
            calculator.record(450);
        }
        assertThat(calculator.nextSize()).isEqualTo(480);
    }

    @Test
    void capacityDoesNotGrowOnSmallReadsAtNonTableMinimum() {
        AdaptiveCalculator calculator = new AdaptiveCalculator(513, 700, 1023);
        for (int i = 0; i < 4; i++) {
            calculator.record(256);
            assertThat(calculator.nextSize()).isEqualTo(513);
        }
    }
}
