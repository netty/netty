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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class OpenSslTest {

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

    @Test
    void boringSslHasX25519MLKEM768EnabledAndPreferredByDefault() throws Exception {
        if (OpenSsl.isBoringSSL() || OpenSsl.isAWSLC()) {
            assertEquals("X25519MLKEM768", OpenSsl.NAMED_GROUPS[0]);
        } else {
            assertNotEquals("X25519MLKEM768", OpenSsl.NAMED_GROUPS[0]);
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
