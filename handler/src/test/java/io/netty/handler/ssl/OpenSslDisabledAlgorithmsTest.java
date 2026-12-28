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
package io.netty.handler.ssl;

import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.internal.tcnative.SSL;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.internal.ResourcesUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import java.io.File;
import java.nio.ByteBuffer;
import java.security.Security;
import java.util.Arrays;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests that the {@code jdk.tls.disabledAlgorithms} security property is respected by the OpenSSL implementation.
 * <p>
 * The security property is global state, so this test must not run concurrently with others.
 */
@Isolated
class OpenSslDisabledAlgorithmsTest {

    private static final String PROPERTY = "jdk.tls.disabledAlgorithms";
    private static final ByteBuffer EMPTY = ByteBuffer.allocate(0);

    private String originalValue;

    @BeforeAll
    static void setUpClass() throws Exception {
        OpenSsl.ensureAvailability();
        // Let the JDK initialize its own (cached) view of the property before we change it, so we do not leak the
        // changes made by this test into tests that use the JDK implementation.
        SSLContext.getDefault().createSSLEngine().getEnabledProtocols();
    }

    @BeforeEach
    void saveProperty() {
        originalValue = Security.getProperty(PROPERTY);
    }

    @AfterEach
    void restoreProperty() {
        Security.setProperty(PROPERTY, originalValue == null ? "" : originalValue);
    }

    private static SslContextBuilder newServerBuilder() {
        File keyFile = ResourcesUtil.getFile(OpenSslDisabledAlgorithmsTest.class, "test_unencrypted.pem");
        File crtFile = ResourcesUtil.getFile(OpenSslDisabledAlgorithmsTest.class, "test.crt");
        return SslContextBuilder.forServer(crtFile, keyFile).sslProvider(SslProvider.OPENSSL);
    }

