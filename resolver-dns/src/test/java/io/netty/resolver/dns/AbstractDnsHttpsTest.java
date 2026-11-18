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
import io.netty.resolver.ResolvedAddressTypes;
import io.netty.resolver.dns.mock.MockDnsServer;
import io.netty.resolver.dns.mock.MockRecordStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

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

    static byte[] bytes(int... values) {
        byte[] bytes = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            bytes[i] = (byte) values[i];
        }
        return bytes;
    }
}
