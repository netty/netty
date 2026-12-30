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
package io.netty.resolver.dns.windows;

import org.junit.jupiter.api.Test;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;

import static org.assertj.core.api.Assertions.assertThat;

class WindowsDnsConfigurationTest {

    private static byte[] ipv4(int a, int b, int c, int d) {
        return new byte[] { (byte) a, (byte) b, (byte) c, (byte) d };
    }

    private static byte[] ipv6(String address, int scopeId) throws Exception {
        byte[] bytes = new byte[20];
        System.arraycopy(InetAddress.getByName(address).getAddress(), 0, bytes, 0, 16);
        bytes[16] = (byte) (scopeId >>> 24);
        bytes[17] = (byte) (scopeId >>> 16);
        bytes[18] = (byte) (scopeId >>> 8);
        bytes[19] = (byte) scopeId;
        return bytes;
    }

    private static NetworkAdapter adapter(int metric, String dnsSuffix, String[] searchSuffixes,
                                          byte[]... nameServers) {
        return new NetworkAdapter(nameServers, dnsSuffix, searchSuffixes, metric, metric);
    }

    private static InetSocketAddress server(String address) throws Exception {
        return new InetSocketAddress(InetAddress.getByName(address), 53);
    }

    @Test
    void nameServersAreOrderedByMetricAndDeduplicated() throws Exception {
        NetworkAdapter wifi = adapter(50, null, null, ipv4(192, 168, 1, 1), ipv4(8, 8, 8, 8));
        NetworkAdapter vpn = adapter(5, null, null, ipv4(10, 0, 0, 1), ipv4(8, 8, 8, 8));

        assertThat(WindowsDnsConfiguration.nameServers(new NetworkAdapter[] { wifi, vpn }))
                .containsExactly(server("10.0.0.1"), server("8.8.8.8"), server("192.168.1.1"));
    }

    @Test
    void nameServersWithSameMetricKeepAdapterOrder() throws Exception {
        NetworkAdapter first = adapter(25, null, null, ipv4(10, 0, 0, 2));
        NetworkAdapter second = adapter(25, null, null, ipv4(10, 0, 0, 1));

        assertThat(WindowsDnsConfiguration.nameServers(new NetworkAdapter[] { first, second }))
                .containsExactly(server("10.0.0.2"), server("10.0.0.1"));
    }

    @Test
    void ipv6NameServersUseIpv6MetricAndKeepScope() throws Exception {
        NetworkAdapter adapter = new NetworkAdapter(
                new byte[][] { ipv4(10, 0, 0, 1), ipv6("fe80::1", 12) }, null, null, 100, 10);

        assertThat(WindowsDnsConfiguration.nameServers(new NetworkAdapter[] { adapter }))
                .hasSize(2)
                .first()
                .satisfies(address -> {
                    assertThat(address.getAddress()).isInstanceOf(Inet6Address.class);
                    assertThat(((Inet6Address) address.getAddress()).getScopeId()).isEqualTo(12);
                    assertThat(address.getPort()).isEqualTo(53);
                });
    }

    @Test
    void deprecatedSiteLocalDefaultsAreSkipped() throws Exception {
        NetworkAdapter adapter = adapter(10, null, null,
                ipv6("fec0:0:0:ffff::1", 1), ipv6("fec0:0:0:ffff::2", 1), ipv6("fec0:0:0:ffff::3", 1),
                ipv6("fec0:0:0:ffff::4", 0), ipv4(10, 0, 0, 1));

        assertThat(WindowsDnsConfiguration.nameServers(new NetworkAdapter[] { adapter }))
                .containsExactly(server("fec0:0:0:ffff::4"), server("10.0.0.1"));
    }

    @Test
    void unknownAndNullEntriesAreSkipped() throws Exception {
        NetworkAdapter adapter = adapter(10, null, null, null, new byte[3], new byte[16], ipv4(10, 0, 0, 1));

        assertThat(WindowsDnsConfiguration.nameServers(new NetworkAdapter[] { adapter, null }))
                .containsExactly(server("10.0.0.1"));
        assertThat(WindowsDnsConfiguration.nameServers(null)).isEmpty();
        assertThat(WindowsDnsConfiguration.nameServers(new NetworkAdapter[0])).isEmpty();
    }

    @Test
    void ipv4MappedAddressWithoutScopeIsReturnedAsIpv4() throws Exception {
        // ::ffff:10.0.0.1 followed by a zero scope id. InetAddress.getByName(...) would already return an
        // Inet4Address, so build the bytes by hand.
        byte[] bytes = new byte[20];
        bytes[10] = (byte) 0xff;
        bytes[11] = (byte) 0xff;
        bytes[12] = 10;
        bytes[15] = 1;
        InetAddress address = WindowsDnsConfiguration.toInetAddress(bytes);
        assertThat(address).isInstanceOf(Inet4Address.class);
        assertThat(address.getHostAddress()).isEqualTo("10.0.0.1");
    }

    @Test
    void globalSearchListWins() {
        NetworkAdapter adapter = adapter(10, "corp.example.com", new String[] { "example.com" });

        assertThat(WindowsDnsConfiguration.searchDomains(
                " a.example.org, ,b.example.org,a.example.org", "primary.example.net",
                new NetworkAdapter[] { adapter }))
                .containsExactly("a.example.org", "b.example.org");
    }

    @Test
    void emptyGlobalSearchListIsIgnored() {
        NetworkAdapter adapter = adapter(10, "corp.example.com", null);

        assertThat(WindowsDnsConfiguration.searchDomains(" , ", null, new NetworkAdapter[] { adapter }))
                .containsExactly("corp.example.com");
    }

    @Test
    void primarySuffixThenAdapterSuffixesOrderedByMetric() {
        NetworkAdapter wifi = adapter(50, "home.example", new String[] { "", "home.example", "lan.example" });
        NetworkAdapter vpn = adapter(5, "corp.example.com", new String[] { "example.com" });

        assertThat(WindowsDnsConfiguration.searchDomains(
                null, "primary.example.net", new NetworkAdapter[] { wifi, null, vpn }))
                .containsExactly("primary.example.net", "corp.example.com", "example.com", "home.example",
                        "lan.example");
    }

    @Test
    void noSearchDomains() {
        assertThat(WindowsDnsConfiguration.searchDomains(null, null, null)).isEmpty();
        assertThat(WindowsDnsConfiguration.searchDomains(null, "", new NetworkAdapter[0])).isEmpty();
    }
}
