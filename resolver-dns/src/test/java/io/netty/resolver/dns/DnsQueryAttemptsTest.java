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
package io.netty.resolver.dns;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.ReflectiveChannelFactory;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.dns.DatagramDnsQuery;
import io.netty.handler.codec.dns.DatagramDnsQueryDecoder;
import io.netty.handler.codec.dns.DatagramDnsResponse;
import io.netty.handler.codec.dns.DatagramDnsResponseEncoder;
import io.netty.handler.codec.dns.DefaultDnsRawRecord;
import io.netty.handler.codec.dns.DnsQuestion;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.handler.codec.dns.DnsSection;
import io.netty.resolver.HostsFileEntriesResolver;
import io.netty.resolver.ResolvedAddressTypes;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.internal.EmptyArrays;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.Closeable;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import static io.netty.handler.codec.dns.DnsResponseCode.NOERROR;
import static io.netty.handler.codec.dns.DnsResponseCode.NXDOMAIN;
import static io.netty.handler.codec.dns.DnsResponseCode.REFUSED;
import static io.netty.handler.codec.dns.DnsResponseCode.SERVFAIL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(10)
public class DnsQueryAttemptsTest {

    private static final String HOSTNAME = "attempts.netty.io";
    private static final DnsResponseCode DROP = null;

    private static EventLoopGroup group;

    @BeforeAll
    static void createGroup() {
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    }

    @AfterAll
    static void destroyGroup() {
        group.shutdownGracefully();
    }

