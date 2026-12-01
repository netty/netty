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
package io.netty.resolver.dns.macos;

import io.netty.resolver.dns.DnsServerAddresses;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.Map;

import static io.netty.resolver.dns.macos.MacOSDnsServerAddressStreamProvider.nameServerAddressStream;
import static org.assertj.core.api.Assertions.assertThat;

public class MacOSDnsServerAddressStreamProviderTest {

    @Test
    public void singleLabelDomainSelectedWhenMatch() {
        Map<String, DnsServerAddresses> resolverMap = new HashMap<String, DnsServerAddresses>();
        resolverMap.put("", DnsServerAddresses.sequential(new InetSocketAddress("127.0.0.2", 53)));
        resolverMap.put("mydomain", DnsServerAddresses.sequential(new InetSocketAddress("127.0.0.4", 53)));
        resolverMap.put("dc1.mydomain", DnsServerAddresses.sequential(new InetSocketAddress("127.0.0.5", 53)));

        assertThat(nameServerAddressStream(resolverMap, "test.mydomain").next().getHostString()).isEqualTo("127.0.0.4");
        assertThat(nameServerAddressStream(resolverMap, "test.dc1.mydomain").next().getHostString())
                .isEqualTo("127.0.0.5");
        // a bare name is expanded with the search domains and stays on the default name servers
        assertThat(nameServerAddressStream(resolverMap, "mydomain").next().getHostString()).isEqualTo("127.0.0.2");
    }
}
