/*
 * Copyright 2015 The Netty Project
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

import io.netty.buffer.AbstractByteBufAllocator;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.handler.ssl.ApplicationProtocolConfig.Protocol;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectedListenerFailureBehavior;
import io.netty.handler.ssl.ApplicationProtocolConfig.SelectorFailureBehavior;
import io.netty.handler.ssl.util.CachedSelfSignedCertificate;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.handler.ssl.util.SelfSignedCertificate;
import io.netty.internal.tcnative.SSL;
import io.netty.pkitesting.CertificateBuilder;
import io.netty.pkitesting.X509Bundle;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.test.LeakPresenceExtension;
import io.netty.util.internal.EmptyArrays;
import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.ResourcesUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.opentest4j.TestAbortedException;

import java.io.File;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.AlgorithmConstraints;
import java.security.AlgorithmParameters;
import java.security.CryptoPrimitive;
import java.security.Key;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.StandardConstants;
import javax.net.ssl.X509ExtendedKeyManager;

import static io.netty.handler.ssl.OpenSslContextOption.MAX_CERTIFICATE_LIST_BYTES;
import static io.netty.handler.ssl.OpenSslTestUtils.checkShouldUseKeyManagerFactory;
import static io.netty.handler.ssl.ReferenceCountedOpenSslEngine.MAX_PLAINTEXT_LENGTH;
import static io.netty.handler.ssl.ReferenceCountedOpenSslEngine.MAX_RECORD_SIZE;
import static io.netty.handler.ssl.SslProvider.OPENSSL;
import static io.netty.handler.ssl.SslProvider.isOptionSupported;
import static io.netty.internal.tcnative.SSL.SSL_CVERIFY_IGNORED;
import static java.lang.Integer.MAX_VALUE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@ExtendWith(LeakPresenceExtension.class)
public class OpenSslEngineTest extends SSLEngineTest {
    private static final String PREFERRED_APPLICATION_LEVEL_PROTOCOL = "my-protocol-http2";
    private static final String FALLBACK_APPLICATION_LEVEL_PROTOCOL = "my-protocol-http1_1";

    private static X509Bundle rsaCert;
    private static X509Bundle ecdsaCert;

    @BeforeAll
    public static void setUpCredentialCerts() throws Exception {
        // Create RSA certificate for credential tests
        rsaCert = new CertificateBuilder()
                .subject("cn=rsa.localhost")
                .rsa2048()
                .setIsCertificateAuthority(true)
                .buildSelfSigned();

        // Create ECDSA certificate for credential tests
        ecdsaCert = new CertificateBuilder()
                .subject("cn=ecdsa.localhost")
                .ecp256()
                .setIsCertificateAuthority(true)
                .buildSelfSigned();
    }

    public OpenSslEngineTest() {
        super(SslProvider.isTlsv13Supported(OPENSSL));
    }

    @Override
    protected List<SSLEngineTestParam> newTestParams() {
        List<SSLEngineTestParam> params = super.newTestParams();
        List<SSLEngineTestParam> testParams = new ArrayList<SSLEngineTestParam>();
        for (SSLEngineTestParam param: params) {
            OpenSslEngineTestParam.expandCombinations(param, testParams);
        }
        return testParams;
    }

    @BeforeAll
    public static void checkOpenSsl() {
        OpenSsl.ensureAvailability();
    }

    @AfterEach
    @Override
    public void tearDown() throws InterruptedException {
        super.tearDown();
        assertEquals(0, SSL.getLastErrorNumber(), "SSL error stack not correctly consumed");
    }

    @Override
    public void testSessionAfterHandshakeKeyManagerFactory(SSLEngineTestParam param) throws Exception {
        checkShouldUseKeyManagerFactory();
        super.testSessionAfterHandshakeKeyManagerFactory(param);
    }

    @Override
    public void testSessionAfterHandshakeKeyManagerFactoryMutualAuth(SSLEngineTestParam param) throws Exception {
        checkShouldUseKeyManagerFactory();
        super.testSessionAfterHandshakeKeyManagerFactoryMutualAuth(param);
    }

    @Override
    public void testMutualAuthInvalidIntermediateCASucceedWithOptionalClientAuth(SSLEngineTestParam param)
            throws Exception {
        checkShouldUseKeyManagerFactory();
        super.testMutualAuthInvalidIntermediateCASucceedWithOptionalClientAuth(param);
    }

    @Override
    public void testMutualAuthInvalidIntermediateCAFailWithOptionalClientAuth(SSLEngineTestParam param)
            throws Exception {
        checkShouldUseKeyManagerFactory();
        super.testMutualAuthInvalidIntermediateCAFailWithOptionalClientAuth(param);
    }

    @Override
    public void testMutualAuthInvalidIntermediateCAFailWithRequiredClientAuth(SSLEngineTestParam param)
            throws Exception {
        checkShouldUseKeyManagerFactory();
        super.testMutualAuthInvalidIntermediateCAFailWithRequiredClientAuth(param);
    }

    @Override
    public void testMutualAuthValidClientCertChainTooLongFailOptionalClientAuth(SSLEngineTestParam param)
            throws Exception {
        checkShouldUseKeyManagerFactory();
        super.testMutualAuthValidClientCertChainTooLongFailOptionalClientAuth(param);
    }

    @Override
    public void testMutualAuthValidClientCertChainTooLongFailRequireClientAuth(SSLEngineTestParam param)
            throws Exception {
        checkShouldUseKeyManagerFactory();
        super.testMutualAuthValidClientCertChainTooLongFailRequireClientAuth(param);
    }

    @Override
    public void testHandshakeSession(SSLEngineTestParam param) throws Exception {
        checkShouldUseKeyManagerFactory();
        super.testHandshakeSession(param);
    }

    @Override
    public void testSupportedSignatureAlgorithms(SSLEngineTestParam param) throws Exception {
        checkShouldUseKeyManagerFactory();
        super.testSupportedSignatureAlgorithms(param);
    }

    @Override
    protected void additionalPeerAssertions(SSLSession sslSession, boolean mutualAuth) {
        if (sslSession instanceof OpenSslSession) {
            assertEquals(mutualAuth, ((OpenSslSession) sslSession).hasPeerCertificates());
        }
    }

    private static boolean isNpnSupported(String versionString) {
        String[] versionStringParts = versionString.split(" ", -1);
        if (versionStringParts.length == 2 && "LibreSSL".equals(versionStringParts[0])) {
            String[] versionParts = versionStringParts[1].split("\\.", -1);
            if (versionParts.length == 3) {
                int major = Integer.parseInt(versionParts[0]);
                if (major < 2) {
                    return true;
                }
                if (major > 2) {
                    return false;
                }
                int minor = Integer.parseInt(versionParts[1]);
                if (minor < 6) {
                    return true;
                }
                if (minor > 6) {
                    return false;
                }
                int bugfix = Integer.parseInt(versionParts[2]);
                if (bugfix > 0) {
                    return false;
                }
            }
        }
        return true;
    }

    @Test
    public void testEnabledProtocolsAreNotSharedBetweenEngines() throws Exception {
        assumeTrue(OpenSsl.isTlsv13Supported());
        File serverKeyFile = ResourcesUtil.getFile(getClass(), "test_unencrypted.pem");
        File serverCrtFile = ResourcesUtil.getFile(getClass(), "test.crt");
        SslContext context = SslContextBuilder.forServer(serverCrtFile, serverKeyFile)
                .sslProvider(sslServerProvider())
                .protocols(SslProtocols.TLS_v1_3, SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_3)
                .build();
        SSLEngine first = null;
        SSLEngine second = null;
        try {
            first = context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            second = context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            String[] contextProtocols = {
                    SslProtocols.SSL_v2_HELLO, SslProtocols.TLS_v1_3, SslProtocols.TLS_v1_2
            };
            assertArrayEquals(contextProtocols, first.getEnabledProtocols());
            assertArrayEquals(contextProtocols, second.getEnabledProtocols());

            Arrays.fill(first.getEnabledProtocols(), "modified");
            assertArrayEquals(contextProtocols, first.getEnabledProtocols());
            assertArrayEquals(contextProtocols, second.getEnabledProtocols());

            first.setEnabledProtocols(new String[] { SslProtocols.TLS_v1_2, SslProtocols.TLS_v1_2 });
            assertArrayEquals(new String[] { SslProtocols.SSL_v2_HELLO, SslProtocols.TLS_v1_2 },
                    first.getEnabledProtocols());
            assertArrayEquals(contextProtocols, second.getEnabledProtocols());

            SSLEngine third = context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            try {
                assertArrayEquals(contextProtocols, third.getEnabledProtocols());
            } finally {
                ReferenceCountUtil.release(third);
            }
        } finally {
            ReferenceCountUtil.release(first);
            ReferenceCountUtil.release(second);
            ReferenceCountUtil.release(context);
        }
    }

    @Test
    public void testAuthMethodsFollowTheCipherSuitesOfTheEngine() throws Exception {
        File serverKeyFile = ResourcesUtil.getFile(getClass(), "test_unencrypted.pem");
        File serverCrtFile = ResourcesUtil.getFile(getClass(), "test.crt");
        SslContext context = SslContextBuilder.forServer(serverCrtFile, serverKeyFile)
                .sslProvider(sslServerProvider())
                .build();
        String[] singleCipherSuite = { "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256" };
        ReferenceCountedOpenSslEngine changed = null;
        ReferenceCountedOpenSslEngine first = null;
        ReferenceCountedOpenSslEngine second = null;
        try {
            changed = (ReferenceCountedOpenSslEngine) context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            first = (ReferenceCountedOpenSslEngine) context.newEngine(UnpooledByteBufAllocator.DEFAULT);
            second = (ReferenceCountedOpenSslEngine) context.newEngine(UnpooledByteBufAllocator.DEFAULT);

            // Ask the engine with its own cipher suites first, so a wrongly shared result would be noticed below.
            changed.setEnabledCipherSuites(singleCipherSuite);
            String[] changedMethods = changed.authMethods();
            assertThat(changedMethods).contains("ECDHE_ECDSA");

            // Only the number of methods is compared, as OpenSSL also reports its TLSv1.3 cipher suites here and
            // does so as ECDHE_RSA, while BoringSSL leaves them out.
            String[] contextMethods = first.authMethods();
            assertThat(contextMethods).contains("ECDHE_RSA");
            assertThat(contextMethods.length).isGreaterThan(changedMethods.length);
            assertArrayEquals(contextMethods, second.authMethods());
            assertArrayEquals(changedMethods, changed.authMethods());

            second.setEnabledCipherSuites(singleCipherSuite);
            assertArrayEquals(changedMethods, second.authMethods());
            assertArrayEquals(contextMethods, first.authMethods());
        } finally {
            ReferenceCountUtil.release(changed);
            ReferenceCountUtil.release(first);
            ReferenceCountUtil.release(second);
            ReferenceCountUtil.release(context);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testNpn(SSLEngineTestParam param) throws Exception {
        String versionString = OpenSsl.versionString();
        assumeTrue(isNpnSupported(versionString), "LibreSSL 2.6.1 removed NPN support, detected " + versionString);
        ApplicationProtocolConfig apn = acceptingNegotiator(Protocol.NPN,
                PREFERRED_APPLICATION_LEVEL_PROTOCOL);
        setupHandlers(param, apn);
        runTest(PREFERRED_APPLICATION_LEVEL_PROTOCOL);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testAlpn(SSLEngineTestParam param) throws Exception {
        assumeTrue(OpenSsl.isAlpnSupported());
        ApplicationProtocolConfig apn = acceptingNegotiator(Protocol.ALPN,
                PREFERRED_APPLICATION_LEVEL_PROTOCOL);
        setupHandlers(param, apn);
        runTest(PREFERRED_APPLICATION_LEVEL_PROTOCOL);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testAlpnCompatibleProtocolsDifferentClientOrder(SSLEngineTestParam param) throws Exception {
        assumeTrue(OpenSsl.isAlpnSupported());
        ApplicationProtocolConfig clientApn = acceptingNegotiator(Protocol.ALPN,
                FALLBACK_APPLICATION_LEVEL_PROTOCOL, PREFERRED_APPLICATION_LEVEL_PROTOCOL);
        ApplicationProtocolConfig serverApn = acceptingNegotiator(Protocol.ALPN,
                PREFERRED_APPLICATION_LEVEL_PROTOCOL, FALLBACK_APPLICATION_LEVEL_PROTOCOL);
        setupHandlers(param, serverApn, clientApn);
        assertNull(serverException);
        runTest(PREFERRED_APPLICATION_LEVEL_PROTOCOL);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testEnablingAnAlreadyDisabledSslProtocol(SSLEngineTestParam param) throws Exception {
        testEnablingAnAlreadyDisabledSslProtocol(param, new String[]{SslProtocols.SSL_v2_HELLO},
            new String[]{SslProtocols.SSL_v2_HELLO, SslProtocols.TLS_v1_2});
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testWrapBuffersNoWritePendingError(SSLEngineTestParam param) throws Exception {
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                        .sslProvider(sslClientProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                                        .sslProvider(sslServerProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());
        SSLEngine clientEngine = null;
        SSLEngine serverEngine = null;
        try {
            clientEngine = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
            serverEngine = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
            handshake(param.type(), param.delegate(), clientEngine, serverEngine);

            ByteBuffer src = allocateBuffer(param.type(), 1024 * 10);
            byte[] data = new byte[src.capacity()];
            ThreadLocalRandom.current().nextBytes(data);
            src.put(data).flip();
            ByteBuffer dst = allocateBuffer(param.type(), 1);
            // Try to wrap multiple times so we are more likely to hit the issue.
            for (int i = 0; i < 100; i++) {
                src.position(0);
                dst.position(0);
                assertSame(SSLEngineResult.Status.BUFFER_OVERFLOW, clientEngine.wrap(src, dst).getStatus());
            }
        } finally {
            cleanupClientSslEngine(clientEngine);
            cleanupServerSslEngine(serverEngine);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testAlertNotLostWhenHandshakeFailsAfterTask(SSLEngineTestParam param) throws Exception {
        testAlertNotLostWhenHandshakeFailsAfterTask0(param, false);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testAlertNotLostWhenHandshakeFailsAfterTaskEmptyDst(SSLEngineTestParam param) throws Exception {
        testAlertNotLostWhenHandshakeFailsAfterTask0(param, true);
    }

    private void testAlertNotLostWhenHandshakeFailsAfterTask0(SSLEngineTestParam param, boolean emptyDstFirst)
            throws Exception {
        // The certificate verification is only offloaded to a task when using BoringSSL or AWS-LC.
        assumeTrue(OpenSsl.isBoringSSL() || OpenSsl.isAWSLC());
        assumeTrue(param instanceof OpenSslEngineTestParam && ((OpenSslEngineTestParam) param).useTasks);
        // With TLSv1.3 the Certificate, CertificateVerify and Finished messages of the client are sent in one record.
        // This means the CertificateVerify message is processed when the handshake is resumed after the certificate
        // verification task was run.
        assumeTrue(SslProtocols.TLS_v1_3.equals(param.combo().protocol));

        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                .keyManager(OpenSslX509KeyManagerFactory.newKeyless(ssc.certificate()))
                // Produce an invalid signature for the CertificateVerify message.
                .option(OpenSslContextOption.PRIVATE_KEY_METHOD, new OpenSslPrivateKeyMethod() {
                    @Override
                    public byte[] sign(SSLEngine engine, int signatureAlgorithm, byte[] input) {
                        byte[] signature = new byte[256];
                        ThreadLocalRandom.current().nextBytes(signature);
                        return signature;
                    }

                    @Override
                    public byte[] decrypt(SSLEngine engine, byte[] input) {
                        throw new UnsupportedOperationException();
                    }
                })
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .sslProvider(sslClientProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .build());
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .clientAuth(ClientAuth.REQUIRE)
                .sslProvider(sslServerProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .build());

        SSLEngine clientEngine = null;
        SSLEngine serverEngine = null;
        try {
            clientEngine = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
            serverEngine = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));

            final ByteBuffer empty = allocateBuffer(param.type(), 0);
            final ByteBuffer cTOs = allocateBuffer(param.type(), clientEngine.getSession().getPacketBufferSize());
            final ByteBuffer sTOc = allocateBuffer(param.type(), serverEngine.getSession().getPacketBufferSize());
            final ByteBuffer clientAppBuffer = allocateBuffer(
                    param.type(), clientEngine.getSession().getApplicationBufferSize());
            final ByteBuffer serverAppBuffer = allocateBuffer(
                    param.type(), serverEngine.getSession().getApplicationBufferSize());

            clientEngine.beginHandshake();
            serverEngine.beginHandshake();

            boolean clientFinished = false;
            boolean taskRunAfterClientFinished = false;
            for (int i = 0; i < 16 && !taskRunAfterClientFinished; i++) {
                cTOs.clear();
                // With TLSv1.3 the client considers the handshake done once it produced its Finished message.
                clientFinished |= wrapAll(clientEngine, empty, cTOs);
                cTOs.flip();
                while (cTOs.hasRemaining()) {
                    SSLEngineResult result = serverEngine.unwrap(cTOs, serverAppBuffer);
                    if (result.getHandshakeStatus() == HandshakeStatus.NEED_TASK) {
                        runTasksIfNeeded(serverEngine);
                        if (clientFinished) {
                            // Once the certificate verification task is done the handshake is resumed and fails
                            // because of the invalid CertificateVerify message.
                            taskRunAfterClientFinished = true;
                            break;
                        }
                    } else if (result.bytesConsumed() == 0) {
                        break;
                    }
                }
                if (taskRunAfterClientFinished) {
                    break;
                }
                sTOc.clear();
                wrapAll(serverEngine, empty, sTOc);
                sTOc.flip();
                while (sTOc.hasRemaining()) {
                    SSLEngineResult result = clientEngine.unwrap(sTOc, clientAppBuffer);
                    if (result.getHandshakeStatus() == HandshakeStatus.NEED_TASK) {
                        runTasksIfNeeded(clientEngine);
                    } else if (result.bytesConsumed() == 0) {
                        break;
                    }
                }
            }
            assertTrue(taskRunAfterClientFinished);

            if (emptyDstFirst) {
                // An empty destination must signal overflow so the caller knows to provide more space for the alert.
                SSLEngineResult emptyResult = serverEngine.wrap(empty, allocateBuffer(param.type(), 0));
                assertEquals(SSLEngineResult.Status.BUFFER_OVERFLOW, emptyResult.getStatus());
                assertEquals(HandshakeStatus.NEED_WRAP, emptyResult.getHandshakeStatus());
                assertEquals(0, emptyResult.bytesConsumed());
                assertEquals(0, emptyResult.bytesProduced());
            }

            // An alert was produced, so we need to call wrap(...) to send it to the remote peer. The handshake failure
            // must only be propagated once the alert was written to the destination buffer.
            assertEquals(HandshakeStatus.NEED_WRAP, serverEngine.getHandshakeStatus());
            sTOc.clear();
            SSLEngineResult result = serverEngine.wrap(empty, sTOc);
            assertEquals(HandshakeStatus.NEED_WRAP, result.getHandshakeStatus());
            assertThat(result.bytesProduced()).isPositive();
            assertEquals(result.bytesProduced(), sTOc.position());

            final SSLEngine server = serverEngine;
            assertThrows(SSLHandshakeException.class, () -> server.wrap(empty, sTOc));

            // The client must receive the alert.
            sTOc.flip();
            final SSLEngine client = clientEngine;
            SSLException clientException = assertThrows(SSLException.class, () -> {
                while (sTOc.hasRemaining()) {
                    if (client.unwrap(sTOc, clientAppBuffer).bytesConsumed() == 0) {
                        break;
                    }
                }
            });
            assertThat(clientException.getMessage()).contains("ALERT");
        } finally {
            cleanupClientSslEngine(clientEngine);
            cleanupServerSslEngine(serverEngine);
        }
    }

    // Calls wrap(...) until nothing is produced anymore and returns true if the handshake was finished.
    private static boolean wrapAll(SSLEngine engine, ByteBuffer src, ByteBuffer dst) throws SSLException {
        boolean finished = false;
        for (;;) {
            SSLEngineResult result = engine.wrap(src, dst);
            if (result.getHandshakeStatus() == HandshakeStatus.FINISHED) {
                finished = true;
            }
            if (result.getHandshakeStatus() == HandshakeStatus.NEED_TASK) {
                runTasksIfNeeded(engine);
            } else if (result.bytesProduced() == 0) {
                return finished;
            }
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testOnlySmallBufferNeededForWrap(SSLEngineTestParam param) throws Exception {
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                        .sslProvider(sslClientProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                                        .sslProvider(sslServerProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());
        SSLEngine clientEngine = null;
        SSLEngine serverEngine = null;
        try {
            clientEngine = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
            serverEngine = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
            handshake(param.type(), param.delegate(), clientEngine, serverEngine);

            // Allocate a buffer which is small enough and set the limit to the capacity to mark its whole content
            // as readable.
            int srcLen = 1024;
            ByteBuffer src = allocateBuffer(param.type(), srcLen);

            ByteBuffer dstTooSmall = allocateBuffer(
                    param.type(), src.capacity() + unwrapEngine(clientEngine).maxWrapOverhead() - 1);
            ByteBuffer dst = allocateBuffer(
                    param.type(), src.capacity() + unwrapEngine(clientEngine).maxWrapOverhead());

            // Check that we fail to wrap if the dst buffers capacity is not at least
            // src.capacity() + ReferenceCountedOpenSslEngine.MAX_TLS_RECORD_OVERHEAD_LENGTH
            SSLEngineResult result = clientEngine.wrap(src, dstTooSmall);
            assertEquals(SSLEngineResult.Status.BUFFER_OVERFLOW, result.getStatus());
            assertEquals(0, result.bytesConsumed());
            assertEquals(0, result.bytesProduced());
            assertEquals(src.remaining(), src.capacity());
            assertEquals(dst.remaining(), dst.capacity());

            // Check that we can wrap with a dst buffer that has the capacity of
            // src.capacity() + ReferenceCountedOpenSslEngine.MAX_TLS_RECORD_OVERHEAD_LENGTH
            result = clientEngine.wrap(src, dst);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(srcLen, result.bytesConsumed());
            assertEquals(0, src.remaining());
            assertTrue(result.bytesProduced() > srcLen);
            assertEquals(src.capacity() - result.bytesConsumed(), src.remaining());
            assertEquals(dst.capacity() - result.bytesProduced(), dst.remaining());
        } finally {
            cleanupClientSslEngine(clientEngine);
            cleanupServerSslEngine(serverEngine);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testNeededDstCapacityIsCorrectlyCalculated(SSLEngineTestParam param) throws Exception {
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                        .sslProvider(sslClientProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                                        .sslProvider(sslServerProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());
        SSLEngine clientEngine = null;
        SSLEngine serverEngine = null;
        try {
            clientEngine = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
            serverEngine = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
            handshake(param.type(), param.delegate(), clientEngine, serverEngine);

            ByteBuffer src = allocateBuffer(param.type(), 1024);
            ByteBuffer src2 = src.duplicate();

            ByteBuffer dst = allocateBuffer(param.type(), src.capacity()
                    + unwrapEngine(clientEngine).maxWrapOverhead());

            SSLEngineResult result = clientEngine.wrap(new ByteBuffer[] { src, src2 }, dst);
            assertEquals(SSLEngineResult.Status.BUFFER_OVERFLOW, result.getStatus());
            assertEquals(0, src.position());
            assertEquals(0, src2.position());
            assertEquals(0, dst.position());
            assertEquals(0, result.bytesConsumed());
            assertEquals(0, result.bytesProduced());
        } finally {
            cleanupClientSslEngine(clientEngine);
            cleanupServerSslEngine(serverEngine);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testSrcsLenOverFlowCorrectlyHandled(SSLEngineTestParam param) throws Exception {
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                        .sslProvider(sslClientProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                                        .sslProvider(sslServerProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());
        SSLEngine clientEngine = null;
        SSLEngine serverEngine = null;
        try {
            clientEngine = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
            serverEngine = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
            handshake(param.type(), param.delegate(), clientEngine, serverEngine);

            ByteBuffer src = allocateBuffer(param.type(), 1024);
            List<ByteBuffer> srcList = new ArrayList<ByteBuffer>();
            long srcsLen = 0;
            long maxLen = ((long) MAX_VALUE) * 2;

            while (srcsLen < maxLen) {
                ByteBuffer dup = src.duplicate();
                srcList.add(dup);
                srcsLen += dup.capacity();
            }

            ByteBuffer[] srcs = srcList.toArray(new ByteBuffer[0]);
            ByteBuffer dst = allocateBuffer(
                    param.type(), unwrapEngine(clientEngine).maxEncryptedPacketLength() - 1);

            SSLEngineResult result = clientEngine.wrap(srcs, dst);
            assertEquals(SSLEngineResult.Status.BUFFER_OVERFLOW, result.getStatus());

            for (ByteBuffer buffer : srcs) {
                assertEquals(0, buffer.position());
            }
            assertEquals(0, dst.position());
            assertEquals(0, result.bytesConsumed());
            assertEquals(0, result.bytesProduced());
        } finally {
            cleanupClientSslEngine(clientEngine);
            cleanupServerSslEngine(serverEngine);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testCalculateOutNetBufSizeOverflow(SSLEngineTestParam param) throws SSLException {
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                        .sslProvider(sslClientProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());
        SSLEngine clientEngine = null;
        try {
            clientEngine = clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT);
            int value = ((ReferenceCountedOpenSslEngine) clientEngine).calculateOutNetBufSize(MAX_VALUE, 1);
            assertTrue(value > 0);
        } finally {
            cleanupClientSslEngine(clientEngine);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testCalculateOutNetBufSize0(SSLEngineTestParam param) throws SSLException {
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                        .sslProvider(sslClientProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());
        SSLEngine clientEngine = null;
        try {
            clientEngine = clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT);
            assertTrue(((ReferenceCountedOpenSslEngine) clientEngine).calculateOutNetBufSize(0, 1) > 0);
        } finally {
            cleanupClientSslEngine(clientEngine);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testCorrectlyCalculateSpaceForAlert(SSLEngineTestParam param) throws Exception {
        testCorrectlyCalculateSpaceForAlert(param, true);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testCorrectlyCalculateSpaceForAlertJDKCompatabilityModeOff(SSLEngineTestParam param) throws Exception {
        testCorrectlyCalculateSpaceForAlert(param, false);
    }

    private void testCorrectlyCalculateSpaceForAlert(SSLEngineTestParam param, boolean jdkCompatabilityMode)
            throws Exception {
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                                        .sslProvider(sslServerProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());

        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                        .sslProvider(sslClientProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());
        SSLEngine clientEngine = null;
        SSLEngine serverEngine = null;
        try {
            if (jdkCompatabilityMode) {
                clientEngine = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
                serverEngine = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
            } else {
                clientEngine = wrapEngine(clientSslCtx.newHandler(UnpooledByteBufAllocator.DEFAULT).engine());
                serverEngine = wrapEngine(serverSslCtx.newHandler(UnpooledByteBufAllocator.DEFAULT).engine());
            }
            handshake(param.type(), param.delegate(), clientEngine, serverEngine);

            // This should produce an alert
            clientEngine.closeOutbound();

            ByteBuffer empty = allocateBuffer(param.type(), 0);
            ByteBuffer dst = allocateBuffer(param.type(), clientEngine.getSession().getPacketBufferSize());
            // Limit to something that is guaranteed to be too small to hold an SSL Record.
            dst.limit(1);

            // As we called closeOutbound() before this should produce a BUFFER_OVERFLOW.
            SSLEngineResult result = clientEngine.wrap(empty, dst);
            assertEquals(SSLEngineResult.Status.BUFFER_OVERFLOW, result.getStatus());

            // This must calculate a length that can hold an alert at least (or more).
            dst.limit(dst.capacity());

            result = clientEngine.wrap(empty, dst);
            assertEquals(SSLEngineResult.Status.CLOSED, result.getStatus());

            // flip the buffer so we can verify we produced a full length buffer.
            dst.flip();

            int length = SslUtils.getEncryptedPacketLength(new ByteBuffer[] { dst }, 0);
            assertEquals(length, dst.remaining());
        } finally {
            cleanupClientSslEngine(clientEngine);
            cleanupServerSslEngine(serverEngine);
        }
    }

    @Override
    protected void mySetupMutualAuthServerInitSslHandler(SslHandler handler) {
        ReferenceCountedOpenSslEngine engine = (ReferenceCountedOpenSslEngine) handler.engine();
        engine.setVerify(SSL_CVERIFY_IGNORED, 1);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testWrapWithDifferentSizesTLSv1(SSLEngineTestParam param) throws Exception {
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                        .sslProvider(sslClientProvider())
                                        .build());
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                .sslProvider(sslServerProvider())
                .option(OpenSslContextOption.TMP_DH_KEYLENGTH, 2048)
                .build());

        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "AES128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "ECDHE-RSA-AES128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "AECDH-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "CAMELLIA128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "SEED-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "RC4-MD5");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "AES256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "ADH-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "EDH-RSA-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "ADH-RC4-MD5");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "IDEA-CBC-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "RC4-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "CAMELLIA256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "AECDH-RC4-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "ECDHE-RSA-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "ECDHE-RSA-AES256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1, "ECDHE-RSA-RC4-SHA");
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testWrapWithDifferentSizesTLSv1_1(SSLEngineTestParam param) throws Exception {
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                                        .trustManager(InsecureTrustManagerFactory.INSTANCE)
                                        .sslProvider(sslClientProvider())
                                        .build());
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                .sslProvider(sslServerProvider())
                .option(OpenSslContextOption.TMP_DH_KEYLENGTH, 2048)
                .build());

        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "ECDHE-RSA-AES256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "AES256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "CAMELLIA256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "ECDHE-RSA-AES256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "SEED-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "CAMELLIA128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "IDEA-CBC-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "AECDH-RC4-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "ADH-RC4-MD5");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "RC4-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "ECDHE-RSA-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "EDH-RSA-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "AECDH-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "ADH-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_1, "DES-CBC3-SHA");
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testWrapWithDifferentSizesTLSv1_2(SSLEngineTestParam param) throws Exception {
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .sslProvider(sslClientProvider())
                .build());
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                .sslProvider(sslServerProvider())
                .option(OpenSslContextOption.TMP_DH_KEYLENGTH, 2048)
                .build());

        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "AES128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "ECDHE-RSA-AES128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "AES128-GCM-SHA256");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "ECDHE-RSA-AES256-SHA384");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "AECDH-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "AES256-GCM-SHA384");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "AES256-SHA256");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "ECDHE-RSA-AES128-GCM-SHA256");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "ECDHE-RSA-AES128-SHA256");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "CAMELLIA128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "SEED-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "RC4-MD5");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "AES256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "ADH-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "EDH-RSA-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "ADH-RC4-MD5");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "RC4-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "CAMELLIA256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "AES128-SHA256");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "AECDH-RC4-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "ECDHE-RSA-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "ECDHE-RSA-AES256-GCM-SHA384");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "ECDHE-RSA-AES256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.TLS_v1_2, "ECDHE-RSA-RC4-SHA");
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testWrapWithDifferentSizesSSLv3(SSLEngineTestParam param) throws Exception {
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .sslProvider(sslClientProvider())
                .build());
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                .sslProvider(sslServerProvider())
                .option(OpenSslContextOption.TMP_DH_KEYLENGTH, 2048)
                .build());

        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "ADH-AES128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "ADH-CAMELLIA128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "AECDH-AES128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "AECDH-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "CAMELLIA128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "DHE-RSA-AES256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "SEED-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "RC4-MD5");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "ADH-AES256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "ADH-SEED-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "ADH-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "EDH-RSA-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "ADH-RC4-MD5");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "IDEA-CBC-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "DHE-RSA-AES128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "RC4-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "CAMELLIA256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "AECDH-RC4-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "DHE-RSA-SEED-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "AECDH-AES256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "ECDHE-RSA-DES-CBC3-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "ADH-CAMELLIA256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "DHE-RSA-CAMELLIA256-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "DHE-RSA-CAMELLIA128-SHA");
        testWrapWithDifferentSizes(param, SslProtocols.SSL_v3, "ECDHE-RSA-RC4-SHA");
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testMultipleRecordsInOneBufferWithNonZeroPositionJDKCompatabilityModeOff(SSLEngineTestParam param)
            throws Exception {
        SelfSignedCertificate cert = CachedSelfSignedCertificate.getCachedCertificate();

        clientSslCtx = wrapContext(param, SslContextBuilder
                .forClient()
                .trustManager(cert.cert())
                .sslProvider(sslClientProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .endpointIdentificationAlgorithm(null)
                .build());
        SSLEngine client = wrapEngine(clientSslCtx.newHandler(UnpooledByteBufAllocator.DEFAULT).engine());

        serverSslCtx = wrapContext(param, SslContextBuilder
                .forServer(cert.certificate(), cert.privateKey())
                .sslProvider(sslServerProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .build());
        SSLEngine server = wrapEngine(serverSslCtx.newHandler(UnpooledByteBufAllocator.DEFAULT).engine());

        try {
            // Choose buffer size small enough that we can put multiple buffers into one buffer and pass it into the
            // unwrap call without exceed MAX_ENCRYPTED_PACKET_LENGTH.
            final int plainClientOutLen = 1024;
            ByteBuffer plainClientOut = allocateBuffer(param.type(), plainClientOutLen);
            ByteBuffer plainServerOut = allocateBuffer(param.type(), server.getSession().getApplicationBufferSize());

            ByteBuffer encClientToServer = allocateBuffer(param.type(), client.getSession().getPacketBufferSize());

            int positionOffset = 1;
            // We need to be able to hold 2 records + positionOffset
            ByteBuffer combinedEncClientToServer = allocateBuffer(
                    param.type(), encClientToServer.capacity() * 2 + positionOffset);
            combinedEncClientToServer.position(positionOffset);

            handshake(param.type(), param.delegate(), client, server);

            plainClientOut.limit(plainClientOut.capacity());
            SSLEngineResult result = client.wrap(plainClientOut, encClientToServer);
            assertEquals(plainClientOut.capacity(), result.bytesConsumed());
            assertTrue(result.bytesProduced() > 0);

            encClientToServer.flip();

            // Copy the first record into the combined buffer
            combinedEncClientToServer.put(encClientToServer);

            plainClientOut.clear();
            encClientToServer.clear();

            result = client.wrap(plainClientOut, encClientToServer);
            assertEquals(plainClientOut.capacity(), result.bytesConsumed());
            assertTrue(result.bytesProduced() > 0);

            encClientToServer.flip();

            // Copy the first record into the combined buffer
            combinedEncClientToServer.put(encClientToServer);

            encClientToServer.clear();

            combinedEncClientToServer.flip();
            combinedEncClientToServer.position(positionOffset);

            // Make sure the limit takes positionOffset into account to the content we are looking at is correct.
            combinedEncClientToServer.limit(
                    combinedEncClientToServer.limit() - positionOffset);
            final int combinedEncClientToServerLen = combinedEncClientToServer.remaining();

            result = server.unwrap(combinedEncClientToServer, plainServerOut);
            assertEquals(0, combinedEncClientToServer.remaining());
            assertEquals(combinedEncClientToServerLen, result.bytesConsumed());
            assertEquals(plainClientOutLen, result.bytesProduced());
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testInputTooBigAndFillsUpBuffersJDKCompatabilityModeOff(SSLEngineTestParam param) throws Exception {
        SelfSignedCertificate cert = CachedSelfSignedCertificate.getCachedCertificate();

        clientSslCtx = wrapContext(param, SslContextBuilder
                .forClient()
                .trustManager(cert.cert())
                .sslProvider(sslClientProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .endpointIdentificationAlgorithm(null)
                .build());
        SSLEngine client = wrapEngine(clientSslCtx.newHandler(UnpooledByteBufAllocator.DEFAULT).engine());

        serverSslCtx = wrapContext(param, SslContextBuilder
                .forServer(cert.certificate(), cert.privateKey())
                .sslProvider(sslServerProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .build());
        SSLEngine server = wrapEngine(serverSslCtx.newHandler(UnpooledByteBufAllocator.DEFAULT).engine());

        try {
            ByteBuffer plainClient = allocateBuffer(param.type(), MAX_PLAINTEXT_LENGTH + 100);
            ByteBuffer plainClient2 = allocateBuffer(param.type(), 512);
            ByteBuffer plainClientTotal =
                    allocateBuffer(param.type(), plainClient.capacity() + plainClient2.capacity());
            plainClientTotal.put(plainClient);
            plainClientTotal.put(plainClient2);
            plainClient.clear();
            plainClient2.clear();
            plainClientTotal.flip();

            // The capacity is designed to trigger an overflow condition.
            ByteBuffer encClientToServerTooSmall = allocateBuffer(param.type(), MAX_PLAINTEXT_LENGTH + 28);
            ByteBuffer encClientToServer = allocateBuffer(param.type(), client.getSession().getApplicationBufferSize());
            ByteBuffer encClientToServerTotal =
                    allocateBuffer(param.type(), client.getSession().getApplicationBufferSize() << 1);
            ByteBuffer plainServer = allocateBuffer(param.type(), server.getSession().getApplicationBufferSize() << 1);

            handshake(param.type(), param.delegate(), client, server);

            int plainClientRemaining = plainClient.remaining();
            int encClientToServerTooSmallRemaining = encClientToServerTooSmall.remaining();
            SSLEngineResult result = client.wrap(plainClient, encClientToServerTooSmall);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(plainClientRemaining - plainClient.remaining(), result.bytesConsumed());
            assertEquals(encClientToServerTooSmallRemaining - encClientToServerTooSmall.remaining(),
                    result.bytesProduced());

            result = client.wrap(plainClient, encClientToServerTooSmall);
            assertEquals(SSLEngineResult.Status.BUFFER_OVERFLOW, result.getStatus());
            assertEquals(0, result.bytesConsumed());
            assertEquals(0, result.bytesProduced());

            plainClientRemaining = plainClient.remaining();
            int encClientToServerRemaining = encClientToServer.remaining();
            result = client.wrap(plainClient, encClientToServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(plainClientRemaining, result.bytesConsumed());
            assertEquals(encClientToServerRemaining - encClientToServer.remaining(), result.bytesProduced());
            assertEquals(0, plainClient.remaining());

            final int plainClient2Remaining = plainClient2.remaining();
            encClientToServerRemaining = encClientToServer.remaining();
            result = client.wrap(plainClient2, encClientToServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(plainClient2Remaining, result.bytesConsumed());
            assertEquals(encClientToServerRemaining - encClientToServer.remaining(), result.bytesProduced());

            // Concatenate the too small buffer
            encClientToServerTooSmall.flip();
            encClientToServer.flip();
            encClientToServerTotal.put(encClientToServerTooSmall);
            encClientToServerTotal.put(encClientToServer);
            encClientToServerTotal.flip();

            // Unwrap in a single call.
            final int encClientToServerTotalRemaining = encClientToServerTotal.remaining();
            result = server.unwrap(encClientToServerTotal, plainServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(encClientToServerTotalRemaining, result.bytesConsumed());
            plainServer.flip();
            assertEquals(plainClientTotal, plainServer);
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testUnwrapFullRecordIntoBufferSizedForThePlaintext(SSLEngineTestParam param) throws Exception {
        SSLEngine[] engines = newJdkCompatibilityModeEngines(param);
        SSLEngine client = engines[0];
        SSLEngine server = engines[1];
        try {
            handshake(param.type(), param.delegate(), client, server);

            byte[] data = new byte[MAX_PLAINTEXT_LENGTH];
            ThreadLocalRandom.current().nextBytes(data);
            ByteBuffer enc = wrapFullRecord(param, client, data);
            int recordLength = enc.remaining();

            // The record is longer than its plaintext because of the cipher overhead, but the plaintext is all the
            // destination needs space for.
            ByteBuffer plain = allocateBuffer(param.type(), MAX_PLAINTEXT_LENGTH);
            SSLEngineResult result = server.unwrap(enc, plain);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(recordLength, result.bytesConsumed());
            assertEquals(MAX_PLAINTEXT_LENGTH, result.bytesProduced());
            assertEquals(0, enc.remaining());
            assertEquals(MAX_PLAINTEXT_LENGTH, server.getSession().getApplicationBufferSize());
            plain.flip();
            assertEquals(ByteBuffer.wrap(data), plain);
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testUnwrapFullRecordIntoTooSmallBufferReportsOverflow(SSLEngineTestParam param) throws Exception {
        SSLEngine[] engines = newJdkCompatibilityModeEngines(param);
        SSLEngine client = engines[0];
        SSLEngine server = engines[1];
        try {
            handshake(param.type(), param.delegate(), client, server);

            byte[] data = new byte[MAX_PLAINTEXT_LENGTH];
            ThreadLocalRandom.current().nextBytes(data);
            ByteBuffer enc = wrapFullRecord(param, client, data);
            int recordLength = enc.remaining();

            ByteBuffer tooSmall = allocateBuffer(param.type(), MAX_PLAINTEXT_LENGTH - 1);
            SSLEngineResult result = server.unwrap(enc, tooSmall);
            assertEquals(SSLEngineResult.Status.BUFFER_OVERFLOW, result.getStatus());
            assertEquals(0, result.bytesConsumed());
            assertEquals(0, result.bytesProduced());
            assertEquals(recordLength, enc.remaining());
            // The caller is told how much space the record may need.
            assertEquals(MAX_RECORD_SIZE, server.getSession().getApplicationBufferSize());

            ByteBuffer plain = allocateBuffer(param.type(), server.getSession().getApplicationBufferSize());
            result = server.unwrap(enc, plain);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(recordLength, result.bytesConsumed());
            assertEquals(MAX_PLAINTEXT_LENGTH, result.bytesProduced());
            plain.flip();
            assertEquals(ByteBuffer.wrap(data), plain);
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testUnwrapRecordLongerThanMaxRecordSizeFails(SSLEngineTestParam param) throws Exception {
        SSLEngine[] engines = newJdkCompatibilityModeEngines(param);
        SSLEngine client = engines[0];
        SSLEngine server = engines[1];
        try {
            handshake(param.type(), param.delegate(), client, server);

            // Only the header of an application data record that is longer than any valid record.
            int length = MAX_RECORD_SIZE + 1;
            ByteBuffer header = allocateBuffer(param.type(), SslUtils.SSL_RECORD_HEADER_LENGTH);
            header.put((byte) SslUtils.SSL_CONTENT_TYPE_APPLICATION_DATA).put((byte) 3).put((byte) 3)
                    .put((byte) (length >> 8)).put((byte) length).flip();
            final ByteBuffer src = header;
            final ByteBuffer dst = allocateBuffer(param.type(), MAX_PLAINTEXT_LENGTH);
            final SSLEngine serverEngine = server;
            SSLException exception = assertThrows(SSLException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    serverEngine.unwrap(src, dst);
                }
            });
            assertTrue(exception.getMessage().contains("Illegal packet length"), exception.getMessage());
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testUnwrapHeapBufferIntoSmallerBufferCopiesEachRecordOnce(SSLEngineTestParam param) throws Exception {
        DirectBytesCountingAllocator alloc = new DirectBytesCountingAllocator();
        SSLEngine[] engines = newEnginesWithNonJdkCompatibilityModeServer(param, alloc);
        SSLEngine client = engines[0];
        SSLEngine server = engines[1];
        try {
            handshake(param.type(), param.delegate(), client, server);

            byte[] data = new byte[4 * MAX_PLAINTEXT_LENGTH];
            ThreadLocalRandom.current().nextBytes(data);
            ByteBuffer enc = wrapIntoHeapBuffer(client, data, MAX_PLAINTEXT_LENGTH);

            // Every unwrap(...) should only copy the record that fits, not all the records that are left.
            ByteBuffer plain = ByteBuffer.allocateDirect(MAX_PLAINTEXT_LENGTH);
            ByteBuffer received = ByteBuffer.allocate(data.length);
            alloc.directBytes = 0;
            int calls = 0;
            while (enc.hasRemaining()) {
                SSLEngineResult result = server.unwrap(enc, plain);
                assertEquals(SSLEngineResult.Status.OK, result.getStatus());
                assertEquals(MAX_PLAINTEXT_LENGTH, result.bytesProduced());
                plain.flip();
                received.put(plain);
                plain.clear();
                calls++;
            }
            received.flip();
            assertEquals(ByteBuffer.wrap(data), received);
            assertThat(alloc.directBytes).isLessThanOrEqualTo(
                    (long) calls * unwrapEngine(server).maxEncryptedPacketLength());
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testUnwrapEmptySourceDrainsPendingPlaintext(SSLEngineTestParam param) throws Exception {
        SSLEngine[] engines = newEnginesWithNonJdkCompatibilityModeServer(param, UnpooledByteBufAllocator.DEFAULT);
        SSLEngine client = engines[0];
        SSLEngine server = engines[1];
        try {
            handshake(param.type(), param.delegate(), client, server);

            byte[] data = new byte[MAX_PLAINTEXT_LENGTH];
            int chunk = (data.length - 200) / 2;
            ThreadLocalRandom.current().nextBytes(data);
            ByteBuffer enc = wrapFullRecord(param, client, data);
            int recordLength = enc.remaining();
            ByteBuffer received = ByteBuffer.allocate(data.length);

            // The record is consumed at once, but only a part of its plaintext fits.
            ByteBuffer plain = allocateBuffer(param.type(), chunk);
            SSLEngineResult result = server.unwrap(enc, plain);
            assertEquals(SSLEngineResult.Status.BUFFER_OVERFLOW, result.getStatus());
            assertEquals(recordLength, result.bytesConsumed());
            assertEquals(chunk, result.bytesProduced());
            assertFalse(enc.hasRemaining());
            plain.flip();
            received.put(plain);

            // A single empty source must still hand out the plaintext that is left inside the engine.
            plain.clear();
            result = server.unwrap(enc, plain);
            assertEquals(SSLEngineResult.Status.BUFFER_OVERFLOW, result.getStatus());
            assertEquals(0, result.bytesConsumed());
            assertEquals(chunk, result.bytesProduced());
            plain.flip();
            received.put(plain);

            // The same must hold when the empty source is one of multiple sources.
            plain.clear();
            ByteBuffer empty = allocateBuffer(param.type(), 0);
            result = unwrapEngine(server).unwrap(new ByteBuffer[] { empty, enc }, new ByteBuffer[] { plain });
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(0, result.bytesConsumed());
            assertEquals(data.length - 2 * chunk, result.bytesProduced());
            plain.flip();
            received.put(plain);

            received.flip();
            assertEquals(ByteBuffer.wrap(data), received);

            // Nothing is left, neither to feed nor to drain.
            plain.clear();
            result = server.unwrap(enc, plain);
            assertEquals(SSLEngineResult.Status.BUFFER_UNDERFLOW, result.getStatus());
            assertEquals(0, result.bytesConsumed());
            assertEquals(0, result.bytesProduced());
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testUnwrapHeapBuffersCopiedInPartsInOrder(SSLEngineTestParam param) throws Exception {
        SSLEngine[] engines = newEnginesWithNonJdkCompatibilityModeServer(param, UnpooledByteBufAllocator.DEFAULT);
        SSLEngine client = engines[0];
        SSLEngine server = engines[1];
        try {
            handshake(param.type(), param.delegate(), client, server);

            byte[] data = new byte[4 * MAX_PLAINTEXT_LENGTH];
            ThreadLocalRandom.current().nextBytes(data);
            ByteBuffer enc = wrapIntoHeapBuffer(client, data, 256);
            int encLength = enc.remaining();
            ByteBuffer first = enc.duplicate();
            first.limit(encLength - 512);
            ByteBuffer second = enc.duplicate();
            second.position(encLength - 512);

            // Small records have more overhead than the engine allows for, so it copies the first buffer in parts.
            ReferenceCountedOpenSslEngine serverEngine = unwrapEngine(server);
            assertThat(first.remaining()).isGreaterThan(
                    data.length + data.length / MAX_PLAINTEXT_LENGTH * serverEngine.maxWrapOverhead());

            // The first buffer must still be decrypted before the second one.
            ByteBuffer plain = ByteBuffer.allocateDirect(data.length);
            SSLEngineResult result = serverEngine.unwrap(
                    new ByteBuffer[] { first, second }, new ByteBuffer[] { plain });
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(encLength, result.bytesConsumed());
            assertEquals(data.length, result.bytesProduced());
            plain.flip();
            assertEquals(ByteBuffer.wrap(data), plain);
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testUnwrapHeapBufferIntoBufferThatBufferedPlaintextFillsCopiesNothing(SSLEngineTestParam param)
            throws Exception {
        DirectBytesCountingAllocator alloc = new DirectBytesCountingAllocator();
        SSLEngine[] engines = newEnginesWithNonJdkCompatibilityModeServer(param, alloc);
        SSLEngine client = engines[0];
        SSLEngine server = engines[1];
        try {
            handshake(param.type(), param.delegate(), client, server);

            byte[] data = new byte[2 * MAX_PLAINTEXT_LENGTH];
            ThreadLocalRandom.current().nextBytes(data);
            ByteBuffer enc = wrapIntoHeapBuffer(client, data, MAX_PLAINTEXT_LENGTH);
            int firstRecordLength = SslUtils.getEncryptedPacketLength(new ByteBuffer[] { enc }, 0);
            ByteBuffer received = ByteBuffer.allocate(data.length);

            // Only half of the plaintext of the first record fits, the engine keeps the rest.
            ByteBuffer plain = ByteBuffer.allocateDirect(MAX_PLAINTEXT_LENGTH / 2);
            SSLEngineResult result = server.unwrap(enc, plain);
            assertEquals(SSLEngineResult.Status.BUFFER_OVERFLOW, result.getStatus());
            assertEquals(firstRecordLength, result.bytesConsumed());
            assertEquals(MAX_PLAINTEXT_LENGTH / 2, result.bytesProduced());
            plain.flip();
            received.put(plain);

            // The rest fills the destination, so nothing of the second record needs to be copied.
            plain.clear();
            alloc.directBytes = 0;
            result = server.unwrap(enc, plain);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(0, result.bytesConsumed());
            assertEquals(MAX_PLAINTEXT_LENGTH / 2, result.bytesProduced());
            assertEquals(0, alloc.directBytes);
            plain.flip();
            received.put(plain);

            int secondRecordLength = enc.remaining();
            plain = ByteBuffer.allocateDirect(MAX_PLAINTEXT_LENGTH);
            result = server.unwrap(enc, plain);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(secondRecordLength, result.bytesConsumed());
            assertEquals(MAX_PLAINTEXT_LENGTH, result.bytesProduced());
            plain.flip();
            received.put(plain);
            received.flip();
            assertEquals(ByteBuffer.wrap(data), received);
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testUnwrapRandomRecordsIntoRandomBuffersJDKCompatibilityModeOn(SSLEngineTestParam param)
            throws Exception {
        SSLEngine[] engines = newJdkCompatibilityModeEngines(param);
        unwrapRandomRecordsIntoRandomBuffers(param, engines[0], engines[1]);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testUnwrapRandomRecordsIntoRandomBuffersJDKCompatibilityModeOff(SSLEngineTestParam param)
            throws Exception {
        SSLEngine[] engines = newEnginesWithNonJdkCompatibilityModeServer(param, UnpooledByteBufAllocator.DEFAULT);
        unwrapRandomRecordsIntoRandomBuffers(param, engines[0], engines[1]);
    }

    /**
     * Unwraps random records, passed in random parts over random source buffers, into random destination buffers.
     */
    private void unwrapRandomRecordsIntoRandomBuffers(SSLEngineTestParam param, SSLEngine client, SSLEngine server)
            throws Exception {
        try {
            handshake(param.type(), param.delegate(), client, server);
            ReferenceCountedOpenSslEngine serverEngine = unwrapEngine(server);
            // Fixed seeds, so that a failure can be reproduced.
            for (long seed = 0; seed < 10; seed++) {
                unwrapRandomRecords(param.type(), seed, client, serverEngine);
            }
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    private static void unwrapRandomRecords(BufferType type, long seed, SSLEngine client,
                                            ReferenceCountedOpenSslEngine server) throws SSLException {
        SplittableRandom random = new SplittableRandom(seed);
        int[] recordLengths = new int[1 + random.nextInt(16)];
        int plaintextLength = 0;
        for (int i = 0; i < recordLengths.length; i++) {
            switch (random.nextInt(4)) {
                case 0:
                    recordLengths[i] = 1 + random.nextInt(64);
                    break;
                case 1:
                    recordLengths[i] = 1 + random.nextInt(2048);
                    break;
                case 2:
                    recordLengths[i] = MAX_PLAINTEXT_LENGTH;
                    break;
                default:
                    recordLengths[i] = 1 + random.nextInt(MAX_PLAINTEXT_LENGTH);
                    break;
            }
            plaintextLength += recordLengths[i];
        }
        byte[] plaintext = new byte[plaintextLength];
        PlatformDependent.splittableRandomNextBytes(random, plaintext);
        ByteBuffer enc = ByteBuffer.allocate(recordLengths.length * client.getSession().getPacketBufferSize());
        for (int i = 0, offset = 0; i < recordLengths.length; offset += recordLengths[i++]) {
            SSLEngineResult result = client.wrap(ByteBuffer.wrap(plaintext, offset, recordLengths[i]), enc);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(recordLengths[i], result.bytesConsumed());
        }
        enc.flip();
        byte[] wire = new byte[enc.remaining()];
        enc.get(wire);

        ByteBuffer received = ByteBuffer.allocate(plaintextLength);
        int consumed = 0;
        boolean stalled = false;
        for (int call = 0; consumed < wire.length || received.hasRemaining(); call++) {
            String message = "seed " + seed + ", call " + call + ", consumed " + consumed + " of " + wire.length +
                    ", received " + received.position() + " of " + plaintextLength;
            assertThat(call).as(message).isLessThan(10000);

            // After a call that made no progress, pass all data and as much space as the engine asks for.
            int available = wire.length - consumed;
            int length = stalled || random.nextBoolean() ? available : random.nextInt(available + 1);
            int applicationBufferSize = server.getSession().getApplicationBufferSize();
            ByteBuffer[] srcs = newRandomSrcs(type, random, wire, consumed, length);
            ByteBuffer[] dsts = newRandomDsts(type, random, stalled ? applicationBufferSize : 0);
            int[] srcPositions = positions(srcs);
            int[] dstPositions = positions(dsts);
            int capacity = 0;
            for (ByteBuffer dst : dsts) {
                capacity += dst.remaining();
            }
            boolean mustMakeProgress = length == available && capacity >= applicationBufferSize;

            SSLEngineResult result = server.unwrap(srcs, dsts);
            message += ", " + result;
            assertThat(result.getStatus()).as(message).isIn(SSLEngineResult.Status.OK,
                    SSLEngineResult.Status.BUFFER_OVERFLOW, SSLEngineResult.Status.BUFFER_UNDERFLOW);

            int srcBytes = 0;
            for (int i = 0; i < srcs.length; i++) {
                srcBytes += srcs[i].position() - srcPositions[i];
            }
            assertEquals(result.bytesConsumed(), srcBytes, message);
            int dstBytes = 0;
            for (int i = 0; i < dsts.length; i++) {
                ByteBuffer produced = dsts[i].duplicate();
                produced.flip();
                produced.position(dstPositions[i]);
                dstBytes += produced.remaining();
                assertThat(produced.remaining()).as(message).isLessThanOrEqualTo(received.remaining());
                received.put(produced);
            }
            assertEquals(result.bytesProduced(), dstBytes, message);

            consumed += result.bytesConsumed();
            boolean progress = result.bytesConsumed() > 0 || result.bytesProduced() > 0;
            assertTrue(progress || !mustMakeProgress, message);
            stalled = !progress;
        }
        received.flip();
        assertEquals(ByteBuffer.wrap(plaintext), received, "seed " + seed);
    }

    private static ByteBuffer[] newRandomSrcs(BufferType type, SplittableRandom random, byte[] data, int offset,
                                              int length) {
        List<ByteBuffer> srcs = new ArrayList<ByteBuffer>();
        int remaining = length;
        do {
            int part = remaining == 0 || random.nextInt(8) == 0 ? 0 :
                    random.nextInt(4) == 0 ? remaining : 1 + random.nextInt(remaining);
            ByteBuffer src = newRandomBuffer(type, random, part);
            src.put(data, offset, part);
            src.limit(src.position());
            src.position(src.position() - part);
            srcs.add(src);
            offset += part;
            remaining -= part;
        } while (remaining > 0);
        return srcs.toArray(new ByteBuffer[0]);
    }

    private static ByteBuffer[] newRandomDsts(BufferType type, SplittableRandom random, int minCapacity) {
        ByteBuffer[] dsts = new ByteBuffer[1 + random.nextInt(3)];
        int capacity = 0;
        for (int i = 0; i < dsts.length; i++) {
            int dstCapacity;
            switch (random.nextInt(5)) {
                case 0:
                    dstCapacity = random.nextInt(17);
                    break;
                case 1:
                    dstCapacity = 1 + random.nextInt(2048);
                    break;
                case 2:
                    dstCapacity = MAX_PLAINTEXT_LENGTH - 1 + random.nextInt(3);
                    break;
                case 3:
                    dstCapacity = MAX_RECORD_SIZE;
                    break;
                default:
                    dstCapacity = 1 + random.nextInt(4 * MAX_PLAINTEXT_LENGTH);
                    break;
            }
            dsts[i] = newRandomBuffer(type, random, dstCapacity);
            capacity += dstCapacity;
        }
        if (capacity < minCapacity) {
            dsts[dsts.length - 1] = newRandomBuffer(type, random, minCapacity);
        }
        return dsts;
    }

    private static ByteBuffer newRandomBuffer(BufferType type, SplittableRandom random, int length) {
        int position = random.nextInt(16);
        boolean direct = type == BufferType.Direct || type == BufferType.Mixed && random.nextBoolean();
        ByteBuffer buffer = direct ? ByteBuffer.allocateDirect(position + length) :
                ByteBuffer.allocate(position + length);
        buffer.position(position);
        return buffer;
    }

    private static int[] positions(ByteBuffer[] buffers) {
        int[] positions = new int[buffers.length];
        for (int i = 0; i < buffers.length; i++) {
            positions[i] = buffers[i].position();
        }
        return positions;
    }

    private static final class DirectBytesCountingAllocator extends AbstractByteBufAllocator {
        long directBytes;

        @Override
        protected ByteBuf newHeapBuffer(int initialCapacity, int maxCapacity) {
            return UnpooledByteBufAllocator.DEFAULT.heapBuffer(initialCapacity, maxCapacity);
        }

        @Override
        protected ByteBuf newDirectBuffer(int initialCapacity, int maxCapacity) {
            directBytes += initialCapacity;
            return UnpooledByteBufAllocator.DEFAULT.directBuffer(initialCapacity, maxCapacity);
        }

        @Override
        public boolean isDirectBufferPooled() {
            return false;
        }
    }

    private SSLEngine[] newJdkCompatibilityModeEngines(SSLEngineTestParam param) throws Exception {
        newContexts(param);
        return new SSLEngine[] {
                wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT)),
                wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT))
        };
    }

    private SSLEngine[] newEnginesWithNonJdkCompatibilityModeServer(SSLEngineTestParam param,
                                                                    ByteBufAllocator serverAlloc) throws Exception {
        newContexts(param);
        return new SSLEngine[] {
                wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT)),
                wrapEngine(serverSslCtx.newHandler(serverAlloc).engine())
        };
    }

    private void newContexts(SSLEngineTestParam param) throws Exception {
        SelfSignedCertificate cert = CachedSelfSignedCertificate.getCachedCertificate();
        clientSslCtx = wrapContext(param, SslContextBuilder
                .forClient()
                .trustManager(cert.cert())
                .sslProvider(sslClientProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .endpointIdentificationAlgorithm(null)
                .build());
        serverSslCtx = wrapContext(param, SslContextBuilder
                .forServer(cert.certificate(), cert.privateKey())
                .sslProvider(sslServerProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .build());
    }

    private static ByteBuffer wrapIntoHeapBuffer(SSLEngine client, byte[] data, int recordLength)
            throws SSLException {
        int maxOverhead = client.getSession().getPacketBufferSize() - MAX_PLAINTEXT_LENGTH;
        ByteBuffer enc = ByteBuffer.allocate(data.length / recordLength * (recordLength + maxOverhead));
        for (int offset = 0; offset < data.length; offset += recordLength) {
            SSLEngineResult result = client.wrap(ByteBuffer.wrap(data, offset, recordLength), enc);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(recordLength, result.bytesConsumed());
        }
        enc.flip();
        return enc;
    }

    /**
     * Wraps {@code data}, which must be {@code MAX_PLAINTEXT_LENGTH} bytes, into a single TLS record and returns it
     * ready to be read.
     */
    private ByteBuffer wrapFullRecord(SSLEngineTestParam param, SSLEngine client, byte[] data)
            throws SSLException {
        ByteBuffer plain = allocateBuffer(param.type(), data.length);
        plain.put(data).flip();
        ByteBuffer enc = allocateBuffer(param.type(), client.getSession().getPacketBufferSize());
        SSLEngineResult result = client.wrap(plain, enc);
        assertEquals(SSLEngineResult.Status.OK, result.getStatus());
        assertEquals(data.length, result.bytesConsumed());
        enc.flip();
        assertTrue(enc.remaining() - SslUtils.SSL_RECORD_HEADER_LENGTH > MAX_PLAINTEXT_LENGTH);
        return enc;
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testPartialPacketUnwrapJDKCompatabilityModeOff(SSLEngineTestParam param) throws Exception {
        SelfSignedCertificate cert = CachedSelfSignedCertificate.getCachedCertificate();

        clientSslCtx = wrapContext(param, SslContextBuilder
                .forClient()
                .trustManager(cert.cert())
                .sslProvider(sslClientProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .endpointIdentificationAlgorithm(null)
                .build());
        SSLEngine client = wrapEngine(clientSslCtx.newHandler(UnpooledByteBufAllocator.DEFAULT).engine());

        serverSslCtx = wrapContext(param, SslContextBuilder
                .forServer(cert.certificate(), cert.privateKey())
                .sslProvider(sslServerProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .build());
        SSLEngine server = wrapEngine(serverSslCtx.newHandler(UnpooledByteBufAllocator.DEFAULT).engine());

        try {
            ByteBuffer plainClient = allocateBuffer(param.type(), 1024);
            ByteBuffer plainClient2 = allocateBuffer(param.type(), 512);
            ByteBuffer plainClientTotal =
                    allocateBuffer(param.type(), plainClient.capacity() + plainClient2.capacity());
            plainClientTotal.put(plainClient);
            plainClientTotal.put(plainClient2);
            plainClient.clear();
            plainClient2.clear();
            plainClientTotal.flip();

            ByteBuffer encClientToServer = allocateBuffer(param.type(), client.getSession().getPacketBufferSize());
            ByteBuffer plainServer = allocateBuffer(param.type(), server.getSession().getApplicationBufferSize());

            handshake(param.type(), param.delegate(), client, server);

            SSLEngineResult result = client.wrap(plainClient, encClientToServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(result.bytesConsumed(), plainClient.capacity());
            final int encClientLen = result.bytesProduced();

            result = client.wrap(plainClient2, encClientToServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(result.bytesConsumed(), plainClient2.capacity());
            final int encClientLen2 = result.bytesProduced();

            // Flip so we can read it.
            encClientToServer.flip();

            // Consume a partial TLS packet.
            ByteBuffer encClientFirstHalf = encClientToServer.duplicate();
            encClientFirstHalf.limit(encClientLen / 2);
            result = server.unwrap(encClientFirstHalf, plainServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(result.bytesConsumed(), encClientLen / 2);
            encClientToServer.position(result.bytesConsumed());

            // We now have half of the first packet and the whole second packet, so lets decode all but the last byte.
            ByteBuffer encClientAllButLastByte = encClientToServer.duplicate();
            final int encClientAllButLastByteLen = encClientAllButLastByte.remaining() - 1;
            encClientAllButLastByte.limit(encClientAllButLastByte.limit() - 1);
            result = server.unwrap(encClientAllButLastByte, plainServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(result.bytesConsumed(), encClientAllButLastByteLen);
            encClientToServer.position(encClientToServer.position() + result.bytesConsumed());

            // Read the last byte and verify the original content has been decrypted.
            result = server.unwrap(encClientToServer, plainServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(result.bytesConsumed(), 1);
            plainServer.flip();
            assertEquals(plainClientTotal, plainServer);
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testBufferUnderFlowAvoidedIfJDKCompatabilityModeOff(SSLEngineTestParam param) throws Exception {
        SelfSignedCertificate cert = CachedSelfSignedCertificate.getCachedCertificate();

        clientSslCtx = wrapContext(param, SslContextBuilder
                .forClient()
                .trustManager(cert.cert())
                .sslProvider(sslClientProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .endpointIdentificationAlgorithm(null)
                .build());
        SSLEngine client = wrapEngine(clientSslCtx.newHandler(UnpooledByteBufAllocator.DEFAULT).engine());

        serverSslCtx = wrapContext(param, SslContextBuilder
                .forServer(cert.certificate(), cert.privateKey())
                .sslProvider(sslServerProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .build());
        SSLEngine server = wrapEngine(serverSslCtx.newHandler(UnpooledByteBufAllocator.DEFAULT).engine());

        try {
            ByteBuffer plainClient = allocateBuffer(param.type(), 1024);
            plainClient.limit(plainClient.capacity());

            ByteBuffer encClientToServer = allocateBuffer(param.type(), client.getSession().getPacketBufferSize());
            ByteBuffer plainServer = allocateBuffer(param.type(), server.getSession().getApplicationBufferSize());

            handshake(param.type(), param.delegate(), client, server);

            SSLEngineResult result = client.wrap(plainClient, encClientToServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(result.bytesConsumed(), plainClient.capacity());

            // Flip so we can read it.
            encClientToServer.flip();
            int remaining = encClientToServer.remaining();

            // We limit the buffer so we have less then the header to read, this should result in an BUFFER_UNDERFLOW.
            encClientToServer.limit(SslUtils.SSL_RECORD_HEADER_LENGTH - 1);
            result = server.unwrap(encClientToServer, plainServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(SslUtils.SSL_RECORD_HEADER_LENGTH - 1, result.bytesConsumed());
            assertEquals(0, result.bytesProduced());
            remaining -= result.bytesConsumed();

            // We limit the buffer so we can read the header but not the rest, this should result in an
            // BUFFER_UNDERFLOW.
            encClientToServer.limit(SslUtils.SSL_RECORD_HEADER_LENGTH);
            result = server.unwrap(encClientToServer, plainServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(1, result.bytesConsumed());
            assertEquals(0, result.bytesProduced());
            remaining -= result.bytesConsumed();

            // We limit the buffer so we can read the header and partly the rest, this should result in an
            // BUFFER_UNDERFLOW.
            encClientToServer.limit(
                    SslUtils.SSL_RECORD_HEADER_LENGTH  + remaining - 1 - SslUtils.SSL_RECORD_HEADER_LENGTH);
            result = server.unwrap(encClientToServer, plainServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(encClientToServer.limit() - SslUtils.SSL_RECORD_HEADER_LENGTH, result.bytesConsumed());
            assertEquals(0, result.bytesProduced());
            remaining -= result.bytesConsumed();

            // Reset limit so we can read the full record.
            encClientToServer.limit(remaining);
            assertEquals(0, encClientToServer.remaining());
            result = server.unwrap(encClientToServer, plainServer);
            assertEquals(SSLEngineResult.Status.BUFFER_UNDERFLOW, result.getStatus());
            assertEquals(0, result.bytesConsumed());
            assertEquals(0, result.bytesProduced());

            encClientToServer.position(0);
            result = server.unwrap(encClientToServer, plainServer);
            assertEquals(SSLEngineResult.Status.OK, result.getStatus());
            assertEquals(remaining, result.bytesConsumed());
            assertEquals(0, result.bytesProduced());
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    private void testWrapWithDifferentSizes(SSLEngineTestParam param, String protocol, String cipher) throws Exception {
        assumeTrue(OpenSsl.isProtocolSupported(protocol));
        if (!OpenSsl.isCipherSuiteAvailable(cipher)) {
            return;
        }

        SSLEngine clientEngine = null;
        SSLEngine serverEngine = null;
        try {
            clientEngine = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
            serverEngine = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
            clientEngine.setEnabledCipherSuites(new String[] { cipher });
            clientEngine.setEnabledProtocols(new String[] { protocol });
            serverEngine.setEnabledCipherSuites(new String[] { cipher });
            serverEngine.setEnabledProtocols(new String[] { protocol });

            try {
                handshake(param.type(), param.delegate(), clientEngine, serverEngine);
            } catch (SSLException e) {
                if (e.getMessage().contains("unsupported protocol") ||
                        e.getMessage().contains("no protocols available")) {
                    throw new TestAbortedException(protocol + " not supported with cipher " + cipher, e);
                }
                throw e;
            }

            int srcLen = 64;
            do {
                testWrapDstBigEnough(param.type(), clientEngine, srcLen);
                srcLen += 64;
            } while (srcLen < MAX_PLAINTEXT_LENGTH);

            testWrapDstBigEnough(param.type(), clientEngine, MAX_PLAINTEXT_LENGTH);
        } finally {
            cleanupClientSslEngine(clientEngine);
            cleanupServerSslEngine(serverEngine);
        }
    }

    private void testWrapDstBigEnough(BufferType type, SSLEngine engine, int srcLen) throws SSLException {
        ByteBuffer src = allocateBuffer(type, srcLen);
        ByteBuffer dst = allocateBuffer(type, srcLen + unwrapEngine(engine).maxWrapOverhead());

        SSLEngineResult result = engine.wrap(src, dst);
        assertEquals(SSLEngineResult.Status.OK, result.getStatus());
        int consumed = result.bytesConsumed();
        int produced = result.bytesProduced();
        assertEquals(srcLen, consumed);
        assertTrue(produced > consumed);

        dst.flip();
        assertEquals(produced, dst.remaining());
        assertFalse(src.hasRemaining());
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testSNIMatchersDoesNotThrow(SSLEngineTestParam param) throws Exception {
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                                        .sslProvider(sslServerProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());

        SSLEngine engine = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
        try {
            SSLParameters parameters = new SSLParameters();
            Java8SslTestUtils.setSNIMatcher(parameters, EmptyArrays.EMPTY_BYTES);
            engine.setSSLParameters(parameters);
        } finally {
            cleanupServerSslEngine(engine);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testSNIMatchersWithSNINameWithUnderscore(SSLEngineTestParam param) throws Exception {
        byte[] name = "rb8hx3pww30y3tvw0mwy.v1_1".getBytes(CharsetUtil.UTF_8);
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                                        .sslProvider(sslServerProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());

        SSLEngine engine = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
        try {
            SSLParameters parameters = new SSLParameters();
            Java8SslTestUtils.setSNIMatcher(parameters, name);
            engine.setSSLParameters(parameters);
            assertFalse(unwrapEngine(engine).checkSniHostnameMatch("other"));
        } finally {
            cleanupServerSslEngine(engine);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testSNIMatchersWithInvalidRequestedSNIName(SSLEngineTestParam param) throws Exception {
        byte[] name = "example.com".getBytes(CharsetUtil.UTF_8);
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                                        .sslProvider(sslServerProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());

        SSLEngine engine = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
        try {
            SSLParameters parameters = new SSLParameters();
            Java8SslTestUtils.setSNIMatcher(parameters, name);
            engine.setSSLParameters(parameters);
            // SNIHostName rejects names with a trailing dot or an empty label, this must not throw.
            assertFalse(unwrapEngine(engine).checkSniHostnameMatch("example.com."));
            assertFalse(unwrapEngine(engine).checkSniHostnameMatch("example..com"));
            assertTrue(unwrapEngine(engine).checkSniHostnameMatch("example.com"));
        } finally {
            cleanupServerSslEngine(engine);
        }
    }

    @CsvSource({
            "TLSv1.2, host_name.example.com, false",
            "TLSv1.3, host_name.example.com, false",
            "TLSv1.2, HostName.Example.COM, true",
            "TLSv1.3, HostName.Example.COM, true",
            // always rejected by the SNIHostName byte constructor (empty label)
            "TLSv1.2, example..com, false",
            "TLSv1.3, example..com, false",
            "TLSv1.2, , false",
            "TLSv1.3, , false"
    })
    @ParameterizedTest
    public void testRequestedServerNames(String protocol, String hostname, boolean validHostname) throws Exception {
        checkShouldUseKeyManagerFactory();
        assumeTrue(OpenSsl.isProtocolSupported(protocol));
        SelfSignedCertificate certificate = CachedSelfSignedCertificate.getCachedCertificate();
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("identity", certificate.key(), "password".toCharArray(),
                new Certificate[] { certificate.cert() });
        KeyManagerFactory keyManagerFactory = KeyManagerFactory.getInstance("SunX509");
        keyManagerFactory.init(keyStore, "password".toCharArray());
        this.serverSslCtx = SslContextBuilder.forServer(keyManagerFactory)
                .sslProvider(this.sslServerProvider())
                .protocols(protocol)
                .build();
        this.clientSslCtx = SslContextBuilder.forClient()
                .trustManager(certificate.cert())
                .sslProvider(this.sslClientProvider())
                .endpointIdentificationAlgorithm(null)
                .protocols(protocol)
                .build();

        SSLEngine client = this.wrapEngine(this.clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
        SSLEngine server = this.wrapEngine(this.serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
        try {
            if (hostname != null) {
                // reproduce the wire name without client-side SNIHostName validation
                SSL.setTlsExtHostName(this.unwrapEngine(client).sslPointer(), hostname);
            }

            this.handshake(BufferType.Direct, false, client, server);
            List<SNIServerName> names = ((ExtendedSSLSession) server.getSession()).getRequestedServerNames();
            if (hostname == null) {
                assertTrue(names.isEmpty());
            } else {
                assertEquals(1, names.size());
                assertEquals(StandardConstants.SNI_HOST_NAME, names.get(0).getType());
                assertArrayEquals(hostname.getBytes(CharsetUtil.UTF_8), names.get(0).getEncoded());

                if (validHostname) {
                    assertEquals(new SNIHostName(hostname.toLowerCase(Locale.ROOT)), names.get(0));
                    assertEquals(hostname, ((SNIHostName) names.get(0)).getAsciiName());
                }
            }
        } finally {
            this.cleanupClientSslEngine(client);
            this.cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testAlgorithmConstraintsThrows(SSLEngineTestParam param) throws Exception {
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                                        .sslProvider(sslServerProvider())
                                        .protocols(param.protocols())
                                        .ciphers(param.ciphers())
                                        .build());

        final SSLEngine engine = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
        final SSLParameters parameters = new SSLParameters();
        parameters.setAlgorithmConstraints(new AlgorithmConstraints() {
            @Override
            public boolean permits(
                    Set<CryptoPrimitive> primitives, String algorithm, AlgorithmParameters parameters) {
                return false;
            }

            @Override
            public boolean permits(Set<CryptoPrimitive> primitives, Key key) {
                return false;
            }

            @Override
            public boolean permits(
                    Set<CryptoPrimitive> primitives, String algorithm, Key key, AlgorithmParameters parameters) {
                return false;
            }
        });
        try {
            assertThrows(IllegalArgumentException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    engine.setSSLParameters(parameters);
                }
            });
        } finally {
            cleanupServerSslEngine(engine);
        }
    }

    private static void runTasksIfNeeded(SSLEngine engine) {
        if (engine.getHandshakeStatus() == HandshakeStatus.NEED_TASK) {
            for (;;) {
                Runnable task = engine.getDelegatedTask();
                if (task == null) {
                    assertNotEquals(HandshakeStatus.NEED_TASK, engine.getHandshakeStatus());
                    break;
                }
                task.run();
            }
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testExtractMasterkeyWorksCorrectly(SSLEngineTestParam param) throws Exception {
        if (param.combo() != ProtocolCipherCombo.tlsv12()) {
            return;
        }
        SelfSignedCertificate cert = CachedSelfSignedCertificate.getCachedCertificate();
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(cert.key(), cert.cert())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .sslProvider(OPENSSL).build());
        final SSLEngine serverEngine =
                wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                .trustManager(cert.certificate())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .endpointIdentificationAlgorithm(null)
                .sslProvider(OPENSSL).build());
        final SSLEngine clientEngine =
                wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));

        final String enabledCipher = "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256";
        try {
            //lets set the cipher suite to a specific one with DHE
            assumeTrue(Arrays.asList(clientEngine.getSupportedCipherSuites()).contains(enabledCipher),
                    "The diffie hellman cipher is not supported on your runtime.");

            //https://www.ietf.org/rfc/rfc5289.txt
            //For cipher suites ending with _SHA256, the PRF is the TLS PRF
            //[RFC5246] with SHA-256 as the hash function.  The MAC is HMAC
            //[RFC2104] with SHA-256 as the hash function.
            clientEngine.setEnabledCipherSuites(new String[] { enabledCipher });
            serverEngine.setEnabledCipherSuites(new String[] { enabledCipher });

            int appBufferMax = clientEngine.getSession().getApplicationBufferSize();
            int netBufferMax = clientEngine.getSession().getPacketBufferSize();

            /*
             * We'll make the input buffers a bit bigger than the max needed
             * size, so that unwrap()s following a successful data transfer
             * won't generate BUFFER_OVERFLOWS.
             */
            ByteBuffer clientIn = ByteBuffer.allocate(appBufferMax + 50);
            ByteBuffer serverIn = ByteBuffer.allocate(appBufferMax + 50);

            ByteBuffer cTOs = ByteBuffer.allocate(netBufferMax);
            ByteBuffer sTOc = ByteBuffer.allocate(netBufferMax);

            ByteBuffer clientOut = ByteBuffer.wrap("Hi Server, I'm Client".getBytes(CharsetUtil.US_ASCII));
            ByteBuffer serverOut = ByteBuffer.wrap("Hello Client, I'm Server".getBytes(CharsetUtil.US_ASCII));

            // This implementation is largely imitated from
            // https://docs.oracle.com/javase/8/docs/technotes/
            // guides/security/jsse/samples/sslengine/SSLEngineSimpleDemo.java
            // It has been simplified however without the need for running delegation tasks

            // Do handshake for SSL
            // A typical handshake will usually contain the following steps:
            // 1. wrap:     ClientHello
            // 2. unwrap:   ServerHello/Cert/ServerHelloDone
            // 3. wrap:     ClientKeyExchange
            // 4. wrap:     ChangeCipherSpec
            // 5. wrap:     Finished
            // 6. unwrap:   ChangeCipherSpec
            // 7. unwrap:   Finished

            //set a for loop; instead of a while loop to guarantee we quit out eventually
            boolean asserted = false;
            for (int i = 0; i < 1000; i++) {

                clientEngine.wrap(clientOut, cTOs);
                serverEngine.wrap(serverOut, sTOc);

                cTOs.flip();
                sTOc.flip();

                runTasksIfNeeded(clientEngine);
                runTasksIfNeeded(serverEngine);

                clientEngine.unwrap(sTOc, clientIn);
                serverEngine.unwrap(cTOs, serverIn);

                runTasksIfNeeded(clientEngine);
                runTasksIfNeeded(serverEngine);

                // check when the application data has fully been consumed and sent
                // for both the client and server
                if ((clientOut.limit() == serverIn.position()) &&
                        (serverOut.limit() == clientIn.position())) {
                    byte[] serverRandom = SSL.getServerRandom(unwrapEngine(serverEngine).sslPointer());
                    byte[] clientRandom = SSL.getClientRandom(unwrapEngine(clientEngine).sslPointer());
                    byte[] serverMasterKey = SSL.getMasterKey(unwrapEngine(serverEngine).sslPointer());
                    byte[] clientMasterKey = SSL.getMasterKey(unwrapEngine(clientEngine).sslPointer());

                    asserted = true;
                    assertArrayEquals(serverMasterKey, clientMasterKey);

                    // let us re-read the encrypted data and decrypt it ourselves!
                    cTOs.flip();
                    sTOc.flip();

                    // See https://tools.ietf.org/html/rfc5246#section-6.3:
                    // key_block = PRF(SecurityParameters.master_secret, "key expansion",
                    //                 SecurityParameters.server_random + SecurityParameters.client_random);
                    //
                    // partitioned:
                    //       client_write_MAC_secret[SecurityParameters.hash_size]
                    //       server_write_MAC_secret[SecurityParameters.hash_size]
                    //       client_write_key[SecurityParameters.key_material_length]
                    //       server_write_key[SecurityParameters.key_material_length]

                    int keySize = 16; // AES is 16 bytes or 128 bits
                    int macSize = 32; // SHA256 is 32 bytes or 256 bits
                    int keyBlockSize = (2 * keySize) + (2 * macSize);

                    byte[] seed = new byte[serverRandom.length + clientRandom.length];
                    System.arraycopy(serverRandom, 0, seed, 0, serverRandom.length);
                    System.arraycopy(clientRandom, 0, seed, serverRandom.length, clientRandom.length);
                    byte[] keyBlock = PseudoRandomFunction.hash(serverMasterKey,
                            "key expansion".getBytes(CharsetUtil.US_ASCII), seed, keyBlockSize, "HmacSha256");

                    int offset = 0;
                    byte[] clientWriteMac = Arrays.copyOfRange(keyBlock, offset, offset + macSize);
                    offset += macSize;

                    byte[] serverWriteMac = Arrays.copyOfRange(keyBlock, offset, offset + macSize);
                    offset += macSize;

                    byte[] clientWriteKey = Arrays.copyOfRange(keyBlock, offset, offset + keySize);
                    offset += keySize;

                    byte[] serverWriteKey = Arrays.copyOfRange(keyBlock, offset, offset + keySize);
                    offset += keySize;

                    //advance the cipher text by 5
                    //to take into account the TLS Record Header
                    cTOs.position(cTOs.position() + 5);

                    byte[] ciphertext = new byte[cTOs.remaining()];
                    cTOs.get(ciphertext);

                    //the initialization vector is the first 16 bytes (128 bits) of the payload
                    byte[] clientWriteIV = Arrays.copyOfRange(ciphertext, 0, 16);
                    ciphertext = Arrays.copyOfRange(ciphertext, 16, ciphertext.length);

                    SecretKeySpec secretKey = new SecretKeySpec(clientWriteKey, "AES");
                    final IvParameterSpec ivForCBC = new IvParameterSpec(clientWriteIV);
                    Cipher cipher = Cipher.getInstance("AES/CBC/NoPadding");
                    cipher.init(Cipher.DECRYPT_MODE, secretKey, ivForCBC);
                    byte[] plaintext = cipher.doFinal(ciphertext);
                    assertTrue(new String(plaintext).startsWith("Hi Server, I'm Client"));
                    break;
                } else {
                    cTOs.compact();
                    sTOc.compact();
                }
            }

            assertTrue(asserted, "The assertions were never executed.");
        } finally {
            cleanupClientSslEngine(clientEngine);
            cleanupServerSslEngine(serverEngine);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testNoKeyFound(final SSLEngineTestParam param) throws Exception {
        checkShouldUseKeyManagerFactory();
        clientSslCtx = wrapContext(param, SslContextBuilder
                .forClient()
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .sslProvider(sslClientProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .build());
        final SSLEngine client = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));

        serverSslCtx = wrapContext(param, SslContextBuilder
                .forServer(new X509ExtendedKeyManager() {
                    @Override
                    public String[] getClientAliases(String keyType, Principal[] issuers) {
                        return new String[0];
                    }

                    @Override
                    public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
                        return null;
                    }

                    @Override
                    public String[] getServerAliases(String keyType, Principal[] issuers) {
                        return new String[0];
                    }

                    @Override
                    public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                        return null;
                    }

                    @Override
                    public X509Certificate[] getCertificateChain(String alias) {
                        return new X509Certificate[0];
                    }

                    @Override
                    public PrivateKey getPrivateKey(String alias) {
                        return null;
                    }
                })
                .sslProvider(sslServerProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .build());
        final SSLEngine server = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));

        try {
            assertThrows(SSLException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    handshake(param.type(), param.delegate(), client, server);
                }
            });
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    @Override
    public void testSessionLocalWhenNonMutualWithKeyManager(SSLEngineTestParam param) throws Exception {
        checkShouldUseKeyManagerFactory();
        super.testSessionLocalWhenNonMutualWithKeyManager(param);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    @Override
    public void testSessionLocalWhenNonMutualWithoutKeyManager(SSLEngineTestParam param) throws Exception {
        // This only really works when the KeyManagerFactory is supported as otherwise we not really know when
        // we need to provide a cert.
        assumeTrue(OpenSsl.supportsKeyManagerFactory());
        super.testSessionLocalWhenNonMutualWithoutKeyManager(param);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testDefaultTLS1NotAcceptedByDefaultServer(SSLEngineTestParam param) throws Exception {
        testDefaultTLS1NotAcceptedByDefault(param, null, SslProtocols.TLS_v1);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testDefaultTLS11NotAcceptedByDefaultServer(SSLEngineTestParam param) throws Exception {
        testDefaultTLS1NotAcceptedByDefault(param, null, SslProtocols.TLS_v1_1);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testDefaultTLS1NotAcceptedByDefaultClient(SSLEngineTestParam param) throws Exception {
        testDefaultTLS1NotAcceptedByDefault(param, SslProtocols.TLS_v1, null);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testDefaultTLS11NotAcceptedByDefaultClient(SSLEngineTestParam param) throws Exception {
        testDefaultTLS1NotAcceptedByDefault(param, SslProtocols.TLS_v1_1, null);
    }

    private void testDefaultTLS1NotAcceptedByDefault(final SSLEngineTestParam param,
                                                     String clientProtocol, String serverProtocol) throws Exception {
        SslContextBuilder clientCtxBuilder = SslContextBuilder.forClient()
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .sslProvider(sslClientProvider())
                .sslContextProvider(clientSslContextProvider());
        if (clientProtocol != null) {
            clientCtxBuilder.protocols(clientProtocol);
        }
        clientSslCtx = wrapContext(param, clientCtxBuilder.build());
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();

        SslContextBuilder serverCtxBuilder = SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                .sslProvider(sslServerProvider())
                .sslContextProvider(serverSslContextProvider());
        if (serverProtocol != null) {
            serverCtxBuilder.protocols(serverProtocol);
        }
        serverSslCtx = wrapContext(param, serverCtxBuilder.build());
        final SSLEngine client = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
        final SSLEngine server = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));

        try {
            assertThrows(SSLHandshakeException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    handshake(param.type(), param.delegate(), client, server);
                }
            });
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    // Pins OPENSSL (not sslClientProvider()) because only the OPENSSL engine has a finalizer to drive the reclaim
    // asserted here; the OPENSSL_REFCNT subclass overrides this to a no-op (it has no finalizer). Verifies that a
    // leaked engine is collected and releases its parent context while the context is still alive -- only possible
    // because OpenSslEngineMap holds engines weakly rather than pinning them for the context's lifetime.
    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    public void leakedEngineIsReclaimedWhileContextAlive() throws Exception {
        assumeTrue(OpenSsl.isAvailable());

        SslContext ctx = SslContextBuilder.forClient()
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .sslProvider(OPENSSL)
                .build();
        try {
            // newEngine retains the context, so its refCnt goes from 1 to 2.
            SSLEngine engine = ctx.newEngine(UnpooledByteBufAllocator.DEFAULT);
            assertEquals(2, ReferenceCountUtil.refCnt(ctx));

            // Drop the engine without releasing it, simulating a leak (e.g. handlerRemoved0 never firing).
            engine = null;

            // Collection triggers OpenSslEngine.finalize(), which releases the context (2 -> 1).
            while (ReferenceCountUtil.refCnt(ctx) != 1) {
                System.gc();
                System.runFinalization();
                Thread.sleep(50);
            }
            assertEquals(1, ReferenceCountUtil.refCnt(ctx));
        } finally {
            ReferenceCountUtil.release(ctx);
        }
    }

    @Override
    protected SslProvider sslClientProvider() {
        return OPENSSL;
    }

    @Override
    protected SslProvider sslServerProvider() {
        return OPENSSL;
    }

    private static ApplicationProtocolConfig acceptingNegotiator(Protocol protocol,
            String... supportedProtocols) {
        return new ApplicationProtocolConfig(protocol,
                SelectorFailureBehavior.NO_ADVERTISE,
                SelectedListenerFailureBehavior.ACCEPT,
                supportedProtocols);
    }

    @Override
    protected SSLEngine wrapEngine(SSLEngine engine) {
        return Java8SslTestUtils.wrapSSLEngineForTesting(engine);
    }

    ReferenceCountedOpenSslEngine unwrapEngine(SSLEngine engine) {
        if (engine instanceof JdkSslEngine) {
            return (ReferenceCountedOpenSslEngine) ((JdkSslEngine) engine).getWrappedEngine();
        }
        return (ReferenceCountedOpenSslEngine) engine;
    }

    @Override
    protected SslContext wrapContext(SSLEngineTestParam param, SslContext context) {
        return OpenSslEngineTestParam.wrapContext(param, context);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    @Override
    public void testSessionCache(SSLEngineTestParam param) throws Exception {
        assumeTrue(OpenSsl.isSessionCacheSupported());
        super.testSessionCache(param);
        assertSessionContext(clientSslCtx);
        assertSessionContext(serverSslCtx);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    @Override
    public void testSessionCacheTimeout(SSLEngineTestParam param) throws Exception {
        assumeTrue(OpenSsl.isSessionCacheSupported());
        super.testSessionCacheTimeout(param);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    @Override
    public void testSessionCacheSize(SSLEngineTestParam param) throws Exception {
        assumeTrue(OpenSsl.isSessionCacheSupported());
        super.testSessionCacheSize(param);
    }

    private static void assertSessionContext(SslContext context) {
        if (context == null) {
            return;
        }
        OpenSslSessionContext serverSessionCtx = (OpenSslSessionContext) context.sessionContext();
        assertTrue(serverSessionCtx.isSessionCacheEnabled());
        if (serverSessionCtx.getIds().hasMoreElements()) {
            serverSessionCtx.setSessionCacheEnabled(false);
            assertFalse(serverSessionCtx.getIds().hasMoreElements());
            assertFalse(serverSessionCtx.isSessionCacheEnabled());
        }
    }

    @Override
    protected void assertSessionReusedForEngine(SSLEngine clientEngine, SSLEngine serverEngine, boolean reuse) {
        assertEquals(reuse, unwrapEngine(clientEngine).isSessionReused());
        assertEquals(reuse, unwrapEngine(serverEngine).isSessionReused());
        super.assertSessionReusedForEngine(clientEngine, serverEngine, reuse);
    }

    @Override
    protected SessionReusedState isSessionReused(SSLEngine engine) {
        return unwrapEngine(engine).isSessionReused() ? SessionReusedState.REUSED : SessionReusedState.NOT_REUSED;
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    @Override
    public void testRSASSAPSS(SSLEngineTestParam param) throws Exception {
        assumeFalse(PlatformDependent.javaVersion() == 26, "Fails on JDK26, possible JDK bug?");
        checkShouldUseKeyManagerFactory();
        super.testRSASSAPSS(param);
    }

    @Test
    public void testExtraDataInLastSrcBufferForClientUnwrapNonjdkCompatabilityMode() throws Exception {
        SSLEngineTestParam param = new SSLEngineTestParam(BufferType.Direct, ProtocolCipherCombo.tlsv12(), false);
        SelfSignedCertificate ssc = CachedSelfSignedCertificate.getCachedCertificate();
        clientSslCtx = wrapContext(param, SslContextBuilder.forClient()
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .sslProvider(sslClientProvider())
                .sslContextProvider(clientSslContextProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .build());
        serverSslCtx = wrapContext(param, SslContextBuilder.forServer(ssc.certificate(), ssc.privateKey())
                .sslProvider(sslServerProvider())
                .sslContextProvider(serverSslContextProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .clientAuth(ClientAuth.NONE)
                .build());
        testExtraDataInLastSrcBufferForClientUnwrap(param,
                wrapEngine(clientSslCtx.newHandler(UnpooledByteBufAllocator.DEFAULT).engine()),
                wrapEngine(serverSslCtx.newHandler(UnpooledByteBufAllocator.DEFAULT).engine()));
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testMaxCertificateListSmallLimitAccept(final SSLEngineTestParam param) throws Exception {
        assumeTrue(isOptionSupported(sslClientProvider(), MAX_CERTIFICATE_LIST_BYTES));
        assumeTrue(isOptionSupported(sslServerProvider(), MAX_CERTIFICATE_LIST_BYTES));
        X509Bundle ssc = createLargeCertificate(1024);
        File privateKey = ssc.toTempPrivateKeyPem();
        File certificate = ssc.toTempCertChainPem();
        // Limits below 16 KiB are ignored:
        clientSslCtx = clientContextWithCertSizeLimit(param, certificate, privateKey, 10);
        serverSslCtx = serverContextWithCertSizeLimit(param, certificate, privateKey, 10);

        final SSLEngine client = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
        final SSLEngine server = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));

        try {
            handshake(param.type(), param.delegate(), client, server);
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testMaxCertificateListSmallLimitReject(final SSLEngineTestParam param) throws Exception {
        assumeTrue(isOptionSupported(sslClientProvider(), MAX_CERTIFICATE_LIST_BYTES));
        assumeTrue(isOptionSupported(sslServerProvider(), MAX_CERTIFICATE_LIST_BYTES));
        X509Bundle ssc = createLargeCertificate(16 * 1024); // This certificate is too large, and must be rejected.
        File privateKey = ssc.toTempPrivateKeyPem();
        File certificate = ssc.toTempCertChainPem();
        // Limits below 16 KiB are ignored:
        clientSslCtx = clientContextWithCertSizeLimit(param, certificate, privateKey, 10);
        serverSslCtx = serverContextWithCertSizeLimit(param, certificate, privateKey, 10);

        final SSLEngine client = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
        final SSLEngine server = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));

        try {
            SSLException e = assertThrows(SSLException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    handshake(param.type(), param.delegate(), client, server);
                }
            });
            // In the case of TLS_v1_3 we might only generate the exception once the actual handshake is considered
            // done. If other protocols this should be generated during the handshake itself and so be of type
            // SSLHandshakeException.
            if (!SslProtocols.TLS_v1_3.equals(client.getSession().getProtocol())) {
                assertInstanceOf(SSLHandshakeException.class, e);
            }
            assertThat(e.getMessage().replace('_', ' ')).containsIgnoringCase("excessive message size");
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testMaxCertificateListAcceptingLargeLimitAccept(final SSLEngineTestParam param) throws Exception {
        assumeTrue(isOptionSupported(sslClientProvider(), MAX_CERTIFICATE_LIST_BYTES));
        assumeTrue(isOptionSupported(sslServerProvider(), MAX_CERTIFICATE_LIST_BYTES));
        int certificateSize = largeCertificateExtensionSize();
        X509Bundle ssc = createLargeCertificate(certificateSize);
        File privateKey = ssc.toTempPrivateKeyPem();
        File certificate = ssc.toTempCertChainPem();
        clientSslCtx = clientContextWithCertSizeLimit(param, certificate, privateKey, certificateSize + 16 * 1024);
        serverSslCtx = serverContextWithCertSizeLimit(param, certificate, privateKey, certificateSize + 16 * 1024);

        final SSLEngine client = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
        final SSLEngine server = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));

        try {
            handshake(param.type(), param.delegate(), client, server);
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testMaxCertificateListAcceptingLargeLimitReject(final SSLEngineTestParam param) throws Exception {
        assumeTrue(isOptionSupported(sslClientProvider(), MAX_CERTIFICATE_LIST_BYTES));
        assumeTrue(isOptionSupported(sslServerProvider(), MAX_CERTIFICATE_LIST_BYTES));
        int certificateSize = largeCertificateExtensionSize();
        X509Bundle ssc = createLargeCertificate(certificateSize);
        File privateKey = ssc.toTempPrivateKeyPem();
        File certificate = ssc.toTempCertChainPem();
        clientSslCtx = clientContextWithCertSizeLimit(param, certificate, privateKey, certificateSize);
        serverSslCtx = serverContextWithCertSizeLimit(param, certificate, privateKey, certificateSize);

        final SSLEngine client = wrapEngine(clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));
        final SSLEngine server = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));

        try {
            SSLException e = assertThrows(SSLException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    handshake(param.type(), param.delegate(), client, server);
                }
            });
            // In the case of TLS_v1_3 we might only generate the exception once the actual handshake is considered
            // done. If other protocols this should be generated during the handshake itself and so be of type
            // SSLHandshakeException.
            if (!SslProtocols.TLS_v1_3.equals(client.getSession().getProtocol())) {
                assertInstanceOf(SSLHandshakeException.class, e);
            }
            assertThat(e.getMessage().replace('_', ' ')).containsIgnoringCase("excessive message size");
        } finally {
            cleanupClientSslEngine(client);
            cleanupServerSslEngine(server);
        }
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testMaxCertificateListAcceptingLargeLimitAcceptWithSessionResumption(final SSLEngineTestParam param)
            throws Exception {
        assumeTrue(isOptionSupported(sslClientProvider(), MAX_CERTIFICATE_LIST_BYTES));
        assumeTrue(isOptionSupported(sslServerProvider(), MAX_CERTIFICATE_LIST_BYTES));
        int certificateSize = largeCertificateExtensionSize();
        X509Bundle ssc = createLargeCertificate(certificateSize);
        File privateKey = ssc.toTempPrivateKeyPem();
        File certificate = ssc.toTempCertChainPem();
        clientSslCtx = clientContextWithCertSizeLimit(param, certificate, privateKey, certificateSize + 16 * 1024);
        serverSslCtx = serverContextWithCertSizeLimit(param, certificate, privateKey, certificateSize + 16 * 1024);

        for (int i = 0; i < 3; i++) {
            final SSLEngine client = wrapEngine(clientSslCtx.newEngine(
                    UnpooledByteBufAllocator.DEFAULT, "netty.io", 80));
            final SSLEngine server = wrapEngine(serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT));

            try {
                handshake(param.type(), param.delegate(), client, server);
            } finally {
                cleanupClientSslEngine(client);
                cleanupServerSslEngine(server);
            }
        }
    }

    private SslContext clientContextWithCertSizeLimit(
            SSLEngineTestParam param, File certificate, File privateKey, int maxCertList) throws SSLException {
        return wrapContext(param, SslContextBuilder.forClient()
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .keyManager(certificate, privateKey)
                .sslProvider(sslClientProvider())
                .sslContextProvider(clientSslContextProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .endpointIdentificationAlgorithm(null)
                .option(MAX_CERTIFICATE_LIST_BYTES, maxCertList)
                .build());
    }

    private SslContext serverContextWithCertSizeLimit(
            SSLEngineTestParam param, File certificate, File privateKey, int maxCertList) throws SSLException {
        return wrapContext(param, SslContextBuilder.forServer(certificate, privateKey)
                .trustManager(InsecureTrustManagerFactory.INSTANCE)
                .sslProvider(sslServerProvider())
                .sslContextProvider(serverSslContextProvider())
                .protocols(param.protocols())
                .ciphers(param.ciphers())
                .option(MAX_CERTIFICATE_LIST_BYTES, maxCertList)
                .clientAuth(ClientAuth.REQUIRE)
                .build());
    }

    private static int largeCertificateExtensionSize() {
        // Ordinary OpenSSL includes the peer certificate in the stateless session ticket and fails with an internal
        // error if the encoded session exceeds 0xFF00 bytes, see construct_stateless_ticket():
        // https://github.com/openssl/openssl/blob/openssl-3.5.0/ssl/statem/statem_srvr.c#L3968
        // BoringSSL/AWS-LC don't have such a limit, so they keep the 100 KiB case.
        return OpenSsl.isBoringSSL() || OpenSsl.isAWSLC() ? 100 * 1024 : 32 * 1024;
    }

    private static X509Bundle createLargeCertificate(int extensionSize) throws Exception {
        byte[] extension = new byte[extensionSize];
        ThreadLocalRandom.current().nextBytes(extension);
        return new CertificateBuilder()
                .subject("cn=netty.io")
                .rsa2048()
                .setIsCertificateAuthority(true)
                .setKeyUsage(true, CertificateBuilder.KeyUsage.digitalSignature)
                .addExtendedKeyUsageClientAuth()
                .addExtendedKeyUsageServerAuth()
                .addExtensionOctetString("1.2.840.113635.100.6.2.1", false, extension)
                .buildSelfSigned();
    }

    private static boolean isWrappingTrustManagerSupported() {
        return OpenSslX509TrustManagerWrapper.isWrappingSupported();
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    @EnabledIf("isWrappingTrustManagerSupported")
    @Override
    public void testUsingX509TrustManagerVerifiesHostname(SSLEngineTestParam param) throws Exception {
        super.testUsingX509TrustManagerVerifiesHostname(param);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    @EnabledIf("isWrappingTrustManagerSupported")
    @Override
    public void testUsingX509TrustManagerVerifiesSNIHostname(SSLEngineTestParam param) throws Exception {
        super.testUsingX509TrustManagerVerifiesSNIHostname(param);
    }

    @MethodSource("newTestParams")
    @ParameterizedTest
    public void testHandshakeWithMultipleCredentials(SSLEngineTestParam param) throws Exception {
        assumeTrue(OpenSslCredential.isAvailable());

        // Create credentials
        OpenSslCredential rsaCredential = OpenSslCredentialBuilder
                .forX509(rsaCert.getKeyPair().getPrivate(), rsaCert.getCertificate())
                .build();

        OpenSslCredential ecdsaCredential = OpenSslCredentialBuilder
                .forX509(ecdsaCert.getKeyPair().getPrivate(), ecdsaCert.getCertificate())
                .build();

        try {
            // Server context with both credentials
            SslContext serverSslContext = wrapContext(param,
                    SslContextBuilder.forServer(rsaCert.getKeyPair().getPrivate(), rsaCert.getCertificate())
                            .sslProvider(SslProvider.OPENSSL_REFCNT)
                            .addCredentials(rsaCredential, ecdsaCredential)
                            .protocols(param.protocols())
                            .ciphers(param.ciphers())
                            .build());

            SslContext clientSslContext = wrapContext(param, SslContextBuilder.forClient()
                    .sslProvider(SslProvider.OPENSSL_REFCNT)
                    .trustManager(InsecureTrustManagerFactory.INSTANCE)
                    .protocols(param.protocols())
                    .ciphers(param.ciphers())
                    .build());

            SSLEngine clientEngine = wrapEngine(clientSslContext.newEngine(UnpooledByteBufAllocator.DEFAULT));
            SSLEngine serverEngine = wrapEngine(serverSslContext.newEngine(UnpooledByteBufAllocator.DEFAULT));

            try {
                // Perform handshake using base class helper
                handshake(param.type(), param.delegate(), clientEngine, serverEngine);

                // Verify handshake succeeded
                assertTrue(serverEngine.getSession().isValid());
            } finally {
                cleanupClientSslContext(clientSslContext);
                cleanupServerSslContext(serverSslContext);
                cleanupClientSslEngine(clientEngine);
                cleanupServerSslEngine(serverEngine);
            }
        } finally {
            ReferenceCountUtil.safeRelease(rsaCredential);
            ReferenceCountUtil.safeRelease(ecdsaCredential);
        }
    }

    @Test
    public void addCredentialRetainsAndShutdownReleases() throws Exception {
        assumeTrue(OpenSslCredential.isAvailable());

        OpenSslCredential credential = OpenSslCredentialBuilder
                .forX509(rsaCert.getKeyPair().getPrivate(), rsaCert.getCertificate())
                .build();

        SslContext serverContext = SslContextBuilder
                .forServer(rsaCert.getKeyPair().getPrivate(), rsaCert.getCertificate())
                .sslProvider(SslProvider.OPENSSL_REFCNT)
                .build();

        try {
            ReferenceCountedOpenSslEngine engine =
                    (ReferenceCountedOpenSslEngine) serverContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
            try {
                assertThat(credential.refCnt()).isEqualTo(1);
                engine.addCredential(credential);
                assertThat(credential.refCnt()).isEqualTo(2);
                engine.shutdown();
                assertThat(credential.refCnt()).isEqualTo(1);
            } finally {
                ReferenceCountUtil.release(engine);
            }
        } finally {
            ReferenceCountUtil.safeRelease(credential);
            ReferenceCountUtil.release(serverContext);
        }
    }

    @Test
    public void testServerSelectsAddedCredentialWithOpenSslProvider() throws Exception {
        assumeTrue(OpenSslCredential.isAvailable());

        // The base/legacy certificate is RSA; the ECDSA certificate is supplied ONLY via
        // addCredentials(). A client that offers only an ECDSA-auth cipher therefore forces the
        // server to select the added ECDSA credential. This must work for the default OPENSSL
        // provider (not just OPENSSL_REFCNT): newServerContextInternal must forward the credentials
        // to OpenSslServerContext, otherwise they are silently dropped and the handshake fails with
        // NO_SHARED_CIPHER.
        OpenSslCredential rsaCredential = OpenSslCredentialBuilder
                .forX509(rsaCert.getKeyPair().getPrivate(), rsaCert.getCertificate())
                .build();
        OpenSslCredential ecdsaCredential = OpenSslCredentialBuilder
                .forX509(ecdsaCert.getKeyPair().getPrivate(), ecdsaCert.getCertificate())
                .build();

        SslContext serverSslContext = null;
        SslContext clientSslContext = null;
        SSLEngine clientEngine = null;
        SSLEngine serverEngine = null;
        try {
            serverSslContext = SslContextBuilder
                    .forServer(rsaCert.getKeyPair().getPrivate(), rsaCert.getCertificate())
                    .sslProvider(SslProvider.OPENSSL)
                    .addCredentials(rsaCredential, ecdsaCredential)
                    .protocols("TLSv1.2")
                    .ciphers(Arrays.asList("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
                            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256"))
                    .build();

            clientSslContext = SslContextBuilder.forClient()
                    .sslProvider(SslProvider.OPENSSL)
                    .trustManager(InsecureTrustManagerFactory.INSTANCE)
                    .protocols("TLSv1.2")
                    .ciphers(Arrays.asList("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256"))
                    .build();

            clientEngine = clientSslContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
            serverEngine = serverSslContext.newEngine(UnpooledByteBufAllocator.DEFAULT);

            handshake(BufferType.Direct, false, clientEngine, serverEngine);

            X509Certificate served =
                    (X509Certificate) clientEngine.getSession().getPeerCertificates()[0];
            assertEquals("EC", served.getPublicKey().getAlgorithm());
        } finally {
            if (clientEngine != null) {
                cleanupClientSslEngine(clientEngine);
            }
            if (serverEngine != null) {
                cleanupServerSslEngine(serverEngine);
            }
            if (clientSslContext != null) {
                cleanupClientSslContext(clientSslContext);
            }
            if (serverSslContext != null) {
                cleanupServerSslContext(serverSslContext);
            }
            ReferenceCountUtil.safeRelease(rsaCredential);
            ReferenceCountUtil.safeRelease(ecdsaCredential);
        }
    }

    @Test
    public void testIsSelectedClientCredentialAfterTls13Handshake() throws Exception {
        assumeTrue(OpenSslCredential.isAvailable());
        assumeTrue(SslProvider.isTlsv13Supported(SslProvider.OPENSSL_REFCNT));

        OpenSslCredential clientCredential = OpenSslCredentialBuilder
                .forX509(ecdsaCert.getKeyPair().getPrivate(), ecdsaCert.getCertificate())
                .build();
        try {
            clientSslCtx = SslContextBuilder.forClient()
                    .sslProvider(SslProvider.OPENSSL_REFCNT)
                    .addCredentials(clientCredential)
                    .trustManager(InsecureTrustManagerFactory.INSTANCE)
                    .protocols(SslProtocols.TLS_v1_3)
                    .build();
            serverSslCtx = SslContextBuilder
                    .forServer(rsaCert.getKeyPair().getPrivate(), rsaCert.getCertificate())
                    .sslProvider(SslProvider.OPENSSL_REFCNT)
                    .clientAuth(ClientAuth.REQUIRE)
                    .trustManager(InsecureTrustManagerFactory.INSTANCE)
                    .protocols(SslProtocols.TLS_v1_3)
                    .build();

            ReferenceCountedOpenSslEngine clientEngine =
                    (ReferenceCountedOpenSslEngine) clientSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT);
            SSLEngine serverEngine = serverSslCtx.newEngine(UnpooledByteBufAllocator.DEFAULT);
            try {
                handshake(BufferType.Direct, false, clientEngine, serverEngine);

                assertThat(serverEngine.getSession().getPeerCertificates()[0])
                        .isEqualTo(ecdsaCert.getCertificate());
                assertThat(clientEngine.isSelectedCredential(clientCredential)).isTrue();
            } finally {
                cleanupClientSslEngine(clientEngine);
                cleanupServerSslEngine(serverEngine);
            }
        } finally {
            ReferenceCountUtil.safeRelease(clientCredential);
        }
    }

    @CsvSource({
            "TLSv1.2, false",
            "TLSv1.2, true",
            "TLSv1.3, false",
            "TLSv1.3, true"
    })
    @ParameterizedTest
    public void testIsSelectedCredentialAfterHandshake(String protocol, boolean addToEngine) throws Exception {
        assumeTrue(OpenSslCredential.isAvailable());
        boolean tls13 = "TLSv1.3".equals(protocol);
        assumeTrue(!tls13 || JRE.currentJre().version() >= JRE.JAVA_19.version());
        assumeTrue(!tls13 || SslProvider.isTlsv13Supported(SslProvider.OPENSSL));

        OpenSslCredential rsaCredential = OpenSslCredentialBuilder
                .forX509(rsaCert.getKeyPair().getPrivate(), rsaCert.getCertificate())
                .build();
        OpenSslCredential ecdsaCredential = OpenSslCredentialBuilder
                .forX509(ecdsaCert.getKeyPair().getPrivate(), ecdsaCert.getCertificate())
                .build();
        OpenSslCredential uninstalledCredential = OpenSslCredentialBuilder
                .forX509(rsaCert.getKeyPair().getPrivate(), rsaCert.getCertificate())
                .build();

        SslContext serverSslContext = null;
        SslContext clientSslContext = null;
        SSLEngine clientEngine = null;
        SSLEngine serverEngine = null;
        try {
            SslContextBuilder serverSslContextBuilder = SslContextBuilder
                    .forServer(rsaCert.getKeyPair().getPrivate(), rsaCert.getCertificate())
                    .sslProvider(SslProvider.OPENSSL)
                    .protocols(protocol);

            if (!addToEngine) {
                serverSslContextBuilder.addCredentials(rsaCredential, ecdsaCredential);
            }

            serverSslContext = serverSslContextBuilder.build();

            SslContextBuilder clientSslContextBuilder = SslContextBuilder.forClient()
                    .sslProvider(tls13 ? SslProvider.JDK : SslProvider.OPENSSL)
                    .trustManager(InsecureTrustManagerFactory.INSTANCE)
                    .protocols(protocol);

            if (!tls13) {
                clientSslContextBuilder.ciphers(Arrays.asList("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256"));
            }

            clientSslContext = clientSslContextBuilder.build();

            clientEngine = clientSslContext.newEngine(UnpooledByteBufAllocator.DEFAULT);

            if (tls13) {
                SSLParameters clientParameters = clientEngine.getSSLParameters();
                SSLParameters.class.getMethod("setSignatureSchemes", String[].class)
                        .invoke(clientParameters, (Object) new String[] {"ecdsa_secp256r1_sha256"});
                clientEngine.setSSLParameters(clientParameters);
            }

            serverEngine = serverSslContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
            ReferenceCountedOpenSslEngine openSslServerEngine = (ReferenceCountedOpenSslEngine) serverEngine;

            if (addToEngine) {
                openSslServerEngine.addCredential(rsaCredential);
                openSslServerEngine.addCredential(ecdsaCredential);
            }

            assertFalse(openSslServerEngine.isSelectedCredential(ecdsaCredential));
            assertFalse(openSslServerEngine.isSelectedCredential(uninstalledCredential));

            handshake(BufferType.Direct, false, clientEngine, serverEngine);

            X509Certificate served =
                    (X509Certificate) clientEngine.getSession().getPeerCertificates()[0];
            assertEquals("EC", served.getPublicKey().getAlgorithm());
            assertTrue(openSslServerEngine.isSelectedCredential(ecdsaCredential));
            assertFalse(openSslServerEngine.isSelectedCredential(rsaCredential));
            assertFalse(openSslServerEngine.isSelectedCredential(uninstalledCredential));
            openSslServerEngine.shutdown();
            assertFalse(openSslServerEngine.isSelectedCredential(ecdsaCredential));
        } finally {
            if (clientEngine != null) {
                cleanupClientSslEngine(clientEngine);
            }
            if (serverEngine != null) {
                cleanupServerSslEngine(serverEngine);
            }
            if (clientSslContext != null) {
                cleanupClientSslContext(clientSslContext);
            }
            if (serverSslContext != null) {
                cleanupServerSslContext(serverSslContext);
            }
            ReferenceCountUtil.safeRelease(rsaCredential);
            ReferenceCountUtil.safeRelease(ecdsaCredential);
            ReferenceCountUtil.safeRelease(uninstalledCredential);
        }
    }
}
