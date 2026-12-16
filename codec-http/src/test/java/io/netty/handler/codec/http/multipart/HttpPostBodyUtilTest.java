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
package io.netty.handler.codec.http.multipart;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpConstants;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Duration;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

public class HttpPostBodyUtilTest {

    private static byte[] repeat(byte b, int length) {
        byte[] bytes = new byte[length];
        Arrays.fill(bytes, b);
        return bytes;
    }

    @Test
    public void testFindDelimiterAdversarial() {
        // The previous naive search was O(n*m) for this input, which would take minutes with these sizes.
        final byte[] delimiter = repeat((byte) '-', 20001);
        delimiter[delimiter.length - 1] = 'x';
        final ByteBuf buffer = Unpooled.wrappedBuffer(repeat((byte) '-', 4 * 1024 * 1024));
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10), new Executable() {
                @Override
                public void execute() {
                    assertEquals(-1, HttpPostBodyUtil.findDelimiter(buffer, buffer.readerIndex(), delimiter, false));
                    assertEquals(-1, HttpPostBodyUtil.findDelimiter(buffer, buffer.readerIndex(), delimiter, true));
                }
            });
        } finally {
            buffer.release();
        }
    }

    @Test
    public void testFindDelimiterAdversarialPrecededByLineBreak() {
        // Every position matches the delimiter, but none is preceded by a line break. The previous naive search
        // compared the whole delimiter again at every position.
        final byte[] delimiter = repeat((byte) '-', 20000);
        final ByteBuf buffer = Unpooled.buffer();
        buffer.writeByte('a');
        buffer.writeBytes(repeat((byte) '-', 4 * 1024 * 1024));
        buffer.writeByte('\n');
        buffer.writeBytes(delimiter);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(10), new Executable() {
                @Override
                public void execute() {
                    assertEquals(4 * 1024 * 1024 + 1,
                            HttpPostBodyUtil.findDelimiter(buffer, buffer.readerIndex(), delimiter, true));
                }
            });
        } finally {
            buffer.release();
        }
    }

    @Test
    public void testFindDelimiterMatchesNaive() {
        Random random = new Random(0);
        byte[] alphabet = {'-', '-', '-', 'x', '\r', '\n'};
        for (int iteration = 0; iteration < 200000; iteration++) {
            byte[] delimiter = randomBytes(random, alphabet, 1 + random.nextInt(6));
            byte[] data = randomBytes(random, alphabet, random.nextInt(30));
            int readerIndex = random.nextInt(3);
            ByteBuf buffer = Unpooled.buffer(readerIndex + data.length);
            try {
                buffer.writeZero(readerIndex);
                buffer.writeBytes(data);
                buffer.readerIndex(readerIndex);
                int index = readerIndex + random.nextInt(data.length + 2);
                boolean precededByLineBreak = random.nextBoolean();
                int expected = naiveFindDelimiter(buffer, index, delimiter, precededByLineBreak);
                int actual = HttpPostBodyUtil.findDelimiter(buffer, index, delimiter, precededByLineBreak);
                assertEquals(expected, actual, "data=" + escape(data) + " delimiter=" + escape(delimiter) +
                        " readerIndex=" + readerIndex + " index=" + index +
                        " precededByLineBreak=" + precededByLineBreak);
            } finally {
                buffer.release();
            }
        }
    }

    private static byte[] randomBytes(Random random, byte[] alphabet, int length) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[i] = alphabet[random.nextInt(alphabet.length)];
        }
        return bytes;
    }

    private static String escape(byte[] bytes) {
        return new String(bytes, CharsetUtil.ISO_8859_1).replace("\r", "\\r").replace("\n", "\\n");
    }

    /**
     * The previous (quadratic) implementation of {@link HttpPostBodyUtil#findDelimiter}, for comparison.
     */
    private static int naiveFindDelimiter(ByteBuf buffer, int index, byte[] delimiter, boolean precededByLineBreak) {
        final int delimiterLength = delimiter.length;
        final int readerIndex = buffer.readerIndex();
        final int writerIndex = buffer.writerIndex();
        int toRead = writerIndex - index;
        int newOffset = index;
        boolean delimiterNotFound = true;
        while (delimiterNotFound && delimiterLength <= toRead) {
            int posDelimiter = buffer.bytesBefore(newOffset, toRead, delimiter[0]);
            if (posDelimiter < 0) {
                return -1;
            }
            newOffset += posDelimiter;
            toRead -= posDelimiter;
            if (toRead >= delimiterLength) {
                delimiterNotFound = false;
                for (int i = 0; i < delimiterLength; i++) {
                    if (buffer.getByte(newOffset + i) != delimiter[i]) {
                        newOffset++;
                        toRead--;
                        delimiterNotFound = true;
                        break;
                    }
                }
            }
            if (!delimiterNotFound) {
                if (precededByLineBreak && newOffset > readerIndex) {
                    if (buffer.getByte(newOffset - 1) == HttpConstants.LF) {
                        newOffset--;
                        if (newOffset > readerIndex && buffer.getByte(newOffset - 1) == HttpConstants.CR) {
                            newOffset--;
                        }
                    } else {
                        newOffset++;
                        toRead--;
                        delimiterNotFound = true;
                        continue;
                    }
                }
                return newOffset - readerIndex;
            }
        }
        return -1;
    }
}
