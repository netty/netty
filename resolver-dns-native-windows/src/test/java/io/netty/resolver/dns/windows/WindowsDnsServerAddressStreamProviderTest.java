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

import io.netty.resolver.dns.DnsServerAddressStream;
import io.netty.resolver.dns.DnsServerAddressStreamProvider;
import io.netty.resolver.dns.DnsServerAddressStreamProviders;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.net.InetSocketAddress;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledOnOs(OS.WINDOWS)
public class WindowsDnsServerAddressStreamProviderTest {

    @Test
    public void testIsAvailable() {
        WindowsDnsServerAddressStreamProvider.ensureAvailability();
        assertThat(WindowsDnsServerAddressStreamProvider.isAvailable()).isTrue();
        assertThat(WindowsDnsServerAddressStreamProvider.unavailabilityCause()).isNull();
    }

    @Test
    public void testNameServerAddressStream() {
        DnsServerAddressStream stream = new WindowsDnsServerAddressStreamProvider().nameServerAddressStream("netty.io");
        assertThat(stream.size()).isPositive();
        for (int i = 0; i < stream.size(); i++) {
            InetSocketAddress address = stream.next();
            assertThat(address.isUnresolved()).isFalse();
            assertThat(address.getPort()).isEqualTo(53);
        }
    }

    @Test
    public void testSearchDomains() {
        List<String> searchDomains = WindowsDnsServerAddressStreamProvider.searchDomains();
        assertThat(searchDomains).doesNotContainNull().doesNotHaveDuplicates();
        for (String domain : searchDomains) {
            assertThat(domain).isNotBlank();
        }
    }

    @Test
    public void testPlatformDefault() {
        DnsServerAddressStreamProvider provider = DnsServerAddressStreamProviders.platformDefault();
        assertThat(provider).isInstanceOf(WindowsDnsServerAddressStreamProvider.class);
    }
}
