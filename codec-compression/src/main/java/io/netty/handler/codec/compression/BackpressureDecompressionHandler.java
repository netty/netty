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
 * replacement for the various decompression decoders (e.g. {@link BrotliDecoder}) that properly handles downstream
 * backpressure.
 * <p>
 * Disable auto-read on the channel to enforce the configured {@link BackpressureGauge backpressure limits}. These
 * limits, not the decompressor's own settings, bound the decompressed output per read: for example
 * {@link JdkZlibDecompressor.Builder#maxAllocation(int)} only limits the size of each output buffer, and unlike
 * {@link JdkZlibDecoder}, the decompressor does not fail when the total output exceeds it. With auto-read enabled, the
 * output is not limited at all.
 * <p>
 * When the input ends after some input was received, but before the compressed stream ended, the end of the input is
 * passed to the decompressor, which fails with a {@link DecompressionException} if the stream was truncated:
 * <ul>
 *     <li>When the input is shut down ({@link ChannelInputShutdownEvent}), the remaining output is still forwarded
 *     as downstream reads it, and the event is forwarded after that output.</li>
 *     <li>When the channel becomes inactive, the remaining output is forwarded up to the limit of one more read, or
 *     up to {@link Builder#maxMessagesOnInactive(int)} messages if configured. If there is more output than that,
 *     decompression fails with a {@link DecompressionException} instead. The {@code channelInactive} event is always
 *     forwarded.</li>
 * </ul>
 * <p>
 * Input that follows the end of the compressed stream fails with a {@link DecompressionException}. Messages that are
 * not {@link ByteBuf}s are forwarded unchanged.
 */
@UnstableApi
public final class BackpressureDecompressionHandler extends AbstractBackpressureDecompressionHandler {
    /**
     * Marks the end of the input when the channel input ends, see {@link #channelInactive} and
     * {@link #inputShutdown}.
     */
    private static final Object INPUT_ENDED = new Object();

    private final Decompressor.AbstractDecompressorBuilder decompressorBuilder;
    private final int maxMessagesOnInactive;
    private boolean inputReceived;
    private boolean endOfOutput;

    BackpressureDecompressionHandler(Builder builder) {
        super(builder);
        this.decompressorBuilder = builder.decompressorBuilder;
        this.maxMessagesOnInactive = builder.maxMessagesOnInactive;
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
        if (evt instanceof ChannelInputShutdownEvent && inputReceived && !endOfOutput) {
            inputShutdown(ctx, evt);
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    private void inputShutdown(ChannelHandlerContext ctx, Object evt) throws Exception {
        // Like the ByteToMessageDecoder based decoders, treat the end of the input as the end of the compressed
        // stream, so that a truncated stream fails instead of looking complete. The channel stays open, so keep
        // the backpressure limits, and forward the event after the remaining output.
        boolean startsReadCycle = !isReading();
        try {
            channelRead(ctx, INPUT_ENDED);
        } finally {
            fireUserEventInOrder(ctx, evt);
        }
        if (startsReadCycle) {
            channelReadComplete(ctx);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        try {
            // No input at all is not truncated.
            if (inputReceived && !endOfOutput) {
                channelReadEndOfInputWithFinalRead(ctx, INPUT_ENDED, maxMessagesOnInactive);
                if (!endOfOutput) {
                    abortDecompression(ctx, new DecompressionException(
                            "Channel became inactive while decompressed output was held back by backpressure"));
                }
            }
        } finally {
            ctx.fireChannelInactive();
        }
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (msg == EndOfContentEvent.INSTANCE || msg == INPUT_ENDED) {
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
    protected void forwardHeldMessageOnRemoval(ChannelHandlerContext ctx, Object msg) {
        if (msg == EndOfContentEvent.INSTANCE) {
            ctx.fireUserEventTriggered(msg);
        } else if (msg != INPUT_ENDED) {
            super.forwardHeldMessageOnRemoval(ctx, msg);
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
        private int maxMessagesOnInactive = -1;

        Builder(Decompressor.AbstractDecompressorBuilder decompressorBuilder) {
            this.decompressorBuilder = ObjectUtil.checkNotNull(decompressorBuilder, "decompressorBuilder");
        }

        @Override
        public Builder backpressureGaugeBuilder(BackpressureGauge.Builder backpressureGaugeBuilder) {
            super.backpressureGaugeBuilder(backpressureGaugeBuilder);
            return this;
        }

        /**
         * Configure how many output messages are forwarded at most when the channel becomes inactive while output is
         * held back by backpressure, i.e. without downstream asking for them. If more output remains, decompression
         * fails with a {@link DecompressionException}.
         * <p>
         * By default, the output of one more read is forwarded, as limited by the
         * {@link #backpressureGaugeBuilder backpressure gauge}. A configured number of messages replaces both limits
         * of the gauge for this final read: the size of each message is only bounded by the decompressor (e.g.
         * {@link JdkZlibDecompressor.Builder#maxAllocation(int)}), so the forwarded output is bounded by the number of
         * messages times that size. {@link Integer#MAX_VALUE} forwards all remaining output, like the
         * {@code ByteToMessageDecoder} based decoders do, but then a peer can bypass the backpressure limits, and
         * with them the protection against decompression bombs, by closing the connection.
         *
         * @param maxMessagesOnInactive The maximum number of messages to forward when the channel becomes inactive
         * @return This builder
         */
        public Builder maxMessagesOnInactive(int maxMessagesOnInactive) {
            this.maxMessagesOnInactive =
                    ObjectUtil.checkPositiveOrZero(maxMessagesOnInactive, "maxMessagesOnInactive");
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
