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

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

public class Http2ObjectAggregatorTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testTerminalRejectionStopsOnlyItsRequestStream(boolean expectContinue) {
        EmbeddedChannel server = new EmbeddedChannel(Http2FrameCodecBuilder.forServer().build(),
                new Http2MultiplexHandler(new ChannelInitializer<Http2StreamChannel>() {
                    @Override
                    protected void initChannel(Http2StreamChannel ch) {
                        ch.pipeline().addLast(new Http2StreamFrameToHttpObjectCodec(true),
                                new Http2ObjectAggregator(4), new SimpleChannelInboundHandler<FullHttpRequest>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
                                ctx.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                                        HttpResponseStatus.OK));
                            }
                        });
                    }
                }));
        EmbeddedChannel client = new EmbeddedChannel(Http2FrameCodecBuilder.forClient().build(),
                new Http2MultiplexHandler(new ChannelInboundHandlerAdapter()));
        try {
            transfer(client, server);
            transfer(server, client);
            transfer(client, server);

            ReceivedFrames rejected = new ReceivedFrames();
            Http2StreamChannel upload = new Http2StreamChannelBootstrap(client).handler(rejected)
                    .open().syncUninterruptibly().getNow();
            ReceivedFrames siblingResponse = new ReceivedFrames();
            Http2StreamChannel sibling = new Http2StreamChannelBootstrap(client).handler(siblingResponse)
                    .open().syncUninterruptibly().getNow();

            sibling.writeAndFlush(new DefaultHttp2HeadersFrame(requestHeaders("GET"))).syncUninterruptibly();
            Http2Headers request = requestHeaders("POST");
            if (expectContinue) {
                request.set(HttpHeaderNames.EXPECT, HttpHeaderValues.CONTINUE);
                request.setInt(HttpHeaderNames.CONTENT_LENGTH, 5);
            }
            upload.writeAndFlush(new DefaultHttp2HeadersFrame(request)).syncUninterruptibly();
            if (!expectContinue) {
                // The client crosses the limit without ending its side of the stream.
                upload.writeAndFlush(new DefaultHttp2DataFrame(Unpooled.wrappedBuffer(new byte[5])))
                        .syncUninterruptibly();
            }

            transfer(client, server);
            transfer(server, client);
            assertThat(rejected.frames).hasSize(2);
            assertThat(rejected.frames.get(0)).isInstanceOfSatisfying(Http2HeadersFrame.class, headers -> {
                assertThat(headers.headers().status().toString()).isEqualTo("413");
                assertThat(headers.isEndStream()).isTrue();
            });
            assertThat(rejected.frames.get(1)).isInstanceOfSatisfying(Http2ResetFrame.class, reset ->
                    assertThat(reset.errorCode()).isEqualTo(Http2Error.NO_ERROR.code()));
            assertThat(upload.closeFuture().isSuccess()).isTrue();

            sibling.writeAndFlush(new DefaultHttp2DataFrame(true)).syncUninterruptibly();
            transfer(client, server);
            transfer(server, client);
            assertThat(siblingResponse.frames).hasSize(1);
            assertThat(siblingResponse.frames.get(0)).isInstanceOfSatisfying(Http2HeadersFrame.class, headers -> {
                assertThat(headers.headers().status().toString()).isEqualTo("200");
                assertThat(headers.isEndStream()).isTrue();
            });
        } finally {
            client.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }

    private static Http2Headers requestHeaders(String method) {
        return new DefaultHttp2Headers().method(method).scheme("http").authority("localhost").path("/");
    }

    private static void transfer(EmbeddedChannel source, EmbeddedChannel destination) {
        Object message;
        while ((message = source.readOutbound()) != null) {
            destination.writeInbound(message);
        }
    }

    private static final class ReceivedFrames extends SimpleChannelInboundHandler<Http2HeadersFrame> {
        final List<Http2StreamFrame> frames = new ArrayList<Http2StreamFrame>();

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Http2HeadersFrame headers) {
            frames.add(headers);
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
            if (event instanceof Http2ResetFrame) {
                frames.add((Http2ResetFrame) event);
            } else {
                super.userEventTriggered(ctx, event);
            }
        }
    }
}
