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
package io.netty.handler.codec.http.websocketx.extensions.compression;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.util.concurrent.FastThreadLocal;
import io.netty.util.internal.EmptyArrays;
import io.netty.util.internal.SystemPropertyUtil;

import java.util.zip.Deflater;

final class PayloadDeflater {

    private static final boolean NO_JDK_ZLIB_ENCODER =
            SystemPropertyUtil.getBoolean("io.netty.noJdkZlibEncoder", false);
    private static final int JDK_WINDOW_SIZE = 15;
    private static final int JDK_MEM_LEVEL = 8;
    private static final int MAX_CHUNK_SIZE = 65536;
    private static final int MIN_WRITABLE_BYTES = 16;

    private static final FastThreadLocal<PayloadDeflater> SPARE = new FastThreadLocal<PayloadDeflater>() {
        @Override
        protected void onRemoval(PayloadDeflater spare) {
            if (spare != null) {
                spare.close();
            }
        }
    };

    private final int compressionLevel;
    private final Deflater deflater;

    private PayloadDeflater(int compressionLevel) {
        this.compressionLevel = compressionLevel;
        deflater = new Deflater(compressionLevel, true);
    }

    static boolean isSupported(int windowSize, int memLevel) {
        return !NO_JDK_ZLIB_ENCODER && windowSize == JDK_WINDOW_SIZE && memLevel == JDK_MEM_LEVEL;
    }

    static PayloadDeflater acquire(int compressionLevel) {
        PayloadDeflater spare = SPARE.getIfExists();
        if (spare != null && spare.compressionLevel == compressionLevel) {
            SPARE.set(null);
            return spare;
        }
        return new PayloadDeflater(compressionLevel);
    }

    void recycle() {
        deflater.reset();
        PayloadDeflater previous = SPARE.getIfExists();
        SPARE.set(this);
        if (previous != null) {
            previous.close();
        }
    }

    void close() {
        deflater.end();
    }

    ByteBuf deflate(ByteBufAllocator alloc, ByteBuf payload) {
        int length = payload.readableBytes();
        int estimate = (int) Math.min(MAX_CHUNK_SIZE, (long) length + (length >> 9) + MIN_WRITABLE_BYTES);
        ByteBuf out = alloc.heapBuffer(estimate);
        boolean success = false;
        try {
            if (payload.hasArray()) {
                deflateChunk(payload.array(), payload.arrayOffset() + payload.readerIndex(), length,
                        Deflater.SYNC_FLUSH, out);
            } else {
                deflateCopied(alloc, payload, out);
            }
            success = true;
            return out;
        } finally {
            deflater.setInput(EmptyArrays.EMPTY_BYTES);
            if (!success) {
                out.release();
            }
        }
    }

    private void deflateCopied(ByteBufAllocator alloc, ByteBuf payload, ByteBuf out) {
        int index = payload.readerIndex();
        int end = payload.writerIndex();
        int chunkSize = Math.min(end - index, MAX_CHUNK_SIZE);
        ByteBuf chunk = alloc.heapBuffer(chunkSize, chunkSize);
        try {
            while (index < end) {
                int length = Math.min(end - index, chunkSize);
                payload.getBytes(index, chunk.array(), chunk.arrayOffset(), length);
                index += length;
                deflateChunk(chunk.array(), chunk.arrayOffset(), length,
                        index < end ? Deflater.NO_FLUSH : Deflater.SYNC_FLUSH, out);
            }
        } finally {
            chunk.release();
        }
    }

    private void deflateChunk(byte[] in, int offset, int length, int flush, ByteBuf out) {
        deflater.setInput(in, offset, length);
        int writable;
        int written;
        do {
            if (out.writableBytes() < MIN_WRITABLE_BYTES) {
                out.ensureWritable(Math.max(MIN_WRITABLE_BYTES, out.writerIndex()));
            }
            int writerIndex = out.writerIndex();
            writable = out.writableBytes();
            written = deflater.deflate(out.array(), out.arrayOffset() + writerIndex, writable, flush);
            out.writerIndex(writerIndex + written);
        } while (written == writable);
    }
}
