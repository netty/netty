/*
 * Copyright 2025 The Netty Project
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

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import io.netty.handler.ssl.util.SimpleKeyManagerFactory;
import io.netty.internal.tcnative.SSL;
import io.netty.internal.tcnative.SSLContext;
import io.netty.internal.tcnative.SSLPrivateKeyMethod;
import io.netty.pkitesting.CertificateBuilder;
import io.netty.pkitesting.X509Bundle;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import io.netty.util.internal.EmptyArrays;
import io.netty.util.internal.PlatformDependent;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.ManagerFactoryParameters;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.X509ExtendedKeyManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class PkiTestingTlsTest {

    static List<Arguments> classicalAlgorithms() {
        List<Arguments> args = new ArrayList<>();
        for (SslProvider provider : tlsv13Providers()) {
            List<CertificateBuilder.Algorithm> algs =  new ArrayList<>();
            algs.add(CertificateBuilder.Algorithm.rsa2048);
            algs.add(CertificateBuilder.Algorithm.ecp256);

            for (CertificateBuilder.Algorithm alg : algs) {
                args.add(Arguments.of(provider, alg));
            }
        }
        return args;
    }

    static List<SslProvider> tlsv13Providers() {
        List<SslProvider> providers = new ArrayList<>();
        if (SslProvider.isTlsv13Supported(SslProvider.JDK)) {
            providers.add(SslProvider.JDK);
        }
        if (OpenSsl.isAvailable() && OpenSsl.supportsKeyManagerFactory() && OpenSsl.isTlsv13Supported()) {
            providers.add(SslProvider.OPENSSL);
        }
        return providers;
    }

    static Stream<Arguments> interoperabilityParams() {
        Stream.Builder<Arguments> builder = Stream.builder();
        for (boolean enableOnClient : new boolean[] {true, false}) {
            for (String[] protocols : new String[][] {{"TLSv1.2"}, {"TLSv1.3"}, {"TLSv1.3", "TLSv1.2"}}) {
                builder.add(Arguments.of(enableOnClient, protocols));
            }
        }
        return builder.build();
    }

    /**
     * A TLS connection with just classical algorithms.
     */
    @ParameterizedTest
    @MethodSource("classicalAlgorithms")
    public void connectWithClassicalAlgorithms(SslProvider provider, CertificateBuilder.Algorithm algorithm)
            throws Exception {
        X509Bundle cert = new CertificateBuilder()
                .algorithm(algorithm)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();

        final SslContext serverContext = SslContextBuilder.forServer(cert.toKeyManagerFactory())
                .sslProvider(provider)
                .build();

        final SslContext clientContext = SslContextBuilder.forClient()
                .trustManager(cert.toTrustManagerFactory())
                .sslProvider(provider)
                .serverName(new SNIHostName("localhost"))
                .protocols("TLSv1.3")
                .build();

        testTlsConnection(serverContext, clientContext, null);
    }

    static List<SslProvider> ed25519Providers() {
        List<SslProvider> providers = tlsv13Providers();
        if (!OpenSsl.isBoringSSL()) {
            // The OPENSSL provider doesn't include `ed25519` in its peer signature algorithms
            // https://github.com/netty/netty-tcnative/pull/1019
            providers.remove(SslProvider.OPENSSL);
        }
        return providers;
    }

    static List<Arguments> ed25519Params() {
        List<Arguments> args = new ArrayList<>();
        for (SslProvider provider : ed25519Providers()) {
            for (boolean useKeyManagerFactory : new boolean[] {true, false}) {
                args.add(Arguments.of(provider, useKeyManagerFactory));
            }
        }
        return args;
    }

    @EnabledForJreRange(min = JRE.JAVA_15)
    @ParameterizedTest
    @MethodSource("ed25519Params")
    public void connectWithEd25519(SslProvider provider, boolean useKeyManagerFactory)
            throws Exception {
        X509Bundle cert = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.ed25519)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();

        SslContextBuilder serverBuilder = useKeyManagerFactory ?
                SslContextBuilder.forServer(cert.toKeyManagerFactory()) :
                SslContextBuilder.forServer(cert.getKeyPair().getPrivate(), cert.getCertificate());
        final SslContext serverContext = serverBuilder
                .sslProvider(provider)
                .build();

        final SslContext clientContext = SslContextBuilder.forClient()
                .trustManager(cert.toTrustManagerFactory())
                .sslProvider(SslProvider.JDK)
                .serverName(new SNIHostName("localhost"))
                .protocols("TLSv1.3")
                .build();

        SSLSession session = testTlsConnection(serverContext, clientContext, null, null);
        assertThat(session.getPeerCertificates()[0]).isEqualTo(cert.getCertificate());
    }

    static List<Arguments> ed25519AndRsaParams() {
        List<Arguments> args = new ArrayList<>();
        for (SslProvider provider : ed25519Providers()) {
            // The JDK client's default signature schemes list ECDSA first, then Ed25519, then RSA.
            args.add(Arguments.of(provider, null, "Ed25519"));
            args.add(Arguments.of(provider, new String[] {"rsa_pss_rsae_sha256"}, "RSA"));
            args.add(Arguments.of(provider, new String[] {"rsa_pss_rsae_sha256", "ed25519"}, "RSA"));
            args.add(Arguments.of(provider, new String[] {"ed25519", "rsa_pss_rsae_sha256"}, "Ed25519"));
        }
        return args;
    }

    /**
     * Requires Java 19 for {@code SSLParameters#setSignatureSchemes(String[])}.
     */
    @EnabledForJreRange(min = JRE.JAVA_19)
    @ParameterizedTest
    @MethodSource("ed25519AndRsaParams")
    public void connectWithEd25519AndRsa(SslProvider provider, String[] clientSignatureSchemes,
                                         String expectedAlgorithm) throws Exception {
        X509Bundle ed25519 = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.ed25519)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();
        X509Bundle rsa = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();

        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("ed25519", ed25519.getKeyPair().getPrivate(), EmptyArrays.EMPTY_CHARS,
                ed25519.getCertificatePath());
        keyStore.setKeyEntry("rsa", rsa.getKeyPair().getPrivate(), EmptyArrays.EMPTY_CHARS,
                rsa.getCertificatePath());
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, EmptyArrays.EMPTY_CHARS);

        final SslContext serverContext = SslContextBuilder.forServer(kmf)
                .sslProvider(provider)
                .build();

        final SslContext clientContext = SslContextBuilder.forClient()
                .trustManager(ed25519.getCertificate(), rsa.getCertificate())
                .sslProvider(SslProvider.JDK)
                .serverName(new SNIHostName("localhost"))
                .protocols("TLSv1.3")
                .build();

        SSLSession session = testTlsConnection(serverContext, clientContext, null, clientSignatureSchemes);
        X509Bundle expected = "RSA".equals(expectedAlgorithm) ? rsa : ed25519;
        assertThat(session.getPeerCertificates()[0]).isEqualTo(expected.getCertificate());
    }

    /**
     * Requires Java 19 for {@code SSLParameters#setSignatureSchemes(String[])}.
     */
    @EnabledForJreRange(min = JRE.JAVA_19)
    @ParameterizedTest
    @MethodSource("tlsv13Providers")
    public void connectWithEd25519FailsWithoutCommonSignatureAlgorithm(SslProvider provider) throws Exception {
        X509Bundle cert = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.ed25519)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();

        final SslContext serverContext = SslContextBuilder.forServer(cert.toKeyManagerFactory())
                .sslProvider(provider)
                .build();

        final SslContext clientContext = SslContextBuilder.forClient()
                .trustManager(cert.toTrustManagerFactory())
                .sslProvider(SslProvider.JDK)
                .serverName(new SNIHostName("localhost"))
                .protocols("TLSv1.3")
                .build();

        assertThrows(SSLException.class, () -> testTlsConnection(
                serverContext, clientContext, null, new String[] {"ecdsa_secp256r1_sha256"}));
    }

    static boolean isMlDsaVerifyAlgorithmPrefsAvailable() {
        if (PlatformDependent.javaVersion() < 24 || !OpenSsl.isBoringSSL() || !OpenSsl.isTlsv13Supported()) {
            return false;
        }
        try {
            long ctx = SSLContext.make(SSL.SSL_PROTOCOL_ALL, SSL.SSL_MODE_CLIENT);
            try {
                long ssl = SSL.newSSL(ctx, false);
                try {
                    return SSL.setVerifyAlgorithmPrefs(ssl, new int[] {0x0905});
                } finally {
                    SSL.clearError();
                    SSL.freeSSL(ssl);
                }
            } finally {
                SSLContext.free(ctx);
            }
        } catch (Throwable ignore) {
            // The native library or the tcnative classes are too old.
            return false;
        }
    }

    /**
     * BoringSSL only accepts the ECDSA and RSA keys of its peer by default, so a server with an ML-DSA key has to be
     * allowed with {@code SSLParameters#setSignatureSchemes(String[])}. Requires Java 19 for that method.
     */
    @EnabledForJreRange(min = JRE.JAVA_24)
    @EnabledIf("isMlDsaVerifyAlgorithmPrefsAvailable")
    @ParameterizedTest
    @ValueSource(strings = { "mldsa44", "mldsa65", "mldsa87" })
    void connectToServerWithMlDsaKey(String scheme) throws Exception {
        CertificateBuilder.Algorithm algorithm = CertificateBuilder.Algorithm.valueOf(
                "mlDsa" + scheme.substring("mldsa".length()));
        X509Bundle cert = new CertificateBuilder()
                .algorithm(algorithm)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();

        // testTlsConnection releases the contexts, so each connection needs its own.
        // The client rejects the server by default ...
        assertThrows(SSLException.class, () -> testTlsConnection(
                mlDsaServerContext(cert), mlDsaClientContext(cert), null, null));
        // ... and accepts it once the signature scheme is listed.
        SSLSession session = testTlsConnection(mlDsaServerContext(cert), mlDsaClientContext(cert), null,
                new String[] {scheme, "ecdsa_secp256r1_sha256"});
        assertThat(session.getPeerCertificates()[0]).isEqualTo(cert.getCertificate());
    }

    private static SslContext mlDsaServerContext(X509Bundle cert) throws Exception {
        // The server asks its key manager for an EC or RSA key, so one that only matches those can't serve an
        // ML-DSA key. This one returns its single key for every key type.
        final X509ExtendedKeyManager keyManager = new X509ExtendedKeyManager() {
            @Override
            public String[] getClientAliases(String keyType, Principal[] issuers) {
                return null;
            }

            @Override
            public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
                return null;
            }

            @Override
            public String[] getServerAliases(String keyType, Principal[] issuers) {
                return new String[] {"server"};
            }

            @Override
            public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                return "server";
            }

            @Override
            public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
                return "server";
            }

            @Override
            public X509Certificate[] getCertificateChain(String alias) {
                return cert.getCertificatePath();
            }

            @Override
            public PrivateKey getPrivateKey(String alias) {
                return cert.getKeyPair().getPrivate();
            }
        };
        return SslContextBuilder.forServer(new SimpleKeyManagerFactory() {
                    @Override
                    protected void engineInit(KeyStore keyStore, char[] var2) {
                    }

                    @Override
                    protected void engineInit(ManagerFactoryParameters managerFactoryParameters) {
                    }

                    @Override
                    protected KeyManager[] engineGetKeyManagers() {
                        return new KeyManager[] {keyManager};
                    }
                })
                .sslProvider(SslProvider.OPENSSL)
                .protocols("TLSv1.3")
                .build();
    }

    private static SslContext mlDsaClientContext(X509Bundle cert) throws Exception {
        return SslContextBuilder.forClient()
                .trustManager(cert.toTrustManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .serverName(new SNIHostName("localhost"))
                .protocols("TLSv1.3")
                .build();
    }

    @EnabledForJreRange(min = JRE.JAVA_19)
    @EnabledIf("isBoringSSLAvailable")
    @Test
    void invalidSignatureSchemesAreRejected() throws Exception {
        X509Bundle cert = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.ecp256)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();
        SslContext clientContext = SslContextBuilder.forClient()
                .trustManager(cert.toTrustManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .protocols("TLSv1.3")
                .build();
        SSLEngine engine = clientContext.newEngine(UnpooledByteBufAllocator.DEFAULT);
        try {
            SSLParameters parameters = engine.getSSLParameters();
            for (String[] schemes : new String[][] {
                    {}, {"unknown"}, {"ed25519", "ed25519"}}) {
                setSignatureSchemes(parameters, schemes);
                assertThrows(IllegalArgumentException.class, () -> engine.setSSLParameters(parameters));
            }
            // The engine is still usable after a rejected call.
            setSignatureSchemes(parameters, new String[] {"ecdsa_secp256r1_sha256", "rsa_pss_rsae_sha256"});
            engine.setSSLParameters(parameters);
            assertThat(OpenSslParametersUtil.getSignatureSchemes(engine.getSSLParameters()))
                    .containsExactly("ecdsa_secp256r1_sha256", "rsa_pss_rsae_sha256");
        } finally {
            ReferenceCountUtil.release(engine);
        }
    }

    /**
     * The OPENSSL provider should report Ed25519 in the peer's supported signature algorithms when the client
     * offers it, so key managers can see what the client actually supports.
     */
    @EnabledForJreRange(min = JRE.JAVA_15)
    @EnabledIf("isBoringSSLAvailable")
    @Test
    public void peerSupportedSignatureAlgorithmsContainEd25519() throws Exception {
        X509Bundle cert = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.ecp256)
            .setIsCertificateAuthority(true)
            .subject("CN=localhost")
            .buildSelfSigned();

        final X509ExtendedKeyManager delegate =
            (X509ExtendedKeyManager) cert.toKeyManagerFactory().getKeyManagers()[0];
        final AtomicReference<String[]> peerAlgorithms = new AtomicReference<>();
        X509ExtendedKeyManager keyManager = new X509ExtendedKeyManager() {
            @Override
            public String[] getClientAliases(String keyType, Principal[] issuers) {
                return delegate.getClientAliases(keyType, issuers);
            }

            @Override
            public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
                return delegate.chooseClientAlias(keyType, issuers, socket);
            }

            @Override
            public String[] getServerAliases(String keyType, Principal[] issuers) {
                return delegate.getServerAliases(keyType, issuers);
            }

            @Override
            public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
                return delegate.chooseServerAlias(keyType, issuers, socket);
            }

            @Override
            public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
                peerAlgorithms.set(((ExtendedSSLSession) engine.getHandshakeSession())
                    .getPeerSupportedSignatureAlgorithms());
                return delegate.chooseEngineServerAlias(keyType, issuers, engine);
            }

            @Override
            public X509Certificate[] getCertificateChain(String alias) {
                return delegate.getCertificateChain(alias);
            }

            @Override
            public PrivateKey getPrivateKey(String alias) {
                return delegate.getPrivateKey(alias);
            }
        };

        final SslContext serverContext = SslContextBuilder.forServer(keyManager)
            .sslProvider(SslProvider.OPENSSL)
            .protocols("TLSv1.3")
            .build();

        // The JDK client offers ed25519 in its signature_algorithms extension by default.
        final SslContext clientContext = SslContextBuilder.forClient()
            .trustManager(cert.toTrustManagerFactory())
            .sslProvider(SslProvider.JDK)
            .serverName(new SNIHostName("localhost"))
            .protocols("TLSv1.3")
            .build();

        testTlsConnection(serverContext, clientContext, null);
        assertThat(peerAlgorithms.get()).contains("Ed25519");
    }

    static List<Arguments> caSignatureAlgorithms() {
        List<CertificateBuilder.Algorithm> algorithms = new ArrayList<>();
        algorithms.add(CertificateBuilder.Algorithm.ed25519);
        algorithms.add(CertificateBuilder.Algorithm.ed448);
        // The JDK can verify ML-DSA signatures since Java 24. OpenSSL before 3.5 can't load certificates they sign.
        if (PlatformDependent.javaVersion() >= 24 &&
                (OpenSsl.isBoringSSL() || OpenSsl.isAWSLC() || OpenSsl.version() >= 0x30500000L)) {
            algorithms.add(CertificateBuilder.Algorithm.mlDsa44);
            algorithms.add(CertificateBuilder.Algorithm.mlDsa65);
            algorithms.add(CertificateBuilder.Algorithm.mlDsa87);
        }
        List<String> protocols = new ArrayList<>();
        protocols.add("TLSv1.2");
        if (OpenSsl.isTlsv13Supported()) {
            protocols.add("TLSv1.3");
        }
        List<Arguments> args = new ArrayList<>();
        for (CertificateBuilder.Algorithm algorithm : algorithms) {
            for (String protocol : protocols) {
                args.add(Arguments.of(algorithm, protocol));
            }
        }
        return args;
    }

    /**
     * The OPENSSL provider passes its session to the JDK trust manager, which only trusts a certificate chain that is
     * signed with the session's local supported signature algorithms. Certificates with a classical key that are
     * signed by an Ed25519 or ML-DSA CA must be trusted on both sides of a mutually authenticated connection.
     * <p>
     * On JDK 26+ with BoringSSL this relies on {@code -Djdk.tls.SunX509KeyManager.certChecking=false}, which the
     * java26/java27 profiles set: BoringSSL doesn't advertise Ed25519 or ML-DSA, so SunX509 would drop the alias.
     */
    @EnabledForJreRange(min = JRE.JAVA_15)
    @EnabledIf("isOpenSslAvailable")
    @ParameterizedTest
    @MethodSource("caSignatureAlgorithms")
    void trustCertificatesSignedByCa(CertificateBuilder.Algorithm caAlgorithm, String protocol) throws Exception {
        X509Bundle ca = new CertificateBuilder()
                .algorithm(caAlgorithm)
                .setIsCertificateAuthority(true)
                .subject("CN=ca")
                .buildSelfSigned();
        X509Bundle cert = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.ecp256)
                .subject("CN=localhost")
                .buildIssuedBy(ca);

        final SslContext serverContext = SslContextBuilder.forServer(cert.toKeyManagerFactory())
                .trustManager(ca.toTrustManagerFactory())
                .clientAuth(ClientAuth.REQUIRE)
                .sslProvider(SslProvider.OPENSSL)
                .protocols(protocol)
                .build();
        final SslContext clientContext = SslContextBuilder.forClient()
                .keyManager(cert.toKeyManagerFactory())
                .trustManager(ca.toTrustManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .serverName(new SNIHostName("localhost"))
                .protocols(protocol)
                .build();

        SSLSession session = testTlsConnection(serverContext, clientContext, null);
        assertThat(session.getPeerCertificates()[0]).isEqualTo(cert.getCertificate());
    }

    static boolean isOpenSslAvailable() {
        return OpenSsl.isAvailable() && OpenSsl.supportsKeyManagerFactory();
    }

    /**
     * ML-DSA requires Java 24+ and a native library whose BoringSSL supports ML-DSA in TLS. netty-tcnative exposes
     * the ML-DSA signature algorithm constants.
     */
    static boolean isMlDsaAvailable() {
        if (!isBoringSSLAvailable() || !OpenSsl.supportsKeyManagerFactory()) {
            return false;
        }
        try {
            SSLPrivateKeyMethod.class.getField("SSL_SIGN_ML_DSA_65");
            KeyPairGenerator.getInstance("ML-DSA");
            return true;
        } catch (ReflectiveOperationException | GeneralSecurityException e) {
            return false;
        }
    }

    private static X509Bundle selfSigned(CertificateBuilder.Algorithm algorithm) throws Exception {
        return new CertificateBuilder()
                .algorithm(algorithm)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();
    }

    private static KeyManagerFactory keyManagerFactory(X509Bundle... bundles) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        for (int i = 0; i < bundles.length; i++) {
            keyStore.setKeyEntry("key" + i, bundles[i].getKeyPair().getPrivate(), EmptyArrays.EMPTY_CHARS,
                    bundles[i].getCertificatePath());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keyStore, EmptyArrays.EMPTY_CHARS);
        return kmf;
    }

    /**
     * The JDK's TLS implementation doesn't support ML-DSA until Java 28, so use BouncyCastle's provider for the client.
     * BouncyCastle doesn't offer ML-DSA by default, so clients must set their signature schemes.
     */
    private static SslContext mlDsaCapableClientContext(X509Certificate... trustedCertificates) throws Exception {
        return SslContextBuilder.forClient()
                .trustManager(trustedCertificates)
                .sslProvider(SslProvider.JDK)
                .sslContextProvider(new BouncyCastleJsseProvider(new BouncyCastleProvider()))
                .serverName(new SNIHostName("localhost"))
                .protocols("TLSv1.3")
                .build();
    }

    @EnabledIf("isMlDsaAvailable")
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void connectWithMlDsa(boolean useKeyManagerFactory) throws Exception {
        X509Bundle cert = selfSigned(CertificateBuilder.Algorithm.mlDsa65);

        SslContextBuilder serverBuilder = useKeyManagerFactory ?
                SslContextBuilder.forServer(cert.toKeyManagerFactory()) :
                SslContextBuilder.forServer(cert.getKeyPair().getPrivate(), cert.getCertificate());
        final SslContext serverContext = serverBuilder
                .sslProvider(SslProvider.OPENSSL)
                .build();

        SSLSession session = testTlsConnection(serverContext, mlDsaCapableClientContext(cert.getCertificate()),
                null, new String[] {"mldsa65"});
        assertThat(session.getPeerCertificates()[0]).isEqualTo(cert.getCertificate());
    }

    static List<Arguments> mlDsaAndEcdsaParams() {
        List<Arguments> args = new ArrayList<>();
        args.add(Arguments.of(new String[] {"mldsa65", "ecdsa_secp384r1_sha384"}, "ML-DSA"));
        args.add(Arguments.of(new String[] {"ecdsa_secp384r1_sha384", "mldsa65"}, "EC"));
        args.add(Arguments.of(new String[] {"ecdsa_secp384r1_sha384"}, "EC"));
        // The server only has an ML-DSA-65 key, so it can't use it for a client that only offers ML-DSA-87
        args.add(Arguments.of(new String[] {"mldsa87", "ecdsa_secp384r1_sha384"}, "EC"));
        return args;
    }

    @EnabledIf("isMlDsaAvailable")
    @ParameterizedTest
    @MethodSource("mlDsaAndEcdsaParams")
    public void connectWithMlDsaAndEcdsa(String[] clientSignatureSchemes, String expectedAlgorithm)
        throws Exception {
        X509Bundle mlDsa = selfSigned(CertificateBuilder.Algorithm.mlDsa65);
        X509Bundle ecdsa = selfSigned(CertificateBuilder.Algorithm.ecp384);

        final SslContext serverContext = SslContextBuilder.forServer(keyManagerFactory(mlDsa, ecdsa))
            .sslProvider(SslProvider.OPENSSL)
            .build();

        SSLSession session = testTlsConnection(serverContext,
            mlDsaCapableClientContext(mlDsa.getCertificate(), ecdsa.getCertificate()),
            null, clientSignatureSchemes);
        X509Bundle expected = "ML-DSA".equals(expectedAlgorithm) ? mlDsa : ecdsa;
        assertThat(session.getPeerCertificates()[0]).isEqualTo(expected.getCertificate());
    }

    @EnabledIf("isMlDsaAvailable")
    @Test
    public void connectWithMlDsaFailsWithoutMatchingParameterSet() throws Exception {
        X509Bundle cert = selfSigned(CertificateBuilder.Algorithm.mlDsa87);

        final SslContext serverContext = SslContextBuilder.forServer(cert.toKeyManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .build();

        assertThrows(SSLException.class, () -> testTlsConnection(serverContext,
                mlDsaCapableClientContext(cert.getCertificate()), null, new String[] {"mldsa65"}));
    }

    static boolean isBoringSSLAvailable() {
        return OpenSsl.isBoringSSL() && OpenSsl.isTlsv13Supported();
    }

    static boolean isX25519MLKEM768Available() {
        return OpenSslTest.supportsX25519MLKEM768() && OpenSsl.isTlsv13Supported();
    }

    /**
     * A TLS connection using the X25519MLKEM768 hybrid classical-and-quantum-safe key exchange.
     * This protects the ephemeral TLS session key from harvest-now-decrypt-later attacks.
     * <p>
     * The ephemeral session key is used for the symmetric encryption algorithm.
     * To make that quantum safe, we just need to double the bit-width, from AES-128 to AES-256.
     */
    @EnabledIf("isX25519MLKEM768Available")
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void connectWithX25519MLKEM768(boolean configureViaParameter) throws Exception {
        // SSLParameters.setNamedGroups only exists since Java 20.
        assumeTrue(!configureViaParameter || PlatformDependent.javaVersion() >= 20);
        X509Bundle cert = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.ecp256)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();

        String[] groups = new String[]{"X25519MLKEM768"};
        SslContextBuilder serverBuilder = SslContextBuilder.forServer(cert.toKeyManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .protocols("TLSv1.3");

        if (!configureViaParameter) {
            serverBuilder.option(OpenSslContextOption.GROUPS, groups.clone());
        }
        final SslContext serverContext = serverBuilder.build();

        SslContextBuilder clientBuilder = SslContextBuilder.forClient()
                .trustManager(cert.toTrustManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .serverName(new SNIHostName("localhost"))
                .protocols("TLSv1.3");

        if (!configureViaParameter) {
            clientBuilder.option(OpenSslContextOption.GROUPS, groups.clone());
        }
        final SslContext clientContext = clientBuilder
                .build();

        SSLSession session = testTlsConnection(
                serverContext, clientContext, configureViaParameter ? groups.clone() : null);
        assertNamedGroup(session, "X25519MLKEM768");
    }

    /**
     * It is possible to enable the X25519MLKEM768 hybrid classical-and-quantum-safe key exchange in an interoperable
     * manner.
     * This way, we can allow the classical algorithms to be used as fallback if the peer doesn't support the hybrid
     * quantum safe key exchange.
     * This allows us to gradually introduce quantum safety into complex systems, without forcing all clients and
     * servers to upgrade at the same time.
     */
    @EnabledIf("isX25519MLKEM768Available")
    @ParameterizedTest
    @MethodSource("interoperabilityParams")
    void x25519MLKEM768Interoperability(boolean enabledOnClient, String[] protocols) throws Exception {
        X509Bundle cert = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.ecp256)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();

        String[] classicalGroups = new String[] {
                "x25519",
                "secp256r1",
                "secp384r1",
                "secp521r1",
        };

        String[] interoperableGroups = new String[] {
                "X25519MLKEM768",
                "x25519",
                "secp256r1",
                "secp384r1",
                "secp521r1",
        };

        SslContextBuilder serverBuilder = SslContextBuilder.forServer(cert.toKeyManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .protocols(protocols);
        SslContextBuilder clientBuilder = SslContextBuilder.forClient()
                .trustManager(cert.toTrustManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .serverName(new SNIHostName("localhost"))
                .protocols(protocols);

        if (enabledOnClient) {
            clientBuilder.option(OpenSslContextOption.GROUPS, interoperableGroups);
            serverBuilder.option(OpenSslContextOption.GROUPS, classicalGroups);
        } else {
            clientBuilder.option(OpenSslContextOption.GROUPS, classicalGroups);
            serverBuilder.option(OpenSslContextOption.GROUPS, interoperableGroups);
        }

        // The classical peer restricts the groups, so the first common one is used.
        assertNamedGroup(testTlsConnection(serverBuilder.build(), clientBuilder.build(), null), "X25519");
    }

    /**
     * A client with the default groups must not need a HelloRetryRequest (an extra round trip) to connect to a
     * server that doesn't support X25519MLKEM768, so it has to send a classical key share as well. This must still be
     * the case when the {@link SSLParameters} of the engine are read and set again to change something else.
     */
    @EnabledIf("isX25519MLKEM768Available")
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void defaultClientSendsClassicalKeyShare(boolean resetParameters) throws Exception {
        assumeTrue(OpenSslTest.usesDefaultNamedGroups());
        X509Bundle cert = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.ecp256)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();

        SslContext serverContext = SslContextBuilder.forServer(cert.toKeyManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .protocols("TLSv1.3")
                .option(OpenSslContextOption.GROUPS, new String[] { "x25519", "secp256r1" })
                .build();
        SslContext clientContext = SslContextBuilder.forClient()
                .trustManager(cert.toTrustManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .serverName(new SNIHostName("localhost"))
                .protocols("TLSv1.3")
                .build();
        SslContext delegatingClientContext = clientContext;
        if (resetParameters) {
            delegatingClientContext = new DelegatingSslContext(clientContext) {
                @Override
                protected void initEngine(SSLEngine engine) {
                    // For example to change the endpoint identification algorithm or SNI.
                    engine.setSSLParameters(engine.getSSLParameters());
                }
            };
        }

        ClientHelloCounter counter = new ClientHelloCounter();
        SSLSession session;
        try {
            session = testTlsConnection(serverContext, delegatingClientContext, null, null, counter);
        } finally {
            if (delegatingClientContext != clientContext) {
                // DelegatingSslContext is not reference counted, so testTlsConnection can't release the client
                // context.
                ReferenceCountUtil.release(clientContext);
            }
        }
        assertNamedGroup(session, "X25519");
        assertEquals(1, counter.clientHellos, "number of ClientHello messages");
    }

    private static void assertNamedGroup(SSLSession session, String expected) {
        assertThat(session).isInstanceOf(OpenSslSession.class);
        assertThat(((OpenSslSession) session).getNamedGroup()).isEqualTo(expected);
    }

    /**
     * Counts the TLS handshake records that start with a ClientHello.
     */
    private static final class ClientHelloCounter extends ChannelInboundHandlerAdapter {
        private final ByteBuf cumulation = Unpooled.buffer();
        int clientHellos;

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            ByteBuf buf = (ByteBuf) msg;
            cumulation.writeBytes(buf, buf.readerIndex(), buf.readableBytes());
            while (cumulation.readableBytes() >= 6) {
                int length = cumulation.getUnsignedShort(cumulation.readerIndex() + 3);
                if (cumulation.readableBytes() < 5 + length) {
                    break;
                }
                // Content type handshake (22), handshake type client_hello (1).
                if (cumulation.getUnsignedByte(cumulation.readerIndex()) == 22 &&
                        cumulation.getUnsignedByte(cumulation.readerIndex() + 5) == 1) {
                    clientHellos++;
                }
                cumulation.skipBytes(5 + length);
            }
            cumulation.discardReadBytes();
            ctx.fireChannelRead(msg);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext ctx) {
            cumulation.release();
        }
    }

    /**
     * With the default configuration, the hybrid X25519MLKEM768 key exchange is negotiated wherever the native library
     * supports it.
     */
    @EnabledIf("isX25519MLKEM768Available")
    @Test
    void x25519MLKEM768NegotiatedByDefault() throws Exception {
        assumeTrue(OpenSslTest.usesDefaultNamedGroups());
        X509Bundle cert = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.ecp256)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();

        SslContext serverContext = SslContextBuilder.forServer(cert.toKeyManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .protocols("TLSv1.3")
                .build();
        SslContext clientContext = SslContextBuilder.forClient()
                .trustManager(cert.toTrustManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .serverName(new SNIHostName("localhost"))
                .protocols("TLSv1.3")
                .build();

        assertNamedGroup(testTlsConnection(serverContext, clientContext, null, null), "X25519MLKEM768");
    }

    private SSLSession testTlsConnection(SslContext serverContext, SslContext clientContext, String[] groups)
            throws Exception {
        return testTlsConnection(serverContext, clientContext, groups, null);
    }

    private SSLSession testTlsConnection(SslContext serverContext, SslContext clientContext, String[] groups,
                                         String[] clientSignatureSchemes) throws Exception {
        return testTlsConnection(serverContext, clientContext, groups, clientSignatureSchemes, null);
    }

    /**
     * @param clientSignatureSchemes sets the preferred client signature schemes. Requires JRE 19+
     * @return the client's session.
     */
    private SSLSession testTlsConnection(SslContext serverContext, SslContext clientContext, String[] groups,
                                         String[] clientSignatureSchemes, ChannelHandler serverRawHandler)
            throws Exception {
        MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
        LocalAddress serverAddress = new LocalAddress(getClass());

        Channel serverChannel = null;
        Channel clientChannel = null;
        final AtomicReference<Future<Channel>> serverHandshake = new AtomicReference<>();
        try {
            serverChannel = new ServerBootstrap()
                    .channel(LocalServerChannel.class)
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) throws Exception {
                            SslHandler handler = serverContext.newHandler(ch.alloc());
                            serverHandshake.set(handler.handshakeFuture());
                            if (groups != null) {
                                SSLParameters parameters = handler.engine().getSSLParameters();
                                OpenSslParametersUtil.setNamesGroups(parameters, groups);
                                handler.engine().setSSLParameters(parameters);
                            }
                            if (serverRawHandler != null) {
                                ch.pipeline().addLast(serverRawHandler);
                            }
                            ch.pipeline().addLast(handler);
                        }
                    })
                    .group(group)
                    .bind(serverAddress).sync().channel();

            Promise<SSLSession> promise = group.next().newPromise();

            clientChannel = new Bootstrap()
                    .channel(LocalChannel.class)
                    .group(group)
                    .handler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) throws Exception {
                            SslHandler handler = clientContext.newHandler(ch.alloc(), "localhost", 0);
                            if (groups != null) {
                                SSLParameters parameters = handler.engine().getSSLParameters();
                                OpenSslParametersUtil.setNamesGroups(parameters, groups);
                                handler.engine().setSSLParameters(parameters);
                            }
                            if (clientSignatureSchemes != null) {
                                SSLParameters parameters = handler.engine().getSSLParameters();
                                setSignatureSchemes(parameters, clientSignatureSchemes);
                                handler.engine().setSSLParameters(parameters);
                            }
                            ch.pipeline()
                                    .addLast(handler)
                                    .addLast(new ChannelInboundHandlerAdapter() {
                                        @Override
                                        public void userEventTriggered(ChannelHandlerContext ctx, Object evt)
                                                throws Exception {
                                            if (evt instanceof SslHandshakeCompletionEvent) {
                                                SslHandshakeCompletionEvent shce = (SslHandshakeCompletionEvent) evt;
                                                if (shce.isSuccess()) {
                                                    SSLSession session = handler.engine().getSession();
                                                    if (session instanceof OpenSslSession) {
                                                        String namedGroup = ((OpenSslSession) handler.engine()
                                                                .getSession()).getNamedGroup();
                                                        assertThat(OpenSsl.NAMED_GROUPS).contains(namedGroup);
                                                    }
                                                    promise.setSuccess(session);
                                                } else {
                                                    promise.setFailure(shce.cause());
                                                }
                                                return;
                                            }
                                            super.userEventTriggered(ctx, evt);
                                        }

                                        @Override
                                        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                            if (!promise.tryFailure(cause)) {
                                                ctx.fireExceptionCaught(cause);
                                            }
                                        }
                                    });
                        }
                    })
                    .connect(serverAddress)
                    .sync()
                    .channel();

            SSLSession session = promise.sync().getNow();
            // In TLSv1.3 the client completes before the server has validated the client's certificate.
            serverHandshake.get().sync();
            return session;
        } finally {
            if (clientChannel != null) {
                clientChannel.close();
            }
            if (serverChannel != null) {
                serverChannel.close();
            }
            if (clientChannel != null) {
                clientChannel.closeFuture().sync();
            }
            if (serverChannel != null) {
                serverChannel.closeFuture().sync();
            }
            group.shutdownGracefully(10, 1000, TimeUnit.MILLISECONDS)
                    .syncUninterruptibly();
            // Release contexts created for this test to avoid leak failures with OPENSSL_REFCNT.
            ReferenceCountUtil.release(clientContext);
            ReferenceCountUtil.release(serverContext);
        }
    }

    /**
     * Uses reflection to invoke the Java 19+ {@code SSLParameters#setSignatureSchemes(String[])}
     */
    private static void setSignatureSchemes(SSLParameters parameters, String[] signatureSchemes) throws Exception {
        SSLParameters.class.getMethod("setSignatureSchemes", String[].class)
                .invoke(parameters, (Object) signatureSchemes);
    }
}
