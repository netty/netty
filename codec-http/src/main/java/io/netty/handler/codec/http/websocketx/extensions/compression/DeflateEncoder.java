/*
 * Copyright 2014 The Netty Project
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
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.CodecException;
import io.netty.handler.codec.compression.ZlibCodecFactory;
import io.netty.handler.codec.compression.ZlibWrapper;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.extensions.WebSocketExtensionEncoder;
import io.netty.handler.codec.http.websocketx.extensions.WebSocketExtensionFilter;

import java.util.List;

import static io.netty.handler.codec.http.websocketx.extensions.compression.PerMessageDeflateDecoder.*;
import static io.netty.util.internal.ObjectUtil.*;

/**
 * Deflate implementation of a payload compressor for
 * <tt>io.netty.handler.codec.http.websocketx.WebSocketFrame</tt>.
 */
abstract class DeflateEncoder extends WebSocketExtensionEncoder {

    static final int DEFAULT_MEM_LEVEL = 8;

    private final int compressionLevel;
    private final int windowSize;
    private final int memLevel;
    private final boolean noContext;
    private final WebSocketExtensionFilter extensionEncoderFilter;
    private final boolean useJdkDeflater;

    private PayloadDeflater deflater;
    private EmbeddedChannel encoder;

    /**
     * Constructor
     * @param compressionLevel compression level of the compressor.
     * @param windowSize maximum size of the window compressor buffer.
     * @param noContext true to disable context takeover.
     * @param extensionEncoderFilter extension encoder filter.
     */
    DeflateEncoder(int compressionLevel, int windowSize, boolean noContext,
                   WebSocketExtensionFilter extensionEncoderFilter) {
        this(compressionLevel, windowSize, DEFAULT_MEM_LEVEL, noContext, extensionEncoderFilter);
    }

    /**
     * Constructor
     * @param compressionLevel compression level of the compressor.
     * @param windowSize maximum size of the window compressor buffer.
     * @param memLevel internal compression state memory level (1..9).
     * @param noContext true to disable context takeover.
     * @param extensionEncoderFilter extension encoder filter.
     */
    DeflateEncoder(int compressionLevel, int windowSize, int memLevel, boolean noContext,
                   WebSocketExtensionFilter extensionEncoderFilter) {
        this.compressionLevel = compressionLevel;
        // JZlib requires at least 9 bits. Its maximum match distance at 9 bits is
        // (1 << 9) - MIN_LOOKAHEAD = 250 bytes, which fits an 8-bit peer's 256-byte window.
        this.windowSize = windowSize == 8 ? 9 : windowSize;
        this.memLevel = memLevel;
        useJdkDeflater = PayloadDeflater.isSupported(this.windowSize, memLevel);
        this.noContext = noContext;
        this.extensionEncoderFilter = checkNotNull(extensionEncoderFilter, "extensionEncoderFilter");
    }

    /**
     * Returns the extension encoder filter.
     */
    protected WebSocketExtensionFilter extensionEncoderFilter() {
        return extensionEncoderFilter;
    }

    /**
     * @param msg the current frame.
     * @return the rsv bits to set in the compressed frame.
     */
    protected abstract int rsv(WebSocketFrame msg);

    /**
     * @param msg the current frame.
     * @return true if compressed payload tail needs to be removed.
     */
    protected abstract boolean removeFrameTail(WebSocketFrame msg);

    @Override
    protected void encode(ChannelHandlerContext ctx, WebSocketFrame msg, List<Object> out) throws Exception {
        final ByteBuf compressedContent;
        if (msg.content().isReadable()) {
            compressedContent = compressContent(ctx, msg);
        } else if (msg.isFinalFragment()) {
            // Set empty DEFLATE block manually for unknown buffer size
            // https://tools.ietf.org/html/rfc7692#section-7.2.3.6
            compressedContent = EMPTY_DEFLATE_BLOCK.duplicate();
            if (noContext) {
                // The message ends here, so the next one must start with an empty sliding window,
                // as when the final fragment has content (see compressContent(...)).
                resetContext();
            }
        } else {
            // Empty non-final fragment: there is nothing to compress and no tail to remove, so the payload stays
            // empty. The frame is still rebuilt below so RSV1 is set on a first fragment.
            // https://tools.ietf.org/html/rfc7692#section-6 and https://tools.ietf.org/html/rfc7692#section-7.2.1
            compressedContent = Unpooled.EMPTY_BUFFER;
        }

        final WebSocketFrame outMsg;
        if (msg instanceof TextWebSocketFrame) {
            outMsg = new TextWebSocketFrame(msg.isFinalFragment(), rsv(msg), compressedContent);
        } else if (msg instanceof BinaryWebSocketFrame) {
            outMsg = new BinaryWebSocketFrame(msg.isFinalFragment(), rsv(msg), compressedContent);
        } else if (msg instanceof ContinuationWebSocketFrame) {
            outMsg = new ContinuationWebSocketFrame(msg.isFinalFragment(), rsv(msg), compressedContent);
        } else {
            throw new CodecException("unexpected frame type: " + msg.getClass().getName());
        }

        out.add(outMsg);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        cleanup();
        super.handlerRemoved(ctx);
    }

    private ByteBuf compressContent(ChannelHandlerContext ctx, WebSocketFrame msg) {
        ByteBuf compressedContent = useJdkDeflater ?
                deflateContent(ctx, msg.content()) : encodeContent(ctx, msg.content());

        if (msg.isFinalFragment() && noContext) {
            resetContext();
        }

        if (removeFrameTail(msg)) {
            int realLength = compressedContent.readableBytes() - FRAME_TAIL.readableBytes();
            return compressedContent.slice(compressedContent.readerIndex(), realLength);
        }
        return compressedContent;
    }

    private ByteBuf deflateContent(ChannelHandlerContext ctx, ByteBuf content) {
        if (deflater == null) {
            deflater = PayloadDeflater.acquire(compressionLevel);
        }
        return deflater.deflate(ctx.alloc(), content);
    }

    private ByteBuf encodeContent(ChannelHandlerContext ctx, ByteBuf content) {
        if (encoder == null) {
            encoder = EmbeddedChannel.builder()
                    .handlers(ZlibCodecFactory.newZlibEncoder(
                            ZlibWrapper.NONE, compressionLevel, windowSize, memLevel))
                    .build();
        }

        encoder.writeOutbound(content.retain());

        CompositeByteBuf fullCompressedContent = ctx.alloc().compositeBuffer();
        for (;;) {
            ByteBuf partCompressedContent = encoder.readOutbound();
            if (partCompressedContent == null) {
                break;
            }
            if (!partCompressedContent.isReadable()) {
                partCompressedContent.release();
                continue;
            }
            fullCompressedContent.addComponent(true, partCompressedContent);
        }

        if (fullCompressedContent.numComponents() <= 0) {
            fullCompressedContent.release();
            throw new CodecException("cannot read compressed buffer");
        }
        return fullCompressedContent;
    }

    private void resetContext() {
        if (deflater != null) {
            deflater.recycle();
            deflater = null;
        }
        cleanup();
    }

    private void cleanup() {
        if (deflater != null) {
            deflater.close();
            deflater = null;
        }
        if (encoder != null) {
            // Clean-up the previous encoder if not cleaned up correctly.
            encoder.finishAndReleaseAll();
            encoder = null;
        }
    }
}
