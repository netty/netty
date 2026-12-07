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
package io.netty.handler.ssl;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.flush.FlushConsolidationHandler;
import io.netty.handler.ssl.util.CachedSelfSignedCertificate;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import io.netty.util.ReferenceCountUtil;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLEngineResult.Status;
import javax.net.ssl.SSLException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies that {@link SslHandler} bounds the TLS control output (for example the reply to a TLS 1.3 KeyUpdate that
 * requests an update) that is pending in the transport, as the remote peer decides how much of it we have to produce.
 */
public class SslHandlerControlOutputTest {

    private static final int APPLICATION_DATA = 23;
    private static final int REQUEST_LENGTH = 21;
    private static final int REPLY_LENGTH = 22;

    @Test
    @Timeout(30)
    public void testConnectionIsClosedWhileControlOutputIsPending() throws Exception {
        final Peer peer = new Peer();
        try {
            peer.writes.hold = true;
            int sent = 0;
            Throwable failure = null;
            // The peer keeps asking for a reply and never reads any of them.
            while (failure == null && sent < 100000) {
                try {
                    peer.server.writeInbound(peer.newRequests(1));
                    sent++;
                } catch (Throwable cause) {
                    failure = cause;
                }
            }
            // A peer that reads what we send can't have more than the high water mark pending, so there must be
            // plenty of room for requests, but not for an unbounded number of them.
            assertThat(sent).isGreaterThan(100).isLessThan(2000);
            assertThat(failure).isInstanceOf(DecoderException.class).hasCauseInstanceOf(SSLException.class);
            assertThat(peer.server.isOpen()).isFalse();
            // The last request was not processed, as we noticed that we have to close when we got it.
            assertThat(peer.writes.replies).isEqualTo(sent);

            // We must not keep the buffer for a whole record allocated for each of the replies.
            assertThat(peer.writes.maxCapacity).isEqualTo(REPLY_LENGTH);
            assertThat(peer.handler.handshakeFuture().isSuccess()).isTrue();
        } finally {
            peer.close();
        }
    }

    @Test
    @Timeout(30)
    public void testManyRequestsInOneReadCloseTheConnection() throws Exception {
        final Peer peer = new Peer();
        try {
            peer.writes.hold = true;
            assertThatThrownBy(new ThrowingCallable() {
                @Override
                public void call() throws Throwable {
                    peer.server.writeInbound(peer.newRequests(5000));
                }
            })
                    .isInstanceOf(DecoderException.class).hasCauseInstanceOf(SSLException.class);
            // Only a part of the requests were processed.
            assertThat(peer.writes.replies).isGreaterThan(100).isLessThan(2000);
            assertThat(peer.server.isOpen()).isFalse();
        } finally {
            peer.close();
        }
    }

    @Test
    @Timeout(30)
    public void testPendingControlOutputDoesNotRetainWholeRecordBuffers() throws Exception {
        final Peer peer = new Peer();
        try {
            peer.writes.hold = true;
            // Far less than what makes us close, so only the size of what is retained for each reply matters.
            peer.server.writeInbound(peer.newRequests(10));
            assertThat(peer.writes.replies).isEqualTo(10);
            // We allocate room for a whole record to wrap into, but must not keep it for a tiny reply.
            assertThat(peer.writes.maxCapacity).isEqualTo(REPLY_LENGTH);
        } finally {
            peer.close();
        }
    }

    @Test
    @Timeout(30)
    public void testWrittenControlOutputIsNotCountedAnymore() throws Exception {
        final Peer peer = new Peer();
        try {
            // Each of the rounds is less than what we accept, but all of them together are not.
            for (int round = 0; round < 10; round++) {
                peer.writes.hold = true;
                for (int i = 0; i < 200; i++) {
                    peer.server.writeInbound(peer.newRequests(1));
                }
                // The peer starts to read again, which completes all the writes.
                peer.writes.release();
            }
            assertThat(peer.writes.replies).isEqualTo(2000);
            assertThat(peer.server.isOpen()).isTrue();
        } finally {
            peer.close();
        }
    }

    @Test
    @Timeout(30)
    public void testUnflushedControlOutputIsFlushedBeforeClosing() throws Exception {
        final Peer peer = new Peer();
        try {
            // The transport writes what we flush, but nothing was flushed until we are done with reading.
            peer.server.writeInbound(peer.newRequests(5000));
            assertThat(peer.writes.replies).isEqualTo(5000);
            assertThat(peer.server.isOpen()).isTrue();
        } finally {
            peer.close();
        }
    }

