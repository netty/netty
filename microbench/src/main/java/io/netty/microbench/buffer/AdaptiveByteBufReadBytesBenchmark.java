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
package io.netty.microbench.buffer;

import io.netty.buffer.AdaptiveByteBufAllocator;
import io.netty.buffer.ByteBuf;
import io.netty.microbench.util.AbstractMicrobenchmark;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.TearDown;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.GatheringByteChannel;

/**
 * Writes a buffer of the {@link AdaptiveByteBufAllocator} to a channel with
 * {@link ByteBuf#readBytes(GatheringByteChannel, int)}, as the NIO transports do when they write a single buffer
 * through {@code doWriteBytes}, and with {@link ByteBuf#readBytes(FileChannel, long, int)}. Run with
 * {@code -prof gc} to see the allocations per write.
 */
public class AdaptiveByteBufReadBytesBenchmark extends AbstractMicrobenchmark {

    @Param({
            "64",
            "1024",
    })
    private int size;

    @Param({
            "true",
            "false",
    })
    private boolean direct;

    private final AdaptiveByteBufAllocator allocator = new AdaptiveByteBufAllocator();
    private ByteBuf buffer;
    private RandomAccessFile file;
    private FileChannel fileChannel;
    private GatheringByteChannel channel;

    @Setup
    public void setup() throws IOException {
        buffer = direct ? allocator.directBuffer(size, size) : allocator.heapBuffer(size, size);
        buffer.writeZero(size);
        File tmp = File.createTempFile("netty-readbytes", ".bin");
        tmp.deleteOnExit();
        file = new RandomAccessFile(tmp, "rw");
        fileChannel = file.getChannel();
        // A channel that consumes everything without a system call, so the benchmark measures the buffer.
        channel = new GatheringByteChannel() {
            @Override
            public long write(ByteBuffer[] srcs, int offset, int length) {
                long written = 0;
                for (int i = offset; i < offset + length; i++) {
                    written += write(srcs[i]);
                }
                return written;
            }

            @Override
            public long write(ByteBuffer[] srcs) {
                return write(srcs, 0, srcs.length);
            }

            @Override
            public int write(ByteBuffer src) {
                int remaining = src.remaining();
                src.position(src.limit());
                return remaining;
            }

            @Override
            public boolean isOpen() {
                return true;
            }

            @Override
            public void close() {
            }
        };
    }

    @Benchmark
    public int readBytesGatheringByteChannel() throws IOException {
        buffer.readerIndex(0);
        return buffer.readBytes(channel, size);
    }

    @Benchmark
    public int readBytesFileChannel() throws IOException {
        buffer.readerIndex(0);
        return buffer.readBytes(fileChannel, 0, size);
    }

    @TearDown
    public void tearDown() throws IOException {
        buffer.release();
        fileChannel.close();
        file.close();
    }
}
