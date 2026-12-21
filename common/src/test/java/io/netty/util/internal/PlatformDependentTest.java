/*
 * Copyright 2015 The Netty Project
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
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;

import static io.netty.util.internal.PlatformDependent.hashCodeAscii;
import static io.netty.util.internal.PlatformDependent.hashCodeAsciiSafe;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class PlatformDependentTest {
    private static final Random r = new Random();

    @Test
    public void testVarHandleQueuesWhenUnsafeIsUnavailable() {
        assumeTrue(!PlatformDependent.hasUnsafe() && PlatformDependent.hasJctoolsVarHandle());

        assertEquals("org.jctools.queues.varhandle.MpscUnboundedVarHandleArrayQueue",
                PlatformDependent.newMpscQueue().getClass().getName());
        assertEquals("org.jctools.queues.varhandle.MpscChunkedVarHandleArrayQueue",
                PlatformDependent.newMpscQueue(16).getClass().getName());
        assertEquals("org.jctools.queues.varhandle.SpscLinkedVarHandleQueue",
                PlatformDependent.newSpscQueue().getClass().getName());
        assertEquals("org.jctools.queues.varhandle.SpscUnboundedVarHandleArrayQueue",
                PlatformDependent.newChunkedSpscQueue(16).getClass().getName());
        assertEquals("org.jctools.queues.varhandle.MpscVarHandleArrayQueue",
                PlatformDependent.newFixedMpscQueue(16).getClass().getName());
        assertEquals("org.jctools.queues.varhandle.unpadded.MpscVarHandleUnpaddedArrayQueue",
                PlatformDependent.newFixedMpscUnpaddedQueue(16).getClass().getName());
        assertEquals("org.jctools.queues.varhandle.MpmcVarHandleArrayQueue",
                PlatformDependent.newFixedMpmcQueue(16).getClass().getName());
    }

    @Test
    public void testEqualsConsistentTime() {
        testEquals(new EqualityChecker() {
            @Override
            public boolean equals(byte[] bytes1, int startPos1, byte[] bytes2, int startPos2, int length) {
                return PlatformDependent.equalsConstantTime(bytes1, startPos1, bytes2, startPos2, length) != 0;
            }
        });
    }

    @Test
    public void testEquals() {
        testEquals(new EqualityChecker() {
            @Override
            public boolean equals(byte[] bytes1, int startPos1, byte[] bytes2, int startPos2, int length) {
                return PlatformDependent.equals(bytes1, startPos1, bytes2, startPos2, length);
            }
        });
    }

    @Test
    public void testIsZero() {
        byte[] bytes = new byte[100];
        assertTrue(PlatformDependent.isZero(bytes, 0, 0));
        assertTrue(PlatformDependent.isZero(bytes, 0, -1));
        assertTrue(PlatformDependent.isZero(bytes, 0, 100));
        assertTrue(PlatformDependent.isZero(bytes, 10, 90));
        bytes[10] = 1;
        assertTrue(PlatformDependent.isZero(bytes, 0, 10));
        assertFalse(PlatformDependent.isZero(bytes, 0, 11));
        assertFalse(PlatformDependent.isZero(bytes, 10, 1));
        assertTrue(PlatformDependent.isZero(bytes, 11, 89));
    }

    private interface EqualityChecker {
        boolean equals(byte[] bytes1, int startPos1, byte[] bytes2, int startPos2, int length);
    }

    private static void testEquals(EqualityChecker equalsChecker) {
        byte[] bytes1 = {'H', 'e', 'l', 'l', 'o', ' ', 'W', 'o', 'r', 'l', 'd'};
        byte[] bytes2 = {'H', 'e', 'l', 'l', 'o', ' ', 'W', 'o', 'r', 'l', 'd'};
        assertNotSame(bytes1, bytes2);
        assertTrue(equalsChecker.equals(bytes1, 0, bytes2, 0, bytes1.length));
        assertTrue(equalsChecker.equals(bytes1, 2, bytes2, 2, bytes1.length - 2));

        bytes1 = new byte[] {1, 2, 3, 4, 5, 6};
        bytes2 = new byte[] {1, 2, 3, 4, 5, 6, 7};
        assertNotSame(bytes1, bytes2);
        assertFalse(equalsChecker.equals(bytes1, 0, bytes2, 1, bytes1.length));
        assertTrue(equalsChecker.equals(bytes2, 0, bytes1, 0, bytes1.length));

        bytes1 = new byte[] {1, 2, 3, 4};
        bytes2 = new byte[] {1, 2, 3, 5};
        assertFalse(equalsChecker.equals(bytes1, 0, bytes2, 0, bytes1.length));
        assertTrue(equalsChecker.equals(bytes1, 0, bytes2, 0, 3));

        bytes1 = new byte[] {1, 2, 3, 4};
        bytes2 = new byte[] {1, 3, 3, 4};
        assertFalse(equalsChecker.equals(bytes1, 0, bytes2, 0, bytes1.length));
        assertTrue(equalsChecker.equals(bytes1, 2, bytes2, 2, bytes1.length - 2));

        bytes1 = new byte[0];
        bytes2 = new byte[0];
        assertNotSame(bytes1, bytes2);
        assertTrue(equalsChecker.equals(bytes1, 0, bytes2, 0, 0));

        bytes1 = new byte[100];
        bytes2 = new byte[100];
        for (int i = 0; i < 100; i++) {
            bytes1[i] = (byte) i;
            bytes2[i] = (byte) i;
        }
        assertTrue(equalsChecker.equals(bytes1, 0, bytes2, 0, bytes1.length));
        bytes1[50] = 0;
        assertFalse(equalsChecker.equals(bytes1, 0, bytes2, 0, bytes1.length));
        assertTrue(equalsChecker.equals(bytes1, 51, bytes2, 51, bytes1.length - 51));
        assertTrue(equalsChecker.equals(bytes1, 0, bytes2, 0, 50));

        bytes1 = new byte[]{1, 2, 3, 4, 5};
        bytes2 = new byte[]{3, 4, 5};
        assertFalse(equalsChecker.equals(bytes1, 0, bytes2, 0, bytes2.length));
        assertTrue(equalsChecker.equals(bytes1, 2, bytes2, 0, bytes2.length));
        assertTrue(equalsChecker.equals(bytes2, 0, bytes1, 2, bytes2.length));

        SplittableRandom rng = new SplittableRandom(r.nextLong());
        for (int i = 0; i < 1000; ++i) {
            bytes1 = new byte[i];
            PlatformDependent.splittableRandomNextBytes(rng, bytes1);
            bytes2 = bytes1.clone();
            assertTrue(equalsChecker.equals(bytes1, 0, bytes2, 0, bytes1.length));
        }

        assertTrue(equalsChecker.equals(bytes1, 0, bytes2, 0, 0));
        assertTrue(equalsChecker.equals(bytes1, 0, bytes2, 0, -1));
    }

    @Test
    public void testSplittableRandomNextBytesFallbackFillsEveryByte() {
        long seed = r.nextLong();
        for (int len = 0; len <= 64; len++) {
            byte[] actual = new byte[len];
            PlatformDependent.splittableRandomNextBytesFallback(new SplittableRandom(seed), actual);

            // Same layout as SplittableRandom.nextBytes: one nextLong() per 8 bytes, low byte first,
            // and one more for the remaining bytes.
            SplittableRandom rng = new SplittableRandom(seed);
            byte[] expected = new byte[len];
            long val = 0;
            for (int i = 0; i < len; i++) {
                if ((i & 7) == 0) {
                    val = rng.nextLong();
                }
                expected[i] = (byte) (val >>> ((i & 7) * Byte.SIZE));
            }
            assertArrayEquals(expected, actual, "length " + len);
        }
    }

    @Test
    public void testHashCodeAscii() {
        SplittableRandom rng = new SplittableRandom(r.nextLong());
        for (int i = 0; i < 1000; ++i) {
            // byte[] and char[] need to be initialized such that there values are within valid "ascii" range
            byte[] bytes = new byte[i];
            char[] bytesChar = new char[i];
            for (int j = 0; j < bytesChar.length; ++j) {
                bytesChar[j] = (char) rng.nextInt(255 + 1);
                bytes[j] = (byte) (bytesChar[j] & 0xff);
            }
            String string = new String(bytesChar);
            assertEquals(hashCodeAsciiSafe(bytes, 0, bytes.length),
                         hashCodeAscii(bytes, 0, bytes.length),
                        "length=" + i);
            assertEquals(hashCodeAscii(bytes, 0, bytes.length),
                        hashCodeAscii(string),
                        "length=" + i);
        }
    }

    @Test
    public void testAllocateWithCapacity0() {
        assumeTrue(PlatformDependent.hasDirectBufferNoCleanerConstructor());
        CleanableDirectBuffer buffer = PlatformDependent.allocateDirect(0);
        assertNotEquals(0, PlatformDependent.directBufferAddress(buffer.buffer()));
        assertEquals(0, buffer.buffer().capacity());
        buffer.clean();
    }

    @EnabledForJreRange(min = JRE.JAVA_25)
    @Test
    void java25MustHaveCleanerImplAvailable() throws Exception {
        assertTrue(CleanerJava25.isSupported(),
                "The CleanerJava25 implementation must be supported on Java 25+");
        // Note: we're not testing on `PlatformDependent.directBufferPreferred()` because some builds
        // might intentionally disable it, in order to exercise those code paths.
    }

    @EnabledForJreRange(min = JRE.JAVA_25)
    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false"})
    void testZeroMaxDirectMemoryKeepsFfmCleaner(boolean nativeAccess, boolean ignoreExpensiveClean) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-XX:MaxDirectMemorySize=16m");
        command.add("-Dio.netty.maxDirectMemory=0");
        command.add("-Dio.netty.noUnsafe=true");
        command.add("-Dio.netty.ignoreExpensiveClean=" + ignoreExpensiveClean);
        if (nativeAccess) {
            command.add("--enable-native-access=ALL-UNNAMED");
        }
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(FfmDirectMemory.class.getName());
        Path output = Files.createTempFile("netty-direct-memory", ".log");
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true)
                    .redirectOutput(output.toFile()).start();
            try {
                assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("child JVM finished").isTrue();
                assertThat(process.exitValue())
                        .withFailMessage("Child JVM output:%n%s",
                                new String(Files.readAllBytes(output), StandardCharsets.UTF_8)).isZero();
            } finally {
                process.destroyForcibly();
            }
        } finally {
            Files.deleteIfExists(output);
        }
    }

    public static final class FfmDirectMemory {
        public static void main(String[] args) {
            assertThat(PlatformDependent.usedDirectMemory()).isEqualTo(-1);
            int capacity = 17 << 20; // Larger than the 16 MiB JDK direct memory limit.
            allocateAndClean(capacity, true);
            assertThat(PlatformDependent.canReliabilyFreeDirectBuffers()).isTrue();

            if (CleanerJava24Linker.isSupported() || Boolean.getBoolean("io.netty.ignoreExpensiveClean")) {
                allocateAndClean(capacity, false);
            } else {
                // The shared-arena cleaner is expensive, so this allocation falls back to the JDK.
                assertThatThrownBy(() -> allocateAndClean(capacity, false)).isExactlyInstanceOf(OutOfMemoryError.class);
            }
        }

        private static void allocateAndClean(int capacity, boolean permitExpensiveClean) {
            PlatformDependent.allocateDirect(capacity, permitExpensiveClean).clean();
        }
    }
}
