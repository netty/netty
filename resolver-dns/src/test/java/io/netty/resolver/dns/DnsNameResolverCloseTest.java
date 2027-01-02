/*
 * Copyright 2027 The Netty Project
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
package io.netty.resolver.dns;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.AddressedEnvelope;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.dns.DefaultDnsQuestion;
import io.netty.handler.codec.dns.DefaultDnsRawRecord;
import io.netty.handler.codec.dns.DnsRecord;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponse;
import io.netty.resolver.ResolvedAddressTypes;
import io.netty.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.DataInputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
public class DnsNameResolverCloseTest {

    private static final int SOCKET_TIMEOUT_MILLIS = 20000;

    private final Queue<NioDatagramChannel> datagramChannels = new ConcurrentLinkedQueue<>();
    private EventLoopGroup group;
    private EventLoop loop;
    // Receives the queries, but only answers if the test does so.
    private DatagramSocket nameServer;

    @BeforeEach
    public void setUp() throws Exception {
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        loop = group.next();
        nameServer = new DatagramSocket(0, InetAddress.getLoopbackAddress());
        nameServer.setSoTimeout(SOCKET_TIMEOUT_MILLIS);
    }

    @AfterEach
    public void tearDown() {
        nameServer.close();
        group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
    }

    private InetSocketAddress nameServerAddress() {
        return (InetSocketAddress) nameServer.getLocalSocketAddress();
    }

    private DnsNameResolverBuilder newResolver(DnsNameResolverChannelStrategy strategy) {
        return new DnsNameResolverBuilder(loop)
                .datagramChannelFactory(() -> {
                    NioDatagramChannel channel = new NioDatagramChannel();
                    datagramChannels.add(channel);
                    return channel;
                })
                .datagramChannelStrategy(strategy)
                .nameServerProvider(new SingletonDnsServerAddressStreamProvider(nameServerAddress()))
                // Each resolution sends exactly one query, which consists only of the header and the question.
                .resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY)
                .searchDomains(Collections.emptyList())
                .hostsFileEntriesResolver((inetHost, resolvedAddressTypes) -> null)
                .optResourceEnabled(false)
                .maxQueriesPerResolve(4)
                // Never time out, so that only the close can fail the query.
                .queryTimeoutMillis(0);
    }

    private DatagramPacket awaitQuery() throws Exception {
        DatagramPacket packet = new DatagramPacket(new byte[512], 512);
        nameServer.receive(packet);
        return packet;
    }

    private void answerTruncated(DatagramPacket query) throws Exception {
        // Set the QR and TC flags.
        query.getData()[2] |= (byte) 0x82;
        nameServer.send(query);
    }

    private void answerWithReferral(DatagramPacket query) throws Exception {
        // Refer to a name server without its address, so that the resolver has to resolve that first.
        ByteBuffer referral = ByteBuffer.allocate(512);
        referral.put(query.getData(), 0, query.getLength());
        referral.put(2, (byte) 0x80); // QR
        referral.putShort(8, (short) 1); // NSCOUNT
        referral.putShort((short) 0xc00c); // The name of the question.
        referral.putShort((short) DnsRecordType.NS.intValue());
        referral.putShort((short) DnsRecord.CLASS_IN);
        referral.putInt(60);
        byte[] name = { 2, 'n', 's', 4, 't', 'e', 's', 't', 0 };
        referral.putShort((short) name.length);
        referral.put(name);
        nameServer.send(new DatagramPacket(referral.array(), referral.position(), query.getSocketAddress()));
    }

    private static void assertFailedByClose(Future<?> future) throws Exception {
        assertThat(future.await().cause())
                .isInstanceOf(UnknownHostException.class)
                .hasRootCauseInstanceOf(ClosedChannelException.class);
    }

    private void assertDatagramChannelsClosed() throws Exception {
        for (NioDatagramChannel channel : datagramChannels) {
            channel.closeFuture().await();
        }
    }

    @ParameterizedTest
    @EnumSource(DnsNameResolverChannelStrategy.class)
    public void closeFailsPendingResolve(DnsNameResolverChannelStrategy strategy) throws Exception {
        DnsNameResolver resolver = newResolver(strategy).build();
        Future<InetAddress> resolve = resolver.resolve("netty.io");
        awaitQuery();
        Future<List<InetAddress>> resolveAll = resolver.resolveAll("example.com");
        awaitQuery();

        resolver.close();

        assertFailedByClose(resolve);
        assertFailedByClose(resolveAll);
        assertDatagramChannelsClosed();
    }

    @ParameterizedTest
    @EnumSource(DnsNameResolverChannelStrategy.class)
    public void resolveAfterCloseFails(DnsNameResolverChannelStrategy strategy) throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        try {
            // Block the event loop, so that the channel is not registered yet when resolve(...) returns.
            loop.submit(() -> {
                gate.await();
                return null;
            });
            DnsNameResolver resolver = newResolver(strategy).localAddress(null).build();
            resolver.close();
            Future<InetAddress> resolve = resolver.resolve("netty.io");
            gate.countDown();

            assertFailedByClose(resolve);
            assertDatagramChannelsClosed();
        } finally {
            gate.countDown();
        }
    }

    @ParameterizedTest
    @EnumSource(DnsNameResolverChannelStrategy.class)
    public void queryAfterCloseFails(DnsNameResolverChannelStrategy strategy) throws Exception {
        DnsNameResolver resolver = newResolver(strategy).localAddress(null).build();
        resolver.close();
        // Wait until the event loop closed the resolver.
        loop.submit(() -> { }).sync();

        Future<?> query = resolver.query(
                nameServerAddress(), new DefaultDnsQuestion("netty.io.", DnsRecordType.A));
        assertThat(query.await().cause())
                .isInstanceOf(DnsNameResolverException.class)
                .hasRootCauseInstanceOf(ClosedChannelException.class);
        assertDatagramChannelsClosed();
    }

    @ParameterizedTest
    @EnumSource(DnsNameResolverChannelStrategy.class)
    public void eventLoopShutdownAfterCloseFailsPendingResolve(DnsNameResolverChannelStrategy strategy)
            throws Exception {
        DnsNameResolver resolver = newResolver(strategy).build();
        Future<InetAddress> resolve = resolver.resolve("netty.io");
        awaitQuery();

        resolver.close();
        group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);

        assertFailedByClose(resolve);
    }

    @Test
    public void closeWhileConnectingTcpFallback() throws Exception {
        try (ServerSocket tcpServer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            AtomicReference<DnsNameResolver> resolver = new AtomicReference<>();
            AtomicReference<NioSocketChannel> tcpChannel = new AtomicReference<>();
            resolver.set(newResolver(DnsNameResolverChannelStrategy.ChannelPerResolver)
                    .socketChannelFactory(() -> {
                        NioSocketChannel channel = new NioSocketChannel() {
                            @Override
                            protected boolean doConnect(SocketAddress remoteAddress, SocketAddress localAddress)
                                    throws Exception {
                                resolver.get().close();
                                return super.doConnect(tcpServer.getLocalSocketAddress(), localAddress);
                            }
                        };
                        tcpChannel.set(channel);
                        return channel;
                    })
                    .build());
            ByteBuf content = Unpooled.buffer().writeZero(1);
            // The UDP query releases the record, so keep a reference to check that the retry doesn't release it again.
            DnsRecord additional = new DefaultDnsRawRecord(
                    "netty.io.", DnsRecordType.TXT, 0, content.retain());
            Future<?> query = resolver.get().query(nameServerAddress(),
                    new DefaultDnsQuestion("netty.io.", DnsRecordType.A), Collections.singletonList(additional));
            answerTruncated(awaitQuery());

            assertThat(query.await().cause()).hasRootCauseInstanceOf(ClosedChannelException.class);
            tcpChannel.get().closeFuture().await();
            // Wait until the event loop is done with the retry.
            loop.submit(() -> { }).sync();
            assertThat(content.refCnt()).isEqualTo(1);
            content.release();
        }
    }

    @Test
    public void closeCompletesPendingTcpFallback() throws Exception {
        try (ServerSocket tcpServer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            tcpServer.setSoTimeout(SOCKET_TIMEOUT_MILLIS);
            DnsNameResolver resolver = newResolver(DnsNameResolverChannelStrategy.ChannelPerResolver)
                    .socketChannelFactory(() -> new NioSocketChannel() {
                        @Override
                        protected boolean doConnect(SocketAddress remoteAddress, SocketAddress localAddress)
                                throws Exception {
                            return super.doConnect(tcpServer.getLocalSocketAddress(), localAddress);
                        }
                    })
                    .build();
            Future<AddressedEnvelope<DnsResponse, InetSocketAddress>> query = resolver.query(
                    nameServerAddress(), new DefaultDnsQuestion("netty.io.", DnsRecordType.A));
            answerTruncated(awaitQuery());

            try (Socket socket = tcpServer.accept()) {
                socket.setSoTimeout(SOCKET_TIMEOUT_MILLIS);
                DataInputStream in = new DataInputStream(socket.getInputStream());
                in.readFully(new byte[in.readUnsignedShort()]);

                resolver.close();

                // This may use the truncated response, like for any other failure of the TCP query.
                if (query.await().isSuccess()) {
                    AddressedEnvelope<DnsResponse, InetSocketAddress> response = query.getNow();
                    assertThat(response.content().isTruncated()).isTrue();
                    response.release();
                } else {
                    assertThat(query.cause()).hasRootCauseInstanceOf(ClosedChannelException.class);
                }
                assertThat(in.read()).isEqualTo(-1);
            }
        }
    }

    @Test
    public void closeWhileResolvingNameServerIsNotCached() throws Exception {
        Queue<String> cachedFailures = new ConcurrentLinkedQueue<>();
        DnsNameResolver resolver = newResolver(DnsNameResolverChannelStrategy.ChannelPerResolver)
                .resolveCache(new DefaultDnsCache() {
                    @Override
                    public DnsCacheEntry cache(String hostname, DnsRecord[] additionals, Throwable cause,
                                               EventLoop loop) {
                        cachedFailures.add(hostname);
                        return super.cache(hostname, additionals, cause, loop);
                    }
                })
                .build();
        Future<InetAddress> resolve = resolver.resolve("netty.io");
        answerWithReferral(awaitQuery());
        awaitQuery();

        resolver.close();

        assertThat(resolve.await().cause()).isInstanceOf(UnknownHostException.class);
        assertThat(cachedFailures).isEmpty();
    }

    @Test
    public void closeWhileResolvingNameServerDoesNotTryOtherSearchDomain() throws Exception {
        DnsCache cache = new DefaultDnsCache();
        DnsNameResolver resolver = newResolver(DnsNameResolverChannelStrategy.ChannelPerResolver)
                .searchDomains(Arrays.asList("first.test", "second.test"))
                .ndots(1)
                .resolveCache(cache)
                .build();
        Future<InetAddress> resolve = resolver.resolve("db");
        DatagramPacket query = awaitQuery();
        // Only cache this now, as otherwise the resolution would use it right away.
        cache.cache("db.second.test", new DnsRecord[0], InetAddress.getLoopbackAddress(), 60, loop);
        answerWithReferral(query);
        awaitQuery();

        resolver.close();

        assertThat(resolve.await().cause()).isInstanceOf(UnknownHostException.class);
    }

    @Test
    public void closeDoesNotTryOtherNameServers() throws Exception {
        AtomicInteger usedNameServers = new AtomicInteger();
        DnsServerAddressStream nameServers = new DnsServerAddressStream() {
            @Override
            public InetSocketAddress next() {
                usedNameServers.incrementAndGet();
                return nameServerAddress();
            }

            @Override
            public int size() {
                return 4;
            }

            @Override
            public DnsServerAddressStream duplicate() {
                return this;
            }
        };
        DnsNameResolver resolver = newResolver(DnsNameResolverChannelStrategy.ChannelPerResolver)
                .nameServerProvider(hostname -> nameServers)
                .build();
        Future<InetAddress> resolve = resolver.resolve("netty.io");
        awaitQuery();

        resolver.close();

        assertFailedByClose(resolve);
        assertThat(usedNameServers).hasValue(1);
    }
}
