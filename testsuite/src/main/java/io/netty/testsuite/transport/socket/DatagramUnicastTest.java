/*
 * Copyright 2012 The Netty Project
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
package io.netty.testsuite.transport.socket;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufHolder;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.DatagramPacket;
import io.netty.util.CharsetUtil;
import io.netty.util.NetUtil;
import io.netty.util.internal.EmptyArrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.Timeout;
import org.opentest4j.TestAbortedException;

import java.net.BindException;
import java.net.DatagramSocket;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.channels.NotYetConnectedException;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assumptions.assumeThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public abstract class DatagramUnicastTest extends AbstractDatagramTest {

    private static final byte[] BAD_PREFIX = "BAD-PREFIX-".getBytes(StandardCharsets.UTF_8);
    private static final byte[] EXPECTED = "EXPECTED-direct-reader-index".getBytes(StandardCharsets.UTF_8);
    private static final byte[] BYTES = {0, 1, 2, 3};
    protected enum WrapType {
        NONE, DUP, SLICE, READ_ONLY
    }

    @Test
    public void testSimpleSendDirectByteBuf(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSimpleSendDirectByteBuf(bootstrap, bootstrap2);
            }
        });
    }

    public void testSimpleSendDirectByteBuf(Bootstrap sb, Bootstrap cb) throws Throwable {
        testSimpleSend(sb, cb, Unpooled.directBuffer().writeBytes(BYTES), true, BYTES, 1);
        testSimpleSend(sb, cb, Unpooled.directBuffer().writeBytes(BYTES), true, BYTES, 4);
    }

    @Test
    public void testSimpleSendHeapByteBuf(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSimpleSendHeapByteBuf(bootstrap, bootstrap2);
            }
        });
    }

    public void testSimpleSendHeapByteBuf(Bootstrap sb, Bootstrap cb) throws Throwable {
        testSimpleSend(sb, cb, Unpooled.buffer().writeBytes(BYTES), true, BYTES, 1);
        testSimpleSend(sb, cb, Unpooled.buffer().writeBytes(BYTES), true, BYTES, 4);
    }

    @Test
    public void testSimpleSendCompositeDirectByteBuf(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSimpleSendCompositeDirectByteBuf(bootstrap, bootstrap2);
            }
        });
    }

    public void testSimpleSendCompositeDirectByteBuf(Bootstrap sb, Bootstrap cb) throws Throwable {
        CompositeByteBuf buf = Unpooled.compositeBuffer();
        buf.addComponent(true, Unpooled.directBuffer().writeBytes(BYTES, 0, 2));
        buf.addComponent(true, Unpooled.directBuffer().writeBytes(BYTES, 2, 2));
        testSimpleSend(sb, cb, buf, true, BYTES, 1);

        CompositeByteBuf buf2 = Unpooled.compositeBuffer();
        buf2.addComponent(true, Unpooled.directBuffer().writeBytes(BYTES, 0, 2));
        buf2.addComponent(true, Unpooled.directBuffer().writeBytes(BYTES, 2, 2));
        testSimpleSend(sb, cb, buf2, true, BYTES, 4);
    }

    @Test
    public void testSimpleSendCompositeHeapByteBuf(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSimpleSendCompositeHeapByteBuf(bootstrap, bootstrap2);
            }
        });
    }

    public void testSimpleSendCompositeHeapByteBuf(Bootstrap sb, Bootstrap cb) throws Throwable {
        CompositeByteBuf buf = Unpooled.compositeBuffer();
        buf.addComponent(true, Unpooled.buffer().writeBytes(BYTES, 0, 2));
        buf.addComponent(true, Unpooled.buffer().writeBytes(BYTES, 2, 2));
        testSimpleSend(sb, cb, buf, true, BYTES, 1);

        CompositeByteBuf buf2 = Unpooled.compositeBuffer();
        buf2.addComponent(true, Unpooled.buffer().writeBytes(BYTES, 0, 2));
        buf2.addComponent(true, Unpooled.buffer().writeBytes(BYTES, 2, 2));
        testSimpleSend(sb, cb, buf2, true, BYTES, 4);
    }

    @Test
    public void testSimpleSendCompositeMixedByteBuf(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSimpleSendCompositeMixedByteBuf(bootstrap, bootstrap2);
            }
        });
    }

    public void testSimpleSendCompositeMixedByteBuf(Bootstrap sb, Bootstrap cb) throws Throwable {
        CompositeByteBuf buf = Unpooled.compositeBuffer();
        buf.addComponent(true, Unpooled.directBuffer().writeBytes(BYTES, 0, 2));
        buf.addComponent(true, Unpooled.buffer().writeBytes(BYTES, 2, 2));
        testSimpleSend(sb, cb, buf, true, BYTES, 1);

        CompositeByteBuf buf2 = Unpooled.compositeBuffer();
        buf2.addComponent(true, Unpooled.directBuffer().writeBytes(BYTES, 0, 2));
        buf2.addComponent(true, Unpooled.buffer().writeBytes(BYTES, 2, 2));
        testSimpleSend(sb, cb, buf2, true, BYTES, 4);
    }

    @Test
    public void testSimpleSendWithoutBind(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSimpleSendWithoutBind(bootstrap, bootstrap2);
            }
        });
    }

    public void testSimpleSendWithoutBind(Bootstrap sb, Bootstrap cb) throws Throwable {
        testSimpleSend(sb, cb, Unpooled.directBuffer().writeBytes(BYTES), false, BYTES, 1);
        testSimpleSend(sb, cb, Unpooled.directBuffer().writeBytes(BYTES), false, BYTES, 4);
    }

    private void testSimpleSend(Bootstrap sb, Bootstrap cb, ByteBuf buf, boolean bindClient,
                                final byte[] bytes, int count) throws Throwable {
        try {
            for (WrapType type: WrapType.values()) {
                testSimpleSend0(sb, cb, buf.retain(), bindClient, bytes, count, type);
            }
        } finally {
            assertTrue(buf.release());
        }
    }

    @Test
    public void testSimpleSendWithConnect(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSimpleSendWithConnect(bootstrap, bootstrap2);
            }
        });
    }

    public void testSimpleSendWithConnect(Bootstrap sb, Bootstrap cb) throws Throwable {
        testSimpleSendWithConnect(sb, cb, Unpooled.directBuffer().writeBytes(BYTES), BYTES, 1);
        testSimpleSendWithConnect(sb, cb, Unpooled.directBuffer().writeBytes(BYTES), BYTES, 4);
    }

    @Test
    public void testReceiveEmptyDatagrams(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testReceiveEmptyDatagrams(bootstrap, bootstrap2);
            }
        });
    }

    public void testReceiveEmptyDatagrams(Bootstrap sb, Bootstrap cb) throws Throwable {
        final Semaphore semaphore = new Semaphore(0);
        Channel server = sb.handler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel ch) throws Exception {
                ch.pipeline().addLast(new SimpleChannelInboundHandler<DatagramPacket>() {
                    @Override
                    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) throws Exception {
                        semaphore.release();
                    }
                });
            }
        }).bind(newSocketAddress()).sync().channel();

        try {
            SocketAddress address = server.localAddress();
            DatagramSocket client;
            try {
                client = new DatagramSocket(newSocketAddress());
            } catch (IllegalArgumentException e) {
                assumeThat(e.getMessage()).doesNotContainIgnoringCase("unsupported address type");
                throw e;
            }
            try {
                SocketAddress sendAddress = address instanceof InetSocketAddress ?
                        convertAnyAddress((InetSocketAddress) address) : address;
                for (int i = 0; i < 100; i++) {
                    try {
                        client.send(new java.net.DatagramPacket(EmptyArrays.EMPTY_BYTES, 0, sendAddress));
                    } catch (BindException e) {
                        throw new TestAbortedException("JDK sockets do not support binding to these addresses.", e);
                    }
                    semaphore.acquire();
                }
            } finally {
                client.close();
            }
        } finally {
            closeChannel(server);
        }
    }

    @Test
    public void testSendEmptyDatagramsInOneFlush(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSendEmptyDatagramsInOneFlush(bootstrap, bootstrap2);
            }
        });
    }

    public void testSendEmptyDatagramsInOneFlush(Bootstrap sb, Bootstrap cb) throws Throwable {
        final String[] sent = { "A", "", "B", "", "C" };
        final List<String> received = new ArrayList<String>();
        // A trailing datagram, sent in its own flush, so that a duplicate of the batch would arrive first.
        final CountDownLatch latch = new CountDownLatch(sent.length + 1);
        Channel sc = null;
        Channel cc = null;
        try {
            sc = sb.handler(new SimpleChannelInboundHandler<ByteBufHolder>() {
                @Override
                protected void channelRead0(ChannelHandlerContext ctx, ByteBufHolder msg) {
                    synchronized (received) {
                        received.add(msg.content().toString(CharsetUtil.US_ASCII));
                    }
                    latch.countDown();
                }
            }).bind(newSocketAddress()).sync().channel();
            cc = cb.handler(new ChannelInboundHandlerAdapter()).bind(newSocketAddress()).sync().channel();

            SocketAddress localAddr = sc.localAddress();
            SocketAddress addr = localAddr instanceof InetSocketAddress ?
                    convertAnyAddress((InetSocketAddress) localAddr) : localAddr;
            final Channel client = cc;
            final SocketAddress remote = addr;
            final List<ChannelFuture> futures = new ArrayList<ChannelFuture>(sent.length);
            // Queue all datagrams before the flush so that they are written as one batch.
            cc.eventLoop().submit(new Runnable() {
                @Override
                public void run() {
                    for (String s : sent) {
                        ByteBuf buf = Unpooled.copiedBuffer(s, CharsetUtil.US_ASCII);
                        futures.add(write(client, buf, remote, WrapType.NONE));
                        // write() retained the buffer
                        buf.release();
                    }
                    client.flush();
                }
            }).sync();
            for (ChannelFuture future : futures) {
                future.sync();
            }
            ByteBuf end = Unpooled.copiedBuffer("END", CharsetUtil.US_ASCII);
            ChannelFuture endFuture = write(cc, end, addr, WrapType.NONE);
            end.release();
            cc.flush();
            endFuture.sync();

            // Each datagram must arrive exactly once, empty ones included.
            assertTrue(latch.await(10, TimeUnit.SECONDS), "received " + received);
            List<String> expected = new ArrayList<String>(Arrays.asList(sent));
            expected.add("END");
            synchronized (received) {
                assertEquals(expected, received);
            }
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    public void testReadInChannelRead(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testReadInChannelRead(bootstrap, bootstrap2);
            }
        });
    }

    public void testReadInChannelRead(Bootstrap sb, Bootstrap cb) throws Throwable {
        final Semaphore received = new Semaphore(0);
        Channel sc = null;
        Channel cc = null;
        try {
            sb.option(ChannelOption.AUTO_READ, false);
            sc = sb.handler(new SimpleChannelInboundHandler<ByteBufHolder>() {
                @Override
                protected void channelRead0(ChannelHandlerContext ctx, ByteBufHolder msg) {
                    received.release();
                    ctx.read();
                }
            }).bind(newSocketAddress()).sync().channel();
            cc = cb.handler(new ChannelInboundHandlerAdapter()).bind(newSocketAddress()).sync().channel();

            SocketAddress localAddr = sc.localAddress();
            SocketAddress addr = localAddr instanceof InetSocketAddress ?
                    convertAnyAddress((InetSocketAddress) localAddr) : localAddr;

            // Only the first read is requested here, all others are requested in channelRead(...).
            sc.read();
            for (int i = 0; i < 3; i++) {
                ByteBuf buf = Unpooled.copiedBuffer("A", CharsetUtil.US_ASCII);
                ChannelFuture future = write(cc, buf, addr, WrapType.NONE);
                buf.release();
                cc.flush();
                future.sync();
                assertTrue(received.tryAcquire(10, TimeUnit.SECONDS), "datagram " + i + " was not received");
            }
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    public void testEmptyDatagramStartsReadLoop(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testEmptyDatagramStartsReadLoop(bootstrap, bootstrap2);
            }
        });
    }

    public void testEmptyDatagramStartsReadLoop(Bootstrap sb, Bootstrap cb) throws Throwable {
        final String[] sent = { "A", "", "B", "", "C" };
        final List<String> received = new ArrayList<String>();
        final CountDownLatch firstReadComplete = new CountDownLatch(1);
        final CountDownLatch latch = new CountDownLatch(sent.length);
        Channel sc = null;
        Channel cc = null;
        try {
            sc = sb.handler(new SimpleChannelInboundHandler<ByteBufHolder>() {
                @Override
                protected void channelRead0(ChannelHandlerContext ctx, ByteBufHolder msg) {
                    synchronized (received) {
                        received.add(msg.content().toString(CharsetUtil.US_ASCII));
                    }
                    latch.countDown();
                }

                @Override
                public void channelReadComplete(ChannelHandlerContext ctx) {
                    firstReadComplete.countDown();
                }
            }).bind(newSocketAddress()).sync().channel();
            cc = cb.handler(new ChannelInboundHandlerAdapter()).bind(newSocketAddress()).sync().channel();

            SocketAddress localAddr = sc.localAddress();
            SocketAddress addr = localAddr instanceof InetSocketAddress ?
                    convertAnyAddress((InetSocketAddress) localAddr) : localAddr;

            ByteBuf first = Unpooled.copiedBuffer(sent[0], CharsetUtil.US_ASCII);
            ChannelFuture firstFuture = write(cc, first, addr, WrapType.NONE);
            first.release();
            cc.flush();
            firstFuture.sync();
            // Wait until the first read loop has completed so that the next one starts with the empty datagram.
            assertTrue(firstReadComplete.await(10, TimeUnit.SECONDS), "received " + received);

            for (int i = 1; i < sent.length; i++) {
                ByteBuf buf = Unpooled.copiedBuffer(sent[i], CharsetUtil.US_ASCII);
                write(cc, buf, addr, WrapType.NONE);
                buf.release();
            }
            cc.flush();

            // A read loop that starts with an empty datagram must not stop before all datagrams are read.
            assertTrue(latch.await(10, TimeUnit.SECONDS), "received " + received);
            synchronized (received) {
                assertEquals(Arrays.asList(sent), received);
            }
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    public void testCloseInChannelReadStopsReading(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testCloseInChannelReadStopsReading(bootstrap, bootstrap2);
            }
        });
    }

    public void testCloseInChannelReadStopsReading(Bootstrap sb, Bootstrap cb) throws Throwable {
        final List<Object> events = new ArrayList<Object>();
        Channel sc = null;
        Channel cc = null;
        try {
            sc = sb.handler(new SimpleChannelInboundHandler<ByteBufHolder>() {
                @Override
                protected void channelRead0(ChannelHandlerContext ctx, ByteBufHolder msg) {
                    synchronized (events) {
                        events.add(msg.content().toString(CharsetUtil.US_ASCII));
                    }
                    ctx.close();
                }

                @Override
                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                    synchronized (events) {
                        events.add(cause);
                    }
                }
            }).bind(newSocketAddress()).sync().channel();
            cc = cb.handler(new ChannelInboundHandlerAdapter()).bind(newSocketAddress()).sync().channel();

            SocketAddress localAddr = sc.localAddress();
            SocketAddress addr = localAddr instanceof InetSocketAddress ?
                    convertAnyAddress((InetSocketAddress) localAddr) : localAddr;

            ByteBuf buf = Unpooled.copiedBuffer("A", CharsetUtil.US_ASCII);
            ChannelFuture future = write(cc, buf, addr, WrapType.NONE);
            buf.release();
            cc.flush();
            future.sync();

            assertTrue(sc.closeFuture().await(10, TimeUnit.SECONDS));
            // The channel is closed from within the read loop, so wait until the loop is done.
            sc.eventLoop().submit(() -> { }).sync();

            // There must be no attempt to read from the closed channel, which would fail with an exception.
            synchronized (events) {
                assertEquals(Collections.<Object>singletonList("A"), events);
            }
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @Test
    public void testSendToUnresolvableAddress(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap bootstrap, Bootstrap bootstrap2) throws Throwable {
                testSendToUnresolvableAddress(bootstrap, bootstrap2);
            }
        });
    }

    public void testSendToUnresolvableAddress(Bootstrap sb, Bootstrap cb) throws Throwable {
        SocketAddress serverAddress = newSocketAddress();
        if (!(serverAddress instanceof InetSocketAddress)) {
            return;
        }
        Channel sc = sb.handler(new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel ch) throws Exception {
                ch.pipeline().addLast(new SimpleChannelInboundHandler<DatagramPacket>() {
                    @Override
                    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
                        // Just drop
                    }
                });
            }
        }).bind(serverAddress).sync().channel();

        Channel cc = cb.option(ChannelOption.DATAGRAM_CHANNEL_ACTIVE_ON_REGISTRATION, true).
                handler(new ChannelInboundHandlerAdapter()).register().sync().channel();
        try {
            InetSocketAddress goodHost = convertAnyAddress((InetSocketAddress) sc.localAddress());
            InetSocketAddress unresolvedHost = new InetSocketAddress("NOT_A_REAL_ADDRESS", goodHost.getPort());

            assertFalse(goodHost.isUnresolved());
            assertTrue(unresolvedHost.isUnresolved());

            String message = "hello world!";
            cc.writeAndFlush(new DatagramPacket(Unpooled.copiedBuffer(message, CharsetUtil.US_ASCII), goodHost)).sync();
            assertInstanceOf(UnresolvedAddressException.class, cc.writeAndFlush(new DatagramPacket(
                    Unpooled.copiedBuffer(message, CharsetUtil.US_ASCII), unresolvedHost)).await().cause());

            // DatagramChannel should still be open after sending to unresolved address
            assertTrue(cc.isOpen());

            // DatagramChannel should still be able to send messages outbound
            cc.writeAndFlush(new DatagramPacket(Unpooled.copiedBuffer(message, CharsetUtil.US_ASCII), goodHost)).sync();
            assertInstanceOf(UnresolvedAddressException.class, cc.writeAndFlush(new DatagramPacket(
                    Unpooled.copiedBuffer(message, CharsetUtil.US_ASCII), unresolvedHost)).await().cause());
            assertTrue(cc.isOpen());
        } finally {
            closeChannel(cc);
            closeChannel(sc);
        }
    }

    @SuppressWarnings("deprecation")
    private void testSimpleSend0(Bootstrap sb, Bootstrap cb, ByteBuf buf, boolean bindClient,
                                final byte[] bytes, int count, WrapType wrapType)
            throws Throwable {
        Channel sc = null;
        Channel cc = null;

        try {
            cb.handler(new SimpleChannelInboundHandler<Object>() {
                @Override
                public void channelRead0(ChannelHandlerContext ctx, Object msgs) {
                    // Nothing will be sent.
                }
            });

            final SocketAddress sender;
            if (bindClient) {
                cc = cb.bind(newSocketAddress()).sync().channel();
                sender = cc.localAddress();
            } else {
                cb.option(ChannelOption.DATAGRAM_CHANNEL_ACTIVE_ON_REGISTRATION, true);
                cc = cb.register().sync().channel();
                sender = null;
            }

            final CountDownLatch latch = new CountDownLatch(count);
            AtomicReference<Throwable> errorRef = new AtomicReference<Throwable>();
            sc = setupServerChannel(sb, bytes, sender, latch, errorRef, false);

            SocketAddress localAddr = sc.localAddress();
            SocketAddress addr = localAddr instanceof InetSocketAddress ?
                    convertAnyAddress((InetSocketAddress) sc.localAddress()) : localAddr;
            List<ChannelFuture> futures = new ArrayList<ChannelFuture>(count);
            for (int i = 0; i < count; i++) {
                futures.add(write(cc, buf, addr, wrapType));
            }
            // release as we used buf.retain() before
            cc.flush();

            for (ChannelFuture future: futures) {
                future.sync();
            }
            if (!latch.await(10, TimeUnit.SECONDS)) {
                Throwable error = errorRef.get();
                if (error != null) {
                    throw error;
                }
                fail();
            }
        } finally {
            // release as we used buf.retain() before
            buf.release();

            closeChannel(cc);
            closeChannel(sc);
        }
    }

    private void testSimpleSendWithConnect(Bootstrap sb, Bootstrap cb, ByteBuf buf, final byte[] bytes, int count)
            throws Throwable {
        try {
            for (WrapType type : WrapType.values()) {
                testSimpleSendWithConnect0(sb, cb, buf.retain(), bytes, count, type);
            }
        } finally {
            assertTrue(buf.release());
        }
    }

    private void testSimpleSendWithConnect0(Bootstrap sb, Bootstrap cb, ByteBuf buf, final byte[] bytes, int count,
                                            WrapType wrapType) throws Throwable {
        Channel sc = null;
        Channel cc = null;
        try {
            final CountDownLatch latch = new CountDownLatch(count);
            final AtomicReference<Throwable> errorRef = new AtomicReference<Throwable>();
            final CountDownLatch clientLatch = new CountDownLatch(count);
            final AtomicReference<Throwable> clientErrorRef = new AtomicReference<Throwable>();
            cc = setupClientChannel(cb, bytes, clientLatch, clientErrorRef);
            sc = setupServerChannel(sb, bytes, cc.localAddress(), latch, errorRef, true);

            SocketAddress localAddr = sc.localAddress();
            SocketAddress addr = localAddr instanceof InetSocketAddress ?
                    convertAnyAddress((InetSocketAddress) sc.localAddress()) : localAddr;
            cc.connect(addr).syncUninterruptibly();

            List<ChannelFuture> futures = new ArrayList<ChannelFuture>();
            for (int i = 0; i < count; i++) {
                futures.add(write(cc, buf, wrapType));
            }
            cc.flush();

            for (ChannelFuture future: futures) {
                future.sync();
            }

            if (!latch.await(10, TimeUnit.SECONDS)) {
                Throwable cause = errorRef.get();
                if (cause != null) {
                    throw cause;
                }
                fail();
            }
            if (!clientLatch.await(10, TimeUnit.SECONDS)) {
                Throwable cause = clientErrorRef.get();
                if (cause != null) {
                    throw cause;
                }
                fail();
            }
            assertTrue(isConnected(cc));

            assertNotNull(cc.localAddress());
            assertNotNull(cc.remoteAddress());

            if (supportDisconnect()) {
                try {
                    // Test what happens when we call disconnect()
                    cc.disconnect().syncUninterruptibly();
                } catch (Throwable e) {
                    if (e instanceof SocketException) {
                        if (disconnectMightFail((DatagramChannel) cc)) {
                            return;
                        }
                    }
                    throw e;
                }
                assertFalse(isConnected(cc));
                assertNotNull(cc.localAddress());
                assertNull(cc.remoteAddress());

                ChannelFuture future = cc.writeAndFlush(
                        buf.retain().duplicate()).awaitUninterruptibly();
                assertInstanceOf(NotYetConnectedException.class, future.cause());

                // Connect again and try to write.
                cc.connect(addr).sync();

                ChannelFuture f = write(cc, buf, wrapType);
                cc.flush();
                f.sync();
            }
        } finally {
            // release as we used buf.retain() before
            buf.release();

            closeChannel(cc);
            closeChannel(sc);
        }
    }

    private static ChannelFuture write(Channel cc, ByteBuf buf, WrapType wrapType) {
        switch (wrapType) {
            case DUP:
                return cc.write(buf.retainedDuplicate());
            case SLICE:
                return cc.write(buf.retainedSlice());
            case READ_ONLY:
                return cc.write(buf.retain().asReadOnly());
            case NONE:
                return cc.write(buf.retain());
            default:
                throw new Error("Unexpected wrap type: " + wrapType);
        }
    }

    @Test
    @Timeout(value = 10000, unit = TimeUnit.MILLISECONDS)
    public void testWriteOffsetBytebuf(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<Bootstrap, Bootstrap>() {
            @Override
            public void run(Bootstrap sb, Bootstrap cb) throws Throwable {
                testWriteOffsetBytebuf(sb, cb);
            }
        });
    }

    private void testWriteOffsetBytebuf(Bootstrap sb, Bootstrap cb) throws Throwable {
        ByteBuf buf = Unpooled.directBuffer(BAD_PREFIX.length + EXPECTED.length);
        buf.writeBytes(BAD_PREFIX);
        buf.writeBytes(EXPECTED);
        buf.readerIndex(BAD_PREFIX.length);
        try {
            for (WrapType type : WrapType.values()) {
                testWriteOffsetBytebuf0(sb, cb, buf.retain(), EXPECTED, type);
            }
            assertEquals(1, buf.refCnt());
        } finally {
            buf.release();
        }
    }

    private void testWriteOffsetBytebuf0(Bootstrap sb, Bootstrap cb, ByteBuf buf, byte[] expected,
                                         WrapType wrapType) throws Throwable {
        CompletableFuture<byte[]> received = new CompletableFuture<>();
        sb.handler(new SimpleChannelInboundHandler<ByteBufHolder>() {
            @Override
            protected void channelRead0(ChannelHandlerContext ctx, ByteBufHolder packet) {
                ByteBuf content = packet.content();
                byte[] bytes = new byte[content.readableBytes()];
                content.getBytes(content.readerIndex(), bytes);
                received.complete(bytes);
            }
        });

        Channel sc = null;
        Channel cc = null;
        try {
            sc = sb.bind(newSocketAddress()).sync().channel();
            SocketAddress serverAddress = sc.localAddress();
            if (serverAddress instanceof InetSocketAddress) {
                // Correctly ha
                serverAddress = convertAnyAddress((InetSocketAddress) serverAddress);
            }
            cb.handler(new SimpleChannelInboundHandler<ByteBufHolder>() {
                @Override
                protected void channelRead0(ChannelHandlerContext ctx, ByteBufHolder msg) {
                    // no-op
                }
            });

            cc = cb.connect(serverAddress).sync().channel();
            ChannelFuture wf = write(cc, buf, wrapType);
            cc.flush();
            wf.sync();
            byte[] actual = received.get();
            assertArrayEquals(expected, actual);
        } finally {
            // release as we used buf.retain() before
            buf.release();

            if (cc != null) {
                cc.close().sync();
            }
            if (sc != null) {
                sc.close().sync();
            }
        }
    }

    protected abstract boolean isConnected(Channel channel);

    protected abstract Channel setupClientChannel(Bootstrap cb, byte[] bytes, CountDownLatch latch,
                                                  AtomicReference<Throwable> errorRef) throws Throwable;

    protected abstract Channel setupServerChannel(Bootstrap sb, byte[] bytes, SocketAddress sender,
                                                  CountDownLatch latch, AtomicReference<Throwable> errorRef,
                                                  boolean echo) throws Throwable;

    protected abstract boolean supportDisconnect();

    protected boolean disconnectMightFail(DatagramChannel channel) {
        return false;
    }

    protected abstract ChannelFuture write(Channel cc, ByteBuf buf, SocketAddress remote, WrapType wrapType);

    protected static void closeChannel(Channel channel) throws Exception {
        if (channel != null) {
            channel.close().sync();
        }
    }

    protected InetSocketAddress convertAnyAddress(InetSocketAddress serverAddress) {
        InetAddress addr = serverAddress.getAddress();
        if (addr.isAnyLocalAddress()) {
            if (addr instanceof Inet6Address) {
                return new InetSocketAddress(NetUtil.LOCALHOST6, serverAddress.getPort());
            }
            return new InetSocketAddress(NetUtil.LOCALHOST4, serverAddress.getPort());
        }
        return serverAddress;
    }
}
