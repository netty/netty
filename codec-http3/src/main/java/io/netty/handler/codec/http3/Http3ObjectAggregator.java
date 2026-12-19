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

package io.netty.handler.codec.http3;

import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.quic.QuicStreamChannel;

/**
 * Aggregates HTTP objects produced by {@link Http3FrameToHttpObjectCodec} on an HTTP/3 request stream.
 * After a terminal rejection is written, an unfinished upload is stopped with {@link Http3ErrorCode#H3_NO_ERROR}.
 * The frame codec finishes the response with FIN.
 */
public final class Http3ObjectAggregator extends HttpObjectAggregator {

    /**
     * Creates a new aggregator for an HTTP/3 request stream.
     *
     * @param maxContentLength the maximum length of the aggregated content in bytes
     */
    public Http3ObjectAggregator(int maxContentLength) {
        super(maxContentLength);
    }

    @Override
    protected void closeAfterResponse(ChannelHandlerContext ctx, ChannelFuture responseWrite,
                                      ChannelFutureListener closeListener) {
        responseWrite.addListener((ChannelFutureListener) future -> {
            if (future.isSuccess() && ctx.channel() instanceof QuicStreamChannel) {
                QuicStreamChannel stream = (QuicStreamChannel) ctx.channel();
                if (stream.isActive() && !stream.isInputShutdown()) {
                    stream.shutdownInput(Http3ErrorCode.H3_NO_ERROR.code())
                            .addListener(stop -> closeListener.operationComplete(future));
                    return;
                }
            }
            closeListener.operationComplete(future);
        });
    }
}
