/*
 * Copyright 2012 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License, version
 * 2.0 (the "License"); you may not use this file except in compliance with the
 * License. You may obtain a copy of the License at:
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package io.netty.handler.codec.http.websocketx;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.ChannelOutboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;

import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpRequestDecoder;
import io.netty.handler.codec.http.HttpResponseEncoder;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.CompletionHandler;
import io.netty.util.concurrent.Promise;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.TimeUnit;

import static io.netty.handler.codec.http.HttpResponseStatus.*;
import static io.netty.handler.codec.http.HttpVersion.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class WebSocketServerProtocolHandlerTest {

    private final Queue<FullHttpResponse> responses = new ArrayDeque<FullHttpResponse>();

    @BeforeEach
    public void setUp() {
        responses.clear();
    }

    @Test
    public void testHttpUpgradeRequestFull() throws Exception {
        testHttpUpgradeRequest0(true);
    }

    @Test
    public void testHttpUpgradeRequestNonFull() throws Exception {
        testHttpUpgradeRequest0(false);
    }

    private void testHttpUpgradeRequest0(boolean full) throws Exception {
        EmbeddedChannel ch = createChannel(new MockOutboundHandler());
        ChannelHandlerContext handshakerCtx = ch.pipeline().context(WebSocketServerProtocolHandshakeHandler.class);
        writeUpgradeRequest(ch, full);

        FullHttpResponse response = ch.readOutbound();
        assertEquals(SWITCHING_PROTOCOLS, response.status());
        response.release();
        assertNotNull(WebSocketServerProtocolHandler.getHandshaker(handshakerCtx.channel()));
        assertFalse(ch.finish());
    }

    @Test
    public void testAllowedOriginAccepted() throws Exception {
        EmbeddedChannel ch = createChannel(originConfig("https://other.example.com", "HTTP://Example.com"),
                new MockOutboundHandler());
        writeUpgradeRequest(ch);

        FullHttpResponse response = ch.readOutbound();
        assertEquals(SWITCHING_PROTOCOLS, response.status());
        response.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testNotAllowedOriginRejected() throws Exception {
        EmbeddedChannel ch = createChannel(originConfig("https://other.example.com"), new MockOutboundHandler());
        ChannelHandlerContext handshakerCtx = ch.pipeline().context(WebSocketServerProtocolHandshakeHandler.class);
        writeUpgradeRequest(ch);

        FullHttpResponse response = ch.readOutbound();
        assertEquals(FORBIDDEN, response.status());
        response.release();
        assertNull(WebSocketServerProtocolHandler.getHandshaker(handshakerCtx.channel()));
        assertFalse(ch.isOpen());
        assertFalse(ch.finish());
    }

    @Test
    public void testNotAllowedOriginRejectedNonFull() throws Exception {
        EmbeddedChannel ch = createChannel(originConfig("https://other.example.com"), new MockOutboundHandler());
        FullHttpRequest fullRequest = (FullHttpRequest) WebSocketRequestBuilder.successful();
        HttpRequest request = new DefaultHttpRequest(fullRequest.protocolVersion(), fullRequest.method(),
                fullRequest.uri(), fullRequest.headers().copy());
        fullRequest.release();
        // The channel is closed once the request head was rejected, so the rest of the request is never delivered.
        ch.writeInbound(request);

        FullHttpResponse response = ch.readOutbound();
        assertEquals(FORBIDDEN, response.status());
        response.release();
        assertFalse(ch.isOpen());
        assertFalse(ch.finish());
    }

    @Test
    public void testNotAllowedOriginAmongMultipleHeadersRejected() throws Exception {
        EmbeddedChannel ch = createChannel(originConfig("http://example.com"), new MockOutboundHandler());
        HttpRequest request = WebSocketRequestBuilder.successful();
        request.headers().add(HttpHeaderNames.ORIGIN, "http://evil.example.com");
        ch.writeInbound(request);

        FullHttpResponse response = ch.readOutbound();
        assertEquals(FORBIDDEN, response.status());
        response.release();
        assertFalse(ch.isOpen());
        assertFalse(ch.finish());
    }

    @Test
    public void testNotAllowedSecWebSocketOriginRejected() throws Exception {
        EmbeddedChannel ch = createChannel(originConfig("http://example.com"), new MockOutboundHandler());
        HttpRequest request = WebSocketRequestBuilder.successful();
        request.headers().remove(HttpHeaderNames.ORIGIN);
        request.headers().add(HttpHeaderNames.SEC_WEBSOCKET_ORIGIN, "http://evil.example.com");
        ch.writeInbound(request);

        FullHttpResponse response = ch.readOutbound();
        assertEquals(FORBIDDEN, response.status());
        response.release();
        assertFalse(ch.isOpen());
        assertFalse(ch.finish());
    }

    @Test
    public void testMissingOriginNotRejected() throws Exception {
        EmbeddedChannel ch = createChannel(originConfig("https://other.example.com"), new MockOutboundHandler());
        HttpRequest request = WebSocketRequestBuilder.successful();
        request.headers().remove(HttpHeaderNames.ORIGIN);
        ch.writeInbound(request);

        FullHttpResponse response = ch.readOutbound();
        assertEquals(SWITCHING_PROTOCOLS, response.status());
        response.release();
        assertFalse(ch.finish());
    }

    private static WebSocketServerProtocolConfig originConfig(String... allowedOrigins) {
        return WebSocketServerProtocolConfig.newBuilder()
                .websocketPath("/test")
                .sendCloseFrame(null)
                .allowedOrigins(allowedOrigins)
                .build();
    }

    @Test
    public void testWebSocketServerProtocolHandshakeHandlerReplacedBeforeHandshake() throws Exception {
        EmbeddedChannel ch = createChannel(new MockOutboundHandler());
        ChannelHandlerContext handshakerCtx = ch.pipeline().context(WebSocketServerProtocolHandshakeHandler.class);
        ch.pipeline().addLast(new ChannelInboundHandler() {
            @Override
            public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                if (evt instanceof WebSocketServerProtocolHandler.HandshakeComplete) {
                    // We should have removed the handler already.
                    assertNull(ctx.pipeline().context(WebSocketServerProtocolHandshakeHandler.class));
                }
            }
        });
        writeUpgradeRequest(ch);

        FullHttpResponse response = ch.readOutbound();
        assertEquals(SWITCHING_PROTOCOLS, response.status());
        response.release();
        assertNotNull(WebSocketServerProtocolHandler.getHandshaker(handshakerCtx.channel()));
        assertFalse(ch.finish());
    }

    @Test
    public void testHttpUpgradeRequestInvalidUpgradeHeader() throws Exception {
        EmbeddedChannel ch = createChannel();
        FullHttpRequest httpRequestWithEntity = new WebSocketRequestBuilder().httpVersion(HTTP_1_1)
                .method(HttpMethod.GET)
                .uri("/test")
                .connection("Upgrade")
                .version00()
                .upgrade("BogusSocket")
                .build();

        ch.writeInbound(httpRequestWithEntity);

        FullHttpResponse response = responses.remove();
        assertEquals(BAD_REQUEST, response.status());
        assertEquals("not a WebSocket handshake request: missing upgrade", getResponseMessage(response));
        response.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testHttpUpgradeRequestMissingWSKeyHeader() throws Exception {
        EmbeddedChannel ch = createChannel();
        HttpRequest httpRequest = new WebSocketRequestBuilder().httpVersion(HTTP_1_1)
                .method(HttpMethod.GET)
                .uri("/test")
                .key(null)
                .connection("Upgrade")
                .upgrade(HttpHeaderValues.WEBSOCKET)
                .version13()
                .build();

        ch.writeInbound(httpRequest);

        FullHttpResponse response = responses.remove();
        assertEquals(BAD_REQUEST, response.status());
        assertEquals("not a WebSocket request: missing key", getResponseMessage(response));
        response.release();
        assertFalse(ch.finish());
    }

    @Test
    public void testCreateUTF8Validator() throws Exception {
        WebSocketServerProtocolConfig config = WebSocketServerProtocolConfig.newBuilder()
                .websocketPath("/test")
                .withUTF8Validator(true)
                .build();

        EmbeddedChannel ch = new EmbeddedChannel(
                new WebSocketServerProtocolHandler(config),
                new HttpRequestDecoder(),
                new HttpResponseEncoder(),
                new MockOutboundHandler());
        writeUpgradeRequest(ch);

        FullHttpResponse response = ch.readOutbound();
        assertEquals(SWITCHING_PROTOCOLS, response.status());
        response.release();

        assertNotNull(ch.pipeline().get(Utf8FrameValidator.class));
    }

    @Test
    public void testDoNotCreateUTF8Validator() throws Exception {
        WebSocketServerProtocolConfig config = WebSocketServerProtocolConfig.newBuilder()
                .websocketPath("/test")
                .withUTF8Validator(false)
                .build();

        EmbeddedChannel ch = new EmbeddedChannel(
                new WebSocketServerProtocolHandler(config),
                new HttpRequestDecoder(),
                new HttpResponseEncoder(),
                new MockOutboundHandler());
        writeUpgradeRequest(ch);

        FullHttpResponse response = ch.readOutbound();
        assertEquals(SWITCHING_PROTOCOLS, response.status());
        response.release();

        assertNull(ch.pipeline().get(Utf8FrameValidator.class));
    }

    @Test
    public void testHandleTextFrame() throws Exception {
        CustomTextFrameHandler customTextFrameHandler = new CustomTextFrameHandler();
        EmbeddedChannel ch = createChannel(customTextFrameHandler);
        writeUpgradeRequest(ch);

        FullHttpResponse response = ch.readOutbound();
        assertEquals(SWITCHING_PROTOCOLS, response.status());
        response.release();

        if (ch.pipeline().context(HttpRequestDecoder.class) != null) {
            // Removing the HttpRequestDecoder because we are writing a TextWebSocketFrame and thus
            // decoding is not necessary.
            ch.pipeline().remove(HttpRequestDecoder.class);
        }

        ch.writeInbound(new TextWebSocketFrame("payload"));

        assertEquals("processed: payload", customTextFrameHandler.getContent());
        assertFalse(ch.finish());
    }

    @Test
    public void testCheckWebSocketPathStartWithSlash() throws Exception {
        WebSocketRequestBuilder builder = new WebSocketRequestBuilder().httpVersion(HTTP_1_1)
                .method(HttpMethod.GET)
                .key(HttpHeaderNames.SEC_WEBSOCKET_KEY)
                .connection("Upgrade")
                .upgrade(HttpHeaderValues.WEBSOCKET)
                .version13();

        WebSocketServerProtocolConfig config = WebSocketServerProtocolConfig.newBuilder()
                .websocketPath("/")
                .checkStartsWith(true)
                .build();

        FullHttpResponse response;

        EmbeddedChannel ch = createChannel(config, null);
        ch.writeInbound(builder.uri("/test").build());
        response = ch.readOutbound();
        assertEquals(SWITCHING_PROTOCOLS, response.status());
        response.release();

        ch = createChannel(config, null);
        ch.writeInbound(builder.uri("/?q=v").build());
        response = ch.readOutbound();
        assertEquals(SWITCHING_PROTOCOLS, response.status());
        response.release();

        ch = createChannel(config, null);
        ch.writeInbound(builder.uri("/").build());
        response = ch.readOutbound();
        assertEquals(SWITCHING_PROTOCOLS, response.status());
        response.release();
    }

    @Test
    public void testCheckValidWebSocketPath() throws Exception {
        HttpRequest httpRequest = new WebSocketRequestBuilder().httpVersion(HTTP_1_1)
                .method(HttpMethod.GET)
                .uri("/test")
                .key(HttpHeaderNames.SEC_WEBSOCKET_KEY)
                .connection("Upgrade")
                .upgrade(HttpHeaderValues.WEBSOCKET)
                .version13()
                .build();

        WebSocketServerProtocolConfig config = WebSocketServerProtocolConfig.newBuilder()
                .websocketPath("/test")
                .checkStartsWith(true)
                .build();

        EmbeddedChannel ch = new EmbeddedChannel(
                new WebSocketServerProtocolHandler(config),
                new HttpRequestDecoder(),
                new HttpResponseEncoder(),
                new MockOutboundHandler());
        ch.writeInbound(httpRequest);

        FullHttpResponse response = ch.readOutbound();
        assertEquals(SWITCHING_PROTOCOLS, response.status());
        response.release();
    }

    @Test
    public void testCheckInvalidWebSocketPath() throws Exception {
        HttpRequest httpRequest = new WebSocketRequestBuilder().httpVersion(HTTP_1_1)
                .method(HttpMethod.GET)
                .uri("/testabc")
                .key(HttpHeaderNames.SEC_WEBSOCKET_KEY)
                .connection("Upgrade")
                .upgrade(HttpHeaderValues.WEBSOCKET)
                .version13()
                .build();

        WebSocketServerProtocolConfig config = WebSocketServerProtocolConfig.newBuilder()
                .websocketPath("/test")
                .checkStartsWith(true)
                .build();

        EmbeddedChannel ch = new EmbeddedChannel(
                new WebSocketServerProtocolHandler(config),
                new HttpRequestDecoder(),
                new HttpResponseEncoder(),
                new MockOutboundHandler());
        ch.writeInbound(httpRequest);

        ChannelHandlerContext handshakerCtx = ch.pipeline().context(WebSocketServerProtocolHandshakeHandler.class);
        assertNull(WebSocketServerProtocolHandler.getHandshaker(handshakerCtx.channel()));
    }

    @Test
    public void testExplicitCloseFrameSentWhenServerChannelClosed() throws Exception {
        WebSocketCloseStatus closeStatus = WebSocketCloseStatus.ENDPOINT_UNAVAILABLE;
        EmbeddedChannel client = createClient();
        EmbeddedChannel server = createServer();

        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));
        assertFalse(client.writeInbound(server.<ByteBuf>readOutbound()));

        // When server channel closed with explicit close-frame
        assertTrue(server.writeOutbound(new CloseWebSocketFrame(closeStatus)));
        server.close();

        // Then client receives provided close-frame
        assertTrue(client.writeInbound(server.<ByteBuf>readOutbound()));
        assertFalse(server.isOpen());

        CloseWebSocketFrame closeMessage = client.readInbound();
        assertEquals(closeMessage.statusCode(), closeStatus.code());
        closeMessage.release();

        client.close();
        assertTrue(ReferenceCountUtil.release(client.readOutbound()));
        assertFalse(client.finishAndReleaseAll());
        assertFalse(server.finishAndReleaseAll());
    }

    @Test
    public void testCloseFrameSentWhenServerChannelClosedSilently() throws Exception {
        EmbeddedChannel client = createClient();
        EmbeddedChannel server = createServer();

        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));
        assertFalse(client.writeInbound(server.<ByteBuf>readOutbound()));

        // When server channel closed without explicit close-frame
        server.close();

        // Then client receives NORMAL_CLOSURE close-frame
        assertTrue(client.writeInbound(server.<ByteBuf>readOutbound()));
        assertFalse(server.isOpen());

        CloseWebSocketFrame closeMessage = client.readInbound();
        assertEquals(closeMessage.statusCode(), WebSocketCloseStatus.NORMAL_CLOSURE.code());
        closeMessage.release();

        client.close();
        assertTrue(ReferenceCountUtil.release(client.readOutbound()));
        assertFalse(client.finishAndReleaseAll());
        assertFalse(server.finishAndReleaseAll());
    }

    @Test
    public void testExplicitCloseFrameSentWhenClientChannelClosed() throws Exception {
        WebSocketCloseStatus closeStatus = WebSocketCloseStatus.INVALID_PAYLOAD_DATA;
        EmbeddedChannel client = createClient();
        EmbeddedChannel server = createServer();

        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));
        assertFalse(client.writeInbound(server.<ByteBuf>readOutbound()));

        // When client channel closed with explicit close-frame
        assertTrue(client.writeOutbound(new CloseWebSocketFrame(closeStatus)));
        client.close();

        // Then client receives provided close-frame
        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));
        assertFalse(client.isOpen());
        assertFalse(server.isOpen());

        CloseWebSocketFrame closeMessage = decode(server.<ByteBuf>readOutbound(), CloseWebSocketFrame.class);
        assertEquals(closeMessage.statusCode(), closeStatus.code());
        closeMessage.release();

        assertFalse(client.finishAndReleaseAll());
        assertFalse(server.finishAndReleaseAll());
    }

    @Test
    public void testCloseFrameSentWhenClientChannelClosedSilently() throws Exception {
        EmbeddedChannel client = createClient();
        EmbeddedChannel server = createServer();

        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));
        assertFalse(client.writeInbound(server.<ByteBuf>readOutbound()));

        // When client channel closed without explicit close-frame
        client.close();

        // Then server receives NORMAL_CLOSURE close-frame
        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));
        assertFalse(client.isOpen());
        assertFalse(server.isOpen());

        CloseWebSocketFrame closeMessage = decode(server.<ByteBuf>readOutbound(), CloseWebSocketFrame.class);
        CloseWebSocketFrame expectedFrame = new CloseWebSocketFrame(WebSocketCloseStatus.NORMAL_CLOSURE);
        assertEquals(expectedFrame, closeMessage);
        closeMessage.release();
        expectedFrame.release();

        assertFalse(client.finishAndReleaseAll());
        assertFalse(server.finishAndReleaseAll());
    }

    @Test
    public void testHandshakeResponseNotSeenByHandlersAfterProtocolHandlerFull() throws Exception {
        testHandshakeResponseNotSeenByHandlersAfterProtocolHandler0(true);
    }

    @Test
    public void testHandshakeResponseNotSeenByHandlersAfterProtocolHandlerNonFull() throws Exception {
        testHandshakeResponseNotSeenByHandlersAfterProtocolHandler0(false);
    }

    private void testHandshakeResponseNotSeenByHandlersAfterProtocolHandler0(boolean full) throws Exception {
        final Queue<Object> writtenAfterProtocolHandler = new ArrayDeque<Object>();
        EmbeddedChannel client = createClient();
        final EmbeddedChannel server;
        if (full) {
            server = createServer();
        } else {
            // No HttpObjectAggregator so that the handshake handler receives a plain HttpRequest.
            server = new EmbeddedChannel(
                new HttpServerCodec(),
                new WebSocketServerProtocolHandler(WebSocketServerProtocolConfig.newBuilder()
                    .websocketPath("/test")
                    .dropPongFrames(false)
                    .build()));
        }
        // Added after register() so the recorder really sits behind the WebSocketServerProtocolHandler.
        server.pipeline().addLast(new ChannelOutboundHandler() {
            @Override
            public void write(ChannelHandlerContext ctx, Object msg, CompletionHandler<Void> handler) {
                writtenAfterProtocolHandler.add(msg);
                ctx.write(msg, handler);
            }
        });

        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));
        assertFalse(client.writeInbound(server.<ByteBuf>readOutbound()));

        // The handshake response must not pass through handlers placed after the protocol handler.
        assertTrue(writtenAfterProtocolHandler.isEmpty());

        client.close();
        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));
        assertFalse(client.isOpen());
        assertFalse(server.isOpen());

        CloseWebSocketFrame closeMessage = decode(server.<ByteBuf>readOutbound(), CloseWebSocketFrame.class);
        assertEquals(closeMessage.statusCode(), WebSocketCloseStatus.NORMAL_CLOSURE.code());
        closeMessage.release();

        assertFalse(client.finishAndReleaseAll());
        assertFalse(server.finishAndReleaseAll());
    }

    @Test
    public void testForceCloseTimeoutAppliedToInboundCloseFrame() throws Exception {
        final long forceCloseTimeoutMillis = 100;
        final Queue<Promise<Void>> stalledWrites = new ArrayDeque<Promise<Void>>();
        EmbeddedChannel client = createClient();
        EmbeddedChannel server = createStallingServer(forceCloseTimeoutMillis, stalledWrites);

        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));
        assertFalse(client.writeInbound(server.<ByteBuf>readOutbound()));

        // The peer initiates the close handshake.
        assertTrue(client.writeOutbound(new CloseWebSocketFrame(WebSocketCloseStatus.NORMAL_CLOSURE)));
        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));

        // The server's echo write is stalled, simulating a peer that stopped draining its socket
        // receive buffer. The channel must not stay open indefinitely waiting on that write.
        assertEquals(1, stalledWrites.size());
        assertTrue(server.isOpen());

        server.advanceTimeBy(forceCloseTimeoutMillis * 2, TimeUnit.MILLISECONDS);
        server.runScheduledPendingTasks();

        assertFalse(server.isOpen());

        client.close();
        assertFalse(client.finishAndReleaseAll());
        assertFalse(server.finishAndReleaseAll());
    }

    @Test
    public void testSimultaneousCloseDoesNotLeakOriginalPromise() throws Exception {
        // The application initiates an outbound close (e.g. via ctx.close()) while the peer's own CLOSE
        // frame is concurrently in flight. Both paths call closeSent(): the second call must not silently
        // overwrite (and orphan) the promise the first call already armed a deadline for.
        final long forceCloseTimeoutMillis = 100;
        final Queue<Promise<Void>> stalledWrites = new ArrayDeque<Promise<Void>>();
        EmbeddedChannel client = createClient();
        EmbeddedChannel server = createStallingServer(forceCloseTimeoutMillis, stalledWrites);

        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));
        assertFalse(client.writeInbound(server.<ByteBuf>readOutbound()));

        // The application decides to close first.
        ChannelHandlerContext serverCtx = server.pipeline().context(WebSocketServerProtocolHandler.class);
        Promise<Void> applicationClosePromise = serverCtx.newPromise();
        ((WebSocketServerProtocolHandler) serverCtx.handler()).close(serverCtx, applicationClosePromise);

        // Before that echo completes, the peer's own CLOSE frame arrives too.
        assertTrue(client.writeOutbound(new CloseWebSocketFrame(WebSocketCloseStatus.NORMAL_CLOSURE)));
        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));

        // We already sent a close frame, so no second close frame must be written in response to the peer's
        // one. A single deadline governs the close handshake.
        assertEquals(1, stalledWrites.size());
        assertTrue(server.isOpen());

        server.advanceTimeBy(forceCloseTimeoutMillis * 2, TimeUnit.MILLISECONDS);
        server.runScheduledPendingTasks();

        assertFalse(server.isOpen());
        // The application's own close promise is not left hanging forever.
        assertTrue(applicationClosePromise.isDone());

        client.close();
        assertFalse(client.finishAndReleaseAll());
        assertFalse(server.finishAndReleaseAll());
    }

    @Test
    public void testServerInitiatedCloseHandshakeWithInboundCloseFrame() throws Exception {
        // Reproducer from https://github.com/netty/netty/issues/17776
        EmbeddedChannel channel = new EmbeddedChannel(
                new HttpServerCodec(), new HttpObjectAggregator(65536), new WebSocketServerProtocolHandler("/ws"));

        FullHttpRequest request = new DefaultFullHttpRequest(HTTP_1_1, HttpMethod.GET, "/ws");
        request.headers()
                .set(HttpHeaderNames.HOST, "localhost")
                .set(HttpHeaderNames.UPGRADE, HttpHeaderValues.WEBSOCKET)
                .set(HttpHeaderNames.CONNECTION, HttpHeaderValues.UPGRADE)
                .set(HttpHeaderNames.SEC_WEBSOCKET_KEY, "dGhlIHNhbXBsZSBub25jZQ==")
                .set(HttpHeaderNames.SEC_WEBSOCKET_VERSION, "13");
        assertFalse(channel.writeInbound(request));
        ReferenceCountUtil.release(channel.readOutbound());

        assertTrue(channel.writeOutbound(new CloseWebSocketFrame(WebSocketCloseStatus.NORMAL_CLOSURE)));
        ReferenceCountUtil.release(channel.readOutbound());
        assertTrue(channel.isOpen());

        // The "client" responds with a close frame, which must not try to reuse the already completed
        // closeSent promise but just close the connection.
        assertFalse(channel.writeInbound(new CloseWebSocketFrame(WebSocketCloseStatus.NORMAL_CLOSURE)));
        assertFalse(channel.isOpen());
        assertNull(channel.readOutbound());

        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testServerInitiatedCloseHandshake() throws Exception {
        EmbeddedChannel client = createClient();
        EmbeddedChannel server = createServer();

        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));
        assertFalse(client.writeInbound(server.<ByteBuf>readOutbound()));

        // The server initiates the close handshake.
        assertTrue(server.writeOutbound(new CloseWebSocketFrame(WebSocketCloseStatus.NORMAL_CLOSURE)));
        CloseWebSocketFrame closeMessage = decode(server.<ByteBuf>readOutbound(), CloseWebSocketFrame.class);
        assertEquals(WebSocketCloseStatus.NORMAL_CLOSURE.code(), closeMessage.statusCode());
        closeMessage.release();
        assertTrue(server.isOpen());

        // The peer responds with its own close frame, which must complete the handshake by closing the
        // connection without sending another close frame.
        assertTrue(client.writeOutbound(new CloseWebSocketFrame(WebSocketCloseStatus.NORMAL_CLOSURE)));
        assertFalse(server.writeInbound(client.<ByteBuf>readOutbound()));
        assertFalse(server.isOpen());
        assertNull(server.readOutbound());

        client.close();
        assertFalse(client.finishAndReleaseAll());
        assertFalse(server.finishAndReleaseAll());
    }

    private static EmbeddedChannel createStallingServer(
            long forceCloseTimeoutMillis, final Queue<Promise<Void>> stalledWrites) throws Exception {
        WebSocketServerProtocolConfig serverConfig = WebSocketServerProtocolConfig.newBuilder()
                .websocketPath("/test")
                .dropPongFrames(false)
                .forceCloseTimeoutMillis(forceCloseTimeoutMillis)
                .build();
        EmbeddedChannel ch = new EmbeddedChannel(false, false,
                new ChannelOutboundHandler() {
                    private boolean handshakeResponseSent;

                    @Override
                    public void write(ChannelHandlerContext ctx, Object msg, CompletionHandler<Void> handler) {
                        if (msg instanceof ByteBuf && handshakeResponseSent) {
                            // Simulate a peer that stopped draining its socket receive buffer: the
                            // close-frame echo write never completes on its own.
                            ReferenceCountUtil.release(msg);
                            stalledWrites.add((Promise<Void>) handler);
                            return;
                        }
                        handshakeResponseSent = true;
                        ctx.write(msg, handler);
                    }
                },
                new HttpServerCodec(),
                new HttpObjectAggregator(8192),
                new WebSocketServerProtocolHandler(serverConfig));
        ch.register();
        // The force close deadline must only elapse via advanceTimeBy(), never because of wall clock time.
        ch.freezeTime();
        return ch;
    }

    private EmbeddedChannel createClient(ChannelHandler... handlers) throws Exception {
        WebSocketClientProtocolConfig clientConfig = WebSocketClientProtocolConfig.newBuilder()
            .webSocketUri("http://test/test")
            .dropPongFrames(false)
            .handleCloseFrames(false)
            .build();
        EmbeddedChannel ch = new EmbeddedChannel(false, false,
            new HttpClientCodec(),
            new HttpObjectAggregator(8192),
            new WebSocketClientProtocolHandler(clientConfig)
        );
        ch.pipeline().addLast(handlers);
        ch.register();
        return ch;
    }

    private EmbeddedChannel createServer(ChannelHandler... handlers) throws Exception {
        WebSocketServerProtocolConfig serverConfig = WebSocketServerProtocolConfig.newBuilder()
            .websocketPath("/test")
            .dropPongFrames(false)
            .build();
        EmbeddedChannel ch = new EmbeddedChannel(false, false,
            new HttpServerCodec(),
            new HttpObjectAggregator(8192),
            new WebSocketServerProtocolHandler(serverConfig)
        );
        ch.pipeline().addLast(handlers);
        ch.register();
        return ch;
    }

    @SuppressWarnings("SameParameterValue")
    private <T> T decode(ByteBuf input, Class<T> clazz) throws Exception {
        EmbeddedChannel ch = new EmbeddedChannel(new WebSocket13FrameDecoder(true, false, 65536, true));
        assertTrue(ch.writeInbound(input));
        Object decoded = ch.readInbound();
        assertNotNull(decoded);
        assertFalse(ch.finish());
        return clazz.cast(decoded);
    }

    private EmbeddedChannel createChannel() {
        return createChannel(null);
    }

    private EmbeddedChannel createChannel(ChannelHandler handler) {
        WebSocketServerProtocolConfig serverConfig = WebSocketServerProtocolConfig.newBuilder()
            .websocketPath("/test")
            .sendCloseFrame(null)
            .build();
        return createChannel(serverConfig, handler);
    }

    private EmbeddedChannel createChannel(WebSocketServerProtocolConfig serverConfig, ChannelHandler handler) {
        return new EmbeddedChannel(
                new WebSocketServerProtocolHandler(serverConfig),
                new HttpRequestDecoder(),
                new HttpResponseEncoder(),
                new MockOutboundHandler(),
                handler);
    }

    private static void writeUpgradeRequest(EmbeddedChannel ch) throws Exception {
        writeUpgradeRequest(ch, true);
    }

    private static void writeUpgradeRequest(EmbeddedChannel ch, boolean full) throws Exception {
        HttpRequest request = WebSocketRequestBuilder.successful();
        if (full) {
            ch.writeInbound(request);
        } else {
            if (request instanceof FullHttpRequest) {
                FullHttpRequest fullHttpRequest = (FullHttpRequest) request;
                HttpRequest req = new DefaultHttpRequest(fullHttpRequest.protocolVersion(), fullHttpRequest.method(),
                        fullHttpRequest.uri(), fullHttpRequest.headers().copy());
                ch.writeInbound(req);
                ch.writeInbound(new DefaultHttpContent(fullHttpRequest.content().copy()));
                ch.writeInbound(LastHttpContent.EMPTY_LAST_CONTENT);
                fullHttpRequest.release();
            } else {
                ch.writeInbound(request);
            }
        }
    }

    private static String getResponseMessage(FullHttpResponse response) {
        return response.content().toString(CharsetUtil.UTF_8);
    }

    private class MockOutboundHandler implements ChannelOutboundHandler {

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, CompletionHandler<Void> handler) {
            responses.add((FullHttpResponse) msg);
            handler.success(null);
        }

        @Override
        public void flush(ChannelHandlerContext ctx) {
        }
    }

    private static class CustomTextFrameHandler implements ChannelInboundHandler {
        private String content;

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            assertNull(content);
            content = "processed: " + ((TextWebSocketFrame) msg).text();
            ReferenceCountUtil.release(msg);
        }

        String getContent() {
            return content;
        }
    }
}
