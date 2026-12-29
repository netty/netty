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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class Http2FlowControlViolationTest {
    private final Http2FrameWriter writer = new DefaultHttp2FrameWriter();
    private EmbeddedChannel peer;
    private ChannelHandlerContext peerCtx;
    private Http2FrameCodec codec;
    private EmbeddedChannel channel;
    private Throwable error;

    @AfterEach
    public void tearDown() throws Exception {
        channel.finishAndReleaseAll();
        peer.finishAndReleaseAll();
    }

    /**
     * A stream that exceeds its own window must fail with FLOW_CONTROL_ERROR without giving back connection window
     * for bytes that other streams have not consumed yet.
     */
    @Test
    public void streamWindowViolationMustNotReturnBytesOfOtherStreams() throws Exception {
        setUp(new Http2Settings().initialWindowSize(5000));
        writeHeaders(3);
        writeHeaders(5);
        writeHeaders(7);
        writeData(5, 4000);
        writeData(7, 4900);
        writeData(3, 5001);
        deliver();

        assertThat(channel.isActive()).isTrue();
        assertThat(connectionUnconsumedBytes()).isEqualTo(4000 + 4900 + 5001);
        assertThat(error).isInstanceOf(Http2FrameStreamException.class);
        assertThat(((Http2FrameStreamException) error).error()).isEqualTo(Http2Error.FLOW_CONTROL_ERROR);

        // Closing the stream returns the bytes of the frame that exceeded the window, and only those.
        codec.connection().stream(3).close();
        assertThat(connectionUnconsumedBytes()).isEqualTo(4000 + 4900);
    }

    /**
     * Exceeding the connection window must stay a connection error, even if the stream has no unconsumed bytes.
     */
    @Test
    public void connectionWindowViolationMustBeConnectionError() throws Exception {
        setUp(new Http2Settings());
        writeHeaders(3);
        writeHeaders(5);
        writeData(3, Http2CodecUtil.DEFAULT_WINDOW_SIZE);
        writeData(5, 1);
        deliver();

        assertThat(error).isInstanceOf(Http2Exception.class);
        assertThat(error).isNotInstanceOf(Http2Exception.StreamException.class);
        assertThat(((Http2Exception) error).error()).isEqualTo(Http2Error.FLOW_CONTROL_ERROR);
        assertThat(channel.isActive()).isFalse();
    }

    private void setUp(Http2Settings settings) throws Exception {
        peer = new EmbeddedChannel(new ChannelInboundHandler() { });
        peerCtx = peer.pipeline().firstContext();
        codec = Http2FrameCodecBuilder.forServer().initialSettings(settings).build();
        channel = new EmbeddedChannel(codec, new ChannelInboundHandler() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                // Never returns any bytes to the flow controller.
                ReferenceCountUtil.release(msg);
            }

            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                error = cause;
            }
        });
        channel.writeInbound(Http2CodecUtil.connectionPrefaceBuf());
        writer.writeSettings(peerCtx, new Http2Settings(), peerCtx.newPromise());
        writer.writeSettingsAck(peerCtx, peerCtx.newPromise());
    }

    private void writeHeaders(int streamId) {
        Http2Headers headers = new DefaultHttp2Headers().method("POST").scheme("https").authority("a").path("/");
        writer.writeHeaders(peerCtx, streamId, headers, 0, false, peerCtx.newPromise());
    }

    private void writeData(int streamId, int length) {
        writer.writeData(peerCtx, streamId, Unpooled.wrappedBuffer(new byte[length]), 0, false, peerCtx.newPromise());
    }

    private void deliver() throws Exception {
        peer.flush();
        for (ByteBuf buf = peer.readOutbound(); buf != null; buf = peer.readOutbound()) {
            channel.writeInbound(buf);
        }
    }

    private int connectionUnconsumedBytes() {
        return codec.connection().local().flowController().unconsumedBytes(codec.connection().connectionStream());
    }
}
