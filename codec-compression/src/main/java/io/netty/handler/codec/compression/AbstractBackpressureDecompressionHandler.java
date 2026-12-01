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
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.internal.ObjectUtil;
import io.netty.util.internal.RecyclableArrayList;
import io.netty.util.internal.UnstableApi;

/**
 * This is a base class for backpressure-aware decompressing handler. The purpose of this class is to share code
 * between the "normal" decompressing handler and the HTTP/1.1 decompressor. This class can handle a single compressed
 * stream or multiple consecutive ones (as in HTTP/1.1 connections), and it can handle framing messages.
 */
@UnstableApi
public abstract class AbstractBackpressureDecompressionHandler extends ChannelDuplexHandler {
    /**
     * The decompressor for the current message.
     */
    private Decompressor decompressor;

    private RecyclableArrayList heldBack;

    private boolean reading;

    private boolean readPending;

    private boolean discardRemainingContent;

    private boolean anyMessageWrittenSinceReadStart;

    /**
     * {@code true} if downstream asked for a read and no message was forwarded since.
     */
    private boolean demand;

    /**
     * {@code true} once the input ended, so that the remaining output is forwarded regardless of backpressure.
     */
    private boolean ignoreBackpressure;

    private final BackpressureGauge backpressureGauge;

    protected AbstractBackpressureDecompressionHandler(Builder builder) {
        this.backpressureGauge = builder.backpressureGaugeBuilder.build();
    }

    private Decompressor.Status decompressorStatus(ChannelHandlerContext ctx) {
        assert decompressor != null;
        try {
            return decompressor.status();
        } catch (Exception e) {
            handleDecompressorException(ctx, e);
            return null;
        }
    }

    private void handleDecompressorException(ChannelHandlerContext ctx, Exception e) {
        Decompressor decompressor = this.decompressor;
        this.decompressor = null;
        try {
            if (decompressor != null) {
                decompressor.close();
            }
        } catch (Exception f) {
            e.addSuppressed(f);
        }
        discardRemainingContent = true;
        ctx.fireExceptionCaught(e);
        fireEndOfOutput(ctx);
    }

    @Override
    public final void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (!reading) {
            reading = true;
            anyMessageWrittenSinceReadStart = false;
        }

        if (heldBack != null) {
            heldBack.add(msg);
            return;
        }

