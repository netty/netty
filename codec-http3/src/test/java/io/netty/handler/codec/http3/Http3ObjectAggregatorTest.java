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

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

final class Http3ObjectAggregatorTest {

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void stopsUploadOnceTerminalResponseIsWritten(boolean unsupportedExpectation) {
        AtomicReference<Runnable> completeResponse = new AtomicReference<Runnable>();
        EmbeddedQuicStreamChannel stream = new EmbeddedQuicStreamChannel(new ChannelOutboundHandlerAdapter() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
                completeResponse.set(() -> ctx.writeAndFlush(msg, promise));
            }
        }, new Http3FrameToHttpObjectCodec(true), new Http3ObjectAggregator(1));
        try {
            Http3Headers request = new DefaultHttp3Headers().method("POST").path("/")
                    .authority("example.com").scheme("https");
            HttpResponseStatus expectedStatus;
            if (unsupportedExpectation) {
                request.set(HttpHeaderNames.EXPECT, "unsupported");
                stream.writeInbound(new DefaultHttp3HeadersFrame(request));
                expectedStatus = HttpResponseStatus.EXPECTATION_FAILED;
            } else {
                stream.writeInbound(new DefaultHttp3HeadersFrame(request));
                stream.writeInbound(new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(new byte[1])));
                assertThat(completeResponse.get()).isNull();
                stream.writeInbound(new DefaultHttp3DataFrame(Unpooled.wrappedBuffer(new byte[1])));
                expectedStatus = HttpResponseStatus.REQUEST_ENTITY_TOO_LARGE;
            }

            assertThat(stream.isActive()).isTrue();
            assertThat(stream.inputShutdownError()).isNull();
            assertThat(stream.outputShutdownError()).isNull();

            Runnable writeResponse = completeResponse.get();
            assertThat(writeResponse).isNotNull();
            writeResponse.run();
            Http3HeadersFrame response = stream.readOutbound();
            assertThat(response).isNotNull();
            assertThat(response.headers().status().toString()).isEqualTo(expectedStatus.codeAsText().toString());
            assertThat(stream.outputShutdownError()).isZero();
            assertThat(stream.inputShutdownError()).isEqualTo(Http3ErrorCode.H3_NO_ERROR.code());
            assertThat(stream.isActive()).isFalse();
        } finally {
            stream.finishAndReleaseAll();
        }
    }
}
