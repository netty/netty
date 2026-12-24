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

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Turns the raw configuration returned by the native code into name servers and search domains. This is kept
 * separate from {@link WindowsDnsServerAddressStreamProvider} so it can be tested without the native library.
 */
final class WindowsDnsConfiguration {
    static final int DNS_PORT = 53;

    private static final int IPV4_ADDRESS_LENGTH = 4;
    private static final int IPV6_ADDRESS_LENGTH = 16;
    private static final int IPV6_ADDRESS_WITH_SCOPE_LENGTH = IPV6_ADDRESS_LENGTH + 4;

    private WindowsDnsConfiguration() {
    }

    /**
     * Returns the name servers of all adapters, without duplicates. Name servers of adapters with a lower interface
     * metric come first, as that is the adapter Windows prefers. For equal metrics the order in which the adapters
     * were returned is kept.
     */
    static List<InetSocketAddress> nameServers(NetworkAdapter[] adapters) {
        if (adapters == null || adapters.length == 0) {
            return Collections.emptyList();
        }
        List<RankedAddress> ranked = new ArrayList<RankedAddress>();
        for (NetworkAdapter adapter : adapters) {
            if (adapter == null) {
                continue;
            }
            for (byte[] nameServer : adapter.nameServers()) {
                InetAddress address = toInetAddress(nameServer);
                if (address == null || isDeprecatedSiteLocalDefault(address)) {
                    continue;
                }
                long metric = unsignedMetric(
                        address instanceof Inet6Address ? adapter.ipv6Metric() : adapter.ipv4Metric());
                ranked.add(new RankedAddress(address, metric, ranked.size()));
            }
        }
        Collections.sort(ranked, RankedAddress.COMPARATOR);

        Set<InetSocketAddress> nameServers = new LinkedHashSet<InetSocketAddress>(ranked.size());
        for (RankedAddress address : ranked) {
            nameServers.add(new InetSocketAddress(address.address, DNS_PORT));
        }
        return new ArrayList<InetSocketAddress>(nameServers);
    }

    /**
     * Returns the search domains, following the same rules as the Windows DNS client:
     * <ul>
     *     <li>If a global suffix search list is configured (via group policy or the "Append these DNS suffixes"
     *     setting) only that list is used.</li>
     *     <li>Otherwise the primary DNS suffix of the computer is used, followed by the connection specific suffixes
     *     of the adapters.</li>
     * </ul>
     *
     * @param globalSearchList the comma separated global suffix search list, or {@code null}.
     * @param primaryDnsSuffix the primary DNS suffix of the computer, or {@code null}.
     * @param adapters the network adapters, may be {@code null}.
     */
    static List<String> searchDomains(String globalSearchList, String primaryDnsSuffix, NetworkAdapter[] adapters) {
        Set<String> searchDomains = new LinkedHashSet<String>();
        if (globalSearchList != null) {
            for (String domain : globalSearchList.split(",")) {
                addSearchDomain(searchDomains, domain);
            }
            if (!searchDomains.isEmpty()) {
                return new ArrayList<String>(searchDomains);
            }
        }

        addSearchDomain(searchDomains, primaryDnsSuffix);
        if (adapters != null) {
            NetworkAdapter[] sorted = adapters.clone();
            // Arrays.sort is stable for objects, so adapters with the same metric keep their order.
            Arrays.sort(sorted, ADAPTER_COMPARATOR);
            for (NetworkAdapter adapter : sorted) {
                if (adapter == null) {
                    continue;
                }
                addSearchDomain(searchDomains, adapter.dnsSuffix());
                for (String suffix : adapter.searchSuffixes()) {
                    addSearchDomain(searchDomains, suffix);
                }
            }
        }
        return new ArrayList<String>(searchDomains);
    }

    private static void addSearchDomain(Set<String> searchDomains, String domain) {
        if (domain == null) {
            return;
        }
        domain = domain.trim();
        if (!domain.isEmpty()) {
            searchDomains.add(domain);
        }
    }

    /**
     * Converts the address encoding used by the native code to an {@link InetAddress}, or returns {@code null} if
     * the encoding is not known.
     */
    static InetAddress toInetAddress(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        try {
            switch (bytes.length) {
                case IPV4_ADDRESS_LENGTH:
                    return InetAddress.getByAddress(bytes);
                case IPV6_ADDRESS_WITH_SCOPE_LENGTH:
                    byte[] ipv6 = Arrays.copyOf(bytes, IPV6_ADDRESS_LENGTH);
                    int scopeId = (bytes[16] & 0xff) << 24 | (bytes[17] & 0xff) << 16 |
                            (bytes[18] & 0xff) << 8 | bytes[19] & 0xff;
                    if (scopeId == 0) {
                        // Without a scope id IPv4-mapped addresses are returned as Inet4Address.
                        return InetAddress.getByAddress(ipv6);
                    }
                    return Inet6Address.getByAddress(null, ipv6, scopeId);
                default:
                    return null;
            }
        } catch (UnknownHostException e) {
            // Only thrown for an illegal length, which we checked above.
            return null;
        }
    }

    /**
     * Windows reports {@code fec0:0:0:ffff::1}, {@code ::2} and {@code ::3} as DNS servers for adapters that have
     * IPv6 enabled but got no DNS server configured. These are deprecated site-local addresses that nothing answers
     * on, so we skip them like other resolvers do.
     */
    static boolean isDeprecatedSiteLocalDefault(InetAddress address) {
        if (!(address instanceof Inet6Address)) {
            return false;
        }
        byte[] bytes = address.getAddress();
        if ((bytes[0] & 0xff) != 0xfe || (bytes[1] & 0xff) != 0xc0) {
            return false;
        }
        for (int i = 2; i < 6; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        if ((bytes[6] & 0xff) != 0xff || (bytes[7] & 0xff) != 0xff) {
            return false;
        }
        for (int i = 8; i < 15; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return bytes[15] >= 1 && bytes[15] <= 3;
    }

    // Metrics are unsigned 32-bit values in Windows.
    private static long unsignedMetric(int metric) {
        return metric & 0xffffffffL;
    }

    private static long metric(NetworkAdapter adapter) {
        return Math.min(unsignedMetric(adapter.ipv4Metric()), unsignedMetric(adapter.ipv6Metric()));
    }

    private static final Comparator<NetworkAdapter> ADAPTER_COMPARATOR = new Comparator<NetworkAdapter>() {
        @Override
        public int compare(NetworkAdapter a1, NetworkAdapter a2) {
            if (a1 == null || a2 == null) {
                return a1 == null ? (a2 == null ? 0 : 1) : -1;
            }
            return compareMetric(metric(a1), metric(a2));
        }
    };

    private static int compareMetric(long m1, long m2) {
        return m1 < m2 ? -1 : m1 == m2 ? 0 : 1;
    }

    private static final class RankedAddress {
        static final Comparator<RankedAddress> COMPARATOR = new Comparator<RankedAddress>() {
            @Override
            public int compare(RankedAddress a1, RankedAddress a2) {
                int result = compareMetric(a1.metric, a2.metric);
                if (result != 0) {
                    return result;
                }
                return a1.index < a2.index ? -1 : a1.index == a2.index ? 0 : 1;
            }
        };

        final InetAddress address;
        final long metric;
        final int index;

        RankedAddress(InetAddress address, long metric, int index) {
            this.address = address;
            this.metric = metric;
            this.index = index;
        }
    }
}
