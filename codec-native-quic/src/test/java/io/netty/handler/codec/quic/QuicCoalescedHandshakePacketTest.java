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
package io.netty.handler.codec.quic;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.DatagramPacket;
import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.pkitesting.CertificateBuilder;
import io.netty.pkitesting.X509Bundle;
import io.netty.util.NetUtil;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ImmediateExecutor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A client that sends 1-RTT data right after its Finished can coalesce the 1-RTT packet with the Handshake packet that
 * carries the Finished. When the server requires a client certificate, the handshake is paused to verify the client
 * certificate while that datagram is processed, so the 1-RTT keys are not available yet when the 1-RTT packet is
 * reached.
 *
 * @see <a href="https://github.com/netty/netty/issues/18742">#18742</a>
 */
public class QuicCoalescedHandshakePacketTest extends AbstractQuicTest {

    private static final InetSocketAddress SERVER_ADDRESS = new InetSocketAddress(NetUtil.LOCALHOST4, 4433);
    private static final InetSocketAddress CLIENT_ADDRESS = new InetSocketAddress(NetUtil.LOCALHOST4, 5555);
    private static final byte[] PAYLOAD = "coalesced with the client Finished".getBytes(StandardCharsets.US_ASCII);

    enum SslTasks {
        // Tasks are run by the event loop, while the datagram is processed.
        IMMEDIATE,
        // Tasks are run later, like they would be when offloaded to another executor.
        DEFERRED
    }

    @ParameterizedTest
    @EnumSource(SslTasks.class)
    public void testDatagramCoalescedWithClientFinished(SslTasks sslTasks) throws Exception {
        X509Bundle ca = new CertificateBuilder()
                .subject("CN=ca.netty.io")
                .setKeyUsage(true, CertificateBuilder.KeyUsage.keyCertSign)
                .setIsCertificateAuthority(true)
                .buildSelfSigned();
        // A small EC certificate, so Certificate, CertificateVerify and Finished all fit into one datagram.
        X509Bundle clientCert = new CertificateBuilder()
                .ecp256()
                .setKeyUsage(false, CertificateBuilder.KeyUsage.digitalSignature)
                .addExtendedKeyUsageClientAuth()
                .subject("CN=client.netty.io")
                .buildIssuedBy(ca);

        Queue<Runnable> deferredSslTasks = new ArrayDeque<>();
        Executor serverSslTaskExecutor = sslTasks == SslTasks.IMMEDIATE ?
                ImmediateExecutor.INSTANCE : deferredSslTasks::add;

        List<byte[]> serverReceived = new ArrayList<>();
        ChannelHandler serverCodec = QuicTestUtils.newQuicServerBuilder(serverSslTaskExecutor,
                        QuicSslContextBuilder.forServer(QuicTestUtils.SELF_SIGNED_CERTIFICATE.privateKey(), null,
                                        QuicTestUtils.SELF_SIGNED_CERTIFICATE.certificate())
                                .trustManager(ca.getCertificate())
                                .clientAuth(ClientAuth.REQUIRE)
                                .applicationProtocols(QuicTestUtils.PROTOS)
                                .build())
                .datagram(10, 10)
                .option(QuicChannelOption.SEGMENTED_DATAGRAM_PACKET_ALLOCATOR, SegmentedDatagramPacketAllocator.NONE)
                .tokenHandler(NoQuicTokenHandler.INSTANCE)
                .handler(new ChannelInboundHandlerAdapter() {
                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) {
                        if (msg instanceof ByteBuf) {
                            serverReceived.add(ByteBufUtil.getBytes((ByteBuf) msg));
                        }
                        ReferenceCountUtil.release(msg);
                    }

                    @Override
                    public boolean isSharable() {
                        return true;
                    }
                })
                .streamHandler(new ChannelInboundHandlerAdapter())
                .build();

        ChannelHandler clientCodec = QuicTestUtils.newQuicClientBuilder(ImmediateExecutor.INSTANCE,
                        QuicSslContextBuilder.forClient()
                                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                .keyManager(clientCert.getKeyPair().getPrivate(), null,
                                        clientCert.getCertificatePath())
                                .applicationProtocols(QuicTestUtils.PROTOS)
                                .build())
                .datagram(10, 10)
                .build();

