/*
 * Copyright 2012 The Netty Project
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
package io.netty.handler.codec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.Charset;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class DelimiterBasedFrameDecoderTest {

    @Test
    public void testMultipleLinesStrippedDelimiters() {
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(8192, true,
                Delimiters.lineDelimiter()));
        ch.writeInbound(Unpooled.copiedBuffer("TestLine\r\ng\r\n", Charset.defaultCharset()));

        ByteBuf buf = ch.readInbound();
        assertEquals("TestLine", buf.toString(Charset.defaultCharset()));

        ByteBuf buf2 = ch.readInbound();
        assertEquals("g", buf2.toString(Charset.defaultCharset()));
        assertNull(ch.readInbound());
        ch.finish();

        buf.release();
        buf2.release();
    }

    @Test
    public void testIncompleteLinesStrippedDelimiters() {
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(8192, true,
                Delimiters.lineDelimiter()));
        ch.writeInbound(Unpooled.copiedBuffer("Test", Charset.defaultCharset()));
        assertNull(ch.readInbound());
        ch.writeInbound(Unpooled.copiedBuffer("Line\r\ng\r\n", Charset.defaultCharset()));

        ByteBuf buf = ch.readInbound();
        assertEquals("TestLine", buf.toString(Charset.defaultCharset()));

        ByteBuf buf2 = ch.readInbound();
        assertEquals("g", buf2.toString(Charset.defaultCharset()));
        assertNull(ch.readInbound());
        ch.finish();

        buf.release();
        buf2.release();
    }

    @Test
    public void testMultipleLines() {
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(8192, false,
                Delimiters.lineDelimiter()));
        ch.writeInbound(Unpooled.copiedBuffer("TestLine\r\ng\r\n", Charset.defaultCharset()));

        ByteBuf buf = ch.readInbound();
        assertEquals("TestLine\r\n", buf.toString(Charset.defaultCharset()));

        ByteBuf buf2 = ch.readInbound();
        assertEquals("g\r\n", buf2.toString(Charset.defaultCharset()));
        assertNull(ch.readInbound());
        ch.finish();

        buf.release();
        buf2.release();
    }

    @Test
    public void testIncompleteLines() {
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(8192, false,
                Delimiters.lineDelimiter()));
        ch.writeInbound(Unpooled.copiedBuffer("Test", Charset.defaultCharset()));
        assertNull(ch.readInbound());
        ch.writeInbound(Unpooled.copiedBuffer("Line\r\ng\r\n", Charset.defaultCharset()));

        ByteBuf buf = ch.readInbound();
        assertEquals("TestLine\r\n", buf.toString(Charset.defaultCharset()));

        ByteBuf buf2 = ch.readInbound();
        assertEquals("g\r\n", buf2.toString(Charset.defaultCharset()));
        assertNull(ch.readInbound());
        ch.finish();

        buf.release();
        buf2.release();
    }

    @Test
    public void testDecode() throws Exception {
        EmbeddedChannel ch = new EmbeddedChannel(
                new DelimiterBasedFrameDecoder(8192, true, Delimiters.lineDelimiter()));

        ch.writeInbound(Unpooled.copiedBuffer("first\r\nsecond\nthird", CharsetUtil.US_ASCII));

        ByteBuf buf = ch.readInbound();
        assertEquals("first", buf.toString(CharsetUtil.US_ASCII));

        ByteBuf buf2 = ch.readInbound();
        assertEquals("second", buf2.toString(CharsetUtil.US_ASCII));
        assertNull(ch.readInbound());
        ch.finish();

        ReferenceCountUtil.release(ch.readInbound());

        buf.release();
        buf2.release();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void testMixedLineDelimiters(boolean crFirst) {
        ByteBuf[] delimiters = crFirst ? new ByteBuf[] { ascii("\r"), ascii("\n"), ascii("\r\n") } :
                new ByteBuf[] { ascii("\r\n"), ascii("\n"), ascii("\r") };
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(4, delimiters));
        try {
            ch.writeInbound(ascii("one\r\ntwo\r"));
            assertFrame(ch, "one");
            // A CR must end the frame immediately, even if no more input arrives.
            assertFrame(ch, "two");
            assertThat(ch.writeInbound(ascii("\n"))).isFalse();

            // Only the LF immediately following a CR belongs to the same delimiter.
            ch.writeInbound(ascii("\nA\r\r\n\nB\r"));
            assertFrame(ch, "");
            assertFrame(ch, "A");
            assertFrame(ch, "");
            assertFrame(ch, "");
            assertFrame(ch, "B");
            ch.writeInbound(ascii("C\n"));
            assertFrame(ch, "C");
            assertThat(ch.finish()).isFalse();
        } finally {
            finishAndReleaseAll(ch, delimiters);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void testSplitCrLfAfterDiscardedFrame(boolean failFast) {
        ByteBuf[] delimiters = { ascii("\n"), ascii("\r"), ascii("\r\n") };
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(2, true, failFast, delimiters));
        try {
            if (failFast) {
                assertThatExceptionOfType(TooLongFrameException.class).isThrownBy(() -> ch.writeInbound(ascii("abc")));
                ch.writeInbound(ascii("\r"));
            } else {
                ch.writeInbound(ascii("abc"));
                assertThatExceptionOfType(TooLongFrameException.class).isThrownBy(() -> ch.writeInbound(ascii("\r")));
            }
            ch.writeInbound(ascii("\nok\n"));
            assertFrame(ch, "ok");
            assertThat(ch.finish()).isFalse();
        } finally {
            finishAndReleaseAll(ch, delimiters);
        }
    }

    @Test
    public void testCrAndLfRemainIndependentWithoutCrLf() {
        ByteBuf[] delimiters = { ascii("\r"), ascii("\n") };
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(4, delimiters));
        try {
            ch.writeInbound(ascii("a\r\n"));
            assertFrame(ch, "a");
            assertFrame(ch, "");
            assertThat(ch.finish()).isFalse();
        } finally {
            finishAndReleaseAll(ch, delimiters);
        }
    }

    @Test
    public void testSplitCrLfRetainsBothBytesWhenNotStripping() {
        ByteBuf[] delimiters = { ascii("\r\n"), ascii("\r"), ascii("\n") };
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(4, false, delimiters));
        try {
            ch.writeInbound(ascii("a\r"));
            assertFrame(ch, "a\r");
            // The CR was already returned, so the LF must be preserved in a separate frame.
            ch.writeInbound(ascii("\nb\r\n"));
            assertFrame(ch, "\n");
            assertFrame(ch, "b\r\n");
            assertThat(ch.finish()).isFalse();
        } finally {
            finishAndReleaseAll(ch, delimiters);
        }
    }

    private static void finishAndReleaseAll(EmbeddedChannel ch, ByteBuf[] delimiters) {
        try {
            ch.finishAndReleaseAll();
        } finally {
            for (ByteBuf delimiter : delimiters) {
                delimiter.release();
            }
        }
    }

    @Test
    public void testMaxLengthFrameWithDelimiterSplitAcrossReads() {
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(4, ascii("##")));
        // The frame has maxFrameLength bytes, the first delimiter byte is in the same read.
        ch.writeInbound(ascii("ABCD#"));
        ch.writeInbound(ascii("#ok##"));
        assertFrame(ch, "ABCD");
        assertFrame(ch, "ok");
        assertNull(ch.readInbound());
        assertFalse(ch.finish());
    }

    @Test
    public void testDelimiterSplitAcrossReadsWhileDiscarding() {
        final EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(4, ascii("##")));
        // failFast: the exception is raised as soon as the frame is known to be too long.
        assertThrows(TooLongFrameException.class, () -> ch.writeInbound(ascii("AAAAAAAAAA#")));
        // The rest of the delimiter ends the discarded frame, the next frame must not be lost.
        ch.writeInbound(ascii("#ok##"));
        assertFrame(ch, "ok");
        assertNull(ch.readInbound());
        assertFalse(ch.finish());
    }

    @Test
    public void testDelimiterSplitAcrossReadsWhileDiscardingNoFailFast() {
        final EmbeddedChannel ch = new EmbeddedChannel(
                new DelimiterBasedFrameDecoder(4, true, false, ascii("##")));
        ch.writeInbound(ascii("AAAAAAAAAA#"));
        // The exception is raised once the delimiter that ends the too long frame was read.
        assertThrows(TooLongFrameException.class, () -> ch.writeInbound(ascii("#ok##")));
        ch.writeInbound(ascii("next##"));
        assertFrame(ch, "ok");
        assertFrame(ch, "next");
        assertNull(ch.readInbound());
        assertFalse(ch.finish());
    }

    @Test
    public void testMaxFrameLengthEnforcedWithDelimiterSplitAcrossReads() {
        final EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(4, ascii("##")));
        // One byte more than maxFrameLength.
        assertThrows(TooLongFrameException.class, () -> ch.writeInbound(ascii("ABCDE#")));
        ch.writeInbound(ascii("#ok##"));
        assertFrame(ch, "ok");
        assertNull(ch.readInbound());
        assertFalse(ch.finish());
    }

    private static ByteBuf ascii(String s) {
        return Unpooled.copiedBuffer(s, CharsetUtil.US_ASCII);
    }

    private static void assertFrame(EmbeddedChannel ch, String expected) {
        ByteBuf frame = ch.readInbound();
        try {
            assertThat(frame.toString(CharsetUtil.US_ASCII)).isEqualTo(expected);
        } finally {
            frame.release();
        }
    }

    /**
     * A multi-byte, non-line delimiter that straddles the resumed-scan boundary must still be
     * found. This guards the scan-offset optimization added to fix the quadratic rescanning of
     * {@link DelimiterBasedFrameDecoder#decode(ChannelHandlerContext, ByteBuf)}: the decoder must
     * not skip past a match whose bytes span the previously-scanned region and newly-arrived data.
     */
    @Test
    public void testMultiByteDelimiterFoundAcrossResumedScanBoundary() {
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(
                8192, true, Unpooled.copiedBuffer("###", CharsetUtil.US_ASCII)));

        // "AB#" - contains only a one-byte prefix of the delimiter; nothing to emit yet.
        ch.writeInbound(Unpooled.copiedBuffer("AB#", CharsetUtil.US_ASCII));
        assertNull(ch.readInbound());

        // "#" - now "AB##"; still only a two-byte prefix of the delimiter.
        ch.writeInbound(Unpooled.copiedBuffer("#", CharsetUtil.US_ASCII));
        assertNull(ch.readInbound());

        // "#" - now "AB###"; the delimiter is completed and spans the resumed-scan boundary.
        ch.writeInbound(Unpooled.copiedBuffer("#", CharsetUtil.US_ASCII));
        ByteBuf buf = ch.readInbound();
        assertEquals("AB", buf.toString(CharsetUtil.US_ASCII));
        assertNull(ch.readInbound());
        buf.release();

        // A second frame after the first still decodes correctly.
        ch.writeInbound(Unpooled.copiedBuffer("CD###", CharsetUtil.US_ASCII));
        ByteBuf buf2 = ch.readInbound();
        assertEquals("CD", buf2.toString(CharsetUtil.US_ASCII));
        buf2.release();

        assertFalse(ch.finish());
    }

    /**
     * Reproduces the DoS scenario: a peer streams delimiter-free bytes one at a time. Before the
     * fix, {@link DelimiterBasedFrameDecoder#decode(ChannelHandlerContext, ByteBuf)} rescanned the
     * whole accumulated buffer from the reader index on every call (no persisted scan-progress
     * offset), making total work quadratic in the number of bytes dripped. With the fix, work is
     * linear, so growing the input 8x should grow the runtime roughly 8x, not roughly 64x.
     */
    @Test
    @Timeout(60)
    public void testDripFeedWithoutDelimiterDoesNotScaleQuadratically() {
        // Warm up the JIT so timing isn't dominated by interpretation/compilation.
        dripFeedNulDelimited(5000);

        long[] elapsed = measureInterleaved(25000, 200000, new Measurement() {
            @Override
            public long run(int size) {
                return dripFeedNulDelimited(size);
            }
        });
        long smallElapsedNanos = elapsed[0];
        long largeElapsedNanos = elapsed[1];

        double ratio = (double) largeElapsedNanos / Math.max(1, smallElapsedNanos);
        // Linear scaling predicts ~8x for 8x more input; quadratic scaling predicts ~64x.
        // Use a generous threshold so the test isn't flaky, while still catching a regression.
        assertTrue(ratio < 24,
                "runtime scaled by " + ratio + "x for 8x the input; expected roughly linear growth "
                        + "(small=" + smallElapsedNanos + "ns, large=" + largeElapsedNanos + "ns)");
    }

    /**
     * With more than one delimiter, a single large buffer made of many tiny frames must not cause every frame to
     * rescan the rest of the buffer for the delimiters that did not match first.
     */
    @Test
    @Timeout(60)
    public void testManyFramesInOneBufferWithMultipleDelimitersDoesNotScaleQuadratically() {
        // Warm up the JIT so timing isn't dominated by interpretation/compilation.
        decodeAllEmptyFrames(5000);

        long[] elapsed = measureInterleaved(20000, 160000, new Measurement() {
            @Override
            public long run(int size) {
                return decodeAllEmptyFrames(size);
            }
        });
        long smallElapsedNanos = elapsed[0];
        long largeElapsedNanos = elapsed[1];

        double ratio = (double) largeElapsedNanos / Math.max(1, smallElapsedNanos);
        // Linear scaling predicts ~8x for 8x more input; quadratic scaling predicts ~64x.
        assertTrue(ratio < 24,
                "runtime scaled by " + ratio + "x for 8x the input; expected roughly linear growth "
                        + "(small=" + smallElapsedNanos + "ns, large=" + largeElapsedNanos + "ns)");
    }

    private interface Measurement {
        long run(int size);
    }

    /**
     * Runs the small and the large size interleaved for a few rounds and returns the best (minimum) time of each.
     * Noise such as GC pauses, safepoints, JIT compilation or CPU throttling can only add time, so the minimum is
     * the most robust estimate, while a quadratic implementation is slow in every round.
     */
    private static long[] measureInterleaved(int smallSize, int largeSize, Measurement measurement) {
        long small = Long.MAX_VALUE;
        long large = Long.MAX_VALUE;
        for (int i = 0; i < 5; i++) {
            small = Math.min(small, measurement.run(smallSize));
            large = Math.min(large, measurement.run(largeSize));
        }
        return new long[] { small, large };
    }

    private static long decodeAllEmptyFrames(int byteCount) {
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(
                Integer.MAX_VALUE, Unpooled.copiedBuffer("a", CharsetUtil.US_ASCII),
                Unpooled.copiedBuffer("b", CharsetUtil.US_ASCII)));
        byte[] bytes = new byte[byteCount];
        Arrays.fill(bytes, (byte) 'a');
        try {
            long start = System.nanoTime();
            ch.writeInbound(Unpooled.wrappedBuffer(bytes));
            long elapsed = System.nanoTime() - start;
            assertEquals(byteCount, ch.inboundMessages().size());
            return elapsed;
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    /**
     * The window based search used for multiple delimiters must pick the same delimiter as a full search, wherever
     * the delimiters are placed relative to the window boundaries.
     */
    @Test
    public void testMultipleDelimitersChooseShortestFrameAcrossWindowBoundaries() {
        for (int pos = 0; pos < 600; pos++) {
            String prefix = repeat('z', pos);
            // The longer delimiter comes first, but the shorter one is found earlier.
            assertSingleFrame(prefix, prefix + "x" + "abc" + "zzz");
            // The longer delimiter is found earlier.
            assertSingleFrame(prefix, prefix + "abc" + "zzz" + "x");
            // The longer delimiter starts before "x" but only partially precedes it, so "x" wins.
            assertSingleFrame(prefix + "ab", prefix + "ab" + "x");
            // Both delimiters present, the one starting at the same offset as another match is the first one.
            assertSingleFrame(prefix, prefix + "abc");
        }
    }

    private static String repeat(char c, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, c);
        return new String(chars);
    }

    private static void assertSingleFrame(String expectedFrame, String input) {
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(
                Integer.MAX_VALUE, Unpooled.copiedBuffer("abc", CharsetUtil.US_ASCII),
                Unpooled.copiedBuffer("x", CharsetUtil.US_ASCII)));
        try {
            ch.writeInbound(Unpooled.copiedBuffer(input, CharsetUtil.US_ASCII));
            ByteBuf frame = ch.readInbound();
            assertEquals(expectedFrame, frame.toString(CharsetUtil.US_ASCII), "input: " + input);
            frame.release();
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    private static long dripFeedNulDelimited(int byteCount) {
        EmbeddedChannel ch = new EmbeddedChannel(new DelimiterBasedFrameDecoder(
                Integer.MAX_VALUE, Delimiters.nulDelimiter()));
        ByteBuf single = Unpooled.buffer(1);
        try {
            long start = System.nanoTime();
            for (int i = 0; i < byteCount; i++) {
                single.setIndex(0, 0);
                single.writeByte('a');
                ch.writeInbound(single.retainedDuplicate());
                ReferenceCountUtil.release(ch.readInbound());
            }
            return System.nanoTime() - start;
        } finally {
            single.release();
            ch.finishAndReleaseAll();
        }
    }
}
