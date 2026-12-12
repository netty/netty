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
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class InputBufferingDecompressorTest {

    @Test
    public void releasesEmptyInput() throws DecompressionException {
        TestInputBufferingDecompressor decompressor = new TestInputBufferingDecompressor();
        ByteBuf input = Unpooled.buffer(0);

        decompressor.addInput(input);

        assertEquals(0, input.refCnt());
        assertEquals(0, decompressor.processInputCalls);
    }

    @Test
    public void buffersUnreadInputUntilClose() throws DecompressionException {
        TestInputBufferingDecompressor decompressor = new TestInputBufferingDecompressor();
        ByteBuf input = Unpooled.buffer(2).writeByte(1).writeByte(2);

        decompressor.addInput(input);

        assertEquals(1, decompressor.processInputCalls);
        assertEquals(1, decompressor.available());
        assertEquals(1, input.refCnt());

        decompressor.close();

        assertEquals(0, input.refCnt());
    }

    @Test
    public void releasesInputWhenProcessingFails() {
        TestInputBufferingDecompressor decompressor = new TestInputBufferingDecompressor();
        decompressor.processInputException = new DecompressionException("input failed");
        ByteBuf input = Unpooled.buffer(1).writeByte(1);

        assertSame(decompressor.processInputException,
                assertThrows(DecompressionException.class, new org.junit.jupiter.api.function.Executable() {
                    @Override
                    public void execute() throws Throwable {
                        decompressor.addInput(input);
                    }
                }));
        assertEquals(0, input.refCnt());
    }

    @Test
    public void takeOutputConsumesBufferedInput() throws DecompressionException {
        TestInputBufferingDecompressor decompressor = new TestInputBufferingDecompressor();
        ByteBuf input = Unpooled.buffer(2).writeByte(1).writeByte(2);

        decompressor.addInput(input);
        ByteBuf output = decompressor.takeOutput();

        assertEquals(1, output.readableBytes());
        assertEquals(2, output.readByte());
        assertEquals(0, decompressor.available());
        assertEquals(0, input.refCnt());

        output.release();
    }

    @Test
    public void takeOutputReleasesOutputWhenStatusFails() throws DecompressionException {
        TestInputBufferingDecompressor decompressor = new TestInputBufferingDecompressor();
        decompressor.statusException = new DecompressionException("status failed");
        ByteBuf input = Unpooled.buffer(2).writeByte(1).writeByte(2);

        decompressor.addInput(input);

        assertSame(decompressor.statusException,
                assertThrows(DecompressionException.class, decompressor::takeOutput));
        assertEquals(0, decompressor.lastOutput.refCnt());
        decompressor.close();
    }

    @Test
    public void closeClearsCumulation() throws DecompressionException {
        TestInputBufferingDecompressor decompressor = new TestInputBufferingDecompressor();
        ByteBuf input = Unpooled.buffer(2).writeByte(1).writeByte(2);

        decompressor.addInput(input);
        decompressor.close();
        decompressor.close();

        assertEquals(0, input.refCnt());
    }

    @Test
    public void doesNotModifyReadOnlyInput() throws DecompressionException {
        byte[] a = randomBytes(100, 1);
        byte[] b = randomBytes(100, 2);
        byte[] secondFrame = fastLzFrame(b);
        // The first frame plus the first byte of the second, so that byte stays buffered in the caller's buffer
        // while most of that buffer is already consumed.
        ByteBuf first = Unpooled.wrappedBuffer(concat(fastLzFrame(a), Arrays.copyOf(secondFrame, 1))).asReadOnly();
        ByteBuf second = Unpooled.wrappedBuffer(
                Arrays.copyOfRange(secondFrame, 1, secondFrame.length)).asReadOnly();
        ByteBuf decompressed = Unpooled.buffer();
        try (Decompressor decompressor = FastLzFrameDecompressor.builder().build(ByteBufAllocator.DEFAULT)) {
            feed(decompressor, first, decompressed);
            feed(decompressor, second, decompressed);

            assertThat(ByteBufUtil.getBytes(decompressed)).isEqualTo(concat(a, b));
            assertThat(first.refCnt()).isZero();
            assertThat(second.refCnt()).isZero();
        } finally {
            decompressed.release();
        }
    }

    @Test
    public void doesNotModifyCallerInput() throws DecompressionException {
        byte[] a = randomBytes(100, 1);
        byte[] b = randomBytes(100, 2);
        byte[] firstFrame = fastLzFrame(a);
        byte[] secondFrame = fastLzFrame(b);
        // A view of the caller's array: the first frame plus the first byte of the second, followed by spare
        // capacity the caller may still use.
        byte[] callerBytes = concat(firstFrame, Arrays.copyOf(secondFrame, 1), new byte[4]);
        byte[] callerBytesBefore = callerBytes.clone();
        ByteBuf first = Unpooled.wrappedBuffer(callerBytes).writerIndex(firstFrame.length + 1);
        ByteBuf decompressed = Unpooled.buffer();
        try (Decompressor decompressor = FastLzFrameDecompressor.builder().build(ByteBufAllocator.DEFAULT)) {
            feed(decompressor, first, decompressed);
            feed(decompressor, Unpooled.wrappedBuffer(secondFrame, 1, secondFrame.length - 1), decompressed);

            assertThat(ByteBufUtil.getBytes(decompressed)).isEqualTo(concat(a, b));
            assertThat(callerBytes).isEqualTo(callerBytesBefore);
            assertThat(first.refCnt()).isZero();
        } finally {
            decompressed.release();
        }
    }

    @Test
    public void sameBufferAddedAgain() throws DecompressionException {
        byte[] a = randomBytes(100, 1);
        byte[] frame = fastLzFrame(a);
        ByteBuf input = Unpooled.buffer(frame.length).writeBytes(frame, 0, 1);
        ByteBuf decompressed = Unpooled.buffer();
        try (Decompressor decompressor = FastLzFrameDecompressor.builder().build(ByteBufAllocator.DEFAULT)) {
            // Keep a reference, write the rest of the frame to the buffer the decompressor holds, and pass it
            // again, like ByteToMessageDecoder supports.
            feed(decompressor, input.retain(), decompressed);
            input.writeBytes(frame, 1, frame.length - 1);
            feed(decompressor, input, decompressed);

            assertThat(ByteBufUtil.getBytes(decompressed)).isEqualTo(a);
            assertThat(input.refCnt()).isZero();
        } finally {
            decompressed.release();
        }
    }

    @Test
    public void copiedInputIsConsumed() throws DecompressionException {
        byte[] a = randomBytes(100, 1);
        byte[] frame = fastLzFrame(a);
        ByteBuf second = Unpooled.buffer(frame.length).writeBytes(frame, 1, 5);
        ByteBuf decompressed = Unpooled.buffer();
        try (Decompressor decompressor = FastLzFrameDecompressor.builder().build(ByteBufAllocator.DEFAULT)) {
            // The first byte stays buffered in the caller's buffer, so the second buffer is copied.
            feed(decompressor, Unpooled.wrappedBuffer(frame, 0, 1), decompressed);
            feed(decompressor, second.retain(), decompressed);
            assertThat(second.isReadable()).isFalse();

            // The caller writes the rest of the frame to the buffer it kept and passes it again.
            second.writeBytes(frame, 6, frame.length - 6);
            feed(decompressor, second, decompressed);

            assertThat(ByteBufUtil.getBytes(decompressed)).isEqualTo(a);
            assertThat(second.refCnt()).isZero();
        } finally {
            decompressed.release();
        }
    }

    @Test
    public void callerBufferStaysUnownedAfterDrainedCumulation() throws DecompressionException {
        TestInputBufferingDecompressor decompressor = new TestInputBufferingDecompressor();
        ByteBuf first = Unpooled.wrappedBuffer(new byte[] {5, 6}).asReadOnly();
        ByteBuf second = Unpooled.wrappedBuffer(new byte[] {7, 8}).asReadOnly();
        try {
            // Each processInput call consumes one byte. Two inputs give a cumulation the decompressor owns.
            decompressor.addInput(Unpooled.wrappedBuffer(new byte[] {1, 2}));
            decompressor.addInput(Unpooled.wrappedBuffer(new byte[] {3, 4}));
            // processOutput drains the owned cumulation and then fails, so the drained cumulation stays buffered.
            decompressor.processOutputException = new DecompressionException("output failed");
            assertThrows(DecompressionException.class, decompressor::takeOutput);
            decompressor.processOutputException = null;
            assertThat(decompressor.available()).isZero();

            // The merge cumulator now uses the caller's read-only buffer directly. It must not be treated as
            // ours, or the next call would compact it.
            decompressor.addInput(first);
            decompressor.addInput(second);
            assertThat(decompressor.available()).isEqualTo(2);
        } finally {
            decompressor.close();
        }
        assertThat(first.refCnt()).isZero();
        assertThat(second.refCnt()).isZero();
    }

    @Test
    public void fastLzBufferedInputStaysBounded() throws DecompressionException {
        byte[] data = incompressibleData();
        ByteBuf compressed = fastLzCompress(data);
        FastLzFrameDecompressor decompressor =
                new FastLzFrameDecompressor(FastLzFrameDecompressor.builder(), ByteBufAllocator.DEFAULT);
        ByteBuf decompressed = Unpooled.buffer(data.length);
        try {
            int maxCapacity = 0;
            while (compressed.isReadable()) {
                // Slightly more than one chunk, so every read ends in the middle of a chunk.
                int n = Math.min(65537, compressed.readableBytes());
                feed(decompressor, compressed.readBytes(n), decompressed);
                maxCapacity = Math.max(maxCapacity, decompressor.bufferedCapacity());
            }
            // Compacting the buffered input must not change the data.
            assertThat(ByteBufUtil.getBytes(decompressed)).isEqualTo(data);
            // Before the fix the buffered input grew with the total input, to several MiB.
            assertThat(maxCapacity).isLessThan(512 * 1024);
        } finally {
            decompressed.release();
            compressed.release();
            decompressor.close();
        }
    }

    @Test
    public void fastLzHeldOutputSlicesKeepBufferedInputBounded() throws DecompressionException {
        // The chunks are stored uncompressed, so every output is a retained slice of the buffered input. While the
        // caller holds such a slice, the cumulation must not be compacted, but it must not grow either.
        byte[] data = incompressibleData();
        ByteBuf compressed = fastLzCompress(data);
        FastLzFrameDecompressor decompressor =
                new FastLzFrameDecompressor(FastLzFrameDecompressor.builder(), ByteBufAllocator.DEFAULT);
        Deque<ByteBuf> held = new ArrayDeque<ByteBuf>();
        try {
            int verifiedBytes = 0;
            int sliceOutputs = 0;
            int maxCapacity = 0;
            while (compressed.isReadable()) {
                assertThat(decompressor.status()).isEqualTo(Decompressor.Status.NEED_INPUT);
                decompressor.addInput(compressed.readBytes(Math.min(65537, compressed.readableBytes())));
                while (decompressor.status() == Decompressor.Status.NEED_OUTPUT) {
                    ByteBuf output = decompressor.takeOutput();
                    if (output.unwrap() != null) {
                        sliceOutputs++;
                    }
                    held.add(output);
                    // Keep the last few outputs alive while more input is added.
                    while (held.size() > 4) {
                        verifiedBytes = verifyAndRelease(held.poll(), data, verifiedBytes);
                    }
                }
                maxCapacity = Math.max(maxCapacity, decompressor.bufferedCapacity());
            }
            while (!held.isEmpty()) {
                verifiedBytes = verifyAndRelease(held.poll(), data, verifiedBytes);
            }
            assertThat(sliceOutputs).isPositive();
            assertThat(verifiedBytes).isEqualTo(data.length);
            assertThat(maxCapacity).isLessThan(512 * 1024);
        } finally {
            for (ByteBuf output : held) {
                output.release();
            }
            compressed.release();
            decompressor.close();
        }
    }

    @Test
    public void snappySkippableChunksBufferedInputStaysBounded() throws DecompressionException {
        SnappyFrameDecompressor decompressor =
                new SnappyFrameDecompressor(SnappyFrameDecompressor.builder(), ByteBufAllocator.DEFAULT);
        try {
            // Stream identifier, plus the first two bytes of the header of the first skippable chunk.
            ByteBuf first = Unpooled.buffer();
            first.writeByte(0xff).writeMediumLE(6).writeBytes(new byte[] {'s', 'N', 'a', 'P', 'p', 'Y'});
            first.writeByte(0x80).writeByte(1);
            feed(decompressor, first, null);
            int maxCapacity = 0;
            for (int i = 0; i < 100000; i++) {
                // Rest of the current skippable chunk (two header bytes, one data byte), then the first two
                // header bytes of the next one, so every read ends in the middle of a chunk header.
                ByteBuf next = Unpooled.buffer(5);
                next.writeShortLE(0).writeByte(0).writeByte(0x80).writeByte(1);
                assertThat(feed(decompressor, next, null)).isZero();
                assertThat(decompressor.available()).isEqualTo(2);
                maxCapacity = Math.max(maxCapacity, decompressor.bufferedCapacity());
            }
            // Before the fix the buffered input grew with the total input, to several hundred KiB.
            assertThat(maxCapacity).isLessThan(1024);
        } finally {
            decompressor.close();
        }
    }

    /**
     * Check that the output matches the original data, i.e. was not changed while it was held, and release it.
     */
    private static int verifyAndRelease(ByteBuf output, byte[] data, int offset) {
        try {
            int length = output.readableBytes();
            assertThat(ByteBufUtil.getBytes(output)).isEqualTo(Arrays.copyOfRange(data, offset, offset + length));
            return offset + length;
        } finally {
            output.release();
        }
    }

    /**
     * Random data, which FastLZ cannot compress, so the stream consists of uncompressed chunks of almost 64 KiB.
     */
    private static byte[] incompressibleData() {
        byte[] data = new byte[8 * 1024 * 1024];
        new Random(42).nextBytes(data);
        return data;
    }

    private static byte[] randomBytes(int length, long seed) {
        byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    private static byte[] concat(byte[]... arrays) {
        ByteBuf buf = Unpooled.buffer();
        for (byte[] array : arrays) {
            buf.writeBytes(array);
        }
        return ByteBufUtil.getBytes(buf);
    }

    private static byte[] fastLzFrame(byte[] data) {
        ByteBuf compressed = fastLzCompress(data);
        try {
            return ByteBufUtil.getBytes(compressed);
        } finally {
            compressed.release();
        }
    }

    private static ByteBuf fastLzCompress(byte[] data) {
        EmbeddedChannel encoder = new EmbeddedChannel(new FastLzFrameEncoder());
        assertThat(encoder.writeOutbound(Unpooled.wrappedBuffer(data))).isTrue();
        assertThat(encoder.finish()).isTrue();
        ByteBuf compressed = Unpooled.buffer();
        for (;;) {
            ByteBuf msg = encoder.readOutbound();
            if (msg == null) {
                return compressed;
            }
            compressed.writeBytes(msg);
            msg.release();
        }
    }

    /**
     * Add one input buffer and take all output it produces, appending it to {@code sink} if that is not null.
     *
     * @return The number of output bytes
     */
    private static int feed(Decompressor decompressor, ByteBuf input, ByteBuf sink) throws DecompressionException {
        try {
            assertThat(decompressor.status()).isEqualTo(Decompressor.Status.NEED_INPUT);
        } catch (Throwable t) {
            input.release();
            throw t;
        }
        decompressor.addInput(input);
        int produced = 0;
        while (decompressor.status() == Decompressor.Status.NEED_OUTPUT) {
            ByteBuf output = decompressor.takeOutput();
            try {
                produced += output.readableBytes();
                if (sink != null) {
                    sink.writeBytes(output);
                }
            } finally {
                output.release();
            }
        }
        return produced;
    }

    private static final class TestInputBufferingDecompressor extends InputBufferingDecompressor {
        int processInputCalls;
        DecompressionException processInputException;
        DecompressionException statusException;
        DecompressionException processOutputException;
        ByteBuf lastOutput;

        TestInputBufferingDecompressor() {
            super(ByteBufAllocator.DEFAULT);
        }

        @Override
        void processInput(ByteBuf buf) throws DecompressionException {
            processInputCalls++;
            if (processInputException != null) {
                throw processInputException;
            }
            if (buf.isReadable()) {
                buf.readByte();
            }
        }

        @Override
        ByteBuf processOutput(ByteBuf buf) throws DecompressionException {
            ByteBuf output = allocator.buffer(buf.readableBytes());
            output.writeBytes(buf);
            lastOutput = output;
            if (processOutputException != null) {
                output.release();
                throw processOutputException;
            }
            return output;
        }

        @Override
        public void endOfInput() {
        }

        @Override
        public Status status() throws DecompressionException {
            if (statusException != null) {
                throw statusException;
            }
            return available() == 0 ? Status.NEED_INPUT : Status.NEED_OUTPUT;
        }
    }
}
