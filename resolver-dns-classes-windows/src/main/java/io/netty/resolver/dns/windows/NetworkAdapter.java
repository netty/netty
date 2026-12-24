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

import io.netty.util.internal.EmptyArrays;

/**
 * The DNS related configuration of a network adapter, as returned by {@code GetAdaptersAddresses}.
 * <p>
 * Instances are created from native code. Don't change the constructor signature without also changing
 * {@code netty_resolver_dns_windows.c}.
 */
final class NetworkAdapter {
    private final byte[][] nameServers;
    private final String dnsSuffix;
    private final String[] searchSuffixes;
    private final int ipv4Metric;
    private final int ipv6Metric;

    /**
     * @param nameServers the name servers of the adapter. Each entry is either 4 bytes (IPv4 address) or 20 bytes
     *                    (IPv6 address followed by the scope id in network byte order). Entries may be {@code null}
     *                    for address families we don't support.
     * @param dnsSuffix the connection specific DNS suffix, may be {@code null}.
     * @param searchSuffixes the DNS suffix search list of the adapter, may be {@code null}.
     * @param ipv4Metric the interface metric used for IPv4.
     * @param ipv6Metric the interface metric used for IPv6.
     */
    NetworkAdapter(byte[][] nameServers, String dnsSuffix, String[] searchSuffixes, int ipv4Metric, int ipv6Metric) {
        this.nameServers = nameServers == null ? new byte[0][] : nameServers;
        this.dnsSuffix = dnsSuffix;
        this.searchSuffixes = searchSuffixes == null ? EmptyArrays.EMPTY_STRINGS : searchSuffixes;
        this.ipv4Metric = ipv4Metric;
        this.ipv6Metric = ipv6Metric;
    }

    byte[][] nameServers() {
        return nameServers;
    }

    String dnsSuffix() {
        return dnsSuffix;
    }

    String[] searchSuffixes() {
        return searchSuffixes;
    }

    int ipv4Metric() {
        return ipv4Metric;
    }

    int ipv6Metric() {
        return ipv6Metric;
    }
}
