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
package io.netty.handler.codec.http;

/**
 * Thrown when more requests on an HTTP/1.1 connection are waiting for a response than allowed, usually because the peer
 * pipelines requests without waiting for the responses to its earlier ones.
 * <p>
 * {@link HttpServerCodec} and {@link HttpContentEncoder} throw this while decoding, so there it reaches the
 * {@link io.netty.channel.ChannelPipeline} as the {@linkplain Throwable#getCause() cause} of a
 * {@link io.netty.handler.codec.DecoderException}.
 * {@link io.netty.handler.codec.http.websocketx.extensions.WebSocketServerExtensionHandler} throws it directly.
 */
public final class HttpPipelineDepthExceededException extends IllegalStateException {
    private static final long serialVersionUID = 4129870365218840973L;

    /**
     * Creates a new instance.
     *
     * @param maxPipelineDepth the maximum number of pipelined requests that was exceeded
     */
    public HttpPipelineDepthExceededException(int maxPipelineDepth) {
        super("maxPipelineDepth exceeded: " + maxPipelineDepth);
    }
}
