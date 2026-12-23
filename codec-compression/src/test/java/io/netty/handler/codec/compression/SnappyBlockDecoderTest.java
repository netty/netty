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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SnappyBlockDecoderTest {
    @ParameterizedTest
    @CsvSource({ "1, 16", "4, 16", "5, 16", "7, 8" })
    void consecutiveLiteralsBeforeCopy(int firstLength, int length) {
        ByteBuf in = Unpooled.directBuffer();
        ByteBuf out = Unpooled.directBuffer(2 * length, 2 * length);
        try {
            String text = "abcdefghijklmnop".substring(0, length);
            in.writeByte(2 * length);
            in.writeByte((firstLength - 1) << 2);
            ByteBufUtil.writeAscii(in, text.substring(0, firstLength));
            in.writeByte((length - firstLength - 1) << 2);
            ByteBufUtil.writeAscii(in, text.substring(firstLength));
            in.writeByte(2 | (length - 1) << 2).writeShortLE(length); // COPY_2 spans both literals.

            new Snappy().decode(in, out);
            assertThat(in.isReadable()).isFalse();
            assertThat(out.toString(CharsetUtil.US_ASCII)).isEqualTo(text + text);
        } finally {
            in.release();
            out.release();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 2, 3, 4, 5, 6, 7 })
    void shortLiteralBeforeCopyOnDirectSlice(int literalLength) {
        ByteBuf input = Unpooled.directBuffer(512);
        ByteBuf output = Unpooled.directBuffer(512);
        try {
            ByteBuf in = input.slice(11, 500).clear();
            int size = 300 + 2 * literalLength + 11 + 9 + 64;
            in.writeByte(0x80 | size & 127).writeByte(size >>> 7);
            in.writeByte(61 << 2).writeShortLE(299);
            for (int i = 0; i < 300; i++) {
                in.writeByte(i);
            }
            // Both copy tags reference the initial literal at offset 300. For
            // lengths above four the full COPY_2 trailer needs another load.
            in.writeByte((literalLength - 1) << 2).writeZero(literalLength);
            in.writeByte(1 | 7 << 2 | 1 << 5).writeByte(44);
            in.writeByte((literalLength - 1) << 2).writeZero(literalLength);
            in.writeByte(2 | 8 << 2).writeShortLE(300);
            for (int i = 0; i < 4; i++) {
                in.writeByte(2 | 15 << 2).writeShortLE(8);
            }
            output.setInt(size, 1234);
            new Snappy().decode(in, output);
            assertThat(in.readableBytes()).isZero();
            assertThat(output.writerIndex()).isEqualTo(size);
            for (int i = 300; i < size - 64; i++) {
                int pos = i - 300;
                boolean literal = pos < literalLength ||
                        pos >= literalLength + 11 && pos < 2 * literalLength + 11;
                assertThat(output.getUnsignedByte(i)).isEqualTo((short) (literal ? 0 : pos));
            }
            for (int i = size - 64; i < size; i++) {
                assertThat(output.getByte(i)).isEqualTo(output.getByte(i - 8));
            }
            assertThat(output.getInt(size)).isEqualTo(1234);
        } finally {
            input.release();
            output.release();
        }
    }

    @ParameterizedTest
    @CsvSource({ "false, false", "true, true", "false, true", "true, false" })
    void decodeSlices(boolean directInput, boolean directOutput) {
        ByteBuf input = directInput ? Unpooled.directBuffer(4096) : Unpooled.buffer(4096);
        ByteBuf output = directOutput ? Unpooled.directBuffer(4096) : Unpooled.buffer(4096);
        try {
            // A 300-byte literal, COPY_1 with high offset bits, then every COPY_2 length.
            byte[] expected = new byte[300 + 11 + 64 * 65 / 2 + 64];
            ByteBuf in = input.slice(11, 4000).clear().writeZero(3).readerIndex(3);
            in.writeByte(0x80 | expected.length & 127).writeByte(expected.length >>> 7);
            in.writeByte(61 << 2).writeShortLE(299);
            for (int i = 0; i < 300; i++) {
                in.writeByte(expected[i] = (byte) (i * 13));
            }
            in.writeByte(1 | 7 << 2 | 1 << 5).writeByte(44);
            System.arraycopy(expected, 0, expected, 300, 11);
            int next = 311;
            for (int len = 1; len <= 64; len++) {
                int offset = 1 + len % 17;
                in.writeByte(2 | (len - 1) << 2).writeShortLE(offset);
                for (int i = 0; i < len; i++, next++) {
                    expected[next] = expected[next - offset];
                }
            }
            in.writeByte(3 | 63 << 2).writeIntLE(300);
            System.arraycopy(expected, next - 300, expected, next, 64);

            ByteBuf out = output.slice(17, 4000).clear().writeInt(42).readerIndex(2);
            out.setInt(4 + expected.length, 1234);
            new Snappy().decode(in, out);
            assertThat(in.readableBytes()).isZero();
            assertThat(out.readerIndex()).isEqualTo(2);
            assertThat(out.writerIndex()).isEqualTo(4 + expected.length);
            assertThat(out.getInt(0)).isEqualTo(42);
            assertThat(out.getInt(out.writerIndex())).isEqualTo(1234);
            assertThat(ByteBufUtil.getBytes(out, 4, expected.length)).isEqualTo(expected);
        } finally {
            input.release();
            output.release();
        }
    }

    @Test
    void decodeDisjointSlicesOfOneHeapArray() {
        ByteBuf buffer = Unpooled.buffer(1024, 1024);
        try {
            ByteBuf in = buffer.slice(0, 512).clear();
            ByteBuf out = buffer.slice(512, 512).clear();
            in.writeByte(0x80).writeByte(4).writeByte(0).writeByte(42);
            for (int i = 0; i < 7; i++) {
                in.writeByte(2 | 63 << 2).writeShortLE(1);
            }
            in.writeByte(2 | 62 << 2).writeShortLE(1);
            new Snappy().decode(in, out);
            assertThat(in.readableBytes()).isZero();
            assertThat(out.writerIndex()).isEqualTo(512);
            assertThat(ByteBufUtil.getBytes(out)).containsOnly((byte) 42);
        } finally {
            buffer.release();
        }
    }

    @Test
    void shortCopyAtOutputLimitOnlyPublishesDecodedBytes() {
        ByteBuf in = Unpooled.buffer();
        ByteBuf out = Unpooled.buffer(23, 23);
        try {
            in.writeByte(23);
            in.writeByte(7 << 2);
            ByteBufUtil.writeAscii(in, "ABCDEFGH");
            // Exactly 12 input and 15 output bytes remain at the start of this literal.
            in.writeByte(6 << 2);
            ByteBufUtil.writeAscii(in, "1234567");
            in.writeByte(1).writeByte(8); // COPY_1 at distance 8 produces H123.
            in.writeByte(3 << 2).writeByte('W'); // Only the first byte of a four-byte literal.

            Snappy decoder = new Snappy();
            decoder.decode(in, out);
            assertThat(out.toString(CharsetUtil.US_ASCII)).isEqualTo("ABCDEFGH1234567H123");
            assertThat(out.writableBytes()).isEqualTo(4);
            assertThat(in.readableBytes()).isOne();

            ByteBufUtil.writeAscii(in, "XYZ");
            decoder.decode(in, out);
            assertThat(out.toString(CharsetUtil.US_ASCII)).isEqualTo("ABCDEFGH1234567H123WXYZ");
            assertThat(in.isReadable()).isFalse();
        } finally {
            in.release();
            out.release();
        }
    }

    @Test
    void resumeAtEverySplitAfterPreamble() {
        ByteBuf in = Unpooled.buffer();
        ByteBuf out = Unpooled.buffer(512, 512);
        try {
            in.writeByte(0x80).writeByte(4);
            for (int i = 0; i < 64; i++) {
                in.writeByte(0).writeByte(i).writeByte(2 | 6 << 2).writeShortLE(1);
            }
            int end = in.writerIndex();
            Snappy decoder = new Snappy();
            for (int split = 2; split <= end; split++) {
                decoder.reset();
                in.setIndex(0, split);
                decoder.decode(in, out.clear());
                in.writerIndex(end);
                decoder.decode(in, out);
                assertThat(in.isReadable()).isFalse();
                assertThat(out.writerIndex()).isEqualTo(512);
                for (int i = 0; i < 512; i++) {
                    assertThat(out.getByte(i)).isEqualTo((byte) (i / 8));
                }
            }
        } finally {
            in.release();
            out.release();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void resumeStreamingInTheMiddleOfABlock(boolean fourByteOffset) {
        ByteBuf in = Unpooled.buffer();
        ByteBuf out = Unpooled.buffer();
        try {
            // Start with a literal and a COPY_1. Follow the fallback element with
            // enough copies that the fast loop still has room when it reaches it.
            in.writeByte(1 + 8 + 1 + 64).writeByte(0).writeByte(42);
            in.writeByte(1 | 4 << 2).writeByte(1);
            if (fourByteOffset) {
                in.writeByte(3).writeIntLE(1);
            } else {
                in.writeByte(62 << 2).writeMediumLE(0).writeByte(42);
            }
            for (int i = 0; i < 4; i++) {
                in.writeByte(2 | 15 << 2).writeShortLE(1);
            }

            int end = in.writerIndex();
            for (int split = 1; split <= end; split++) {
                Snappy decoder = new Snappy();
                in.setIndex(0, split);
                decoder.decode(in, out.clear());
                in.writerIndex(end);
                decoder.decode(in, out);
                assertThat(decoder.isAtElementBoundary()).isTrue();
                assertThat(in.readerIndex()).isEqualTo(end);
                assertThat(out.writerIndex()).isEqualTo(74);
                assertThat(ByteBufUtil.getBytes(out)).containsOnly((byte) 42);
            }
        } finally {
            in.release();
            out.release();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 0, 9, 65535 })
    void copyCannotReadBeforeStartOfBlock(int offset) {
        ByteBuf in = Unpooled.buffer();
        ByteBuf out = Unpooled.buffer();
        try {
            out.writeZero(32);
            in.writeByte(100).writeByte(7 << 2).writeLong(42);
            in.writeByte(2 | 63 << 2).writeShortLE(offset).writeZero(80);
            assertThatThrownBy(() -> new Snappy().decode(in, out)).isInstanceOf(DecompressionException.class);
            assertThat(out.writerIndex()).isEqualTo(40);
        } finally {
            in.release();
            out.release();
        }
    }
}
