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
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.util.internal.ObjectUtil;
import io.netty.util.internal.UnstableApi;

/**
 * A channel handler that decompresses incoming {@link ByteBuf}s using a {@link Decompressor}. This is designed as a
 * drop-in replacement for the various decompression decoders (e.g. {@link BrotliDecoder}), but properly handles
 * downstream backpressure.
 * <p>
 * Disable auto-read on the channel to enforce the configured backpressure limits.
 * <p>
 * When the channel becomes inactive or its input is shut down after some input was received, but before the
 * compressed stream ended, the remaining output is forwarded regardless of backpressure, and the end of the input is
 * passed to the decompressor, which fails with a {@link DecompressionException} if the stream was truncated.
 * <p>
 * Messages that are not {@link ByteBuf}s are forwarded unchanged.
 */
@UnstableApi
public final class BackpressureDecompressionHandler extends AbstractBackpressureDecompressionHandler {
    private final Decompressor.AbstractDecompressorBuilder decompressorBuilder;
    private boolean inputReceived;
    private boolean endOfOutput;

    BackpressureDecompressionHandler(Builder builder) {
        super(builder);
        this.decompressorBuilder = builder.decompressorBuilder;
    }

    /**
     * Create a new handler builder.
     *
     * @param decompressorBuilder The decompressor builder to use. This builder is invoked lazily when the handler
     *                            is added to the pipeline.
     * @return The builder for the decompression handler
     */
    public static Builder builder(Decompressor.AbstractDecompressorBuilder decompressorBuilder) {
        return new Builder(decompressorBuilder);
    }

    /**
     * Create a new decompression handler with default settings. Equivalent to
     * {@code builder(decompressorBuilder).build()}.
     *
     * @param decompressorBuilder The decompressor builder to use. This builder is invoked lazily when the handler
     *                            is added to the pipeline.
     * @return The decompression handler
     */
    public static BackpressureDecompressionHandler create(
            Decompressor.AbstractDecompressorBuilder decompressorBuilder) {
        return builder(decompressorBuilder).build();
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt == EndOfContentEvent.INSTANCE) {
            channelRead(ctx, evt);
            channelReadComplete(ctx);
            return;
        }
        if (evt instanceof ChannelInputShutdownEvent) {
            inputClosed(ctx);
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        inputClosed(ctx);
        ctx.fireChannelInactive();
    }

    private void inputClosed(ChannelHandlerContext ctx) throws Exception {
        // Like the ByteToMessageDecoder based decoders, treat the end of the connection as the end of the input, so
        // that a truncated stream fails instead of looking complete. No input at all is not truncated.
        if (inputReceived && !endOfOutput) {
            ignoreBackpressure(ctx);
            if (!endOfOutput) {
                channelRead(ctx, EndOfContentEvent.INSTANCE);
                channelReadComplete(ctx);
            }
        }
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg == EndOfContentEvent.INSTANCE) {
            channelReadEndOfInput(ctx);
        } else if (msg instanceof ByteBuf) {
            ByteBuf buf = (ByteBuf) msg;
            if (buf.isReadable()) {
                inputReceived = true;
            }
            channelReadBytes(ctx, buf);
        } else {
            fireFramingMessage(ctx, msg);
        }
    }

    @Override
    protected void fireEndOfOutput(ChannelHandlerContext ctx) {
        endOfOutput = true;
        ctx.fireUserEventTriggered(EndOfContentEvent.INSTANCE);
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
        inputReceived = false;
        endOfOutput = false;
        beginDecompression(ctx, decompressorBuilder);
    }

    @UnstableApi
    public static final class Builder extends AbstractBackpressureDecompressionHandler.Builder {
        private final Decompressor.AbstractDecompressorBuilder decompressorBuilder;

        Builder(Decompressor.AbstractDecompressorBuilder decompressorBuilder) {
            this.decompressorBuilder = ObjectUtil.checkNotNull(decompressorBuilder, "decompressorBuilder");
        }

        @Override
        public Builder backpressureGaugeBuilder(BackpressureGauge.Builder backpressureGaugeBuilder) {
            super.backpressureGaugeBuilder(backpressureGaugeBuilder);
            return this;
        }

        /**
         * Create a new decompression handler. Note that the actual decompressor is only created when the handler is
         * added to a pipeline, to avoid memory leaks if the handler is never used.
         *
         * @return The handler
         */
        public BackpressureDecompressionHandler build() {
            return new BackpressureDecompressionHandler(this);
        }
    }

    /**
     * Special {@link #userEventTriggered(ChannelHandlerContext, Object) user event} that is used to signify that no
     * more {@link #channelRead(ChannelHandlerContext, Object)} events are forthcoming.
     * {@link BackpressureDecompressionHandler} will handle this event and
     * {@link Decompressor#endOfInput() forward it to the decompressor}. When the decompressor signals no more output
     * is available, the handler will also fire this event.
     */
    @UnstableApi
    public static final class EndOfContentEvent {
        @SuppressWarnings("InstantiationOfUtilityClass")
        public static final EndOfContentEvent INSTANCE = new EndOfContentEvent();

        private EndOfContentEvent() {
        }
    }
}
