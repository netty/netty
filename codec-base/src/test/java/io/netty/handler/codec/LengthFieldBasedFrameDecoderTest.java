/*
 * Copyright 2013 The Netty Project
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
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.test.Fragmentations;
import io.netty.util.test.Fragmentations.Fragmentation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class LengthFieldBasedFrameDecoderTest {

    @Test
    public void testDiscardTooLongFrame1() {
        ByteBuf buf = Unpooled.buffer();
        buf.writeInt(32);
        for (int i = 0; i < 32; i++) {
            buf.writeByte(i);
        }
        buf.writeInt(1);
        buf.writeByte('a');
        EmbeddedChannel channel = new EmbeddedChannel(new LengthFieldBasedFrameDecoder(16, 0, 4));
        assertThrows(TooLongFrameException.class, () -> channel.writeInbound(buf));
        assertTrue(channel.finish());

        ByteBuf b = channel.readInbound();
        assertEquals(5, b.readableBytes());
        assertEquals(1, b.readInt());
        assertEquals('a', b.readByte());
        b.release();

        assertNull(channel.readInbound());
        channel.finish();
    }

    @Test
    public void testDiscardTooLongFrame2() {
        ByteBuf buf = Unpooled.buffer();
        buf.writeInt(32);
        for (int i = 0; i < 32; i++) {
            buf.writeByte(i);
        }
        buf.writeInt(1);
        buf.writeByte('a');
        EmbeddedChannel channel = new EmbeddedChannel(new LengthFieldBasedFrameDecoder(16, 0, 4));
        assertThrows(TooLongFrameException.class, () -> channel.writeInbound(buf.readRetainedSlice(14)));
        assertTrue(channel.writeInbound(buf.readRetainedSlice(buf.readableBytes())));

        assertTrue(channel.finish());

        ByteBuf b = channel.readInbound();
        assertEquals(5, b.readableBytes());
        assertEquals(1, b.readInt());
        assertEquals('a', b.readByte());
        b.release();

        assertNull(channel.readInbound());
        channel.finish();

        buf.release();
    }

    @Test
    public void testDecodeNextFrameAfterFrameLengthLessThanInitialBytesToStrip() {
        EmbeddedChannel channel = new EmbeddedChannel(new LengthFieldBasedFrameDecoder(16, 0, 4, 0, 6));

        // The adjusted frame length (4) is less than initialBytesToStrip (6).
        assertThrows(CorruptedFrameException.class, () -> channel.writeInbound(Unpooled.buffer().writeInt(0)));

        // The next frame must be decoded again.
        ByteBuf buf = Unpooled.buffer().writeInt(4).writeShort(1).writeShort(2);
        assertTrue(channel.writeInbound(buf));
        ByteBuf b = channel.readInbound();
        assertEquals(2, b.readableBytes());
        assertEquals(2, b.readShort());
        b.release();

        assertNull(channel.readInbound());
        assertFalse(channel.finish());
    }

    @Test
    public void testDecodeNextFrameAfterFrameLengthLessThanInitialBytesToStripInSeparateReads() {
        EmbeddedChannel channel = new EmbeddedChannel(new LengthFieldBasedFrameDecoder(16, 0, 4, 0, 10));

        // The length field arrives first, and the rest of the malformed frame (adjusted length 8 is less than
        // initialBytesToStrip 10) arrives in a later read.
        assertFalse(channel.writeInbound(Unpooled.buffer().writeInt(4)));
        assertThrows(CorruptedFrameException.class, () -> channel.writeInbound(Unpooled.buffer().writeInt(0)));

        ByteBuf buf = Unpooled.buffer().writeInt(8).writeInt(1).writeShort(2).writeShort(3);
        assertTrue(channel.writeInbound(buf));
        ByteBuf b = channel.readInbound();
        assertEquals(2, b.readableBytes());
        assertEquals(3, b.readShort());
        b.release();

        assertNull(channel.readInbound());
        assertFalse(channel.finish());
    }

    static Stream<Arguments> lengthFieldLayouts() {
        List<Arguments> layouts = new ArrayList<Arguments>();
        for (int lengthFieldLength : new int[] { 1, 2, 3, 4, 8 }) {
            for (ByteOrder order : new ByteOrder[] { ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN }) {
                layouts.add(Arguments.of(lengthFieldLength, order, true));
                layouts.add(Arguments.of(lengthFieldLength, order, false));
            }
        }
        return layouts.stream();
    }

    @ParameterizedTest(name = "lengthFieldLength={0}, {1}, stripHeader={2}")
    @MethodSource("lengthFieldLayouts")
    void decodesFramesRegardlessOfHowInputIsFragmented(int lengthFieldLength, ByteOrder order, boolean stripHeader) {
        // Each frame is a 2-byte prefix, the length field and the payload. Either the header is stripped and the
        // length field holds the payload length, or the header is kept and the length field holds the length of
        // the whole frame, which lengthAdjustment corrects for.
        int headerLength = 2 + lengthFieldLength;
        byte[][] payloads = { new byte[0], { 1 }, { 2, 3, 4, 5, 6 }, new byte[200] };
        payloads[3][199] = 7;

        ByteBuf wire = Unpooled.buffer();
        List<byte[]> expected = new ArrayList<byte[]>();
        for (byte[] payload : payloads) {
            int frameStart = wire.writerIndex();
            wire.writeByte(0xCA).writeByte(0xFE);
            writeLength(wire, lengthFieldLength, order, stripHeader ? payload.length : headerLength + payload.length);
            wire.writeBytes(payload);
            expected.add(stripHeader ? payload : ByteBufUtil.getBytes(wire, frameStart, headerLength + payload.length));
        }
        byte[] input = ByteBufUtil.getBytes(wire);
        wire.release();

        for (Fragmentation fragmentation : Fragmentations.of(input)) {
            EmbeddedChannel channel = new EmbeddedChannel(new LengthFieldBasedFrameDecoder(
                    order, 1024, 2, lengthFieldLength, stripHeader ? 0 : -headerLength,
                    stripHeader ? headerLength : 0, true));
            for (byte[] chunk : fragmentation.chunks()) {
                channel.writeInbound(Unpooled.wrappedBuffer(chunk));
            }
            for (byte[] frame : expected) {
                ByteBuf decoded = channel.readInbound();
                assertThat(decoded).as(fragmentation.toString()).isNotNull();
                try {
                    assertThat(ByteBufUtil.getBytes(decoded)).as(fragmentation.toString()).isEqualTo(frame);
                } finally {
                    decoded.release();
                }
            }
            assertThat((Object) channel.readInbound()).as(fragmentation.toString()).isNull();
            assertFalse(channel.finish(), fragmentation.toString());
        }
    }

    private static void writeLength(ByteBuf buf, int lengthFieldLength, ByteOrder order, int length) {
        boolean be = order == ByteOrder.BIG_ENDIAN;
        switch (lengthFieldLength) {
        case 1:
            buf.writeByte(length);
            break;
        case 2:
            if (be) {
                buf.writeShort(length);
            } else {
                buf.writeShortLE(length);
            }
            break;
        case 3:
            if (be) {
                buf.writeMedium(length);
            } else {
                buf.writeMediumLE(length);
            }
            break;
        case 4:
            if (be) {
                buf.writeInt(length);
            } else {
                buf.writeIntLE(length);
            }
            break;
        case 8:
            if (be) {
                buf.writeLong(length);
            } else {
                buf.writeLongLE(length);
            }
            break;
        default:
            throw new IllegalArgumentException("lengthFieldLength: " + lengthFieldLength);
        }
    }
}
