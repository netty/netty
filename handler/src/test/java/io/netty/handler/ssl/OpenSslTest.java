/*
 * Copyright 2017 The Netty Project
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
package io.netty.handler.ssl;

import io.netty.internal.tcnative.SSL;
import io.netty.internal.tcnative.SSLContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

final class OpenSslTest {

    @ParameterizedTest
    @EnumSource(value = SslProvider.class, names = { "OPENSSL", "OPENSSL_REFCNT" })
    void implementedOptionsAreAdvertised(SslProvider provider) {
        assertThat(SslProvider.isOptionSupported(provider, OpenSslContextOption.GROUPS))
                .isEqualTo(OpenSsl.isAvailable());
        assertThat(SslProvider.isOptionSupported(provider, OpenSslContextOption.MAX_CERTIFICATE_LIST_BYTES))
                .isEqualTo(OpenSsl.isAvailable());
        assertThat(SslProvider.isOptionSupported(provider, OpenSslContextOption.USE_JDK_PROVIDER_SIGNATURES))
                .isEqualTo(OpenSsl.isAvailable() && (OpenSsl.isBoringSSL() || OpenSsl.isAWSLC()));
    }

    @Test
    void renegotiationRequiresAvailableOpenSsl() {
        assertThat(OpenSsl.isRenegotiationSupported()).isEqualTo(
                OpenSsl.isAvailable() && !OpenSsl.isBoringSSL() && !OpenSsl.isAWSLC());
    }

    @Test
    void ocspSupportMatchesNativeLibrary() throws Exception {
        if (!OpenSsl.isAvailable()) {
            assertFalse(OpenSsl.isOcspSupported());
            return;
        }
        long ctx = SSLContext.make(SSL.SSL_PROTOCOL_TLSV1_2, SSL.SSL_MODE_CLIENT);
        try {
            try {
                SSLContext.enableOcsp(ctx, true);
            } catch (Throwable unsupported) {
                assertFalse(OpenSsl.isOcspSupported());
                return;
            }
            assertTrue(OpenSsl.isOcspSupported());
        } finally {
            SSLContext.free(ctx);
        }
    }

    @Test
    void testDefaultCiphers() {
        if (!OpenSsl.isTlsv13Supported()) {
            assertTrue(
                    OpenSsl.DEFAULT_CIPHERS.size() <= SslUtils.DEFAULT_CIPHER_SUITES.length);
        }
    }

    /**
     * Returns {@code true} if the native library supports the X25519MLKEM768 group (for example BoringSSL, AWS-LC and
     * OpenSSL 3.5+), checked independently of the default groups in {@link OpenSsl}.
     */
    static boolean supportsX25519MLKEM768() {
        if (!OpenSsl.isAvailable()) {
            return false;
        }
        try {
            long ctx = SSLContext.make(SSL.SSL_PROTOCOL_ALL, SSL.SSL_MODE_SERVER);
            try {
                return SSLContext.setCurvesList(ctx, "X25519MLKEM768");
            } finally {
                SSL.clearError();
                SSLContext.free(ctx);
            }
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Returns {@code true} if the default groups are not overridden via {@code -Djdk.tls.namedGroups}.
     */
    static boolean usesDefaultNamedGroups() {
        return System.getProperty("jdk.tls.namedGroups") == null;
    }

    @Test
    void x25519MLKEM768EnabledAndPreferredByDefaultWhereSupported() throws Exception {
        assumeTrue(OpenSsl.isAvailable());
        assumeTrue(usesDefaultNamedGroups());
        if (supportsX25519MLKEM768()) {
            assertEquals("X25519MLKEM768", OpenSsl.NAMED_GROUPS[0]);
        } else {
            // If the native library doesn't support the group, it must have been filtered out of the defaults.
            assertThat(OpenSsl.NAMED_GROUPS).doesNotContain("X25519MLKEM768").isNotEmpty();
        }
    }

    @Test
    void defaultGroupsSendClassicalKeyShareOnOpenSsl() throws Exception {
        assumeTrue(usesDefaultNamedGroups());
        assumeTrue(supportsX25519MLKEM768());
        if (OpenSsl.isBoringSSL() || OpenSsl.isAWSLC()) {
            // These always send a classical key share in addition to the hybrid one, and don't support the syntax.
            assertThat(OpenSsl.NAMED_GROUPS_SPEC).isEqualTo(OpenSsl.NAMED_GROUPS);
        } else {
            // LibreSSL reports a lower version number and doesn't support the key share syntax.
            assumeTrue(OpenSsl.version() >= 0x30500000L);
            // OpenSSL 3.5+: key shares for X25519MLKEM768 and the first classical group, with X25519MLKEM768 in its
            // own preference tuple.
            List<String> classicalGroups = Arrays.asList(OpenSsl.NAMED_GROUPS).subList(1, OpenSsl.NAMED_GROUPS.length);
            assertThat(OpenSsl.NAMED_GROUPS_SPEC).containsExactly(
                    "*X25519MLKEM768/*" + String.join(":", classicalGroups));
        }
    }

    @Test
    void availableJavaCipherSuitesMustNotContainNullOrEmptyElement() {
        OpenSsl.availableJavaCipherSuites().forEach(suite -> {
            assertNotNull(suite);
            assertFalse(suite.isEmpty());
        });
    }

    @Test
    void availableOpenSslCipherSuitesMustNotContainNullOrEmptyElement() {
        OpenSsl.availableOpenSslCipherSuites().forEach(suite -> {
            assertNotNull(suite);
            assertFalse(suite.isEmpty());
        });
    }
}
