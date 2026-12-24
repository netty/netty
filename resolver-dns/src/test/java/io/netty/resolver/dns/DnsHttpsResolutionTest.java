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

import io.netty.channel.ChannelFuture;
import io.netty.channel.EventLoop;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.dns.DefaultDnsOptEcsRecord;
import io.netty.handler.codec.dns.DnsQuestion;
import io.netty.handler.codec.dns.DnsRecord;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.handler.codec.dns.ProtocolId;
import io.netty.handler.codec.dns.SvcParam;
import io.netty.resolver.ResolvedAddressTypes;
import io.netty.resolver.dns.mock.DeferredDnsAnswer;
import io.netty.resolver.dns.mock.MockDnsServer;
import io.netty.resolver.dns.mock.MockRecordStore;
import io.netty.util.concurrent.Future;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.netty.resolver.dns.mock.MockDnsServer.a;
import static io.netty.resolver.dns.mock.MockDnsServer.alpn;
import static io.netty.resolver.dns.mock.MockDnsServer.ech;
import static io.netty.resolver.dns.mock.MockDnsServer.https;
import static io.netty.resolver.dns.mock.MockDnsServer.ipv4Hint;
import static io.netty.resolver.dns.mock.MockDnsServer.ipv6Hint;
import static io.netty.resolver.dns.mock.MockDnsServer.port;
import static io.netty.resolver.dns.mock.MockDnsServer.raw;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests the resolution of HTTPS records through {@link DnsNameResolver#resolveAll(DnsHttpsQuery)}: the records
 * answered by the server and the settings of the resolver in, the {@link DnsHttpsAddress}es and the queries out.
 */
public class DnsHttpsResolutionTest extends AbstractDnsHttpsTest {

    /**
     * The number of AliasMode records followed for one resolution.
     */
    private static final int MAX_ALIASES = 8;

    @Test
    public void testServiceModeRecordsSortedByPriority() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 2, "b.example.net.", port(443));
        records.addHTTPS("example.com.", TEST_TTL, 1, "a.example.net.", alpn("h3"));
        records.addHTTPS("example.com.", TEST_TTL, 1, "c.example.net.");
        records.addA("a.example.net.", TEST_TTL, "198.51.100.1");
        records.addA("b.example.net.", TEST_TTL, "198.51.100.2");
        records.addA("c.example.net.", TEST_TTL, "198.51.100.3");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.1", 443, "h3", "http/1.1"),
                endpoint(1, "198.51.100.3", 443, "http/1.1"), endpoint(2, "198.51.100.2", 443, "http/1.1"));
    }

    @Test
    public void testKnownProtocolsAreTheProtocolIdConstants() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "a.example.net.", alpn("h2", "h3", "h3-29"));
        records.addA("a.example.net.", TEST_TTL, "198.51.100.1");

        List<ProtocolId> protocols = resolve(query("example.com")).get(0).protocols();

        assertThat(protocols).hasSize(4);
        assertThat(protocols.get(0)).isSameAs(ProtocolId.H2);
        assertThat(protocols.get(1)).isSameAs(ProtocolId.H3);
        assertThat(protocols.get(2)).isEqualTo(ProtocolId.valueOf("h3-29"));
        assertThat(protocols.get(3)).isSameAs(ProtocolId.HTTP_1_1);
    }

    @Test
    public void testEndpointParameters() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "a.example.net.", alpn("h2", "h3"));
        records.addHTTPS("example.com.", TEST_TTL, 2, "b.example.net.", alpn("h3"), SvcParam.NoDefaultAlpn.INSTANCE,
                port(8443), ipv4Hint("192.0.2.1"), ech(bytes(1, 2, 3)), ipv6Hint("2001:db8::1"));
        records.addA("a.example.net.", TEST_TTL, "198.51.100.1");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        // The second endpoint has no address: its hints are used.
        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.1", 443, "h2", "h3", "http/1.1"),
                endpoint(2, "192.0.2.1", 8443, bytes(1, 2, 3), "h3"),
                endpoint(2, "2001:db8::1", 8443, bytes(1, 2, 3), "h3"));
    }

    @Test
    public void testPortZeroIsReported() throws Exception {
        // RFC 9460, Section 7.2 allows a port between 0 and 65535: an endpoint on port 0 is not filtered.
        records.addHTTPS("example.com.", TEST_TTL, 1, ".", port(0));
        records.addA("example.com.", TEST_TTL, "192.0.2.1");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 0, "http/1.1"), host("192.0.2.1"));
    }

    @Test
    public void testUnsupportedMandatoryKey() throws Exception {
        // RFC 9460, Section 8: a record with a mandatory key the client does not support is ignored; ech is not
        // supported by default.
        records.addHTTPS("example.com.", TEST_TTL, 1, "ech.example.net.",
                new SvcParam.Mandatory(Collections.singletonList(SvcParam.ECH)), ech(bytes(1, 2, 3)));
        records.addHTTPS("example.com.", TEST_TTL, 2, "plain.example.net.");
        records.addA("ech.example.net.", TEST_TTL, "198.51.100.1");
        records.addA("plain.example.net.", TEST_TTL, "198.51.100.2");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(2, "198.51.100.2", 443, "http/1.1"));
    }

    @Test
    public void testNonSelfConsistentRecordDropped() throws Exception {
        // SvcPriority 1, TargetName ".", mandatory=port without a port SvcParam
        records.add(raw("example.com.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 1, 0, 0, 0, 0, 2, 0, 3)));
        records.addHTTPS("example.com.", TEST_TTL, 2, "valid.example.net.");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addA("valid.example.net.", TEST_TTL, "198.51.100.7");
        // Same record with the port SvcParam (8443), sent the same way, to show raw records do reach the resolver
        records.add(raw("consistent.example.com.", TEST_TTL, DnsRecordType.HTTPS,
                bytes(0, 1, 0, 0, 0, 0, 2, 0, 3, 0, 3, 0, 2, 0x20, 0xfb)));
        records.addA("consistent.example.com.", TEST_TTL, "192.0.2.2");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));
        List<DnsHttpsAddress> consistent = resolve(query("consistent.example.com"));

        assertThat(addresses).containsExactly(endpoint(2, "198.51.100.7", 443, "http/1.1"), host("192.0.2.1"));
        assertThat(consistent).containsExactly(endpoint(1, "192.0.2.2", 8443, "http/1.1"), host("192.0.2.2"));
    }

    // AliasMode

    @Test
    public void testAliasEndpointIsAppendedAfterAliasMode() throws Exception {
        // RFC 9460, Section 3, step 6: after an AliasMode record, an endpoint made of the final QNAME, the authority
        // port and no SvcParams is appended, here without any ServiceMode record at the alias target.
        records.addHTTPS("example.com.", TEST_TTL, 0, "cdn.example.net.");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        records.addA("cdn.example.net.", TEST_TTL, "198.51.100.7");
        List<DnsHttpsAddress> addresses = resolve(query("example.com"));
        records.clear();
        List<DnsHttpsAddress> fromCache = resolve(query("example.com"));

        for (List<DnsHttpsAddress> r : Arrays.asList(addresses, fromCache)) {
            // Without SvcParams, the ALPN set is the HTTPS default one (RFC 9460, Section 9): http/1.1 is the only
            // protocol the DNS data guarantees, the client can still negotiate HTTP/2 in the TLS handshake.
            assertThat(r).containsExactly(endpoint(65535, "198.51.100.7", 443, "http/1.1"),
                    host("192.0.2.1"), host("2001:db8::1"));
        }
    }

    @Test
    public void testAliasEndpointComesAfterServiceModeEndpoints() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 0, "cdn.example.net.");
        records.addHTTPS("cdn.example.net.", TEST_TTL, 2, "b.example.net.");
        records.addHTTPS("cdn.example.net.", TEST_TTL, 1, "a.example.net.",
                alpn("h2", "h3"), port(8443), ech(bytes(1, 2, 3)));
        records.addA("a.example.net.", TEST_TTL, "198.51.100.1");
        records.addA("b.example.net.", TEST_TTL, "198.51.100.2");
        records.addA("cdn.example.net.", TEST_TTL, "198.51.100.7");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        // The ServiceMode endpoints of the alias target by priority with their parameters, the alias endpoint with
        // the addresses of the alias target, then the host.
        assertThat(addresses).containsExactly(
                endpoint(1, "198.51.100.1", 8443, bytes(1, 2, 3), "h2", "h3", "http/1.1"),
                endpoint(2, "198.51.100.2", 443, "http/1.1"), endpoint(65535, "198.51.100.7", 443, "http/1.1"),
                host("192.0.2.1"));
    }

    @Test
    public void testAliasEndpointIsTheFinalAliasTarget() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 0, "a.example.net.");
        records.addHTTPS("a.example.net.", TEST_TTL, 0, "b.example.net.");
        records.addA("a.example.net.", TEST_TTL, "198.51.100.1");
        records.addA("b.example.net.", TEST_TTL, "198.51.100.2");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(65535, "198.51.100.2", 443, "http/1.1"));
    }

    @Test
    public void testNoAliasEndpointWhenAliasLimitReached() throws Exception {
        // RFC 9460, Section 3.1: reaching the limit falls back to the authority endpoint, without alias endpoint.
        for (int i = 0; i < MAX_ALIASES + 1; i++) {
            records.addHTTPS("n" + i + ".example.com.", TEST_TTL, 0, "n" + (i + 1) + ".example.com.");
            records.addA("n" + (i + 1) + ".example.com.", TEST_TTL, "198.51.100." + (i + 1));
        }
        records.addA("n0.example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("n0.example.com.", TEST_TTL, "2001:db8::1");

        List<DnsHttpsAddress> addresses = resolve(query("n0.example.com"));

        assertThat(addresses).containsExactly(host("192.0.2.1"), host("2001:db8::1"));
    }

    @Test
    public void testAliasModeWinsOverServiceMode() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "ignored.example.net.");
        records.addHTTPS("example.com.", TEST_TTL, 0, "svc.example.net.");
        records.addHTTPS("svc.example.net.", TEST_TTL, 1, ".");
        records.addA("ignored.example.net.", TEST_TTL, "198.51.100.9");
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        // The ServiceMode endpoint of the alias target, then the alias endpoint.
        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"),
                endpoint(65535, "198.51.100.7", 443, "http/1.1"));
    }

    @Test
    public void testFirstOfSeveralAliasModeRecordsIsFollowed() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 0, "first.example.net.");
        records.addHTTPS("example.com.", TEST_TTL, 0, "second.example.net.");
        records.addHTTPS("first.example.net.", TEST_TTL, 1, ".");
        records.addHTTPS("second.example.net.", TEST_TTL, 1, ".");
        records.addA("first.example.net.", TEST_TTL, "198.51.100.1");
        records.addA("second.example.net.", TEST_TTL, "198.51.100.2");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.1", 443, "http/1.1"),
                endpoint(65535, "198.51.100.1", 443, "http/1.1"));
    }

    @Test
    public void testAliasModeParamsAreIgnored() throws Exception {
        // SvcPriority 0, TargetName "svc.example.net.", mandatory=key65280 (unsupported, and missing)
        records.add(raw("example.com.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 0,
                3, 's', 'v', 'c', 7, 'e', 'x', 'a', 'm', 'p', 'l', 'e', 3, 'n', 'e', 't', 0,
                0, 0, 0, 2, 0xff, 0x00)));
        records.addHTTPS("svc.example.net.", TEST_TTL, 1, ".");
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        // The ServiceMode endpoint of the alias target, then the alias endpoint.
        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"),
                endpoint(65535, "198.51.100.7", 443, "http/1.1"));
    }

    @Test
    public void testAliasModeToRootMeansServiceUnavailable() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 0, ".");

        Throwable cause = failure(resolver, query("example.com"));

        // "." is not an alias target: nothing else is queried, and without addresses nothing is left.
        assertThat(cause).isInstanceOf(UnknownHostException.class);
        assertThat(receivedNames()).containsOnly("example.com.");
    }

    @Test
    public void testAliasModeLoop() throws Exception {
        records.addHTTPS("a.example.com.", TEST_TTL, 0, "b.example.com.");
        records.addHTTPS("b.example.com.", TEST_TTL, 0, "a.example.com.");

        Throwable cause = failure(resolver, query("a.example.com"));

        assertThat(cause).isExactlyInstanceOf(UnknownHostException.class);
        // The loop is detected without going round it up to the limit.
        assertThat(receivedNames()).containsOnlyOnce("b.example.com.");
    }

    @Test
    public void testAliasModeLimit() throws Exception {
        for (int i = 0; i < MAX_ALIASES + 1; i++) {
            records.addHTTPS("n" + i + ".example.com.", TEST_TTL, 0, "n" + (i + 1) + ".example.com.");
        }
        String last = "n" + (MAX_ALIASES + 1) + ".example.com.";
        records.addHTTPS(last, TEST_TTL, 1, ".");
        records.addA(last, TEST_TTL, "198.51.100.9");

        Throwable cause = failure(resolver, query("n0.example.com"));
        List<DnsHttpsAddress> addresses = resolve(query("n1.example.com"));

        assertThat(cause).isExactlyInstanceOf(UnknownHostException.class);
        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.9", 443, "http/1.1"),
                endpoint(65535, "198.51.100.9", 443, "http/1.1"));
    }

    @Test
    public void testAliasModeTargetWithCnameCacheLoop() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 0, "svc.example.net.");
        DnsCnameCache cnameCache = new DefaultDnsCnameCache();
        cnameCache.cache("svc.example.net.", "a.example.net.", Long.MAX_VALUE, group.next());
        cnameCache.cache("a.example.net.", "svc.example.net.", Long.MAX_VALUE, group.next());
        DnsNameResolver loopResolver = build(newResolver().cnameCache(cnameCache));

        Throwable cause = failure(loopResolver, query("example.com"));

        assertThat(cause).isExactlyInstanceOf(UnknownHostException.class);
        assertThat(cause.getMessage()).contains("CNAME loop");
    }

    // Port prefixed names

    @Test
    public void testHttpsRecordsOfAnotherPortUseThePortPrefixedName() throws Exception {
        // RFC 9460, Section 9.1: the HTTPS records of https://example.com:8443 are at _8443._https.example.com, while
        // the addresses are those of example.com; the records of example.com are for port 443.
        records.addHTTPS("example.com.", TEST_TTL, 1, "port443.example.net.");
        records.addHTTPS("_8443._https.example.com.", TEST_TTL, 1, "svc.example.net.", alpn("h3"));
        records.addA("port443.example.net.", TEST_TTL, "198.51.100.4");
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");

        List<DnsHttpsAddress> addresses = resolve(new DnsHttpsQuery("https", "example.com", 8443));
        int queries = receivedTypes().size();
        List<DnsHttpsAddress> fromCache = resolve(new DnsHttpsQuery("https", "example.com", 8443));
        int cachedQueries = receivedTypes().size();
        List<DnsHttpsAddress> port443 = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 8443, "h3", "http/1.1"),
                host("192.0.2.1", 8443));
        assertThat(fromCache).isEqualTo(addresses);
        assertThat(cachedQueries).isEqualTo(queries);
        // The records of example.com were not cached for port 8443: they are queried for port 443.
        assertThat(port443).containsExactly(endpoint(1, "198.51.100.4", 443, "http/1.1"), host("192.0.2.1"));
        assertThat(receivedNames(DnsRecordType.HTTPS))
                .containsExactly("_8443._https.example.com.", "example.com.");
    }

    @Test
    public void testDotTargetOfThePortPrefixedNameIsTheOriginHost() throws Exception {
        // RFC 9460, Section 2.5.2 makes "." the owner name, _8443._https.example.com, which has no addresses: like the
        // example of Section 10.4.1, it stands for the origin host, whose addresses are already resolved.
        records.addHTTPS("_8443._https.example.com.", TEST_TTL, 1, ".", alpn("h3"));
        records.addA("example.com.", TEST_TTL, "192.0.2.1");

        List<DnsHttpsAddress> addresses = resolve(new DnsHttpsQuery("https", "example.com", 8443));

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 8443, "h3", "http/1.1"),
                host("192.0.2.1", 8443));
        // Only the HTTPS query is sent for the port prefixed name.
        assertThat(receivedNames()).containsOnlyOnce("_8443._https.example.com.");
    }

    @Test
    public void testDotTargetOfThePortPrefixedNameUsesTheOriginAddressesOverHints() throws Exception {
        // RFC 9460, Section 7.3: the addresses of the origin host are available, so the hints are ignored.
        records.addHTTPS("_8443._https.example.com.", TEST_TTL, 1, ".", alpn("h3"), ipv4Hint("192.0.2.9"));
        records.addA("example.com.", TEST_TTL, "192.0.2.1");

        List<DnsHttpsAddress> addresses = resolve(new DnsHttpsQuery("https", "example.com", 8443));

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 8443, "h3", "http/1.1"),
                host("192.0.2.1", 8443));
    }

    // Malformed records

    @Test
    public void testCompressedTargetNameIsMalformed() throws Exception {
        // RFC 9460, Section 2.2 requires an uncompressed TargetName without listing compression as malformed: it is
        // treated as malformed, so the whole RRset is rejected.
        // SvcPriority 1, compressed TargetName
        records.add(raw("compressed.example.com.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 1, 0xc0, 0x0c)));
        records.addHTTPS("with-addresses.example.com.", TEST_TTL, 1, "valid.example.net.");
        records.add(raw("with-addresses.example.com.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 2, 0xc0, 0x0c)));
        records.addA("valid.example.net.", TEST_TTL, "198.51.100.7");
        records.addA("with-addresses.example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("with-addresses.example.com.", TEST_TTL, "2001:db8::1");

        Throwable withoutAddresses = failure(resolver, query("compressed.example.com"));
        List<DnsHttpsAddress> withAddresses = resolve(query("with-addresses.example.com"));

        assertThat(withoutAddresses).isInstanceOf(UnknownHostException.class)
                .hasCauseInstanceOf(CorruptedFrameException.class);
        assertThat(withAddresses).containsExactly(host("192.0.2.1"), host("2001:db8::1"));
    }

    @Test
    public void testMalformedWithAddressesFallsBackToAddresses() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "valid.example.net.");
        records.add(raw("example.com.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 2, 0, 0, 3, 0, 1, 1)));
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        records.addHTTPS("ipv4.example.com.", TEST_TTL, 1, "valid.example.net.");
        records.add(raw("ipv4.example.com.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 2, 0, 0, 3, 0, 1, 1)));
        records.addA("ipv4.example.com.", TEST_TTL, "192.0.2.1");
        records.addA("valid.example.net.", TEST_TTL, "198.51.100.7");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));
        List<DnsHttpsAddress> oneFamily = resolve(query("ipv4.example.com"));

        // The whole RRset is rejected, and the resolution falls back to non-SVCB (RFC 9460, Section 2.2), with any
        // address available.
        assertThat(addresses).containsExactly(host("192.0.2.1"), host("2001:db8::1"));
        assertThat(oneFamily).containsExactly(host("192.0.2.1"));
    }

    @Test
    public void testMalformedRecordWithAliasToRootFallsBackToAddresses() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 0, ".");
        records.add(raw("example.com.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 2, 0, 0, 3, 0, 1, 1)));
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        records.addHTTPS("no-addresses.example.com.", TEST_TTL, 0, ".");
        records.add(raw("no-addresses.example.com.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 2, 0, 0, 3, 0, 1, 1)));

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));
        Throwable withoutAddresses = failure(resolver, query("no-addresses.example.com"));

        // Rejecting the RRset also rejects its AliasMode record to ".".
        assertThat(addresses).containsExactly(host("192.0.2.1"), host("2001:db8::1"));
        assertThat(withoutAddresses).isInstanceOf(UnknownHostException.class)
                .hasCauseInstanceOf(CorruptedFrameException.class);
    }

    @Test
    public void testMalformedSetAtAliasTargetFallsBackToOriginAddresses() throws Exception {
        // RFC 9460 rejects the malformed RRset without saying what happens to the alias chain leading to it: the
        // resolution rejects all its HTTPS records and falls back to the addresses of the origin.
        records.addHTTPS("example.com.", TEST_TTL, 0, "svc.example.net.");
        records.addHTTPS("svc.example.net.", TEST_TTL, 1, "valid.example.net.");
        records.add(raw("svc.example.net.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 2, 0, 0, 3, 0, 1, 1)));
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");
        records.addA("valid.example.net.", TEST_TTL, "198.51.100.8");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(host("192.0.2.1"), host("2001:db8::1"));
    }

    @Test
    public void testMalformedWithoutAddressesFailsAsMalformed() throws Exception {
        // RFC 9460, Section 2.2 falls back to non-SVCB connection, which needs addresses: without them, the resolution
        // fails with a distinct exception so that the caller can fall back itself.
        // SvcPriority 1, TargetName ".", port with a 1-byte value
        records.add(raw("example.com.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 1, 0, 0, 3, 0, 1, 1)));

        Throwable noRecords = failure(resolver, query("example.com"));
        records.fail(DnsRecordType.A, DnsResponseCode.SERVFAIL);
        records.fail(DnsRecordType.AAAA, DnsResponseCode.SERVFAIL);
        Throwable queriesFailed = failure(resolver, query("example.com"));

        assertThat(noRecords).isInstanceOf(UnknownHostException.class)
                .hasCauseInstanceOf(CorruptedFrameException.class);
        assertThat(queriesFailed).isInstanceOf(UnknownHostException.class)
                .hasCauseInstanceOf(CorruptedFrameException.class);
    }

    @Test
    public void testMalformedOutcomeIsNotCached() throws Exception {
        // RFC 9460 says nothing about caching: neither the fallback nor the failure caused by a malformed RRset is
        // cached for HTTPS, even with negative caching, so that a fixed zone is used by the next resolution.
        records.add(raw("example.com.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 1, 0, 0, 3, 0, 1, 1)));
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        records.add(raw("no-addresses.example.com.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 1, 0, 0, 3, 0, 1, 1)));
        DnsNameResolver negativeCaching = build(newResolver().negativeTtl(30));
        List<DnsHttpsAddress> fallback = resolve(negativeCaching, query("example.com"));
        Throwable failure = failure(negativeCaching, query("no-addresses.example.com"));
        records.clear();
        records.addHTTPS("example.com.", TEST_TTL, 1, ".");
        records.addHTTPS("no-addresses.example.com.", TEST_TTL, 1, ".", ipv4Hint("192.0.2.9"));

        List<DnsHttpsAddress> fixed = resolve(negativeCaching, query("example.com"));
        List<DnsHttpsAddress> fixedWithoutAddresses = resolve(negativeCaching, query("no-addresses.example.com"));

        assertThat(fallback).containsExactly(host("192.0.2.1"), host("2001:db8::1"));
        assertThat(failure).isInstanceOf(UnknownHostException.class)
                .hasCauseInstanceOf(CorruptedFrameException.class);
        // The addresses are still cached, the HTTPS records are queried again.
        assertThat(fixed).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"),
                endpoint(1, "2001:db8::1", 443, "http/1.1"), host("192.0.2.1"), host("2001:db8::1"));
        assertThat(fixedWithoutAddresses).containsExactly(endpoint(1, "192.0.2.9", 443, "http/1.1"));
    }

    @Test
    public void testMalformedAddressRecordIsIgnoredLikeResolveAll() throws Exception {
        // RFC 9460 does not cover A/AAAA records: like DnsNameResolver.resolveAll, an address record with an RDATA of
        // the wrong length, including the length of the other family, is ignored, without affecting the rest of the
        // resolution.
        for (String name : Arrays.asList("example.com.", "other.example.com.")) {
            records.addHTTPS(name, TEST_TTL, 1, ".");
            records.addA(name, TEST_TTL, "192.0.2.1");
            records.add(raw(name, TEST_TTL, DnsRecordType.A, bytes(192, 0, 2, 2, 9)));
            records.add(raw(name, TEST_TTL, DnsRecordType.A, InetAddress.getByName("2001:db8::2").getAddress()));
            records.add(raw(name, TEST_TTL, DnsRecordType.AAAA, InetAddress.getByName("192.0.2.3").getAddress()));
        }

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));
        List<InetAddress> resolveAll = resolver.resolveAll("other.example.com.").get(10, TimeUnit.SECONDS);

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"), host("192.0.2.1"));
        assertThat(resolveAll).containsExactly(InetAddress.getByName("192.0.2.1"));
    }

    @Test
    public void testHttpsRecordsUpToTheLimitAreUsed() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "a.example.net.");
        records.addHTTPS("example.com.", TEST_TTL, 2, "b.example.net.");
        records.addA("a.example.net.", TEST_TTL, "198.51.100.1");
        records.addA("b.example.net.", TEST_TTL, "198.51.100.2");
        DnsNameResolver resolver = build(newResolver().maxHttpsRecords(2));

        assertThat(resolve(resolver, query("example.com"))).containsExactly(
                endpoint(1, "198.51.100.1", 443, "http/1.1"), endpoint(2, "198.51.100.2", 443, "http/1.1"));
    }

    @Test
    public void testHttpsRecordsAboveTheLimitFallBackToTheAddresses() throws Exception {
        // An RRset with more HTTPS records than the limit is rejected like a malformed one: the resolution falls back
        // to the addresses of the host, and nothing is cached so that a fixed zone is used by the next resolution.
        records.addHTTPS("example.com.", TEST_TTL, 1, "a.example.net.");
        records.addHTTPS("example.com.", TEST_TTL, 2, "b.example.net.");
        records.addHTTPS("example.com.", TEST_TTL, 3, "c.example.net.");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        DnsNameResolver resolver = build(newResolver().maxHttpsRecords(2));

        List<DnsHttpsAddress> addresses = resolve(resolver, query("example.com"));
        int queries = receivedTypes().size();
        resolve(resolver, query("example.com"));

        assertThat(addresses).containsExactly(host("192.0.2.1"));
        assertThat(receivedTypesSince(queries)).containsExactly(DnsRecordType.HTTPS);
    }

    @Test
    public void testHttpsRecordsAboveTheLimitWithoutAddressesFail() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "a.example.net.");
        records.addHTTPS("example.com.", TEST_TTL, 2, "b.example.net.");
        records.addHTTPS("example.com.", TEST_TTL, 3, "c.example.net.");
        DnsNameResolver resolver = build(newResolver().maxHttpsRecords(2));

        Throwable cause = failure(resolver, query("example.com"));

        assertThat(cause).isInstanceOf(UnknownHostException.class);
        assertThat(cause.getCause()).hasMessage("more than 2 HTTPS records for example.com.");
    }

    // Targets and hints

    @Test
    public void testTargetAddressesReuseOriginAnswers() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, ".");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        // Without resolve cache, the target cannot be answered by the cache instead.
        DnsNameResolver noResolveCache = build(newResolver().resolveCache(NoopDnsCache.INSTANCE));

        List<DnsHttpsAddress> addresses = resolve(noResolveCache, query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"),
                endpoint(1, "2001:db8::1", 443, "http/1.1"), host("192.0.2.1"), host("2001:db8::1"));
        // Only the three parallel queries: the target is the origin, whose answers are reused.
        assertThat(receivedTypes())
                .containsExactlyInAnyOrder(DnsRecordType.HTTPS, DnsRecordType.A, DnsRecordType.AAAA);
    }

    @Test
    public void testTargetAddressesResolvedOncePerTarget() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.", port(443));
        records.addHTTPS("example.com.", TEST_TTL, 2, "svc.example.net.", port(8443));
        records.addA("svc.example.net.", TEST_TTL, "192.0.2.1");
        records.addAAAA("svc.example.net.", TEST_TTL, "2001:db8::1");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"),
                endpoint(1, "2001:db8::1", 443, "http/1.1"), endpoint(2, "192.0.2.1", 8443, "http/1.1"),
                endpoint(2, "2001:db8::1", 8443, "http/1.1"));
        // One A query for example.com. (parallel) and one for svc.example.net., not one per endpoint.
        assertThat(receivedTypes()).containsExactlyInAnyOrder(
                DnsRecordType.HTTPS, DnsRecordType.A, DnsRecordType.AAAA, DnsRecordType.A, DnsRecordType.AAAA);
    }

    @Test
    public void testTargetsAreResolvedWithoutHttpsQuery() throws Exception {
        // A target only needs its addresses: its own HTTPS records are not queried.
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.");
        records.addHTTPS("svc.example.net.", TEST_TTL, 1, "other.example.net.");
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"));
        assertThat(receivedNames(DnsRecordType.HTTPS)).containsExactly("example.com.");
    }

    @Test
    public void testTargetAddressesFollowCname() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.");
        records.addCNAME("svc.example.net.", TEST_TTL, "cdn.example.net.");
        records.addA("cdn.example.net.", TEST_TTL, "198.51.100.7");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"));
    }

    @Test
    public void testUnresolvableTargetKeepsEndpoint() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.", ipv4Hint("192.0.2.9"));

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.9", 443, "http/1.1"));
    }

    @Test
    public void testAddressServfailWithHttps() throws Exception {
        records.fail(DnsRecordType.A, DnsResponseCode.SERVFAIL);
        records.fail(DnsRecordType.AAAA, DnsResponseCode.SERVFAIL);
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.", ipv4Hint("192.0.2.9"));

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        // The endpoint is kept: its target addresses could not be resolved either, but it has hints.
        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.9", 443, "http/1.1"));
    }

    @Test
    public void testHintsIgnoredWhenTheTargetHasAddresses() throws Exception {
        // RFC 9460, Section 7.3: if A and AAAA records for TargetName are available, the client SHOULD ignore hints.
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.", ipv4Hint("192.0.2.9"));
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"));
    }

    @Test
    public void testHintsOfTheAddressTypesOfTheResolver() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.",
                ipv4Hint("192.0.2.9"), ipv6Hint("2001:db8::9"));
        DnsNameResolver ipv4Only = build(newResolver().resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY));
        DnsNameResolver ipv6Preferred = build(newResolver().resolvedAddressTypes(ResolvedAddressTypes.IPV6_PREFERRED));

        assertThat(resolve(ipv4Only, query("example.com"))).containsExactly(endpoint(1, "192.0.2.9", 443, "http/1.1"));
        assertThat(resolve(ipv6Preferred, query("example.com"))).containsExactly(
                endpoint(1, "2001:db8::9", 443, "http/1.1"), endpoint(1, "192.0.2.9", 443, "http/1.1"));
    }

    @Test
    public void testAddressTypesOfTheResolver() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, ".");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        DnsNameResolver ipv4Only = build(newResolver().resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY));
        DnsNameResolver ipv6Preferred = build(newResolver().resolvedAddressTypes(ResolvedAddressTypes.IPV6_PREFERRED));

        List<DnsHttpsAddress> v4 = resolve(ipv4Only, query("example.com"));
        assertThat(receivedTypes()).doesNotContain(DnsRecordType.AAAA);
        List<DnsHttpsAddress> v6First = resolve(ipv6Preferred, query("example.com"));

        assertThat(v4).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"), host("192.0.2.1"));
        assertThat(v6First).containsExactly(endpoint(1, "2001:db8::1", 443, "http/1.1"),
                endpoint(1, "192.0.2.1", 443, "http/1.1"), host("2001:db8::1"), host("192.0.2.1"));
    }

    @Test
    public void testDuplicateRecordsAreRemoved() throws Exception {
        // An answer repeating its records gives each endpoint and each address once, in their order.
        records.addHTTPS("example.com.", TEST_TTL, 1, ".", alpn("h2"));
        records.addHTTPS("example.com.", TEST_TTL, 1, ".", alpn("h2"));
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addA("example.com.", TEST_TTL, "192.0.2.2");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 443, "h2", "http/1.1"),
                endpoint(1, "192.0.2.2", 443, "h2", "http/1.1"), host("192.0.2.1"), host("192.0.2.2"));
    }

    @Test
    public void testQueriesOfAResolutionShareTheQueryBudget() throws Exception {
        // The HTTPS records, the addresses and the targets of a resolution send at most maxQueriesPerResolve queries
        // in total, like resolveAll(String), so that many targets do not multiply the queries.
        for (int i = 1; i <= 10; i++) {
            records.addHTTPS("example.com.", TEST_TTL, i, "t" + i + ".example.net.");
            records.addA("t" + i + ".example.net.", TEST_TTL, "198.51.100." + i);
        }
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        DnsNameResolver resolver = build(newResolver().maxQueriesPerResolve(8));

        List<DnsHttpsAddress> addresses = resolve(resolver, query("example.com"));

        // HTTPS, A and AAAA for example.com, A and AAAA for t1 and t2, and only A for t3 when the budget runs out: the
        // targets are resolved in priority order, the others are not reached, like the existing resolver the result is
        // what was obtained.
        assertThat(receivedTypes()).hasSize(8);
        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.1", 443, "http/1.1"),
                endpoint(2, "198.51.100.2", 443, "http/1.1"), endpoint(3, "198.51.100.3", 443, "http/1.1"),
                host("192.0.2.1"));
    }

    // Caching

    @Test
    public void testAddressesCachedInResolveCache() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, ".");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));
        int queries = receivedTypes().size();
        List<InetAddress> resolveAll = resolver.resolveAll("example.com").get(10, TimeUnit.SECONDS);
        List<DnsHttpsAddress> fromCache = resolve(query("example.com"));

        // The addresses are those resolveAll uses, the HTTPS records are cached too.
        assertThat(resolveAll).containsExactly(
                InetAddress.getByName("192.0.2.1"), InetAddress.getByName("2001:db8::1"));
        assertThat(fromCache).isEqualTo(addresses);
        assertThat(receivedTypes()).hasSize(queries);
    }

    @Test
    public void testAddressesComeFromTheSharedResolveCache() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");
        records.addAAAA("svc.example.net.", TEST_TTL, "2001:db8::7");
        DnsCache resolveCache = new DefaultDnsCache();
        DnsNameResolver first = build(newResolver().resolveCache(resolveCache));
        DnsNameResolver second = build(newResolver().resolveCache(resolveCache));
        resolve(first, query("example.com"));
        int queries = receivedTypes().size();

        List<DnsHttpsAddress> addresses = resolve(second, query("example.com"));

        // The origin and target addresses go to the resolve cache of the resolver: another resolver with the same
        // resolve cache, but not the same HTTPS cache, only queries the HTTPS records.
        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"),
                endpoint(1, "2001:db8::7", 443, "http/1.1"), host("192.0.2.1"), host("2001:db8::1"));
        assertThat(receivedTypesSince(queries)).containsExactly(DnsRecordType.HTTPS);
    }

    @Test
    public void testCachedAddressesOfOneFamilyAreNotQueriedAgain() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, ".");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        DnsCache resolveCache = new DefaultDnsCache();
        DnsNameResolver ipv4Only = build(newResolver().resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY)
                .resolveCache(resolveCache));
        DnsNameResolver ipv4Preferred = build(newResolver().resolveCache(resolveCache));
        ipv4Only.resolveAll("example.com").get(10, TimeUnit.SECONDS);

        List<DnsHttpsAddress> addresses = resolve(ipv4Preferred, query("example.com"));
        List<InetAddress> resolveAll = ipv4Preferred.resolveAll("example.com").get(10, TimeUnit.SECONDS);

        // The cached addresses are used like DnsNameResolver does, only the HTTPS records are queried.
        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"), host("192.0.2.1"));
        assertThat(resolveAll).containsExactly(InetAddress.getByName("192.0.2.1"));
        assertThat(receivedTypes()).containsExactly(DnsRecordType.A, DnsRecordType.HTTPS);
    }

    @Test
    public void testCachedAddressesFilteredByTheAddressTypes() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, ".");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        DnsCache resolveCache = new DefaultDnsCache();
        DnsNameResolver ipv4Preferred = build(newResolver().resolveCache(resolveCache));
        DnsNameResolver ipv6Only = build(newResolver().resolvedAddressTypes(ResolvedAddressTypes.IPV6_ONLY)
                .resolveCache(resolveCache));
        resolve(ipv4Preferred, query("example.com"));
        int queries = receivedTypes().size();

        List<DnsHttpsAddress> addresses = resolve(ipv6Only, query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "2001:db8::1", 443, "http/1.1"), host("2001:db8::1"));
        assertThat(receivedTypesSince(queries)).containsExactly(DnsRecordType.HTTPS);
    }

    @Test
    public void testCachedHttpsRecordsAreNotQueriedAgain() throws Exception {
        // The addresses expired from the cache before the HTTPS records: only the addresses are queried.
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.");
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        resolve(query("example.com"));
        resolver.resolveCache().clear("example.com.");
        int queries = receivedTypes().size();

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"), host("192.0.2.1"));
        assertThat(receivedTypesSince(queries)).containsExactlyInAnyOrder(DnsRecordType.A, DnsRecordType.AAAA);
    }

    @Test
    public void testTargetAddressesOnCacheHit() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");
        records.addAAAA("svc.example.net.", TEST_TTL, "2001:db8::7");
        resolve(query("example.com"));
        records.clear();

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        // Both the HTTPS result and the target addresses come from the caches.
        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"),
                endpoint(1, "2001:db8::7", 443, "http/1.1"), host("192.0.2.1"), host("2001:db8::1"));
    }

    @Test
    public void testAliasChainFromCache() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 0, "svc.example.net.");
        records.addHTTPS("svc.example.net.", TEST_TTL, 1, ".");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");
        resolve(query("example.com"));
        records.clear();

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        // The ServiceMode endpoint of the alias target, then the alias endpoint.
        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"),
                endpoint(65535, "198.51.100.7", 443, "http/1.1"), host("192.0.2.1"), host("2001:db8::1"));
    }

    @Test
    public void testHttpsFailureNotCachedWithAddresses() throws Exception {
        records.fail(DnsRecordType.HTTPS, DnsResponseCode.SERVFAIL);
        records.addHTTPS("example.com.", TEST_TTL, 1, ".");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        List<DnsHttpsAddress> first = resolve(query("example.com"));
        records.clear();
        records.addHTTPS("example.com.", TEST_TTL, 1, ".");

        List<DnsHttpsAddress> second = resolve(query("example.com"));

        // The addresses of the first resolution are cached, but the missing HTTPS records are queried again.
        assertThat(first).containsExactly(host("192.0.2.1"), host("2001:db8::1"));
        assertThat(second).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"),
                endpoint(1, "2001:db8::1", 443, "http/1.1"), host("192.0.2.1"), host("2001:db8::1"));
    }

    @Test
    public void testAbsenceOfHttpsRecordsIsCachedWithSoaTtl() throws Exception {
        // RFC 2308, Section 5: the absence of records is cached for the minimum of the SOA TTL and SOA MINIMUM.
        records.addA("example.com.", 300, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        records.addSOA("example.com.", 600, 60);
        records.addA("example.net.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.net.", TEST_TTL, "2001:db8::1");
        records.addSOA("example.net.", 30, 60);

        long before = System.nanoTime();
        List<DnsHttpsAddress> com = resolve(query("example.com"));
        List<DnsHttpsAddress> net = resolve(query("example.net"));
        int queries = receivedTypes().size();
        List<DnsHttpsAddress> fromCache = resolve(query("example.com"));
        long after = System.nanoTime();

        // The addresses of the host are used as long as the absence of HTTPS records is cached, which bounds their
        // TTL below the one of their own records.
        assertThat(com).containsExactly(host("192.0.2.1"), host("2001:db8::1"));
        assertTtl(com.get(0), 60, before, after);
        assertTtl(net.get(0), 30, before, after);
        assertThat(fromCache).isEqualTo(com);
        assertTtl(fromCache.get(0), 60, before, after);
        assertThat(receivedTypes()).hasSize(queries);
    }

    @Test
    public void testAbsenceOfHttpsRecordsWithoutSoaIsNotCached() throws Exception {
        // RFC 2308, Section 5: negative responses without SOA records SHOULD NOT be cached. Only the HTTPS records are
        // queried again, the addresses are still cached.
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");

        resolve(query("example.com"));
        int queries = receivedTypes().size();
        resolve(query("example.com"));

        assertThat(receivedTypesSince(queries)).containsExactly(DnsRecordType.HTTPS);
    }

    @Test
    public void testNegativeCaching() throws Exception {
        DnsNameResolver negativeCaching = build(newResolver().negativeTtl(30));
        Throwable first = failure(negativeCaching, query("example.com"));
        int queries = receivedTypes().size();
        records.addHTTPS("example.com.", TEST_TTL, 1, ".", ipv4Hint("192.0.2.9"));

        Throwable second = failure(negativeCaching, query("example.com"));

        assertThat(first).isExactlyInstanceOf(UnknownHostException.class);
        assertThat(second).isSameAs(first);
        assertThat(receivedTypes()).hasSize(queries);
    }

    @Test
    public void testNoNegativeCachingByDefault() throws Exception {
        Throwable first = failure(resolver, query("example.com"));
        records.addHTTPS("example.com.", TEST_TTL, 1, ".", ipv4Hint("192.0.2.9"));

        List<DnsHttpsAddress> addresses = resolve(query("example.com"));

        assertThat(first).isExactlyInstanceOf(UnknownHostException.class);
        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.9", 443, "http/1.1"));
    }

    @Test
    public void testNegativeTtlAppliesToTheHttpsCacheWithACustomResolveCache() throws Exception {
        // No record at all: the resolution fails, and the failure of the HTTPS records is cached for the negative TTL,
        // while the custom resolve cache does not cache the failure of the addresses.
        DnsNameResolver negativeTtl = build(newResolver().resolveCache(new DefaultDnsCache()).negativeTtl(600));
        Throwable first = failure(negativeTtl, query("example.com"));
        int queries = receivedTypes().size();

        Throwable second = failure(negativeTtl, query("example.com"));

        assertThat(first).isInstanceOf(UnknownHostException.class);
        assertThat(second).isInstanceOf(UnknownHostException.class);
        assertThat(receivedTypesSince(queries)).containsExactlyInAnyOrder(DnsRecordType.A, DnsRecordType.AAAA);
    }

    @Test
    public void testServiceUnavailableNotCached() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 0, ".");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        DnsNameResolver negativeCaching = build(newResolver().negativeTtl(30));
        List<DnsHttpsAddress> first = resolve(negativeCaching, query("example.com"));
        records.clear();
        records.addHTTPS("example.com.", TEST_TTL, 1, ".");

        List<DnsHttpsAddress> second = resolve(negativeCaching, query("example.com"));

        assertThat(first).containsExactly(host("192.0.2.1"));
        assertThat(second).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"), host("192.0.2.1"));
    }

    @Test
    public void testMaxTtlZeroDisablesTheHttpsCache() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, ".");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        // The TTLs also apply to the CNAME and authoritative caches, which do not accept a maximum TTL of 0.
        DnsNameResolver noCaching = build(newResolver().cnameCache(NoopDnsCnameCache.INSTANCE)
                .authoritativeDnsServerCache(NoopAuthoritativeDnsServerCache.INSTANCE).ttl(0, 0));
        resolve(noCaching, query("example.com"));
        int queries = receivedTypes().size();

        List<DnsHttpsAddress> addresses = resolve(noCaching, query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"), host("192.0.2.1"));
        assertThat(receivedTypesSince(queries)).contains(DnsRecordType.HTTPS);
    }

    @Test
    public void testResultsWithAdditionalsAreNotCached() throws Exception {
        // The answers to queries with additionals, e.g. an ECS option, may depend on them: like the resolve cache,
        // the HTTPS cache neither answers nor keeps them.
        records.addHTTPS("example.com.", TEST_TTL, 1, ".");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        List<DnsRecord> additionals = Collections.<DnsRecord>singletonList(
                new DefaultDnsOptEcsRecord(1024, 24, new byte[] { (byte) 192, 0, 2, 0 }));
        resolver.resolveAll(query("example.com"), additionals).get(10, TimeUnit.SECONDS);
        int queries = receivedTypes().size();
        List<DnsHttpsAddress> withAdditionals =
                resolver.resolveAll(query("example.com"), additionals).get(10, TimeUnit.SECONDS);
        int queriesWithAdditionals = receivedTypes().size();
        resolve(query("example.com"));
        int queriesWithout = receivedTypes().size();

        List<DnsHttpsAddress> cached = resolver.resolveAll(query("example.com"), additionals)
                .get(10, TimeUnit.SECONDS);

        assertThat(withAdditionals).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"), host("192.0.2.1"));
        assertThat(receivedTypes().subList(queries, queriesWithAdditionals)).contains(DnsRecordType.HTTPS);
        // Without additionals, the result was not cached by the resolutions with additionals.
        assertThat(receivedTypes().subList(queriesWithAdditionals, queriesWithout))
                .contains(DnsRecordType.HTTPS);
        // With additionals, the result cached without them is not used.
        assertThat(cached).isEqualTo(withAdditionals);
        assertThat(receivedTypesSince(queriesWithout)).contains(DnsRecordType.HTTPS);
    }

    // Parallel queries

    @Test
    public void testHttpsAndAddressQueriesSentInParallel() throws Exception {
        DeferredDnsAnswer deferredHttps = records.deferred().addHTTPS("example.com.", TEST_TTL, 1, ".");
        DeferredDnsAnswer deferredA = records.deferred().addA("example.com.", TEST_TTL, "192.0.2.1");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("example.com.", TEST_TTL, "2001:db8::1");

        Future<List<DnsHttpsAddress>> result = resolver.resolveAll(query("example.com"));
        // The HTTPS, A and AAAA queries arrive while none is answered.
        assertQueried(deferredHttps.queried(), deferredA.queried(), deferredAaaa.queried());
        release(deferredHttps);
        release(deferredA);
        release(deferredAaaa);
        List<DnsHttpsAddress> addresses = result.get(10, TimeUnit.SECONDS);

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"),
                endpoint(1, "2001:db8::1", 443, "http/1.1"), host("192.0.2.1"), host("2001:db8::1"));
        assertThat(receivedTypes())
                .containsExactlyInAnyOrder(DnsRecordType.HTTPS, DnsRecordType.A, DnsRecordType.AAAA);
    }

    @Test
    public void testParallelHttpsNoDataWithAddresses() throws Exception {
        // The SOA defers the NODATA answer of the HTTPS query.
        DeferredDnsAnswer deferredSoa = records.deferred().addSOA("example.com.", 300, 60);
        DeferredDnsAnswer deferredA = records.deferred().addA("example.com.", TEST_TTL, "192.0.2.1");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("example.com.", TEST_TTL, "2001:db8::1");

        Future<List<DnsHttpsAddress>> result = resolver.resolveAll(query("example.com"));
        assertQueried(deferredSoa.queried(), deferredA.queried(), deferredAaaa.queried());
        release(deferredSoa);
        release(deferredA);
        release(deferredAaaa);
        List<DnsHttpsAddress> addresses = result.get(10, TimeUnit.SECONDS);

        assertThat(addresses).containsExactly(host("192.0.2.1"), host("2001:db8::1"));
    }

    @Test
    public void testParallelAliasModeWithAddresses() throws Exception {
        DeferredDnsAnswer deferredHttps = records.deferred().addHTTPS("example.com.", TEST_TTL, 0, "svc.example.net.");
        DeferredDnsAnswer deferredA = records.deferred().addA("example.com.", TEST_TTL, "192.0.2.1");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        records.addHTTPS("svc.example.net.", TEST_TTL, 1, ".", port(8443));
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");

        Future<List<DnsHttpsAddress>> result = resolver.resolveAll(query("example.com"));
        // The HTTPS, A and AAAA queries for example.com. arrive while none is answered; the follow-up queries for
        // svc.example.net. come after.
        assertQueried(deferredHttps.queried(), deferredA.queried(), deferredAaaa.queried());
        release(deferredHttps);
        release(deferredA);
        release(deferredAaaa);
        List<DnsHttpsAddress> addresses = result.get(10, TimeUnit.SECONDS);

        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 8443, "http/1.1"),
                endpoint(65535, "198.51.100.7", 443, "http/1.1"), host("192.0.2.1"), host("2001:db8::1"));
        // The parallel queries, the follow-up HTTPS query for svc.example.net., then its A/AAAA lookup.
        assertThat(receivedTypes()).containsExactlyInAnyOrder(
                DnsRecordType.HTTPS, DnsRecordType.A, DnsRecordType.AAAA,
                DnsRecordType.HTTPS, DnsRecordType.A, DnsRecordType.AAAA);
    }

    @Test
    public void testParallelQueriesFollowTheOriginCname() throws Exception {
        // The answers through the CNAME hold the deferred records of its target.
        records.addCNAME("example.com.", TEST_TTL, "cdn.example.net.");
        DeferredDnsAnswer deferredHttps = records.deferred().addHTTPS("cdn.example.net.", TEST_TTL, 1, ".");
        DeferredDnsAnswer deferredA = records.deferred().addA("cdn.example.net.", TEST_TTL, "192.0.2.1");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("cdn.example.net.", TEST_TTL, "2001:db8::1");

        Future<List<DnsHttpsAddress>> result = resolver.resolveAll(query("example.com"));
        assertQueried(deferredHttps.queried(), deferredA.queried(), deferredAaaa.queried());
        release(deferredHttps);
        release(deferredA);
        release(deferredAaaa);
        List<DnsHttpsAddress> addresses = result.get(10, TimeUnit.SECONDS);

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"),
                endpoint(1, "2001:db8::1", 443, "http/1.1"), host("192.0.2.1"), host("2001:db8::1"));
    }

    // Failures

    @Test
    public void testHttpsTimeoutWithAddresses() throws Exception {
        // Never released: the HTTPS queries time out.
        records.deferred(DnsRecordType.HTTPS);
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        DnsNameResolver fastResolver = build(newResolver().queryTimeoutMillis(500));

        List<DnsHttpsAddress> addresses = resolve(fastResolver, query("example.com"));

        assertThat(addresses).containsExactly(host("192.0.2.1"), host("2001:db8::1"));
    }

    @Test
    public void testHttpsRetriedOnNextServerWhileAddressesAnswered() throws Exception {
        // The first server answers the addresses but not HTTPS; the second one answers everything.
        // Never released: the HTTPS queries time out.
        records.deferred(DnsRecordType.HTTPS);
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        MockRecordStore secondRecords = new MockRecordStore().addHTTPS("example.com.", TEST_TTL, 1, ".", port(8443));
        MockDnsServer second = new MockDnsServer().store(secondRecords).start();
        try {
            DnsNameResolver twoServers = build(newResolver()
                    .nameServerProvider(new SequentialDnsServerAddressStreamProvider(
                            server.localAddress(), second.localAddress()))
                    .queryTimeoutMillis(500));

            List<DnsHttpsAddress> addresses = resolve(twoServers, query("example.com"));

            assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 8443, "http/1.1"),
                    endpoint(1, "2001:db8::1", 8443, "http/1.1"), host("192.0.2.1"), host("2001:db8::1"));
            assertThat(second.receivedQuestions()).extracting(DnsQuestion::type).contains(DnsRecordType.HTTPS);
        } finally {
            second.stop();
            secondRecords.clear();
        }
    }

    @Test
    public void testAllQueriesFail() throws Exception {
        records.fail(DnsRecordType.HTTPS, DnsResponseCode.SERVFAIL);
        records.fail(DnsRecordType.A, DnsResponseCode.SERVFAIL);
        records.fail(DnsRecordType.AAAA, DnsResponseCode.SERVFAIL);

        Throwable cause = failure(resolver, query("example.com"));

        assertThat(cause).isInstanceOf(UnknownHostException.class);
    }

    // Early completion: the resolution completes once it has the HTTPS part and an address of the family preferred
    // by the address types; the other family is not waited for.

    @Test
    public void testCompleteEarlyWithoutWaitingForTheOtherAddressFamily() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");
        DnsNameResolver completeEarly = build(newCompleteEarlyResolver());

        List<DnsHttpsAddress> addresses = resolve(completeEarly, query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"), host("192.0.2.1"));
        release(deferredAaaa);
    }

    @Test
    public void testCompleteEarlyWaitsForTheHttpsAnswer() throws Exception {
        DeferredDnsAnswer deferredHttps = records.deferred().addHTTPS("example.com.", TEST_TTL, 1, ".");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        CountDownLatch addressDone = new CountDownLatch(1);
        DnsNameResolver observedResolver = newObservedResolver(addressDone, DnsRecordType.A);

        Future<List<DnsHttpsAddress>> future = observedResolver.resolveAll(query("example.com"));

        assertThat(addressDone.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(isDone(future)).isFalse();
        release(deferredHttps);
        assertThat(future.get(10, TimeUnit.SECONDS)).containsExactly(
                endpoint(1, "192.0.2.1", 443, "http/1.1"), host("192.0.2.1"));
    }

    @Test
    public void testCompleteEarlyWaitsForThePreferredAddressFamily() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, ".");
        DeferredDnsAnswer deferredA = records.deferred().addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        CountDownLatch done = new CountDownLatch(2);
        DnsNameResolver observedResolver = newObservedResolver(done, DnsRecordType.HTTPS, DnsRecordType.AAAA);

        Future<List<DnsHttpsAddress>> future = observedResolver.resolveAll(query("example.com"));

        // The HTTPS answer and the other family are in, but not the preferred family.
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(isDone(future)).isFalse();
        release(deferredA);
        assertThat(future.get(10, TimeUnit.SECONDS)).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"),
                endpoint(1, "2001:db8::1", 443, "http/1.1"), host("192.0.2.1"), host("2001:db8::1"));
    }

    @Test
    public void testCompleteEarlyWithoutHttpsRecords() throws Exception {
        // An answer without HTTPS records completes the HTTPS part.
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        DnsNameResolver completeEarly = build(newCompleteEarlyResolver());

        List<DnsHttpsAddress> addresses = resolve(completeEarly, query("example.com"));

        assertThat(addresses).containsExactly(host("192.0.2.1"));
        release(deferredAaaa);
    }

    @Test
    public void testCompleteEarlyWaitsForTheAliasTarget() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 0, "svc.example.net.");
        records.addHTTPS("svc.example.net.", TEST_TTL, 1, ".");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");
        DnsNameResolver completeEarly = build(newCompleteEarlyResolver());

        List<DnsHttpsAddress> addresses = resolve(completeEarly, query("example.com"));

        // Completing on the AliasMode record would give the alias endpoint only, without the ServiceMode endpoint.
        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"),
                endpoint(65535, "198.51.100.7", 443, "http/1.1"), host("192.0.2.1"));
        release(deferredAaaa);
    }

    @Test
    public void testCompleteEarlyWhenTheHttpsQueryFails() throws Exception {
        // Without the HTTPS part, the resolution is a resolution of the addresses: it completes once it has the
        // preferred family, without waiting for the other one.
        records.fail(DnsRecordType.HTTPS, DnsResponseCode.SERVFAIL);
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        DnsNameResolver completeEarly = build(newCompleteEarlyResolver());

        List<DnsHttpsAddress> addresses = resolve(completeEarly, query("example.com"));

        assertThat(addresses).containsExactly(host("192.0.2.1"));
        release(deferredAaaa);
    }

    @Test
    public void testCompleteEarlyUsesTheOriginAddressesOverHints() throws Exception {
        // RFC 9460, Section 7.3: the A records of the target are available, so its hints are ignored. The AAAA
        // answer is not waited for, like for the addresses of the host, and its hints are not used in its place.
        records.addHTTPS("example.com.", TEST_TTL, 1, ".", alpn("h3"), port(4044), ipv4Hint("192.0.2.9"),
                ipv6Hint("2001:db8::9"));
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        DnsNameResolver completeEarly = build(newCompleteEarlyResolver());

        List<DnsHttpsAddress> addresses = resolve(completeEarly, query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.1", 4044, "h3", "http/1.1"), host("192.0.2.1"));
        release(deferredAaaa);
    }

    @Test
    public void testCompleteEarlyUsesTheHintsOfThePreferredFamily() throws Exception {
        // RFC 9460, Section 7.3: hints minimize connection latency. The target is still resolved so that its
        // addresses are cached for future connections.
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.", ipv4Hint("192.0.2.9"));
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        DeferredDnsAnswer deferredA = records.deferred().addA("svc.example.net.", TEST_TTL, "198.51.100.7");
        final CountDownLatch targetCached = new CountDownLatch(1);
        DnsCache resolveCache = new DefaultDnsCache() {
            @Override
            public DnsCacheEntry cache(String hostname, DnsRecord[] additionals, InetAddress address,
                                       long originalTtl, EventLoop loop) {
                if (hostname.startsWith("svc.example.net")) {
                    targetCached.countDown();
                }
                return super.cache(hostname, additionals, address, originalTtl, loop);
            }
        };
        DnsNameResolver completeEarly = build(newCompleteEarlyResolver().resolveCache(resolveCache));

        List<DnsHttpsAddress> addresses = resolve(completeEarly, query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "192.0.2.9", 443, "http/1.1"), host("192.0.2.1"));
        release(deferredAaaa);
        release(deferredA);
        assertThat(targetCached.await(10, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    public void testCompleteEarlyUsesTheIpv6HintsWhenIpv6IsPreferred() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.", ipv6Hint("2001:db8::9"));
        DeferredDnsAnswer deferredA = records.deferred().addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("svc.example.net.", TEST_TTL, "2001:db8::7");
        DnsNameResolver completeEarly = build(newCompleteEarlyResolver()
                .resolvedAddressTypes(ResolvedAddressTypes.IPV6_PREFERRED));

        List<DnsHttpsAddress> addresses = resolve(completeEarly, query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "2001:db8::9", 443, "http/1.1"), host("2001:db8::1"));
        release(deferredA);
        release(deferredAaaa);
    }

    @Test
    public void testCompleteEarlyWaitsForATargetWithoutHintOfThePreferredFamily() throws Exception {
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.", ipv6Hint("2001:db8::9"));
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("example.com.", TEST_TTL, "2001:db8::1");
        DeferredDnsAnswer deferredA = records.deferred().addA("svc.example.net.", TEST_TTL, "198.51.100.7");
        CountDownLatch done = new CountDownLatch(2);
        DnsNameResolver observedResolver = newObservedResolver(done, DnsRecordType.HTTPS, DnsRecordType.A);

        Future<List<DnsHttpsAddress>> future = observedResolver.resolveAll(query("example.com"));

        // The HTTPS answer and the preferred family of the origin are in, but the target is still resolved.
        assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(isDone(future)).isFalse();
        release(deferredAaaa);
        release(deferredA);
        assertThat(future.get(10, TimeUnit.SECONDS)).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"),
                host("192.0.2.1"));
    }

    @Test
    public void testCompleteEarlyResolvesTargetsLikeResolveAll() throws Exception {
        // The target is resolved like resolveAll(String) with completeOncePreferredResolved: only its preferred
        // family is waited for.
        records.addHTTPS("example.com.", TEST_TTL, 1, "svc.example.net.");
        records.addA("example.com.", TEST_TTL, "192.0.2.1");
        records.addA("svc.example.net.", TEST_TTL, "198.51.100.7");
        DeferredDnsAnswer deferredAaaa = records.deferred().addAAAA("svc.example.net.", TEST_TTL, "2001:db8::7");
        DnsNameResolver completeEarly = build(newCompleteEarlyResolver());

        List<DnsHttpsAddress> addresses = resolve(completeEarly, query("example.com"));

        assertThat(addresses).containsExactly(endpoint(1, "198.51.100.7", 443, "http/1.1"), host("192.0.2.1"));
        release(deferredAaaa);
    }

    // Search domains

    @Test
    public void testSearchDomainUsesCache() throws Exception {
        records.addHTTPS("svc.example.com.", TEST_TTL, 1, ".");
        records.addA("svc.example.com.", TEST_TTL, "192.0.2.1");
        records.addAAAA("svc.example.com.", TEST_TTL, "2001:db8::1");
        DnsNameResolver searchResolver = newSearchDomainResolver();
        List<DnsHttpsAddress> resolved = resolve(searchResolver, query("svc"));
        records.clear();

        List<DnsHttpsAddress> cached = resolve(searchResolver, query("svc"));

        assertThat(resolved).containsExactly(endpoint(1, "192.0.2.1", 443, "http/1.1"),
                endpoint(1, "2001:db8::1", 443, "http/1.1"), host("192.0.2.1"), host("2001:db8::1"));
        assertThat(cached).isEqualTo(resolved);
    }

    @Test
    public void testSearchDomainServiceUnavailable() throws Exception {
        // The search domain attempt "svc.example.com." finds an AliasMode record to ".", and the resolution should
        // report it rather than trying "svc." next, whose addresses would be used otherwise.
        records.addHTTPS("svc.example.com.", TEST_TTL, 0, ".");
        records.addA("svc.", TEST_TTL, "192.0.2.1");

        Throwable cause = failure(newSearchDomainResolver(), query("svc"));

        assertThat(cause).isInstanceOf(UnknownHostException.class);
        assertThat(receivedNames()).doesNotContain("svc.");
    }

    @Test
    public void testSearchDomainMalformedRecord() throws Exception {
        records.add(raw("svc.example.com.", TEST_TTL, DnsRecordType.HTTPS, bytes(0, 1, 0, 0, 3, 0, 1, 1)));

        Throwable cause = failure(newSearchDomainResolver(), query("svc"));

        assertThat(cause).isInstanceOf(UnknownHostException.class).hasCauseInstanceOf(CorruptedFrameException.class);
    }

    @Test
    public void testSearchDomainCacheUsedLikeResolveAll() throws Exception {
        records.addA("svc.sub.example.com.", TEST_TTL, "192.0.2.1");
        // The absence of HTTPS records is cached too.
        records.addSOA("example.com.", 300, 300);
        DnsNameResolver searchResolver = newSearchDomainResolver();
        resolve(searchResolver, query("svc.sub"));
        int queries = receivedTypes().size();

        // "svc.sub" has ndots dots, so it would be queried as is first: the cached search domain permutation
        // answers instead, as it does for resolveAll.
        List<DnsHttpsAddress> addresses = resolve(searchResolver, query("svc.sub"));
        List<InetAddress> resolveAll = searchResolver.resolveAll("svc.sub").get(10, TimeUnit.SECONDS);

        assertThat(addresses).containsExactly(host("192.0.2.1"));
        assertThat(resolveAll).containsExactly(InetAddress.getByName("192.0.2.1"));
        assertThat(receivedTypes()).hasSize(queries);
    }

    @Test
    public void testSearchDomainResultsComeFromOnePermutation() throws Exception {
        // Each search domain permutation queries all the types in parallel, and the first one with records wins, like
        // resolveAll: the endpoints and the addresses are never mixed from different names.
        records.addHTTPS("svc.example.com.", TEST_TTL, 1, ".", ipv4Hint("192.0.2.9"));
        records.addA("svc.example.net.", TEST_TTL, "192.0.2.1");
        records.addAAAA("svc.example.net.", TEST_TTL, "2001:db8::1");
        records.addA("web.example.com.", TEST_TTL, "192.0.2.7");
        records.addHTTPS("web.example.net.", TEST_TTL, 1, ".");
        DnsNameResolver searchResolver = build(newResolver()
                .searchDomains(Arrays.asList("example.com", "example.net"))
                .ndots(1));

        List<DnsHttpsAddress> svc = resolve(searchResolver, query("svc"));
        List<DnsHttpsAddress> web = resolve(searchResolver, query("web"));

        assertThat(svc).containsExactly(endpoint(1, "192.0.2.9", 443, "http/1.1"));
        assertThat(web).containsExactly(host("192.0.2.7"));
        assertThat(receivedNames()).contains("svc.example.com.", "web.example.com.")
                .doesNotContain("svc.example.net.", "web.example.net.");
    }

    private DnsNameResolver newSearchDomainResolver() {
        return build(newResolver().searchDomains(Collections.singletonList("example.com")).ndots(1));
    }

    private static void assertQueried(Future<?>... queried) throws InterruptedException {
        for (Future<?> future : queried) {
            assertThat(future.await(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    /**
     * Returns a resolver builder completing once the preferred address family is resolved, with a query timeout long
     * enough for the deferred queries not to time out before the resolution is awaited.
     */
    private DnsNameResolverBuilder newCompleteEarlyResolver() {
        return newResolver().completeOncePreferredResolved(true).queryTimeoutMillis(60000);
    }

    /**
     * Returns a resolver completing early, counting down {@code done} when a query of one of the {@code types}
     * completes.
     */
    private DnsNameResolver newObservedResolver(final CountDownLatch done, DnsRecordType... types) {
        final List<DnsRecordType> observed = Arrays.asList(types);
        final CountDownLatch ignored = new CountDownLatch(0);
        return build(newCompleteEarlyResolver().dnsQueryLifecycleObserverFactory(question ->
                new CompletionObserver(observed.contains(question.type()) ? done : ignored)));
    }

    /**
     * Returns whether {@code future} is done once the tasks already submitted to the event loop of the resolvers have
     * run, so that a completion triggered by an answer already processed is visible.
     */
    private boolean isDone(Future<?> future) throws Exception {
        group.next().submit(() -> { }).sync();
        return future.isDone();
    }

    /**
     * Counts down a latch when the query completes.
     */
    private static final class CompletionObserver implements DnsQueryLifecycleObserver {
        private final CountDownLatch done;

        CompletionObserver(CountDownLatch done) {
            this.done = done;
        }

        @Override
        public void queryWritten(InetSocketAddress dnsServerAddress, ChannelFuture future) {
        }

        @Override
        public void queryCancelled(int queriesRemaining) {
            done.countDown();
        }

        @Override
        public DnsQueryLifecycleObserver queryRedirected(List<InetSocketAddress> nameServers) {
            return this;
        }

        @Override
        public DnsQueryLifecycleObserver queryCNAMEd(DnsQuestion cnameQuestion) {
            return this;
        }

        @Override
        public DnsQueryLifecycleObserver queryNoAnswer(DnsResponseCode code) {
            return this;
        }

        @Override
        public void queryFailed(Throwable cause) {
            done.countDown();
        }

        @Override
        public void querySucceed() {
            done.countDown();
        }
    }
}
