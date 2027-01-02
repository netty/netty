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

import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.dns.DnsQuestion;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.ProtocolId;
import io.netty.resolver.ResolvedAddressTypes;
import io.netty.resolver.dns.mock.DeferredDnsAnswer;
import io.netty.resolver.dns.mock.MockDnsServer;
import io.netty.resolver.dns.mock.MockRecordStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

abstract class AbstractDnsHttpsTest {

    static final long TEST_TTL = 300;

    EventLoopGroup group;
    MockRecordStore records;
    MockDnsServer server;
    DnsNameResolver resolver;
    private final List<DnsNameResolver> resolvers = new ArrayList<DnsNameResolver>();

    @BeforeEach
    public void setUp() throws Exception {
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        records = new MockRecordStore();
        server = new MockDnsServer().store(records).start();
        resolver = build(newResolver());
    }

    /**
     * Returns a builder of a resolver of the IPv4 preferred address types, querying {@link #server}.
     */
    DnsNameResolverBuilder newResolver() {
        return new DnsNameResolverBuilder(group.next())
                .datagramChannelType(NioDatagramChannel.class)
                .resolvedAddressTypes(ResolvedAddressTypes.IPV4_PREFERRED)
                .nameServerProvider(new SingletonDnsServerAddressStreamProvider(server.localAddress()))
                .searchDomains(Collections.<String>emptyList())
                .maxQueriesPerResolve(32);
    }

    /**
     * Builds a resolver closed after the test.
     */
    DnsNameResolver build(DnsNameResolverBuilder builder) {
        DnsNameResolver resolver = builder.build();
        resolvers.add(resolver);
        return resolver;
    }

    @AfterEach
    public void tearDown() throws Exception {
        for (DnsNameResolver resolver : resolvers) {
            resolver.close();
        }
        server.stop();
        records.clear();
        group.shutdownGracefully();
    }

    /**
     * Returns the types of the queries received by {@link #server} so far, in arrival order.
     */
    List<DnsRecordType> receivedTypes() {
        List<DnsRecordType> types = new ArrayList<DnsRecordType>();
        for (DnsQuestion question : server.receivedQuestions()) {
            types.add(question.type());
        }
        return types;
    }

    /**
     * Returns the types of the queries received by {@link #server} after the first {@code count} ones.
     */
    List<DnsRecordType> receivedTypesSince(int count) {
        List<DnsRecordType> types = receivedTypes();
        return types.subList(count, types.size());
    }

    /**
     * Returns the lower-case names of the queries received by {@link #server} so far, in arrival order.
     */
    List<String> receivedNames() {
        List<String> names = new ArrayList<String>();
        for (DnsQuestion question : server.receivedQuestions()) {
            names.add(question.name().toLowerCase(Locale.ROOT));
        }
        return names;
    }

    /**
     * Returns the lower-case names of the queries of {@code type} received by {@link #server} so far.
     */
    List<String> receivedNames(DnsRecordType type) {
        List<String> names = new ArrayList<String>();
        for (DnsQuestion question : server.receivedQuestions()) {
            if (question.type() == type) {
                names.add(question.name().toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }

    /**
     * Releases the answers deferred by {@code deferred}, once queried.
     */
    static void release(DeferredDnsAnswer deferred) throws InterruptedException {
        assertThat(deferred.queried().await(10, TimeUnit.SECONDS)).isTrue();
        deferred.queried().getNow().release();
    }

    static byte[] bytes(int... values) {
        byte[] bytes = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            bytes[i] = (byte) values[i];
        }
        return bytes;
    }

    static DnsHttpsQuery query(String host) {
        return new DnsHttpsQuery("https", host, 443);
    }

    List<DnsHttpsAddress> resolve(DnsHttpsQuery query) throws Exception {
        return resolve(resolver, query);
    }

    static List<DnsHttpsAddress> resolve(DnsNameResolver resolver, DnsHttpsQuery query) throws Exception {
        return resolver.resolveAll(query).get(10, TimeUnit.SECONDS);
    }

    static Throwable failure(DnsNameResolver resolver, DnsHttpsQuery query) throws Exception {
        return resolver.resolveAll(query).await().cause();
    }

    /**
     * Returns an address resolved through an HTTPS record of SvcPriority {@code priority}, without ECH.
     */
    static DnsHttpsAddress endpoint(int priority, String address, int port, String... protocols)
            throws UnknownHostException {
        return endpoint(priority, address, port, null, protocols);
    }

    /**
     * Returns an address resolved through an HTTPS record of SvcPriority {@code priority}, with the ECH configuration
     * {@code ech}.
     */
    static DnsHttpsAddress endpoint(int priority, String address, int port, byte[] ech, String... protocols)
            throws UnknownHostException {
        List<ProtocolId> ids = new ArrayList<ProtocolId>(protocols.length);
        for (String protocol : protocols) {
            ids.add(ProtocolId.valueOf(protocol));
        }
        return new DnsHttpsAddress(InetAddress.getByName(address), port, ids, ech, priority, null);
    }

    /**
     * Returns an address of the host, on port 443.
     */
    static DnsHttpsAddress host(String address) throws UnknownHostException {
        return host(address, 443);
    }

    static DnsHttpsAddress host(String address, int port) throws UnknownHostException {
        return DnsHttpsAddress.of(InetAddress.getByName(address), port);
    }

    static List<InetAddress> ips(List<DnsHttpsAddress> addresses) {
        List<InetAddress> result = new ArrayList<InetAddress>(addresses.size());
        for (DnsHttpsAddress address : addresses) {
            result.add(address.address());
        }
        return result;
    }

    /**
     * Asserts the TTL of {@code address}, whose records were cached during a resolution that started at
     * {@code beforeNanos} and whose result was computed before {@code afterNanos}, both from {@link System#nanoTime()}.
     */
    static void assertTtl(DnsHttpsAddress address, long ttlSeconds, long beforeNanos, long afterNanos) {
        assertThat(address.ttl()).isBetween(
                Duration.ofSeconds(ttlSeconds).minusNanos(afterNanos - beforeNanos), Duration.ofSeconds(ttlSeconds));
    }
}