    @Test
    void protocolsDisabledViaSecurityPropertyAreNotEnabled() throws Exception {
        assumeTrue(OpenSsl.isProtocolSupported(SslProtocols.TLS_v1));
        Security.setProperty(PROPERTY, "SSLv3, TLSv1");
        SslContext context = newServerBuilder().protocols(SslProtocols.TLS_v1, SslProtocols.TLS_v1_2).build();
        SSLEngine engine = null;
        try {
            engine = context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            assertThat(engine.getEnabledProtocols()).containsExactly(SslProtocols.SSL_v2_HELLO, SslProtocols.TLS_v1_2);

            engine.setEnabledProtocols(new String[] { SslProtocols.TLS_v1, SslProtocols.TLS_v1_2 });
            assertThat(engine.getEnabledProtocols()).containsExactly(SslProtocols.SSL_v2_HELLO, SslProtocols.TLS_v1_2);
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void protocolsNotDisabledViaSecurityPropertyAreEnabled() throws Exception {
        assumeTrue(OpenSsl.isProtocolSupported(SslProtocols.TLS_v1));
        Security.setProperty(PROPERTY, "SSLv3");
        SslContext context = newServerBuilder().protocols(SslProtocols.TLS_v1, SslProtocols.TLS_v1_2).build();
        SSLEngine engine = null;
        try {
            engine = context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            assertThat(engine.getEnabledProtocols())
                    .containsExactly(SslProtocols.SSL_v2_HELLO, SslProtocols.TLS_v1, SslProtocols.TLS_v1_2);
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void parsedSecurityPropertyIsReusedUntilItChanges() {
        Security.setProperty(PROPERTY, "TLSv1, RC4");
        JdkDisabledAlgorithms first = JdkDisabledAlgorithms.current();
        assertThat(JdkDisabledAlgorithms.current()).isSameAs(first);

        Security.setProperty(PROPERTY, "TLSv1.1");
        JdkDisabledAlgorithms second = JdkDisabledAlgorithms.current();
        assertThat(second).isNotSameAs(first);
        assertThat(second.isProtocolDisabled(SslProtocols.TLS_v1_1)).isTrue();
        assertThat(second.isProtocolDisabled(SslProtocols.TLS_v1)).isFalse();
        assertThat(JdkDisabledAlgorithms.current()).isSameAs(second);
    }

    @Test
    void changeOfSecurityPropertyIsPickedUpByNewContexts() throws Exception {
        assumeTrue(OpenSsl.isProtocolSupported(SslProtocols.TLS_v1));
        Security.setProperty(PROPERTY, "");
        SslContext first = newServerBuilder().protocols(SslProtocols.TLS_v1, SslProtocols.TLS_v1_2).build();
        Security.setProperty(PROPERTY, "TLSv1");
        SslContext second = newServerBuilder().protocols(SslProtocols.TLS_v1, SslProtocols.TLS_v1_2).build();
        SSLEngine firstEngine = null;
        SSLEngine secondEngine = null;
        try {
            firstEngine = first.newEngine(UnpooledByteBufAllocator.DEFAULT);
            secondEngine = second.newEngine(UnpooledByteBufAllocator.DEFAULT);
            assertThat(firstEngine.getEnabledProtocols())
                    .containsExactly(SslProtocols.SSL_v2_HELLO, SslProtocols.TLS_v1, SslProtocols.TLS_v1_2);
            assertThat(secondEngine.getEnabledProtocols())
                    .containsExactly(SslProtocols.SSL_v2_HELLO, SslProtocols.TLS_v1_2);
        } finally {
            ReferenceCountUtil.release(firstEngine);
            ReferenceCountUtil.release(secondEngine);
            ReferenceCountUtil.release(first);
            ReferenceCountUtil.release(second);
        }
    }

    @Test
    void cipherSuitesDisabledViaSecurityPropertyAreRemoved() throws Exception {
        String disabled = "TLS_RSA_WITH_AES_128_CBC_SHA";
        String enabled = "TLS_RSA_WITH_AES_256_CBC_SHA";
        assumeTrue(OpenSsl.isCipherSuiteAvailable(disabled) && OpenSsl.isCipherSuiteAvailable(enabled));
        Security.setProperty(PROPERTY, disabled);
        SslContext context = newServerBuilder()
                .protocols(SslProtocols.TLS_v1_2)
                .ciphers(Arrays.asList(disabled, enabled))
                .build();
        try {
            assertThat(context.cipherSuites()).containsExactly(enabled);
        } finally {
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void contextCreationFailsIfAllCipherSuitesAreDisabledViaSecurityProperty() {
        String cipher = "TLS_RSA_WITH_AES_128_CBC_SHA";
        assumeTrue(OpenSsl.isCipherSuiteAvailable(cipher));
        Security.setProperty(PROPERTY, cipher);
        SslContextBuilder builder = newServerBuilder()
                .protocols(SslProtocols.TLS_v1_2)
                .ciphers(Collections.singletonList(cipher));
        // Must not fall back to the OpenSSL defaults, which would silently enable the disabled cipher suite.
        assertThatThrownBy(builder::build).isInstanceOf(SSLException.class).hasMessageContaining(PROPERTY);
    }

    @Test
    void cipherSuiteWildcardPatternsAreRespected() throws Exception {
        Security.setProperty(PROPERTY, "TLS_RSA_*");
        SslContext context = newServerBuilder().build();
        try {
            assertThat(context.cipherSuites()).noneMatch(suite -> suite.startsWith("TLS_RSA_"));
        } finally {
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void cipherSuitesDisabledViaJdkAlgorithmNamesAreRemoved() throws Exception {
        Security.setProperty(PROPERTY, "SHA1");
        SslContext context = newServerBuilder().build();
        try {
            assertThat(context.cipherSuites()).noneMatch(suite -> suite.endsWith("_SHA"));
        } finally {
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void cipherSuitesInOpenSslFormatDisabledViaSecurityPropertyAreRemoved() throws Exception {
        String disabled = "TLS_RSA_WITH_AES_128_CBC_SHA";
        String enabled = "TLS_RSA_WITH_AES_256_CBC_SHA";
        assumeTrue(OpenSsl.isCipherSuiteAvailable(disabled) && OpenSsl.isCipherSuiteAvailable(enabled));
        Security.setProperty(PROPERTY, disabled);
        SslContext context = newServerBuilder()
                .protocols(SslProtocols.TLS_v1_2)
                .ciphers(Arrays.asList("AES128-SHA", "AES256-SHA"))
                .build();
        SSLEngine engine = null;
        try {
            engine = context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            assertThat(engine.getEnabledCipherSuites()).contains(enabled).doesNotContain(disabled);
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void cipherSuitesDisabledViaSecurityPropertyAreNotEnabledOnTheEngine() throws Exception {
        String disabled = "TLS_RSA_WITH_AES_128_CBC_SHA";
        String enabled = "TLS_RSA_WITH_AES_256_CBC_SHA";
        assumeTrue(OpenSsl.isCipherSuiteAvailable(disabled) && OpenSsl.isCipherSuiteAvailable(enabled));
        Security.setProperty(PROPERTY, disabled);
        SslContext context = newServerBuilder().protocols(SslProtocols.TLS_v1_2).build();
        SSLEngine engine = null;
        try {
            engine = context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            engine.setEnabledCipherSuites(new String[] { disabled, enabled });
            assertThat(engine.getEnabledCipherSuites()).contains(enabled).doesNotContain(disabled);
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void protocolDisabledInsideTheEnabledRangeIsNotEnabled() throws Exception {
        assumeTrue(OpenSsl.isProtocolSupported(SslProtocols.TLS_v1) &&
                OpenSsl.isProtocolSupported(SslProtocols.TLS_v1_1));
        Security.setProperty(PROPERTY, SslProtocols.TLS_v1_1);
        SslContext context = newServerBuilder()
                .protocols(SslProtocols.TLS_v1, SslProtocols.TLS_v1_1, SslProtocols.TLS_v1_2)
                .build();
        ReferenceCountedOpenSslEngine engine = null;
        try {
            engine = (ReferenceCountedOpenSslEngine) context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            int options = SSL.getOptions(engine.sslPointer());
            assertThat(options & SSL.SSL_OP_NO_TLSv1_1).as("SSL_OP_NO_TLSv1_1").isEqualTo(SSL.SSL_OP_NO_TLSv1_1);
            // The range must stay contiguous, so everything below the disabled protocol is disabled as well.
            assertThat(options & SSL.SSL_OP_NO_TLSv1).as("SSL_OP_NO_TLSv1").isEqualTo(SSL.SSL_OP_NO_TLSv1);
            assertThat(options & SSL.SSL_OP_NO_TLSv1_2).as("SSL_OP_NO_TLSv1_2").isZero();
            // What is reported must match what is really enabled.
            assertThat(engine.getEnabledProtocols()).containsExactly(SslProtocols.SSL_v2_HELLO, SslProtocols.TLS_v1_2);

            engine.setEnabledProtocols(
                    new String[] { SslProtocols.TLS_v1, SslProtocols.TLS_v1_1, SslProtocols.TLS_v1_2 });
            options = SSL.getOptions(engine.sslPointer());
            assertThat(options & SSL.SSL_OP_NO_TLSv1).as("SSL_OP_NO_TLSv1").isEqualTo(SSL.SSL_OP_NO_TLSv1);
            assertThat(options & SSL.SSL_OP_NO_TLSv1_1).as("SSL_OP_NO_TLSv1_1").isEqualTo(SSL.SSL_OP_NO_TLSv1_1);
            assertThat(options & SSL.SSL_OP_NO_TLSv1_2).as("SSL_OP_NO_TLSv1_2").isZero();
            assertThat(engine.getEnabledProtocols()).containsExactly(SslProtocols.SSL_v2_HELLO, SslProtocols.TLS_v1_2);
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void settingOnlyDisabledCipherSuitesOnTheEngineFails() throws Exception {
        String disabled = "TLS_RSA_WITH_AES_128_CBC_SHA";
        assumeTrue(OpenSsl.isCipherSuiteAvailable(disabled));
        Security.setProperty(PROPERTY, disabled);
        SslContext context = newServerBuilder().protocols(SslProtocols.TLS_v1_2).build();
        SSLEngine engine = null;
        try {
            engine = context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            SSLEngine sslEngine = engine;
            assertThatThrownBy(() -> sslEngine.setEnabledCipherSuites(new String[] { disabled }))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(PROPERTY);
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void protocolsAreNotEnabledIfOnlyTlsv13CipherSuitesAreLeft() throws Exception {
        String disabled = "TLS_RSA_WITH_AES_128_CBC_SHA";
        assumeTrue(OpenSsl.isTlsv13Supported() && OpenSsl.isCipherSuiteAvailable(disabled));
        Security.setProperty(PROPERTY, disabled);
        SslContext context = newServerBuilder()
                .protocols(SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_3)
                .ciphers(Arrays.asList(disabled, "TLS_AES_128_GCM_SHA256"))
                .build();
        ReferenceCountedOpenSslEngine engine = null;
        try {
            engine = (ReferenceCountedOpenSslEngine) context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            assertThat(engine.getEnabledProtocols()).doesNotContain(SslProtocols.TLS_v1_2);
            assertThat(SSL.getOptions(engine.sslPointer()) & SSL.SSL_OP_NO_TLSv1_2).isNotZero();
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void tlsv12IsNotEnabledIfOnlyTlsv13CipherSuitesAreConfigured() throws Exception {
        assumeTrue(OpenSsl.isTlsv13Supported());
        Security.setProperty(PROPERTY, "TLS_RSA_*");
        SslContext context = newServerBuilder()
                .protocols(SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_3)
                .ciphers(Collections.singletonList("TLS_AES_128_GCM_SHA256"))
                .build();
        ReferenceCountedOpenSslEngine engine = null;
        try {
            engine = (ReferenceCountedOpenSslEngine) context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            assertThat(engine.getEnabledProtocols()).doesNotContain(SslProtocols.TLS_v1_2);
            assertThat(SSL.getOptions(engine.sslPointer()) & SSL.SSL_OP_NO_TLSv1_2).isNotZero();
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void reEnablingTlsv12OnTheEngineDoesNotEnableDisabledNativeDefaultCipherSuites() throws Exception {
        assumeTrue(OpenSsl.isTlsv13Supported());
        Security.setProperty(PROPERTY, "TLS_RSA_*");
        // Only a TLSv1.3 cipher suite is configured, so TLSv1.2 is not enabled by default (see
        // tlsv12IsNotEnabledIfOnlyTlsv13CipherSuitesAreConfigured()).
        SslContext context = newServerBuilder()
                .protocols(SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_3)
                .ciphers(Collections.singletonList("TLS_AES_128_GCM_SHA256"))
                .build();
        ReferenceCountedOpenSslEngine engine = null;
        try {
            engine = (ReferenceCountedOpenSslEngine) context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            assertThat(engine.getEnabledProtocols()).doesNotContain(SslProtocols.TLS_v1_2);

            // The user explicitly enables TLSv1.2 on the engine. This is allowed, but must not make the suites that
            // are disabled via the security property available, which would be the case if the library defaults were
            // used for TLSv1.2.
            engine.setEnabledProtocols(new String[] { SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_3 });
            assertThat(SSL.getOptions(engine.sslPointer()) & SSL.SSL_OP_NO_TLSv1_2).isZero();
            assertThat(engine.getEnabledCipherSuites())
                    .isNotEmpty()
                    .noneMatch(suite -> suite.startsWith("TLS_RSA_"));
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void tlsv12CanNotBeEnabledOnTheEngineIfAllNonTlsv13CipherSuitesAreDisabled() throws Exception {
        assumeTrue(OpenSsl.isTlsv13Supported());
        // Disables all non TLSv1.3 cipher suites, so there is nothing that could be used for TLSv1.2 and the library
        // defaults, which are not filtered by the property, must not be used either.
        Security.setProperty(PROPERTY, "TLS_*_WITH_*");
        SslContext context = newServerBuilder()
                .protocols(SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_3)
                .ciphers(Collections.singletonList("TLS_AES_128_GCM_SHA256"))
                .build();
        ReferenceCountedOpenSslEngine engine = null;
        try {
            engine = (ReferenceCountedOpenSslEngine) context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            engine.setEnabledProtocols(new String[] { SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_3 });
            assertThat(engine.getEnabledProtocols()).doesNotContain(SslProtocols.TLS_v1_2);
            assertThat(SSL.getOptions(engine.sslPointer()) & SSL.SSL_OP_NO_TLSv1_2).isNotZero();

            engine.setEnabledCipherSuites(new String[] { "TLS_AES_128_GCM_SHA256" });
            engine.setEnabledProtocols(new String[] { SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_3 });
            assertThat(engine.getEnabledProtocols()).doesNotContain(SslProtocols.TLS_v1_2);
            assertThat(SSL.getOptions(engine.sslPointer()) & SSL.SSL_OP_NO_TLSv1_2).isNotZero();
        } finally {
            ReferenceCountUtil.release(engine);
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void handshakeDoesNotNegotiateDisabledCipherSuiteIfTlsv12IsEnabledOnTheEngine() throws Exception {
        assumeTrue(OpenSsl.isTlsv13Supported());
        // Create the client first, as the security property is also applied to client contexts.
        Security.setProperty(PROPERTY, "");
        SslContext clientContext = SslContextBuilder.forClient()
                .sslProvider(SslProvider.OPENSSL)
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .endpointIdentificationAlgorithm(null)
                .protocols(SslProtocols.TLS_v1_2)
                .ciphers(Collections.singletonList("TLS_RSA_WITH_AES_128_GCM_SHA256"))
                .build();
        SslContext controlServerContext = null;
        SslContext serverContext = null;
        SSLEngine client = null;
        SSLEngine server = null;
        try {
            // Control: without the property the library defaults are used for TLSv1.2 and the handshake works, so
            // the failure below is caused by the property and not by the setup.
            controlServerContext = newServerBuilder()
                    .protocols(SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_3)
                    .ciphers(Collections.singletonList("TLS_AES_128_GCM_SHA256"))
                    .build();
            client = clientContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
            server = controlServerContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
            server.setEnabledProtocols(new String[] { SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_3 });
            boolean controlSucceeded;
            try {
                handshake(client, server);
                controlSucceeded = true;
            } catch (SSLException ignore) {
                controlSucceeded = false;
            }
            assumeTrue(controlSucceeded, "TLS_RSA_WITH_AES_128_GCM_SHA256 can not be negotiated by this OpenSSL build");

            Security.setProperty(PROPERTY, "TLS_RSA_*");
            serverContext = newServerBuilder()
                    .protocols(SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_3)
                    .ciphers(Collections.singletonList("TLS_AES_128_GCM_SHA256"))
                    .build();
            ReferenceCountUtil.release(client);
            ReferenceCountUtil.release(server);
            client = clientContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
            server = serverContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
            server.setEnabledProtocols(new String[] { SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_3 });

            SSLEngine c = client;
            SSLEngine s = server;
            // The only suite the client offers is disabled for the server, so the handshake must fail.
            assertThatThrownBy(() -> handshake(c, s)).isInstanceOf(SSLException.class);
        } finally {
            ReferenceCountUtil.release(client);
            ReferenceCountUtil.release(server);
            ReferenceCountUtil.release(clientContext);
            ReferenceCountUtil.release(controlServerContext);
            ReferenceCountUtil.release(serverContext);
        }
    }

    @Test
    void contextCreationFailsIfOnlyTlsv12AndTlsv13CipherSuitesAreConfigured() {
        assumeTrue(OpenSsl.isTlsv13Supported());
        Security.setProperty(PROPERTY, "TLS_RSA_*");
        SslContextBuilder builder = newServerBuilder()
                .protocols(SslProtocols.TLS_v1_2)
                .ciphers(Collections.singletonList("TLS_AES_128_GCM_SHA256"));
        // TLSv1.2 can not be used without a TLSv1.2 cipher suite, so there is no protocol left.
        assertThatThrownBy(builder::build).isInstanceOf(SSLException.class).hasMessageContaining(PROPERTY);
    }

    @Test
    void contextCreationFailsIfAllProtocolsAreDisabledViaSecurityProperty() {
        assumeTrue(OpenSsl.isProtocolSupported(SslProtocols.TLS_v1));
        Security.setProperty(PROPERTY, SslProtocols.TLS_v1);
        SslContextBuilder builder = newServerBuilder().protocols(SslProtocols.TLS_v1);
        assertThatThrownBy(builder::build).isInstanceOf(SSLException.class).hasMessageContaining(PROPERTY);
    }

    @Test
    void noPaddingDisablesCbcAndGcmButNotChaCha20() throws Exception {
        String chacha = "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256";
        String cbc = "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA";
        String gcm = "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256";
        assumeTrue(OpenSsl.isCipherSuiteAvailable(chacha) && OpenSsl.isCipherSuiteAvailable(cbc) &&
                OpenSsl.isCipherSuiteAvailable(gcm));
        // The JDK transformation of ChaCha20-Poly1305 does not include NoPadding.
        Security.setProperty(PROPERTY, "NoPadding");
        SslContext context = newServerBuilder()
                .protocols(SslProtocols.TLS_v1_2)
                .ciphers(Arrays.asList(chacha, cbc, gcm))
                .build();
        try {
            assertThat(context.cipherSuites()).containsExactly(chacha);
        } finally {
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    void handshakeFailsIfTheOnlyProtocolOfThePeerIsDisabled() throws Exception {
        assumeTrue(OpenSsl.isProtocolSupported(SslProtocols.TLS_v1));
        // Create the client first, as the security property is also applied to client contexts.
        Security.setProperty(PROPERTY, "");
        SslContext clientContext = SslContextBuilder.forClient()
                .sslProvider(SslProvider.OPENSSL)
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .endpointIdentificationAlgorithm(null)
                .protocols(SslProtocols.TLS_v1)
                .build();
        SslContext allowedServerContext = newServerBuilder()
                .protocols(SslProtocols.TLS_v1, SslProtocols.TLS_v1_2)
                .build();
        SSLEngine client = null;
        SSLEngine server = null;
        SSLEngine disabledServer = null;
        SslContext disabledServerContext = null;
        try {
            // Control: without the property the handshake works, so a failure below is caused by the property
            // and not by the OpenSSL build not being able to speak TLSv1 at all.
            client = clientContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
            server = allowedServerContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
            boolean controlSucceeded;
            try {
                handshake(client, server);
                controlSucceeded = true;
            } catch (SSLException ignore) {
                controlSucceeded = false;
            }
            assumeTrue(controlSucceeded, "TLSv1 can not be negotiated by this OpenSSL build");

            Security.setProperty(PROPERTY, SslProtocols.TLS_v1);
            disabledServerContext = newServerBuilder()
                    .protocols(SslProtocols.TLS_v1, SslProtocols.TLS_v1_2)
                    .build();
            ReferenceCountUtil.release(client);
            client = clientContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
            disabledServer = disabledServerContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
            SSLEngine c = client;
            SSLEngine s = disabledServer;
            assertThatThrownBy(() -> handshake(c, s)).isInstanceOf(SSLException.class);
        } finally {
            ReferenceCountUtil.release(client);
            ReferenceCountUtil.release(server);
            ReferenceCountUtil.release(disabledServer);
            ReferenceCountUtil.release(clientContext);
            ReferenceCountUtil.release(allowedServerContext);
            ReferenceCountUtil.release(disabledServerContext);
        }
    }

    /**
     * Drives the handshake of the two engines in memory until both are done.
     */
    private static void handshake(SSLEngine client, SSLEngine server) throws SSLException {
        ByteBuffer clientToServer = ByteBuffer.allocate(64 * 1024);
        ByteBuffer serverToClient = ByteBuffer.allocate(64 * 1024);
        ByteBuffer app = ByteBuffer.allocate(64 * 1024);
        client.beginHandshake();
        server.beginHandshake();
        while (client.getHandshakeStatus() != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING ||
                server.getHandshakeStatus() != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) {
            boolean progress = pump(client, serverToClient, clientToServer, app);
            progress |= pump(server, clientToServer, serverToClient, app);
            if (!progress) {
                throw new IllegalStateException("handshake is stuck: " + client.getHandshakeStatus() + " / " +
                        server.getHandshakeStatus());
            }
        }
    }

    private static boolean pump(SSLEngine engine, ByteBuffer in, ByteBuffer out, ByteBuffer app)
            throws SSLException {
        boolean progress = false;
        for (;;) {
            switch (engine.getHandshakeStatus()) {
                case NEED_TASK:
                    for (Runnable task; (task = engine.getDelegatedTask()) != null;) {
                        task.run();
                    }
                    progress = true;
                    break;
                case NEED_WRAP:
                    SSLEngineResult wrapResult = engine.wrap(EMPTY, out);
                    if (wrapResult.bytesProduced() == 0 &&
                            wrapResult.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                        return progress;
                    }
                    progress = true;
                    break;
                case NEED_UNWRAP:
                    in.flip();
                    SSLEngineResult unwrapResult;
                    try {
                        unwrapResult = engine.unwrap(in, app);
                    } finally {
                        in.compact();
                        app.clear();
                    }
                    if (unwrapResult.bytesConsumed() == 0 &&
                            unwrapResult.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_UNWRAP) {
                        return progress;
                    }
                    progress = true;
                    break;
                default:
                    return progress;
            }
        }
    }

    @Test
    void emptyCipherSuitesAreFilteredByTheSecurityProperty() throws Exception {
        Security.setProperty(PROPERTY, "TLS_RSA_*");
        // An empty list would use the native defaults, which are not aware of the security property.
        SslContext context = newServerBuilder().ciphers(Collections.<String>emptyList()).build();
        try {
            assertThat(context.cipherSuites()).isNotEmpty().noneMatch(suite -> suite.startsWith("TLS_RSA_"));
        } finally {
            ReferenceCountUtil.release(context);
        }
    }
}
