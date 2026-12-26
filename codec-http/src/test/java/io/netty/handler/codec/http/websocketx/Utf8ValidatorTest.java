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
package io.netty.handler.codec.http.websocketx;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.util.Arrays;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;

public class Utf8ValidatorTest {

    private static final byte[][] VALID_SEQUENCES = {
            "é".getBytes(CharsetUtil.UTF_8),
            "€".getBytes(CharsetUtil.UTF_8),
            "日".getBytes(CharsetUtil.UTF_8),
            "\uD83D\uDE00".getBytes(CharsetUtil.UTF_8),
    };

    private static final byte[][] INVALID_SEQUENCES = {
            { (byte) 0x80 },                                     // lone continuation byte
            { (byte) 0xC0, (byte) 0x80 },                        // overlong NUL
            { (byte) 0xE0, (byte) 0x80, (byte) 0xAF },           // overlong '/'
            { (byte) 0xED, (byte) 0xA0, (byte) 0x80 },           // surrogate half
            { (byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80 }, // above U+10FFFF
            { (byte) 0xFF },
            { (byte) 0xC3 },                                     // truncated sequence
    };

    @Test
    public void invalidByteAfterLongAsciiRun() {
        for (int prefix = 0; prefix < 40; prefix++) {
            for (byte[] invalid : INVALID_SEQUENCES) {
                byte[] data = concat(ascii(prefix), invalid, ascii(17));
                assertThat(isValid(data, prefix % 7, 1)).as("prefix %d", prefix).isFalse();
            }
        }
    }

    @Test
    public void multiByteSequenceAtEveryOffset() {
        for (int prefix = 0; prefix < 40; prefix++) {
            for (byte[] valid : VALID_SEQUENCES) {
                byte[] data = concat(ascii(prefix), valid, ascii(19), valid, ascii(prefix));
                assertThat(isValid(data, prefix % 5, 1)).as("prefix %d", prefix).isTrue();
            }
        }
    }

    @Test
    public void sequenceSplitAcrossChecks() {
        byte[] data = concat(ascii(13), VALID_SEQUENCES[3], ascii(11));
        for (int split = 0; split <= data.length; split++) {
            Utf8Validator validator = new Utf8Validator();
            validator.check(Unpooled.wrappedBuffer(data, 0, split));
            validator.check(Unpooled.wrappedBuffer(data, split, data.length - split));
            validator.finish();
        }
    }

    @Test
    public void matchesJdkDecoderOnRandomInput() {
        Random random = new Random(0x5eed);
        for (int i = 0; i < 20000; i++) {
            byte[] data = randomText(random);
            boolean expected = jdkAccepts(data);
            int offset = random.nextInt(9);
            int chunks = 1 + random.nextInt(3);
            assertThat(isValid(data, offset, chunks))
                    .as("input %s", Arrays.toString(data))
                    .isEqualTo(expected);
        }
    }

    private static boolean isValid(byte[] data, int offset, int chunks) {
        return isValid(Unpooled.wrappedBuffer(concat(new byte[offset], data)), offset, data.length, chunks) &&
               isValid(Unpooled.directBuffer(offset + data.length).writeZero(offset).writeBytes(data),
                       offset, data.length, chunks);
    }

    private static boolean isValid(ByteBuf buf, int offset, int length, int chunks) {
        try {
            Utf8Validator validator = new Utf8Validator();
            int index = offset;
            int end = offset + length;
            for (int i = 1; i < chunks; i++) {
                int len = (end - index) / 2;
                validator.check(buf, index, len);
                index += len;
            }
            validator.check(buf, index, end - index);
            validator.finish();
            return true;
        } catch (CorruptedWebSocketFrameException e) {
            return false;
        } finally {
            buf.release();
        }
    }

    private static boolean jdkAccepts(byte[] data) {
        try {
            CharsetUtil.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }

    private static byte[] randomText(Random random) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int parts = random.nextInt(8);
        for (int i = 0; i < parts; i++) {
            int kind = random.nextInt(10);
            if (kind < 5) {
                byte[] run = ascii(random.nextInt(24));
                out.write(run, 0, run.length);
            } else if (kind < 9) {
                byte[] seq = VALID_SEQUENCES[random.nextInt(VALID_SEQUENCES.length)];
                out.write(seq, 0, seq.length);
            } else if (random.nextBoolean()) {
                byte[] seq = INVALID_SEQUENCES[random.nextInt(INVALID_SEQUENCES.length)];
                out.write(seq, 0, seq.length);
            } else {
                out.write(0x80 + random.nextInt(0x80));
            }
        }
        return out.toByteArray();
    }

    private static byte[] ascii(int length) {
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) {
            bytes[i] = (byte) ('a' + i % 26);
        }
        return bytes;
    }

    private static byte[] concat(byte[]... arrays) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] array : arrays) {
            out.write(array, 0, array.length);
        }
        return out.toByteArray();
    }
}