        AtomicBoolean datagramWritten = new AtomicBoolean();
        EmbeddedChannel server = new EmbeddedChannel(serverCodec);
        EmbeddedChannel client = new EmbeddedChannel(clientCodec);
        List<ByteBuf> held = new ArrayList<>();
        ByteBuf lastFromServer = null;
        try {
            Future<QuicChannel> connectFuture = QuicChannel.newBootstrap(client)
                    .handler(new ChannelInboundHandlerAdapter() {
                        @Override
                        public void channelActive(ChannelHandlerContext ctx) {
                            // Send a DATAGRAM as soon as the handshake is complete on the client side. DATAGRAM
                            // frames are never retransmitted, so the server can only receive it if it processes the
                            // packet that we coalesce with the client Finished.
                            ctx.writeAndFlush(Unpooled.wrappedBuffer(PAYLOAD));
                            datagramWritten.set(true);
                            ctx.fireChannelActive();
                        }
                    })
                    .streamHandler(new ChannelInboundHandlerAdapter())
                    .localAddress(CLIENT_ADDRESS)
                    .remoteAddress(SERVER_ADDRESS)
                    .connect();

            // Hold back the second flight of the client (everything it sends once it has received the first flight
            // of the server), until the client sends its first 1-RTT packet. Then deliver all of it to the server as
            // a single datagram.
            long deadline = deadline();
            boolean coalesced = false;
            while (!coalesced) {
                assertThat(System.nanoTime() - deadline).as("client never sent the DATAGRAM").isNegative();
                runTasks(client, server, deferredSslTasks);
                for (DatagramPacket packet; (packet = client.readOutbound()) != null;) {
                    ByteBuf content = packet.content();
                    if (lastFromServer == null) {
                        // The first flight of the client.
                        server.writeInbound(new DatagramPacket(content, SERVER_ADDRESS, CLIENT_ADDRESS));
                    } else if (!datagramWritten.get()) {
                        assertThat(content.getUnsignedByte(content.readerIndex()) & 0x80)
                                .as("long header packet").isNotZero();
                        int offset = QuicCoalescedPackets.shortHeaderPacketOffset(
                                content, content.readerIndex(), content.readableBytes());
                        if (offset > 0) {
                            // quiche coalesces its own first 1-RTT packet with the Finished as well. Drop it, so
                            // the 1-RTT packet that carries the DATAGRAM can be coalesced with the Finished instead.
                            // For the client this is like packet loss, so it retransmits what it contained.
                            content.writerIndex(content.readerIndex() + offset);
                        }
                        held.add(content);
                    } else {
                        assertThat(held).as("client second flight").isNotEmpty();
                        ByteBuf datagram = server.alloc().directBuffer();
                        for (ByteBuf buf : held) {
                            datagram.writeBytes(buf);
                            buf.release();
                        }
                        held.clear();
                        datagram.writeBytes(content);
                        content.release();
                        int offset = QuicCoalescedPackets.shortHeaderPacketOffset(
                                datagram, datagram.readerIndex(), datagram.readableBytes());
                        assertThat(offset).as("short header packet in the coalesced datagram").isPositive();
                        server.writeInbound(new DatagramPacket(datagram, SERVER_ADDRESS, CLIENT_ADDRESS));
                        coalesced = true;
                        break;
                    }
                }
                for (DatagramPacket packet; (packet = server.readOutbound()) != null;) {
                    if (lastFromServer != null) {
                        lastFromServer.release();
                    }
                    lastFromServer = packet.content().copy();
                    client.writeInbound(new DatagramPacket(packet.content(), CLIENT_ADDRESS, SERVER_ADDRESS));
                }
                if (!coalesced && !held.isEmpty() && !datagramWritten.get()) {
                    // The client completes the handshake while sending its Finished, but only notices it the next
                    // time it receives a datagram. As we hold back its Finished, give it a duplicate.
                    client.writeInbound(new DatagramPacket(lastFromServer.copy(), CLIENT_ADDRESS, SERVER_ADDRESS));
                }
            }

            pumpUntil(client, server, deferredSslTasks, () -> !serverReceived.isEmpty());
            assertThat(serverReceived).containsExactly(PAYLOAD);
            assertThat(connectFuture.isSuccess()).isTrue();

            Future<Void> closeFuture = connectFuture.getNow().close();
            pumpUntil(client, server, deferredSslTasks, closeFuture::isDone);
        } finally {
            for (ByteBuf buf : held) {
                buf.release();
            }
            if (lastFromServer != null) {
                lastFromServer.release();
            }
            client.finishAndReleaseAll();
            server.finishAndReleaseAll();
        }
    }

    private static long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    }

    private static void runTasks(EmbeddedChannel client, EmbeddedChannel server, Queue<Runnable> deferredSslTasks) {
        client.runPendingTasks();
        client.runScheduledPendingTasks();
        for (Runnable task; (task = deferredSslTasks.poll()) != null;) {
            task.run();
        }
        server.runPendingTasks();
        server.runScheduledPendingTasks();
    }

    /**
     * Runs both channels and moves the datagrams that they write to each other, until the condition is met.
     */
    private static void pumpUntil(EmbeddedChannel client, EmbeddedChannel server, Queue<Runnable> deferredSslTasks,
                                  BooleanSupplier condition) {
        long deadline = deadline();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime() - deadline).as("timed out").isNegative();
            runTasks(client, server, deferredSslTasks);
            for (DatagramPacket packet; (packet = client.readOutbound()) != null;) {
                server.writeInbound(new DatagramPacket(packet.content(), SERVER_ADDRESS, CLIENT_ADDRESS));
            }
            for (DatagramPacket packet; (packet = server.readOutbound()) != null;) {
                client.writeInbound(new DatagramPacket(packet.content(), CLIENT_ADDRESS, SERVER_ADDRESS));
            }
        }
    }
}
