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
package io.netty.handler.codec.quic;

import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.InetSocketAddress;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the hybrid post-quantum group {@code X25519MLKEM768} is enabled by default, while peers that only
 * support classical groups can still connect.
 */
public class QuicNamedGroupsTest extends AbstractQuicTest {

    private static final String[] HYBRID_ONLY = { "X25519MLKEM768" };

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testDefaultClientAndServer(Executor executor) throws Throwable {
        try {
            // Both sides use the defaults, which prefer X25519MLKEM768.
            assertHandshake(executor, null, null, "X25519MLKEM768");
        } finally {
            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testDefaultClientOffersHybridGroup(Executor executor) throws Throwable {
        try {
            // The server only accepts X25519MLKEM768, so this only works if the default client offers it.
            assertHandshake(executor, null, HYBRID_ONLY, "X25519MLKEM768");
        } finally {
            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testDefaultServerAcceptsHybridGroup(Executor executor) throws Throwable {
        try {
            // The client only offers X25519MLKEM768, so this only works if the default server accepts it.
            assertHandshake(executor, HYBRID_ONLY, null, "X25519MLKEM768");
        } finally {
            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testJavaGroupNameIsConverted(Executor executor) throws Throwable {
        try {
            // The lowercase Java name must be converted to the case-sensitive BoringSSL name.
            assertHandshake(executor, new String[] { "x25519mlkem768" }, HYBRID_ONLY, "X25519MLKEM768");
        } finally {
            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testClassicalOnlyClient(Executor executor) throws Throwable {
        try {
            assertHandshake(executor, new String[] { "x25519" }, null, "X25519");
            assertHandshake(executor, new String[] { "secp256r1" }, null, "P-256");
        } finally {
            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testClassicalOnlyServer(Executor executor) throws Throwable {
        try {
            assertHandshake(executor, null, new String[] { "x25519" }, "X25519");
            assertHandshake(executor, null, new String[] { "secp256r1" }, "P-256");
        } finally {
            shutdown(executor);
        }
    }

    @ParameterizedTest
    @MethodSource("newSslTaskExecutors")
    public void testNoCommonGroupFails(Executor executor) throws Throwable {
        try {
            // Sanity check that restricting the groups is effective, otherwise the tests above prove nothing.
            assertThrows(ExecutionException.class,
                    () -> assertHandshake(executor, new String[] { "x25519" }, HYBRID_ONLY, null));
        } finally {
            shutdown(executor);
        }
    }

    private static void assertHandshake(Executor executor, String @Nullable [] clientGroups,
                                        String @Nullable [] serverGroups, @Nullable String expectedGroup)
            throws Throwable {
        QuicSslContextBuilder serverContextBuilder = QuicSslContextBuilder.forServer(
                        QuicTestUtils.SELF_SIGNED_CERTIFICATE.privateKey(), null,
                        QuicTestUtils.SELF_SIGNED_CERTIFICATE.certificate())
                .applicationProtocols(QuicTestUtils.PROTOS);
        if (serverGroups != null) {
            serverContextBuilder.option(BoringSSLContextOption.GROUPS, serverGroups);
        }
        Channel server = QuicTestUtils.newServer(
                QuicTestUtils.newQuicServerBuilder(executor, serverContextBuilder.build()),
                InsecureQuicTokenHandler.INSTANCE, QuicTestUtils.NOOP_HANDLER, QuicTestUtils.NOOP_HANDLER);

        QuicSslContextBuilder clientContextBuilder = QuicSslContextBuilder.forClient()
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .applicationProtocols(QuicTestUtils.PROTOS);
        if (clientGroups != null) {
            clientContextBuilder.option(BoringSSLContextOption.GROUPS, clientGroups);
        }
        Channel channel = QuicTestUtils.newClient(
                QuicTestUtils.newQuicClientBuilder(executor, clientContextBuilder.build()));
        try {
            QuicChannel quicChannel = QuicTestUtils.newQuicChannelBootstrap(channel)
                    .handler(new ChannelInboundHandlerAdapter())
                    .streamHandler(new ChannelInboundHandlerAdapter())
                    .remoteAddress((InetSocketAddress) server.localAddress())
                    .connect()
                    .get();
            assertTrue(quicChannel.isActive());
            // The group used for the key exchange is captured from the native handshake callback.
            assertEquals(expectedGroup, ((QuicheQuicSslEngine) quicChannel.sslEngine()).namedGroup());
            quicChannel.close().sync();
        } finally {
            server.close().sync();
            channel.close().sync();
        }
    }
}
