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
package io.netty.handler.codec.http2;

import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpObjectAggregator;

/**
 * Aggregates HTTP objects after {@link Http2StreamFrameToHttpObjectCodec} on a server request stream.
 * When a terminal rejection finishes the response while the request is still arriving, sends
 * {@code RST_STREAM(NO_ERROR)} as specified by RFC 9113 section 8.1.
 */
public final class Http2ObjectAggregator extends HttpObjectAggregator {

    /**
     * Creates a server stream aggregator.
     *
     * @param maxContentLength the maximum length of the aggregated request content
     */
    public Http2ObjectAggregator(final int maxContentLength) {
        super(maxContentLength);
    }

    @Override
    protected void closeAfterResponse(ChannelHandlerContext ctx, ChannelFuture responseWrite,
                                      ChannelFutureListener closeListener) {
        responseWrite.addListener((ChannelFutureListener) completed -> {
            if (completed.isSuccess() && ctx.channel() instanceof Http2StreamChannel && ctx.channel().isActive()
                    && ((Http2StreamChannel) ctx.channel()).stream().state() == Http2Stream.State.HALF_CLOSED_LOCAL) {
                // A successful reset closes the stream through the HTTP/2 connection's normal state transition.
                ctx.writeAndFlush(new DefaultHttp2ResetFrame(Http2Error.NO_ERROR))
                        .addListener((ChannelFutureListener) reset -> {
                            if (!reset.isSuccess() && ctx.channel().isOpen()) {
                                closeListener.operationComplete(completed);
                            }
                        });
            } else {
                closeListener.operationComplete(completed);
            }
        });
    }
}
