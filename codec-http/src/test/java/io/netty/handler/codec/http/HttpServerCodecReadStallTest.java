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

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.flow.FlowControlHandler;
import io.netty.util.NetUtil;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class HttpServerCodecReadStallTest {

    private static final int BODY_SIZE = 1024 * 1024;
    private static final int CHUNK_SIZE = 16 * 1024;

    @Test
    public void testOneReadPerEchoedChunkReadsWholeBody() throws Exception {
        final AtomicLong receivedBytes = new AtomicLong();
        final CountDownLatch bodyReceived = new CountDownLatch(1);
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        Channel server = null;
        Channel client = null;
        try {
            server = new ServerBootstrap()
                    .group(group)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new HttpServerCodec());
                            ch.pipeline().addLast(new FlowControlHandler());
                            ch.pipeline().addLast(new EchoBodyHandler(receivedBytes, bodyReceived));
                        }
                    })
                    .bind(NetUtil.LOCALHOST, 0).sync().channel();

            client = new Bootstrap()
                    .group(group)
                    .channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new HttpClientCodec());
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                    ReferenceCountUtil.release(msg);
                                }
                            });
                        }
                    })
                    .connect(server.localAddress()).sync().channel();

            HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.PUT, "/");
            HttpUtil.setContentLength(request, BODY_SIZE);
            client.writeAndFlush(request);
            for (int sent = 0; sent < BODY_SIZE; sent += CHUNK_SIZE) {
                client.writeAndFlush(new DefaultHttpContent(Unpooled.wrappedBuffer(new byte[CHUNK_SIZE])));
            }
            client.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);

            assertTrue(bodyReceived.await(10, SECONDS),
                    "server stopped reading after " + receivedBytes.get() + " of " + BODY_SIZE + " bytes");
        } finally {
            if (client != null) {
                client.close().syncUninterruptibly();
            }
            if (server != null) {
                server.close().syncUninterruptibly();
            }
            group.shutdownGracefully(0, 0, SECONDS).syncUninterruptibly();
        }
    }

    /**
     * Turns auto-read off on the request and then reads one message at a time, asking for the next one only once
     * the previous one has been echoed back to the client.
     */
    private static final class EchoBodyHandler extends ChannelInboundHandlerAdapter {
        private final AtomicLong receivedBytes;
        private final CountDownLatch bodyReceived;

        EchoBodyHandler(AtomicLong receivedBytes, CountDownLatch bodyReceived) {
            this.receivedBytes = receivedBytes;
            this.bodyReceived = bodyReceived;
        }

        @Override
        public void channelRead(final ChannelHandlerContext ctx, Object msg) {
            ChannelFuture echoed;
            if (msg instanceof HttpRequest) {
                ctx.channel().config().setAutoRead(false);
                HttpResponse response = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
                HttpUtil.setTransferEncodingChunked(response, true);
                echoed = ctx.writeAndFlush(response);
            } else {
                HttpContent content = (HttpContent) msg;
                if (receivedBytes.addAndGet(content.content().readableBytes()) >= BODY_SIZE) {
                    bodyReceived.countDown();
                }
                echoed = ctx.writeAndFlush(content);
            }
            echoed.addListener(future -> ctx.read());
        }
    }
}
