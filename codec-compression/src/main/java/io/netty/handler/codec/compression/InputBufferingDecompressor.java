/*
 * Copyright 2025 The Netty Project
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
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.ByteToMessageDecoder;

/**
 * Special decompressor implementation that buffers input so that it can be processed piecemeal, similar to
 * {@link io.netty.handler.codec.ByteToMessageDecoder}.
 */
abstract class InputBufferingDecompressor implements Decompressor {
    protected final ByteBufAllocator allocator;
    private ByteBuf cumulation;
    /**
     * Whether {@link #cumulation} was allocated by this class. If not, it is an input buffer the caller passed in,
     * which may be read-only or share memory with buffers the caller still uses, so we must not modify it.
     */
    private boolean cumulationOwned;

    InputBufferingDecompressor(ByteBufAllocator allocator) {
        this.allocator = allocator;
    }

    @Override
    public final void addInput(ByteBuf buf) throws DecompressionException {
        if (!buf.isReadable()) {
            buf.release();
            return;
        }
        boolean owned = false;
        if (this.cumulation != null) {
            ByteBuf in = buf;
            boolean sameBuffer = this.cumulation == in;
            buf = cumulate(this.cumulation, in);
            this.cumulation = null;
            // Derive ownership from the result: a buffer other than the input was allocated by us. The input
            // itself can come back if it is the buffer we already hold (ownership unchanged), or if the merge
            // cumulator uses it directly because our cumulation was drained (then it is the caller's buffer).
            owned = buf != in || sameBuffer && this.cumulationOwned;
        }
        try {
            processInput(buf);
        } catch (Throwable t) {
            buf.release();
            throw t;
        }
        if (buf.isReadable()) {
            this.cumulation = buf;
            this.cumulationOwned = owned;
        } else {
            buf.release();
        }
    }

    /**
     * Append {@code in} to the buffered input. Both buffers are released (or reused) by this method. The returned
     * buffer is either {@code in} itself or a buffer this class allocated.
     */
    private ByteBuf cumulate(ByteBuf cumulation, ByteBuf in) {
        if (cumulation == in) {
            // The caller passed the buffer we already hold again, e.g. after writing more data to it, so it is
            // retained twice. Release it once, like MERGE_CUMULATOR does.
            in.release();
            return cumulation;
        }
        if (cumulationOwned) {
            // Free up the space taken by input that was already consumed, like ByteToMessageDecoder does. Without
            // this, a decompressor that keeps a partial chunk buffered would grow the cumulation with every new
            // input buffer. Only compact if nobody else holds a reference to the buffer (e.g. a retained slice
            // that was returned as output), and the subclass does not rely on the buffer contents staying in place.
            try {
                if (cumulation.refCnt() == 1 && canDiscardReadBytes()) {
                    cumulation.discardSomeReadBytes();
                }
            } catch (Throwable t) {
                // The caller handed over ownership of in, so release it. The cumulation is still referenced by
                // this decompressor and released on close().
                in.release();
                throw t;
            }
            // Releases in, and returns either cumulation or a new buffer that replaces it.
            return ByteToMessageDecoder.MERGE_CUMULATOR.cumulate(allocator, cumulation, in);
        }
        // The cumulation is an input buffer of the caller. Copy it instead of appending to it, so that we never
        // write to a buffer we do not own.
        int oldBytes = cumulation.readableBytes();
        int newBytes = in.readableBytes();
        ByteBuf merged = null;
        try {
            merged = allocator.buffer(oldBytes + newBytes);
            // Consume in, like MERGE_CUMULATOR does, in case the caller still holds a reference to it.
            merged.writeBytes(cumulation, cumulation.readerIndex(), oldBytes)
                    .writeBytes(in, newBytes);
        } catch (Throwable t) {
            if (merged != null) {
                merged.release();
            }
            // The caller handed over ownership of in, so release it. The cumulation is still referenced by this
            // decompressor and released on close().
            in.release();
            throw t;
        }
        cumulation.release();
        in.release();
        return merged;
    }

    @Override
    public final ByteBuf takeOutput() throws DecompressionException {
        ByteBuf buf = cumulation == null ? Unpooled.EMPTY_BUFFER : cumulation;
        ByteBuf output = processOutput(buf);
        try {
            if (status() == Status.NEED_INPUT && buf.isReadable()) {
                processInput(buf);
            }
        } catch (Throwable t) {
            output.release();
            throw t;
        }
        if (this.cumulation != null && !this.cumulation.isReadable()) {
            this.cumulation.release();
            this.cumulation = null;
        }
        return output;
    }

    /**
     * Whether the bytes already consumed from the buffered input may be discarded, which moves the unread bytes
     * within the buffer. Subclasses that keep a reference to the buffer contents (e.g. by handing its backing array
     * to native code) must return {@code false} while they do so.
     *
     * @return {@code true} if read bytes may be discarded
     */
    boolean canDiscardReadBytes() {
        return true;
    }

    /**
     * Capacity of the buffered input, for tests.
     *
     * @return The capacity of the input buffer, or {@code 0} if no input is buffered
     */
    final int bufferedCapacity() {
        return cumulation == null ? 0 : cumulation.capacity();
    }

    /**
     * Process some input. The input buffer ownership <i>does not</i> transfer to this method: If there's still data
     * unread after this method finishes, it will be buffered.
     *
     * @param buf The input buffer
     */
    abstract void processInput(ByteBuf buf) throws DecompressionException;

    /**
     * Produce some output. The input buffer parameter may be read from to consume some more data, but note that this
     * method <i>must</i> return a buffer even if the input is too short.
     *
     * @param buf The input buffer
     */
    abstract ByteBuf processOutput(ByteBuf buf) throws DecompressionException;

    /**
     * Number of buffered bytes.
     *
     * @return Number of buffered bytes
     */
    final int available() {
        return cumulation == null ? 0 : cumulation.readableBytes();
    }

    @Override
    public void close() {
        if (this.cumulation != null) {
            this.cumulation.release();
            this.cumulation = null;
        }
    }
}