    @Test
    void timeoutFailsAfterOneQueryByDefault() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(DROP, NOERROR)) {
            Future<InetAddress> result = resolve(newBuilder(server).queryTimeoutMillis(200));
            assertThat(result.cause()).cause().isInstanceOf(DnsNameResolverTimeoutException.class);
            assertThat(server.aQueries()).isEqualTo(1);
        }
    }

    @Test
    void timeoutIsRetriedOnTheSameServer() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(DROP, NOERROR)) {
            assertThat(resolve(newBuilder(server).queryAttempts(2)).isSuccess()).isTrue();
            assertThat(server.aQueries()).isEqualTo(2);
        }
    }

    @Test
    void servFailFailsAfterOneQueryByDefault() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(SERVFAIL, NOERROR)) {
            assertDnsError(resolve(newBuilder(server)), SERVFAIL);
            assertThat(server.aQueries()).isEqualTo(1);
        }
    }

    @Test
    void servFailIsRetriedOnTheSameServer() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(SERVFAIL, NOERROR)) {
            assertThat(resolve(newBuilder(server).queryAttempts(2)).isSuccess()).isTrue();
            assertThat(server.aQueries()).isEqualTo(2);
        }
    }

    @Test
    void nxDomainIsNotRetriedOnTheSameServer() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(NXDOMAIN, NOERROR)) {
            assertDnsError(resolve(newBuilder(server).queryAttempts(3)), NXDOMAIN);
            assertThat(server.aQueries()).isEqualTo(1);
        }
    }

    @Test
    void nxDomainEndsTheRetries() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(DROP, NXDOMAIN, NOERROR)) {
            assertDnsError(resolve(newBuilder(server).queryAttempts(3)), NXDOMAIN);
            assertThat(server.aQueries()).isEqualTo(2);
        }
    }

    @Test
    void allServersAreTriedBeforeTheNextAttempt() throws Exception {
        try (ScriptedDnsServer first = new ScriptedDnsServer(DROP, NOERROR);
             ScriptedDnsServer second = new ScriptedDnsServer(DROP, NOERROR)) {
            assertThat(resolve(newBuilder(first, second).queryAttempts(2)).isSuccess()).isTrue();
            assertThat(first.aQueries()).isEqualTo(2);
            assertThat(second.aQueries()).isEqualTo(1);
        }
    }

    @Test
    void maxQueriesPerResolveStillLimitsTheAttempts() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(DROP, DROP, DROP, NOERROR)) {
            assertThat(resolve(newBuilder(server).maxQueriesPerResolve(3).queryAttempts(10)
                    .queryTimeoutMillis(200)).cause())
                    .cause().isInstanceOf(DnsNameResolverTimeoutException.class);
            assertThat(server.aQueries()).isEqualTo(3);
        }
    }

    @Test
    void resultIsNotDelayedByRetriesOfAnotherRecordType() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(NOERROR)) {
            assertThat(resolve(newBuilder(server).queryAttempts(3)
                    .resolvedAddressTypes(ResolvedAddressTypes.IPV4_PREFERRED)).isSuccess()).isTrue();
            assertThat(server.aQueries()).isEqualTo(1);
            assertThat(server.aaaaQueries()).isEqualTo(1);
        }
    }

    @Test
    void recordTypesHaveIndependentAttempts() throws Exception {
        // A gets SERVFAIL while AAAA times out. Both questions should exhaust their own attempts.
        try (ScriptedDnsServer server = new ScriptedDnsServer(SERVFAIL)) {
            assertThat(resolve(newBuilder(server).queryAttempts(2)
                    .queryTimeoutMillis(200)
                    .resolvedAddressTypes(ResolvedAddressTypes.IPV4_PREFERRED)).cause())
                    .isInstanceOf(UnknownHostException.class);
            assertThat(server.aQueries()).isEqualTo(2);
            assertThat(server.aaaaQueries()).isEqualTo(2);
        }
    }

    @Test
    void recordTypesShareMaxQueriesPerResolve() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(DROP, NOERROR)) {
            assertThat(resolve(newBuilder(server).maxQueriesPerResolve(2).queryAttempts(2)
                    .queryTimeoutMillis(200)
                    .resolvedAddressTypes(ResolvedAddressTypes.IPV4_PREFERRED)).cause())
                    .isInstanceOf(UnknownHostException.class);
            assertThat(server.aQueries()).isEqualTo(1);
            assertThat(server.aaaaQueries()).isEqualTo(1);
        }
    }

    @Test
    void lastServerDecidesIfThereIsAnotherAttempt() throws Exception {
        try (ScriptedDnsServer first = new ScriptedDnsServer(DROP, NOERROR);
             ScriptedDnsServer second = new ScriptedDnsServer(REFUSED)) {
            assertThat(resolve(newBuilder(first, second).queryAttempts(2)).cause())
                    .isInstanceOf(UnknownHostException.class);
            assertThat(first.aQueries()).isEqualTo(1);
            assertThat(second.aQueries()).isEqualTo(1);
        }
    }

    @Test
    void unsupportedAddressFamilyPreservesServFailForRetry() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(SERVFAIL, NOERROR)) {
            InetSocketAddress ipv6Server = new InetSocketAddress(NetUtil.LOCALHOST6, server.address().getPort());
            assertThat(resolve(newBuilder(server).maxQueriesPerResolve(3).queryAttempts(2)
                    .localAddress(new InetSocketAddress(NetUtil.LOCALHOST4, 0))
                    .nameServerProvider(new SequentialDnsServerAddressStreamProvider(server.address(), ipv6Server)))
                    .isSuccess()).isTrue();
            assertThat(server.aQueries()).isEqualTo(2);
        }
    }

    @Test
    void refusedStopsAnAdditionalPassBeforeTheNextServer() throws Exception {
        try (ScriptedDnsServer first = new ScriptedDnsServer(DROP, REFUSED);
             ScriptedDnsServer second = new ScriptedDnsServer(SERVFAIL, NOERROR)) {
            assertThat(resolve(newBuilder(first, second).queryAttempts(2).queryTimeoutMillis(200)).cause())
                    .isInstanceOf(UnknownHostException.class);
            assertThat(first.aQueries()).isEqualTo(2);
            assertThat(second.aQueries()).isEqualTo(1);
        }
    }

    @Test
    void servFailIsRetriedForEachSearchDomain() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(SERVFAIL)) {
            assertThat(resolve(newBuilder(server).queryAttempts(2)
                    .ndots(5).searchDomains(Arrays.asList("a.test", "b.test"))).cause())
                    .isInstanceOf(UnknownHostException.class);
            // Two search domains and the name itself.
            assertThat(server.aQueries()).isEqualTo(6);
        }
    }

    @Test
    void eachAttemptFallsBackToTcpOnTimeout() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(DROP)) {
            AtomicInteger connections = new AtomicInteger();
            Channel tcpServer = new ServerBootstrap().group(group)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            connections.incrementAndGet();
                            // Close without a response so the resolver retries over UDP.
                            ch.close();
                        }
                    }).bind(server.address()).await().channel();
            try {
                Assumptions.assumeTrue(tcpServer.isActive(), "Unable to bind TCP to " + server.address());
                assertThat(resolve(newBuilder(server).queryAttempts(2)
                        .socketChannelType(NioSocketChannel.class, true)).cause())
                        .cause().isInstanceOf(DnsNameResolverTimeoutException.class);
                assertThat(server.aQueries()).isEqualTo(2);
                assertThat(connections.get()).isEqualTo(2);
            } finally {
                tcpServer.close().syncUninterruptibly();
            }
        }
    }

    @Test
    void authoritativeServerIsRetried() throws Exception {
        try (ScriptedDnsServer server = new ScriptedDnsServer(DROP, NOERROR);
             ScriptedDnsServer unused = new ScriptedDnsServer(NOERROR)) {
            DnsCache cache = new DefaultDnsCache();
            cache.cache("ns.netty.io", null, server.address().getAddress(), 60, group.next());
            // Name servers that were learned from a redirect are cached unresolved.
            AuthoritativeDnsServerCache authoritativeCache = new DefaultAuthoritativeDnsServerCache();
            authoritativeCache.cache("netty.io.", InetSocketAddress.createUnresolved("ns.netty.io", 53), 60,
                    group.next());
            DnsServerAddressStreamProvider provider = new SingletonDnsServerAddressStreamProvider(unused.address());
            try (DnsNameResolver resolver = new DnsNameResolver(
                    group.next(), new ReflectiveChannelFactory<DatagramChannel>(NioDatagramChannel.class), null, false,
                    cache, NoopDnsCnameCache.INSTANCE, authoritativeCache, null,
                    NoopDnsQueryLifecycleObserverFactory.INSTANCE, 1000, ResolvedAddressTypes.IPV4_ONLY, true,
                    16, 2, false, 4096, false, HostsFileEntriesResolver.DEFAULT, provider,
                    new ThreadLocalNameServerAddressStream(provider), EmptyArrays.EMPTY_STRINGS, 1, true, false, 0,
                    DnsNameResolverChannelStrategy.ChannelPerResolver, false, false) {
                @Override
                InetSocketAddress newRedirectServerAddress(InetAddress address) {
                    return new InetSocketAddress(address, server.address().getPort());
                }
            }) {
                assertThat(resolver.resolve(HOSTNAME).await().isSuccess()).isTrue();
            }
            assertThat(server.aQueries()).isEqualTo(2);
            assertThat(unused.aQueries()).isEqualTo(0);
        }
    }

    @Test
    void attemptsMustBePositive() {
        assertThatThrownBy(() -> new DnsNameResolverBuilder().queryAttempts(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static void assertDnsError(Future<InetAddress> result, DnsResponseCode expected) {
        assertThat(result.cause()).cause().isInstanceOfSatisfying(DnsErrorCauseException.class,
                cause -> assertThat(cause.getCode()).isEqualTo(expected));
    }

    private static Future<InetAddress> resolve(DnsNameResolverBuilder builder) throws InterruptedException {
        try (DnsNameResolver resolver = builder.copy().build()) {
            return resolver.resolve(HOSTNAME).await();
        }
    }

    private static DnsNameResolverBuilder newBuilder(ScriptedDnsServer... servers) {
        InetSocketAddress[] addresses = Arrays.stream(servers).map(ScriptedDnsServer::address)
                .toArray(InetSocketAddress[]::new);
        return new DnsNameResolverBuilder(group.next())
                .datagramChannelType(NioDatagramChannel.class)
                .resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY)
                .searchDomains(Collections.<String>emptyList())
                .nameServerProvider(new SequentialDnsServerAddressStreamProvider(addresses))
                .queryTimeoutMillis(1000)
                .maxQueriesPerResolve(16);
    }

    /**
     * A queries consume the scripted responses, repeating the last one when the script runs out.
     * AAAA queries are counted and dropped without advancing the script.
     */
    private static final class ScriptedDnsServer extends SimpleChannelInboundHandler<DatagramDnsQuery>
            implements Closeable {
        private final DatagramChannel channel;
        private final DnsResponseCode[] script;
        // Only the channel event loop increments these counters. The test thread reads them.
        private volatile int aQueries;
        private volatile int aaaaQueries;

        ScriptedDnsServer(DnsResponseCode... script) throws InterruptedException {
            this.script = script;
            channel = (DatagramChannel) new Bootstrap().group(group)
                    .channel(NioDatagramChannel.class)
                    .handler(new ChannelInitializer<DatagramChannel>() {
                        @Override
                        protected void initChannel(DatagramChannel ch) {
                            ch.pipeline().addLast(new DatagramDnsQueryDecoder(), new DatagramDnsResponseEncoder(),
                                    ScriptedDnsServer.this);
                        }
                    }).bind(NetUtil.LOCALHOST4, 0).sync().channel();
        }

        InetSocketAddress address() {
            return channel.localAddress();
        }

        int aQueries() {
            return aQueries;
        }

        int aaaaQueries() {
            return aaaaQueries;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, DatagramDnsQuery query) {
            DnsQuestion question = query.recordAt(DnsSection.QUESTION);
            if (question.type() == DnsRecordType.AAAA) {
                aaaaQueries++;
                return;
            }

            DnsResponseCode code = script[Math.min(aQueries++, script.length - 1)];
            if (code == DROP) {
                return;
            }

            DatagramDnsResponse response = new DatagramDnsResponse(query.recipient(), query.sender(), query.id())
                    .setRecursionDesired(query.isRecursionDesired())
                    .setRecursionAvailable(true)
                    .setCode(code)
                    .addRecord(DnsSection.QUESTION, question);
            if (code == NOERROR) {
                response.addRecord(DnsSection.ANSWER, new DefaultDnsRawRecord(question.name(), DnsRecordType.A,
                        60, Unpooled.wrappedBuffer(new byte[] { 10, 1, 2, 3 })));
            }
            ctx.writeAndFlush(response);
        }

        @Override
        public void close() {
            channel.close().syncUninterruptibly();
        }
    }
}