    @Test
    @Timeout(30)
    public void testManyRequestsWhileWritingIsFine() throws Exception {
        final Peer peer = new Peer();
        try {
            for (int i = 0; i < 10000; i++) {
                peer.server.writeInbound(peer.newRequests(1));
                peer.server.releaseOutbound();
            }
            assertThat(peer.writes.replies).isEqualTo(10000);
            assertThat(peer.server.isOpen()).isTrue();
        } finally {
            peer.close();
        }
    }

    @Test
    @Timeout(30)
    public void testConsolidatedFlushesDoNotCloseTheConnection() throws Exception {
        final Peer peer = new Peer(true);
        try {
            // The transport only writes when the flush is not consolidated anymore, which is when we are done with
            // reading, so more than the limit is pending while we read, but the peer reads everything.
            for (int round = 0; round < 5; round++) {
                peer.server.writeInbound(peer.newRequests(400));
            }
            assertThat(peer.writes.replies).isEqualTo(2000);
            assertThat(peer.server.isOpen()).isTrue();
        } finally {
            peer.close();
        }
    }

    @Test
    @Timeout(30)
    public void testLowHighWaterMarkDoesNotCloseTheConnection() throws Exception {
        final Peer peer = new Peer();
        try {
            peer.server.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1, 2));
            peer.writes.hold = true;
            // The write buffer high water mark is way lower than what a peer that reads may have pending.
            peer.server.writeInbound(peer.newRequests(50));
            assertThat(peer.writes.replies).isEqualTo(50);
            assertThat(peer.server.isOpen()).isTrue();
        } finally {
            peer.close();
        }
    }

    @Test
    @Timeout(30)
    public void testHugeHighWaterMarkStillCloseTheConnection() throws Exception {
        final Peer peer = new Peer();
        try {
            peer.server.config().setWriteBufferWaterMark(new WriteBufferWaterMark(1, Integer.MAX_VALUE));
            peer.writes.hold = true;
            peer.engine.repliesPerRequest = 200000;
            assertThatThrownBy(new ThrowingCallable() {
                @Override
                public void call() throws Throwable {
                    peer.server.writeInbound(peer.newRequests(1));
                }
            })
                    .isInstanceOf(DecoderException.class).hasCauseInstanceOf(SSLException.class);
            assertThat(peer.writes.replies).isGreaterThan(1000).isLessThan(100000);
            assertThat(peer.server.isOpen()).isFalse();
        } finally {
            peer.close();
        }
    }

    @Test
    @Timeout(30)
    public void testManyRepliesToOneRecordCloseTheConnection() throws Exception {
        final Peer peer = new Peer();
        try {
            peer.writes.hold = true;
            // The engine answers a single record with many replies, and we are not asked for anything else.
            peer.engine.repliesPerRequest = 5000;
            assertThatThrownBy(new ThrowingCallable() {
                @Override
                public void call() throws Throwable {
                    peer.server.writeInbound(peer.newRequests(1));
                }
            })
                    .isInstanceOf(DecoderException.class).hasCauseInstanceOf(SSLException.class);
            assertThat(peer.writes.replies).isGreaterThan(100).isLessThan(2000);
            assertThat(peer.server.isOpen()).isFalse();
        } finally {
            peer.close();
        }
    }

    @Test
    @Timeout(30)
    public void testRealKeyUpdateRequestsCloseTheConnection() throws Exception {
        assumeTrue(SslProvider.isTlsv13Supported(SslProvider.JDK));
        SelfSignedCertificate cert = CachedSelfSignedCertificate.getCachedCertificate();
        SslContext serverCtx = SslContextBuilder.forServer(cert.key(), cert.cert())
                .protocols(SslProtocols.TLS_v1_3).sslProvider(SslProvider.JDK).build();
        SslContext clientCtx = SslContextBuilder.forClient().protocols(SslProtocols.TLS_v1_3)
                .trustManager(InsecureTrustManagerFactory.INSTANCE).sslProvider(SslProvider.JDK).build();
        EmbeddedChannel server = new EmbeddedChannel();
        EmbeddedChannel client = new EmbeddedChannel();
        WriteHoldingHandler writes = new WriteHoldingHandler();
        SslHandler serverHandler = serverCtx.newHandler(server.alloc());
        SslHandler clientHandler = clientCtx.newHandler(client.alloc());
        try {
            server.pipeline().addLast(writes);
            server.pipeline().addLast(serverHandler);
            client.pipeline().addLast(clientHandler);
            for (int i = 0; i < 50 && !(serverHandler.handshakeFuture().isDone()
                    && clientHandler.handshakeFuture().isDone()); i++) {
                shuttle(client, server);
                shuttle(server, client);
            }
            assertTrue(serverHandler.handshakeFuture().isSuccess());
            assertTrue(clientHandler.handshakeFuture().isSuccess());

            // The client keeps asking for a KeyUpdate and never reads what the server answers.
            writes.hold = true;
            int requests = 0;
            while (server.isOpen() && requests < 100000) {
                clientHandler.engine().beginHandshake();
                client.flush();
                try {
                    shuttle(client, server);
                } catch (DecoderException expected) {
                    assertThat(expected).hasCauseInstanceOf(SSLException.class);
                }
                requests++;
            }
            assertThat(server.isOpen()).isFalse();
            assertThat(requests).isGreaterThan(100).isLessThan(2000);
        } finally {
            writes.discard();
            client.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }

    private static void shuttle(EmbeddedChannel from, EmbeddedChannel to) {
        ByteBuf buf;
        while ((buf = from.readOutbound()) != null) {
            to.writeInbound(buf);
        }
    }

    private static final class Peer {
        final EmbeddedChannel server = new EmbeddedChannel();
        final EmbeddedChannel client = new EmbeddedChannel();
        final WriteHoldingHandler writes = new WriteHoldingHandler();
        final KeyUpdateSimulatingEngine engine;
        final SslHandler handler;

        Peer() throws Exception {
            this(false);
        }

        Peer(boolean consolidateFlushes) throws Exception {
            SelfSignedCertificate cert = CachedSelfSignedCertificate.getCachedCertificate();
            SslContext serverCtx = SslContextBuilder.forServer(cert.key(), cert.cert())
                    .sslProvider(SslProvider.JDK).build();
            SslContext clientCtx = SslContextBuilder.forClient()
                    .trustManager(InsecureTrustManagerFactory.INSTANCE).sslProvider(SslProvider.JDK).build();
            engine = new KeyUpdateSimulatingEngine(serverCtx.newEngine(server.alloc()));
            SslHandler serverHandler = handler = new SslHandler(engine);
            SslHandler clientHandler = clientCtx.newHandler(client.alloc());
            if (consolidateFlushes) {
                server.pipeline().addLast(new FlushConsolidationHandler());
            }
            server.pipeline().addLast(writes);
            server.pipeline().addLast(serverHandler);
            client.pipeline().addLast(clientHandler);

            for (int i = 0; i < 50 && !(serverHandler.handshakeFuture().isDone()
                    && clientHandler.handshakeFuture().isDone()); i++) {
                ByteBuf buf;
                while ((buf = client.readOutbound()) != null) {
                    server.writeInbound(buf);
                }
                while ((buf = server.readOutbound()) != null) {
                    client.writeInbound(buf);
                }
            }
            assertTrue(serverHandler.handshakeFuture().isSuccess());
            assertTrue(clientHandler.handshakeFuture().isSuccess());
            // From now on the engine behaves like it receives a KeyUpdate for every record.
            engine.simulate = true;
            writes.simulating = true;
        }

        /**
         * Records that make the engine ask for a wrap.
         */
        ByteBuf newRequests(int count) {
            ByteBuf buf = server.alloc().buffer((5 + REQUEST_LENGTH) * count);
            for (int i = 0; i < count; i++) {
                buf.writeByte(APPLICATION_DATA).writeShort(0x0303).writeShort(REQUEST_LENGTH);
                buf.writeZero(REQUEST_LENGTH);
            }
            return buf;
        }

        public void close() {
            writes.discard();
            client.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }

    /**
     * Holds back all writes while {@link #hold} is set, like a transport that does not write anything, which keeps
     * the promises of the writes incomplete.
     */
    private static final class WriteHoldingHandler extends ChannelOutboundHandlerAdapter {
        private ChannelHandlerContext ctx;
        private final List<Object> heldMessages = new ArrayList<Object>();
        private final List<ChannelPromise> heldPromises = new ArrayList<ChannelPromise>();
        volatile boolean simulating;
        boolean hold;
        int replies;
        int maxCapacity;

        @Override
        public void handlerAdded(ChannelHandlerContext ctx) {
            this.ctx = ctx;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            ByteBuf buf = (ByteBuf) msg;
            // Only count the replies, not for example the alert we send when we close the connection.
            if (simulating && buf.readableBytes() == REPLY_LENGTH) {
                replies++;
                maxCapacity = Math.max(maxCapacity, buf.capacity());
            }
            if (hold) {
                heldMessages.add(msg);
                heldPromises.add(promise);
            } else {
                ctx.write(msg, promise);
            }
        }

        @Override
        public void flush(ChannelHandlerContext ctx) {
            if (!hold) {
                ctx.flush();
            }
        }

        /**
         * Stops to hold back writes, and writes what we held back until now and flushes it, which completes the
         * promises.
         */
        void release() {
            hold = false;
            List<Object> messages = new ArrayList<Object>(heldMessages);
            List<ChannelPromise> promises = new ArrayList<ChannelPromise>(heldPromises);
            heldMessages.clear();
            heldPromises.clear();
            for (int i = 0; i < messages.size(); i++) {
                ctx.write(messages.get(i), promises.get(i));
            }
            ctx.flush();
            ((EmbeddedChannel) ctx.channel()).releaseOutbound();
        }

        void discard() {
            for (int i = 0; i < heldMessages.size(); i++) {
                ReferenceCountUtil.release(heldMessages.get(i));
                heldPromises.get(i).tryFailure(new ClosedChannelException());
            }
            heldMessages.clear();
            heldPromises.clear();
        }
    }

    /**
     * An {@link SSLEngine} that, once {@link #simulate} is set, behaves as if every record it gets is a KeyUpdate:
     * It consumes it and wants to wrap the reply.
     */
    private static final class KeyUpdateSimulatingEngine extends JdkSslEngine {
        volatile boolean simulate;
        /**
         * The number of replies the engine wants to wrap for each record it gets.
         */
        volatile int repliesPerRequest = 1;
        private int pendingReplies;

        KeyUpdateSimulatingEngine(SSLEngine engine) {
            super(engine);
        }

        @Override
        public HandshakeStatus getHandshakeStatus() {
            if (simulate) {
                return pendingReplies > 0 ? HandshakeStatus.NEED_WRAP : HandshakeStatus.NOT_HANDSHAKING;
            }
            return super.getHandshakeStatus();
        }

        @Override
        public SSLEngineResult wrap(ByteBuffer src, ByteBuffer dst) throws SSLException {
            return wrap(new ByteBuffer[] { src }, 0, 1, dst);
        }

        @Override
        public SSLEngineResult wrap(ByteBuffer[] srcs, ByteBuffer dst) throws SSLException {
            return wrap(srcs, 0, srcs.length, dst);
        }

        @Override
        public SSLEngineResult wrap(ByteBuffer[] srcs, int offset, int length, ByteBuffer dst) throws SSLException {
            if (!simulate) {
                return super.wrap(srcs, offset, length, dst);
            }
            if (pendingReplies == 0) {
                return new SSLEngineResult(Status.OK, HandshakeStatus.NOT_HANDSHAKING, 0, 0);
            }
            pendingReplies--;
            // Like for a real reply we only know how much we produce when we are asked to, and the buffer is bigger.
            dst.put((byte) APPLICATION_DATA).putShort((short) 0x0303).putShort((short) (REPLY_LENGTH - 5));
            dst.put(new byte[REPLY_LENGTH - 5]);
            return new SSLEngineResult(Status.OK,
                    pendingReplies > 0 ? HandshakeStatus.NEED_WRAP : HandshakeStatus.NOT_HANDSHAKING, 0, REPLY_LENGTH);
        }

        @Override
        public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer dst) throws SSLException {
            return unwrap(src, new ByteBuffer[] { dst }, 0, 1);
        }

        @Override
        public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts) throws SSLException {
            return unwrap(src, dsts, 0, dsts.length);
        }

        @Override
        public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts, int offset, int length)
                throws SSLException {
            if (!simulate) {
                return super.unwrap(src, dsts, offset, length);
            }
            int consumed = src.remaining();
            src.position(src.limit());
            pendingReplies += repliesPerRequest;
            return new SSLEngineResult(Status.OK, HandshakeStatus.NEED_WRAP, consumed, 0);
        }
    }
}
