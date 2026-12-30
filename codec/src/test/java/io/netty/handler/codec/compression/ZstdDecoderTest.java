/*
 * Copyright 2024 The Netty Project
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

import com.github.luben.zstd.Zstd;
import com.github.luben.zstd.ZstdCompressCtx;
import io.netty.buffer.AbstractByteBufAllocator;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;


public class ZstdDecoderTest extends AbstractDecoderTest {

    public ZstdDecoderTest() throws Exception {
    }

    @Override
    public EmbeddedChannel createChannel() {
        return new EmbeddedChannel(new ZstdDecoder());
    }

    @Override
    protected byte[] compress(byte[] data) throws Exception {
        return Zstd.compress(data);
    }

    static List<Arguments> truncatedFrames() {
        byte[] compressed = compressWithChecksum(BYTES_SMALL);
        byte[] missingChecksum = Arrays.copyOf(compressed, compressed.length - 1);
        return Arrays.asList(
                Arguments.of("header", Arrays.copyOf(compressed, 1), false),
                Arguments.of("body", Arrays.copyOf(compressed, compressed.length / 2), false),
                Arguments.of("checksum", missingChecksum, false),
                Arguments.of("input shutdown", missingChecksum, true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("truncatedFrames")
    public void testTruncatedFrameAtEndOfInput(String part, byte[] compressed, boolean inputShutdown) {
        final EmbeddedChannel channel = this.channel;
        channel.writeInbound(Unpooled.wrappedBuffer(compressed));

        if (inputShutdown) {
            channel.pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
            assertThatThrownBy(new ThrowingCallable() {
                @Override
                public void call() {
                    channel.checkException();
                }
            }).as(part).isInstanceOf(DecompressionException.class);
            channel.finish();
        } else {
            assertThatThrownBy(new ThrowingCallable() {
                @Override
                public void call() {
                    channel.finish();
                }
            }).as(part).isInstanceOf(DecompressionException.class);
        }
    }

    static List<Arguments> concatenatedFrameCases() {
        return Arrays.asList(
                Arguments.of(true, true),
                Arguments.of(true, false),
                Arguments.of(false, true),
                Arguments.of(false, false));
    }

    @ParameterizedTest(name = "sameBuffer={0}, truncated={1}")
    @MethodSource("concatenatedFrameCases")
    public void testConcatenatedFramesAtEndOfInput(boolean sameBuffer, boolean truncated) {
        final EmbeddedChannel channel = this.channel;
        byte[] first = compressWithChecksum(BYTES_SMALL);
        byte[] second = truncated ? Arrays.copyOf(first, first.length / 2) : first;
        if (sameBuffer) {
            channel.writeInbound(Unpooled.buffer(first.length + second.length)
                    .writeBytes(first).writeBytes(second));
        } else {
            channel.writeInbound(Unpooled.wrappedBuffer(first));
            channel.writeInbound(Unpooled.wrappedBuffer(second));
        }

        if (truncated) {
            assertThatThrownBy(new ThrowingCallable() {
                @Override
                public void call() {
                    channel.finish();
                }
            }).isInstanceOf(DecompressionException.class);
        } else {
            channel.finish();
            ByteBuf decoded = readDecompressed(channel);
            try {
                assertThat(decoded.readSlice(BYTES_SMALL.length)).isEqualTo(WRAPPED_BYTES_SMALL);
                assertThat(decoded.readSlice(BYTES_SMALL.length)).isEqualTo(WRAPPED_BYTES_SMALL);
                assertThat(decoded.isReadable()).isFalse();
            } finally {
                decoded.release();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testEmptyInputAtEndOfInput(boolean emptyFrame) {
        if (emptyFrame) {
            channel.writeInbound(Unpooled.wrappedBuffer(Zstd.compress(new byte[0])));
        }
        assertThat(channel.finish()).isFalse();
    }

    @Test
    public void testCloseAfterDecompressionFailure() {
        final byte[] compressed = compressWithChecksum(BYTES_SMALL);
        compressed[compressed.length - 1] ^= 1;

        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() {
                channel.writeInbound(Unpooled.wrappedBuffer(compressed));
            }
        }).isInstanceOf(DecompressionException.class);
        channel.finishAndReleaseAll();
    }

    @Test
    public void testFrameWithWindowLogAboveCapIsRejected() {
        // Incompressible random data so libzstd actually has to use the declared window
        // (highly compressible content lets libzstd shrink the effective window to the
        // content size, making setLongMax ineffective for the test).
        byte[] payload = new byte[256 * 1024];
        new Random(12345L).nextBytes(payload);

        // Compressed with windowLog = 21 (2 MiB window).
        final byte[] compressed = compressWithWindowLog(payload, 21);

        // Decoder caps Window_Log at 15 (32 KiB) -> the frame must be rejected.
        final EmbeddedChannel ch = new EmbeddedChannel(new ZstdDecoder(4 * 1024 * 1024, 15));
        try {
            assertThrows(DecompressionException.class, new Executable() {
                @Override
                public void execute()  {
                    ch.writeInbound(Unpooled.wrappedBuffer(compressed));
                }
            });
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    public void testFrameWithWindowLogWithinCapIsAccepted() {
        byte[] payload = new byte[256 * 1024];
        new Random(12345L).nextBytes(payload);

        byte[] compressed = compressWithWindowLog(payload, 18); // 256 KiB window

        EmbeddedChannel ch = new EmbeddedChannel(new ZstdDecoder(4 * 1024 * 1024, 20));
        try {
            assertTrue(ch.writeInbound(Unpooled.wrappedBuffer(compressed)));

            ByteBuf acc = Unpooled.buffer();
            try {
                ByteBuf b;
                while ((b = ch.readInbound()) != null) {
                    try {
                        acc.writeBytes(b);
                    } finally {
                        b.release();
                    }
                }
                byte[] actual = new byte[acc.readableBytes()];
                acc.readBytes(actual);
                assertArrayEquals(payload, actual);
            } finally {
                acc.release();
            }
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    public void testFrameContentSizeDoesNotDriveAllocationWhenUnlimited() {
        // Frame header declaring a Frame_Content_Size of 0x7FFFFFF0 followed by a single raw
        // block that only holds one byte.
        final byte[] frame = {
                0x28, (byte) 0xB5, 0x2F, (byte) 0xFD, // magic
                (byte) 0x80, // FCS field 4 bytes, no single segment
                0x00, // Window_Descriptor: 1 KiB window
                (byte) 0xF0, (byte) 0xFF, (byte) 0xFF, 0x7F, // Frame_Content_Size
                0x09, 0x00, 0x00, // last raw block of 1 byte
                0x41
        };

        final int[] maxRequested = new int[1];
        final EmbeddedChannel ch = new EmbeddedChannel(new ZstdDecoder(0));
        ch.config().setAllocator(new AbstractByteBufAllocator() {
            @Override
            protected ByteBuf newHeapBuffer(int initialCapacity, int maxCapacity) {
                maxRequested[0] = Math.max(maxRequested[0], initialCapacity);
                if (initialCapacity > CompressionUtil.DEFAULT_MAX_FORWARD_BYTES) {
                    // Don't actually allocate ~2 GiB in the test.
                    throw new IllegalStateException("requested " + initialCapacity + " bytes");
                }
                return Unpooled.buffer(initialCapacity, maxCapacity);
            }

            @Override
            protected ByteBuf newDirectBuffer(int initialCapacity, int maxCapacity) {
                return Unpooled.directBuffer(initialCapacity, maxCapacity);
            }

            @Override
            public boolean isDirectBufferPooled() {
                return false;
            }
        });
        try {
            assertThrows(DecompressionException.class, new Executable() {
                @Override
                public void execute() {
                    ch.writeInbound(Unpooled.wrappedBuffer(frame));
                }
            });
            assertTrue(maxRequested[0] <= CompressionUtil.DEFAULT_MAX_FORWARD_BYTES,
                    "requested " + maxRequested[0] + " bytes");
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    public void testDecompressLargeFrameWhenUnlimited() {
        byte[] payload = new byte[1024 * 1024];
        new Random(12345L).nextBytes(payload);
        byte[] compressed = Zstd.compress(payload);

        EmbeddedChannel ch = new EmbeddedChannel(new ZstdDecoder(0));
        try {
            assertTrue(ch.writeInbound(Unpooled.wrappedBuffer(compressed)));

            ByteBuf acc = Unpooled.buffer();
            try {
                ByteBuf b;
                while ((b = ch.readInbound()) != null) {
                    try {
                        assertTrue(b.readableBytes() <= CompressionUtil.DEFAULT_MAX_FORWARD_BYTES);
                        acc.writeBytes(b);
                    } finally {
                        b.release();
                    }
                }
                assertEquals(payload.length, acc.readableBytes());
                byte[] actual = new byte[acc.readableBytes()];
                acc.readBytes(actual);
                assertArrayEquals(payload, actual);
            } finally {
                acc.release();
            }
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    public void testDecompressWhenUnlimitedWithNonPositiveDefaultMaxForwardBytes(int defaultMaxForwardBytes) {
        byte[] payload = new byte[1024 * 1024];
        new Random(12345L).nextBytes(payload);
        byte[] compressed = Zstd.compress(payload);

        EmbeddedChannel ch = new EmbeddedChannel(
                new ZstdDecoder(0, ZstdDecoder.DEFAULT_MAX_WINDOW_LOG, defaultMaxForwardBytes));
        try {
            assertTrue(ch.writeInbound(Unpooled.wrappedBuffer(compressed)));

            ByteBuf acc = Unpooled.buffer();
            try {
                ByteBuf b;
                while ((b = ch.readInbound()) != null) {
                    try {
                        assertTrue(b.isReadable());
                        assertTrue(b.readableBytes() <= ZstdDecoder.DEFAULT_OUTPUT_BUFFER_SIZE);
                        acc.writeBytes(b);
                    } finally {
                        b.release();
                    }
                }
                byte[] actual = new byte[acc.readableBytes()];
                acc.readBytes(actual);
                assertArrayEquals(payload, actual);
            } finally {
                acc.release();
            }
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    private static byte[] compressWithChecksum(byte[] data) {
        ZstdCompressCtx ctx = new ZstdCompressCtx();
        try {
            return ctx.setChecksum(true).compress(data);
        } finally {
            ctx.close();
        }
    }

    private static byte[] compressWithWindowLog(byte[] data, int windowLog) {
        ZstdCompressCtx ctx = new ZstdCompressCtx();
        try {
            ctx.setLevel(Zstd.defaultCompressionLevel());
            ctx.setWindowLog(windowLog);
            byte[] dst = new byte[(int) Zstd.compressBound(data.length)];
            int written = ctx.compressByteArray(dst, 0, dst.length, data, 0, data.length);
            byte[] out = new byte[written];
            System.arraycopy(dst, 0, out, 0, written);
            return out;
        } finally {
            ctx.close();
        }
    }
}
