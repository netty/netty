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
import io.netty.util.internal.UnstableApi;

import java.util.ArrayDeque;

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

    /**
     * Input messages (and framing messages and events) that wait for output that is held back by backpressure.
     * {@code null} while no output is held back.
     */
    private ArrayDeque<Object> heldBack;

    /**
     * The held back messages that are being replayed, so that {@link #handlerRemoved} can forward the rest.
     */
    private ArrayDeque<Object> replaying;

    private boolean reading;

    private boolean readPending;

    private boolean discardRemainingContent;

    private boolean anyMessageWrittenSinceReadStart;

    /**
     * {@code true} if downstream asked for a read and no message was forwarded since.
     */
    private boolean demand;

    private final BackpressureGauge backpressureGauge;

    protected AbstractBackpressureDecompressionHandler(Builder builder) {
        this.backpressureGauge = builder.backpressureGaugeBuilder.build();
        this.backpressureGauge.relieveBackpressure();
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

        if (msg instanceof HeldEvent) {
            ctx.fireUserEventTriggered(((HeldEvent) msg).event);
        } else if (msg instanceof HeldFramingMessage) {
            fireFramingMessage(ctx, ((HeldFramingMessage) msg).message);
        } else {
            channelRead0(ctx, msg);
        }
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
     * Start decompressing a message. If a previous message is still being decompressed, its decompressor is closed.
     *
     * @param builder The decompression format
     */
    protected final void beginDecompression(
            ChannelHandlerContext ctx, Decompressor.AbstractDecompressorBuilder builder) {
        Decompressor previous = this.decompressor;
        this.decompressor = null;
        if (previous != null) {
            try {
                previous.close();
            } catch (Exception e) {
                ctx.fireExceptionCaught(e);
            }
        }
        // Don't relieve backpressure here: several messages in one read cycle share the budget of that read.
        decompressor = builder.build(ctx.alloc());
        discardRemainingContent = false;
        anyMessageWrittenSinceReadStart = true;
    }

    /**
     * Send a framing message downstream, i.e. {@link BackpressureGauge#countNonByteMessage()}. You can also use this
     * to send byte messages when processing non-compressed input. If output is held back by backpressure, the message
     * is held back as well, so that it does not overtake that output.
     */
    protected final void fireFramingMessage(ChannelHandlerContext ctx, Object msg) {
        if (heldBack != null) {
            heldBack.add(new HeldFramingMessage(msg));
            return;
        }
        backpressureGauge.countNonByteMessage();
        anyMessageWrittenSinceReadStart = true;
        demand = false;
        readPending = false;
        ctx.fireChannelRead(msg);
    }

    /**
     * Send a user event downstream. If output is held back by backpressure, the event is held back as well, so that it
     * does not overtake that output.
     */
    protected final void fireUserEventInOrder(ChannelHandlerContext ctx, Object evt) {
        if (heldBack != null) {
            heldBack.add(new HeldEvent(evt));
        } else {
            ctx.fireUserEventTriggered(evt);
        }
    }

    @Override
    public final void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
        while (completeReadCycle(ctx)) {
            // fulfillDemandOutsideRead forwarded more output, which needs another channelReadComplete
        }
    }

    /**
     * @return {@code true} if output was forwarded outside a read cycle, and the read cycle needs to be completed
     * again. This is to avoid recursion
     */
    private boolean completeReadCycle(ChannelHandlerContext ctx) throws Exception {
        if (!reading) {
            // No channelRead in this read cycle (e.g. upstream consumed a TLS handshake record), so nothing was
            // forwarded either.
            anyMessageWrittenSinceReadStart = false;
        }
        if (!anyMessageWrittenSinceReadStart) {
            // we didn't forward any messages, so we need to ask upstream for more
            reading = false;
            boolean readPending = this.readPending;
            this.readPending = false;
            if (readPending) {
                demand = true;
                backpressureGauge.relieveBackpressure();
            }
            if (heldBack != null) {
                // The input of this read cycle is queued behind output that downstream did not ask for yet. Don't
                // read more input, but serve a pending read from the held back output.
                return demand && fulfillDemandOutsideRead(ctx);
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
            return false;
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
                return false;
            }
        }
        return fulfillDemandOutsideRead(ctx);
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

        ArrayDeque<Object> queue = this.heldBack;
        if (queue == null) {
            ctx.read();
            return false;
        }

        reading = true;
        anyMessageWrittenSinceReadStart = false;
        forwardOutput(ctx);
        if (ctx.isRemoved()) {
            // handlerRemoved forwarded the held back messages. Still complete the read cycle of the forwarded output.
            return anyMessageWrittenSinceReadStart;
        }
        Decompressor.Status status = decompressor == null ? null : decompressorStatus(ctx);
        if (ctx.isRemoved()) {
            return anyMessageWrittenSinceReadStart;
        }
        if (status != Decompressor.Status.NEED_OUTPUT) {
            // The held back output is forwarded, replay the held back input.
            this.heldBack = null;
            replaying = queue;
            try {
                Object msg;
                while ((msg = queue.poll()) != null) {
                    try {
                        channelRead(ctx, msg);
                    } catch (Throwable t) {
                        // Report the failure and keep going, like separate channelRead calls would.
                        ctx.fireExceptionCaught(t);
                    }
                    if (ctx.isRemoved()) {
                        // handlerRemoved forwarded the rest
                        break;
                    }
                    if (this.heldBack != null) {
                        // The output is held back again. Keep the rest of the queue, in front of anything that was
                        // added since.
                        if (!queue.isEmpty()) {
                            queue.addAll(this.heldBack);
                            this.heldBack = queue;
                        }
                        break;
                    }
                }
            } finally {
                replaying = null;
            }
        }
        if (anyMessageWrittenSinceReadStart) {
            return true; // channelReadComplete(ctx)
        }
        // Nothing was forwarded, e.g. because the held back output turned out to be empty. Downstream still waits for
        // a message, so read more input unless the output is held back again.
        reading = false;
        if (this.heldBack == null && !ctx.isRemoved()) {
            ctx.read();
        }
        return false;
    }

    /**
     * @return {@code true} while in a read cycle, i.e. between a {@link #channelRead} and the following
     * {@link #channelReadComplete}
     */
    final boolean isReading() {
        return reading;
    }

    @SuppressWarnings("BooleanMethodIsAlwaysInverted")
    private static boolean isAutoRead(ChannelHandlerContext ctx) {
        return ctx.channel().config().isAutoRead();
    }

    private boolean downstreamMessageLimitExceeded(ChannelHandlerContext ctx) {
        return backpressureGauge.backpressureLimitExceeded() && !isAutoRead(ctx);
    }

    @Override
    public final void read(ChannelHandlerContext ctx) throws Exception {
        if (decompressor == null) {
            // A message that starts with this read gets the budget of this read.
            backpressureGauge.relieveBackpressure();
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
     * Pass the end of the input to {@link #channelRead0} as {@code endOfInputMessage}, when the input ended without
     * downstream asking for the remaining output, e.g. because the channel became inactive. The output that downstream
     * did not ask for yet is forwarded up to the limit of one more read, or up to {@code maxMessages} messages
     * regardless of their size if that is not negative. Check whether the decompression finished afterwards, and if
     * not, {@link #abortDecompression abort it}.
     */
    protected final void channelReadEndOfInputWithFinalRead(
            ChannelHandlerContext ctx, Object endOfInputMessage, int maxMessages) throws Exception {
        if (reading) {
            channelReadComplete(ctx);
        }
        if (maxMessages < 0) {
            backpressureGauge.relieveBackpressure();
        } else {
            backpressureGauge.relieveBackpressure(maxMessages, Long.MAX_VALUE);
        }
        if (heldBack != null) {
            heldBack.add(endOfInputMessage);
            if (fulfillDemandOutsideRead(ctx)) {
                channelReadComplete(ctx);
            }
        } else {
            channelRead(ctx, endOfInputMessage);
            channelReadComplete(ctx);
        }
    }

    /**
     * Stop decompressing the current message: close the decompressor, release the held back messages, and report the
     * failure downstream, followed by {@link #fireEndOfOutput}. Does nothing if no message is being decompressed.
     */
    protected final void abortDecompression(ChannelHandlerContext ctx, Exception cause) {
        if (decompressor == null) {
            return;
        }
        ArrayDeque<Object> heldBack = this.heldBack;
        this.heldBack = null;
        handleDecompressorException(ctx, cause);
        if (heldBack != null) {
            Object msg;
            while ((msg = heldBack.poll()) != null) {
                if (msg instanceof HeldEvent) {
                    ctx.fireUserEventTriggered(((HeldEvent) msg).event);
                } else if (msg instanceof HeldFramingMessage) {
                    ReferenceCountUtil.release(((HeldFramingMessage) msg).message);
                } else {
                    ReferenceCountUtil.release(msg);
                }
            }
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
                            heldBack = new ArrayDeque<>();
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
                    readPending = false;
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

    /**
     * Forward a held back input message when this handler is removed, like {@code ByteToMessageDecoder} forwards its
     * buffered input. Subclasses can override this to translate or drop their own messages.
     */
    protected void forwardHeldMessageOnRemoval(ChannelHandlerContext ctx, Object msg) {
        ctx.fireChannelRead(msg);
    }

    @Override
    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
        // the read cycle won't complete through this handler anymore
        boolean read = (readPending || demand) && !isAutoRead(ctx);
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
        ArrayDeque<Object> replaying = this.replaying;
        ArrayDeque<Object> heldBack = this.heldBack;
        this.replaying = null;
        this.heldBack = null;
        try {
            boolean forwarded = forwardHeldMessagesOnRemoval(ctx, replaying);
            forwarded |= forwardHeldMessagesOnRemoval(ctx, heldBack);
            if (forwarded) {
                ctx.fireChannelReadComplete();
            }
        } finally {
            if (read) {
                ctx.read();
            }
        }
        if (closeFailure != null) {
            throw closeFailure;
        }
    }

    private boolean forwardHeldMessagesOnRemoval(ChannelHandlerContext ctx, ArrayDeque<Object> queue) {
        if (queue == null || queue.isEmpty()) {
            return false;
        }
        try {
            Object msg;
            while ((msg = queue.poll()) != null) {
                if (msg instanceof HeldEvent) {
                    ctx.fireUserEventTriggered(((HeldEvent) msg).event);
                } else if (msg instanceof HeldFramingMessage) {
                    ctx.fireChannelRead(((HeldFramingMessage) msg).message);
                } else {
                    forwardHeldMessageOnRemoval(ctx, msg);
                }
            }
        } finally {
            Object msg;
            while ((msg = queue.poll()) != null) {
                ReferenceCountUtil.release(msg instanceof HeldFramingMessage ?
                        ((HeldFramingMessage) msg).message : msg);
            }
        }
        return true;
    }

    private static final class HeldEvent {
        final Object event;

        HeldEvent(Object event) {
            this.event = event;
        }
    }

    private static final class HeldFramingMessage {
        final Object message;

        HeldFramingMessage(Object message) {
            this.message = message;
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