        channelRead0(ctx, msg);
    }

    /**
     * Handle an input message from {@link #channelRead(ChannelHandlerContext, Object)}. This method is only called
     * when the decompressor is capable of accepting input ({@link #channelReadBytes} or
     * {@link #channelReadEndOfInput}).
     */
    protected abstract void channelRead0(ChannelHandlerContext ctx, Object msg) throws Exception;

    /**
     * Feed some input data to the decompressor. Must be called at most once from {@link #channelRead0}, and only from
     * there.
     */
    protected final void channelReadBytes(ChannelHandlerContext ctx, ByteBuf msg) {
        if (decompressor == null) {
            if (msg.isReadable() && !discardRemainingContent) {
                msg.release();
                discardRemainingContent = true;
                throw new DecompressionException("Additional input after compressed data");
            }
            msg.release();
        } else {
            Decompressor.Status status = decompressorStatus(ctx);
            if (status == null) {
                msg.release();
                return;
            }
            if (status != Decompressor.Status.NEED_INPUT) {
                msg.release();
                throw new IllegalStateException("Unexpected decompressor status: " + status);
            }
            if (msg.isReadable()) {
                int readableBytes = msg.readableBytes();
                boolean failed = false;
                try {
                    decompressor.addInput(msg);
                } catch (Exception e) {
                    handleDecompressorException(ctx, e);
                    failed = true;
                }
                if (!failed) {
                    forwardOutput(ctx);
                }
                if (!isAutoRead(ctx) && !anyMessageWrittenSinceReadStart) {
                    backpressureGauge.countMessage(readableBytes);
                }
            } else {
                msg.release();
                if (!isAutoRead(ctx) && !anyMessageWrittenSinceReadStart) {
                    backpressureGauge.countMessage(0);
                }
            }
        }
    }

    /**
     * Signal end of input from {@link #channelRead0}. Must be called at most once, and only from that method. Must not
     * be called if {@link #channelReadBytes} has been called–if you need both, please go through {@link #channelRead}
     * twice instead, so that the message can be delayed if necessary.
     */
    protected final void channelReadEndOfInput(ChannelHandlerContext ctx) {
        if (decompressor == null) {
            // already done
            return;
        }
        Decompressor.Status status = decompressorStatus(ctx);
        if (status == null) {
            return;
        }
        if (status == Decompressor.Status.NEED_INPUT) {
            try {
                decompressor.endOfInput();
            } catch (Exception e) {
                handleDecompressorException(ctx, e);
                return;
            }
            forwardOutput(ctx);
        } else {
            throw new IllegalStateException(
                    "Please don't call channelReadEndOfInput immediately after channelReadBytes, go through " +
                            "channelRead again instead.");
        }
    }

    /**
     * Called when the end of decompressed output is reached. This can also happen as a result of a decompression
     * exception.
     */
    protected abstract void fireEndOfOutput(ChannelHandlerContext ctx);

    /**
     * Start decompressing a message.
     *
     * @param builder The decompression format
     */
    protected final void beginDecompression(
            ChannelHandlerContext ctx, Decompressor.AbstractDecompressorBuilder builder) {
        decompressor = builder.build(ctx.alloc());
        backpressureGauge.relieveBackpressure();
        discardRemainingContent = false;
        anyMessageWrittenSinceReadStart = true;
    }

    /**
     * Send a framing message downstream, i.e. {@link BackpressureGauge#countNonByteMessage()}. You can also use this
     * to send byte messages when processing non-compressed input.
     */
    protected final void fireFramingMessage(ChannelHandlerContext ctx, Object msg) {
        backpressureGauge.countNonByteMessage();
        anyMessageWrittenSinceReadStart = true;
        demand = false;
        ctx.fireChannelRead(msg);
    }

    @Override
    public final void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        if (!reading) {
            // No channelRead in this read cycle (e.g. upstream consumed a TLS handshake record), so nothing was
            // forwarded either.
            anyMessageWrittenSinceReadStart = false;
        }
        do {
            if (!anyMessageWrittenSinceReadStart) {
                // we didn't forward any messages, so we need to ask upstream for more
                reading = false;
                boolean readPending = this.readPending;
                this.readPending = false;
                if (readPending) {
                    demand = true;
                    backpressureGauge.relieveBackpressure();
                }
                if (!isAutoRead(ctx) && decompressor != null && !backpressureGauge.backpressureLimitExceeded()) {
                    ctx.read();
                } else {
                    backpressureGauge.increaseBackpressure();
                    ctx.fireChannelReadComplete();
                    if (!isAutoRead(ctx)) {
                        if (decompressor == null) {
                            if (readPending) {
                                ctx.read();
                            }
                        } else if (demand) {
                            // Too much input without any output for one read. Downstream still waits for a message,
                            // so continue reading, but give other channels a chance first.
                            ctx.executor().execute(() -> {
                                if (demand && !ctx.isRemoved()) {
                                    try {
                                        read(ctx);
                                    } catch (Exception e) {
                                        ctx.fireExceptionCaught(e);
                                    }
                                }
                            });
                        }
                    }
                }
                return;
            }

            // accept that we might not have hit the target.
            backpressureGauge.increaseBackpressure();

            ctx.fireChannelReadComplete();
            reading = false;
            if (readPending) {
                readPending = false;
                demand = true;
                backpressureGauge.relieveBackpressure();
                if (decompressor == null) {
                    if (!isAutoRead(ctx)) {
                        ctx.read();
                    }
                    return;
                }
            }

        } while (fulfillDemandOutsideRead(ctx));
    }

    /**
     * @return {@code true} if {@link #channelReadComplete(ChannelHandlerContext)} should be called next. This is to
     * avoid recursion
     */
    private boolean fulfillDemandOutsideRead(ChannelHandlerContext ctx) throws Exception {
        assert !reading;

        if (decompressor == null) {
            return false;
        }
        if (downstreamMessageLimitExceeded(ctx)) {
            return false;
        }

        RecyclableArrayList heldBack = this.heldBack;
        if (heldBack == null) {
            ctx.read();
            return false;
        }

        reading = true;
        anyMessageWrittenSinceReadStart = false;
        forwardOutput(ctx);
        if (this.heldBack != heldBack) {
            return false;
        }
        Decompressor.Status status = decompressor == null ? null : decompressorStatus(ctx);
        if (this.heldBack != heldBack) {
            return false;
        }
        if (status != Decompressor.Status.NEED_OUTPUT) {
            this.heldBack = null;
            if (heldBack.isEmpty() && !anyMessageWrittenSinceReadStart) {
                heldBack.recycle();
                return false;
            } else {
                // this sets reading = true
                int messageIndex = 0;
                boolean success = false;
                try {
                    // stop if a downstream handler removed this handler, the rest is released below
                    while (messageIndex < heldBack.size() && !ctx.isRemoved()) {
                        Object msg = heldBack.get(messageIndex++);
                        channelRead(ctx, msg);
                    }
                    success = true;
                } finally {
                    while (messageIndex < heldBack.size()) {
                        ReferenceCountUtil.release(heldBack.get(messageIndex++));
                    }
                    heldBack.recycle();
                    if (!success) {
                        // channelReadComplete won't run, don't swallow future reads
                        reading = false;
                    }
                }
                return true; // channelReadComplete(ctx)
            }
        } else {
            if (anyMessageWrittenSinceReadStart) {
                return true; // channelReadComplete(ctx)
            }
            ctx.read();
            return false;
        }
    }

    @SuppressWarnings("BooleanMethodIsAlwaysInverted")
    private static boolean isAutoRead(ChannelHandlerContext ctx) {
        return ctx.channel().config().isAutoRead();
    }

    private boolean downstreamMessageLimitExceeded(ChannelHandlerContext ctx) {
        return !ignoreBackpressure && backpressureGauge.backpressureLimitExceeded() && !isAutoRead(ctx);
    }

    @Override
    public final void read(ChannelHandlerContext ctx) throws Exception {
        if (decompressor == null) {
            ctx.read();
            return;
        }

        if (reading) {
            readPending = true;
            return;
        }

        demand = true;
        backpressureGauge.relieveBackpressure();
        if (fulfillDemandOutsideRead(ctx)) {
            channelReadComplete(ctx);
        }
    }

    /**
     * Stop enforcing the backpressure limits, and forward the output and replay the input that is held back. Use this
     * when the input ends, e.g. when the channel becomes inactive, so that the remaining output and the end of the
     * input are not lost.
     */
    protected final void ignoreBackpressure(ChannelHandlerContext ctx) throws Exception {
        ignoreBackpressure = true;
        if (heldBack != null && !reading && fulfillDemandOutsideRead(ctx)) {
            channelReadComplete(ctx);
        }
    }

    private void forwardOutput(ChannelHandlerContext ctx) {
        while (true) {
            Decompressor.Status status = decompressorStatus(ctx);
            if (status == null) {
                return;
            }
            switch (status) {
                case NEED_OUTPUT:
                    if (downstreamMessageLimitExceeded(ctx)) {
                        if (heldBack == null) {
                            heldBack = RecyclableArrayList.newInstance();
                        }
                        return;
                    }
                    Decompressor decompressor = this.decompressor;
                    ByteBuf output;
                    try {
                        output = decompressor.takeOutput();
                    } catch (Exception e) {
                        handleDecompressorException(ctx, e);
                        return;
                    }
                    if (!output.isReadable()) {
                        output.release();
                        break;
                    }
                    backpressureGauge.countMessage(output.readableBytes());
                    anyMessageWrittenSinceReadStart = true;
                    demand = false;
                    if (readPending) {
                        readPending = false;
                    }
                    ctx.fireChannelRead(wrapOutputBuffer(output));
                    if (this.decompressor != decompressor) {
                        return;
                    }
                    break;
                case NEED_INPUT:
                    return;
                case COMPLETE:
                    Decompressor completeDecompressor = this.decompressor;
                    this.decompressor = null;
                    try {
                        completeDecompressor.close();
                    } catch (Exception e) {
                        ctx.fireExceptionCaught(e);
                    }
                    fireEndOfOutput(ctx);
                    return;
                default:
                    throw new AssertionError("Unknown status: " + status);
            }
        }
    }

    /**
     * Wrap an output buffer before sending it down the pipeline. This is used for HttpContent.
     */
    protected Object wrapOutputBuffer(ByteBuf output) {
        return output;
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        if (readPending && !isAutoRead(ctx)) {
            // the read cycle won't complete through this handler anymore
            ctx.read();
        }
        reading = false;
        readPending = false;
        demand = false;
        Exception closeFailure = null;
        if (decompressor != null) {
            try {
                decompressor.close();
            } catch (Exception e) {
                closeFailure = e;
            }
            decompressor = null;
        }
        if (heldBack != null) {
            RecyclableArrayList heldBack = this.heldBack;
            this.heldBack = null;
            try {
                for (Object o : heldBack) {
                    ReferenceCountUtil.release(o);
                }
            } finally {
                heldBack.recycle();
            }
        }
        if (closeFailure != null) {
            throw closeFailure;
        }
    }

    @UnstableApi
    public abstract static class Builder {
        BackpressureGauge.Builder backpressureGaugeBuilder = BackpressureGauge.builder();

        public Builder backpressureGaugeBuilder(BackpressureGauge.Builder backpressureGaugeBuilder) {
            this.backpressureGaugeBuilder =
                    ObjectUtil.checkNotNull(backpressureGaugeBuilder, "backpressureGaugeBuilder");
            return this;
        }

        public abstract ChannelDuplexHandler build();
    }
}
