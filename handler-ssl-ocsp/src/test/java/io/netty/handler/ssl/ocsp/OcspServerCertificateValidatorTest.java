/*
 * Copyright 2022 The Netty Project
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
package io.netty.handler.ssl.ocsp;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;
import io.netty.handler.ssl.ocsp.OcspTestUtil.CertAndKey;
import io.netty.handler.ssl.ocsp.OcspTestUtil.ResponderMode;
import io.netty.resolver.dns.DnsNameResolver;
import io.netty.util.NetUtil;
import io.netty.util.ReferenceCountUtil;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder;
import org.bouncycastle.cert.ocsp.OCSPException;
import org.bouncycastle.cert.ocsp.OCSPReq;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.netty.handler.ssl.ocsp.OcspServerCertificateValidator.createDefaultResolver;
import static io.netty.handler.ssl.ocsp.OcspTestUtil.buildCertificate;
import static io.netty.handler.ssl.ocsp.OcspTestUtil.ocspUrlExtension;
import static io.netty.handler.ssl.ocsp.OcspTestUtil.startOcspResponder;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OcspServerCertificateValidatorTest {

    // Same as the default of OcspServerCertificateValidator.
    private static final long DEFAULT_QUERY_TIMEOUT_MILLIS = 10000;

    @Test
    void defaultResolverUsesSecondFactorDefences() {
        DnsNameResolver resolver = OcspServerCertificateValidator.createDefaultResolver(IoTransport.DEFAULT);
        try {
            assertTrue(resolver.isCaseRandomizationEnabled());
            assertTrue(resolver.isDnsCookiesEnabled());
        } finally {
            resolver.close();
        }
    }

    /**
     * Full round trip against a local TLS server whose certificate points at a local OCSP responder: a good
     * response must result in a {@link OcspResponse.Status#VALID} verdict.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void connectUsingHttpAndValidateCertificateUsingOcspTest() throws Exception {
        Outcome outcome = validateCertificate(new Scenario());

        assertNull(outcome.failure.get());
        assertEquals(OcspResponse.Status.VALID, outcome.status.get());
        assertEquals(1, outcome.ocspRequests.size());
        // The OCSP responder must have been asked about the certificate of the real issuer.
        assertTrue(outcome.ocspRequests.peek().getRequestList()[0].getCertID().matchesIssuer(
                new JcaX509CertificateHolder(outcome.issuer.certificate),
                new JcaDigestCalculatorProviderBuilder().build()));
    }

    /**
     * The issuer is looked up using the {@link X509TrustManager} that is passed to the validator. The default trust
     * manager of the JVM does not trust the private CA of the test, so the validation must fail closed instead of
     * falling back to the certificate the peer sent at position 1 of its chain.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void issuerIsNotFoundWithDefaultTrustManagerFailsClosed() throws Exception {
        Outcome outcome = validateCertificate(new Scenario().defaultTrustManager());

        assertNotEquals(OcspResponse.Status.VALID, outcome.status.get());
        assertInstanceOf(CertificateException.class, outcome.failure.get());
        assertEquals(0, outcome.ocspRequests.size(), "OCSP responder must not be queried without a trusted issuer");
        assertTrue(outcome.channelClosed, "Channel was not closed");
    }

    /**
     * The OCSP response must be verified against the certificate that issued the server certificate and not against
     * whatever the peer put at position 1 of its chain, otherwise the response can be forged by the peer.
     * <p>
     * The responder answers for the CertID it was asked about and signs with the key of the forged issuer the peer
     * sent, which is what an attacker would do. If the forged issuer were used as the issuer, this would be VALID.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void responseSignedByForgedIssuerSentByPeerIsRejected() throws Exception {
        Outcome outcome = validateCertificate(new Scenario().forgedIssuerOnWire());

        assertNotEquals(OcspResponse.Status.VALID, outcome.status.get());
        assertEquals(1, outcome.ocspRequests.size(), "OCSP responder must be queried with the real issuer");
        assertTrue(outcome.ocspRequests.peek().getRequestList()[0].getCertID().matchesIssuer(
                new JcaX509CertificateHolder(outcome.issuer.certificate),
                new JcaDigestCalculatorProviderBuilder().build()));
        assertInstanceOf(OCSPException.class, outcome.failure.get());
        assertTrue(outcome.channelClosed, "Channel was not closed for a forged OCSP response");
    }

    /**
     * Like {@link #responseSignedByForgedIssuerSentByPeerIsRejected()}, but the response also includes the forged
     * issuer certificate, which is marked for OCSP signing. If the forged issuer were used as the issuer, it would be
     * seen as the issuing CA itself, and otherwise it must not be accepted as a delegated responder either, as the
     * real issuer did not issue it.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void responseSignedByForgedIssuerIncludedInResponseIsRejected() throws Exception {
        Outcome outcome = validateCertificate(new Scenario().forgedIssuerOnWire().includeSignerCertificate());

        assertNotEquals(OcspResponse.Status.VALID, outcome.status.get());
        assertEquals(1, outcome.ocspRequests.size(), "OCSP responder must be queried with the real issuer");
        assertTrue(outcome.ocspRequests.peek().getRequestList()[0].getCertID().matchesIssuer(
                new JcaX509CertificateHolder(outcome.issuer.certificate),
                new JcaDigestCalculatorProviderBuilder().build()));
        assertInstanceOf(OCSPException.class, outcome.failure.get());
        assertTrue(outcome.channelClosed, "Channel was not closed for a forged OCSP response");
    }

    /**
     * An OCSP response with a well-formed outer {@code OCSPResp} envelope but a corrupt inner
     * {@code BasicOCSPResponse} must fail the query right away instead of leaving the connection waiting for a
     * verdict that is never delivered.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void corruptBasicResponseFailsQueryAndClosesChannel() throws Exception {
        Outcome outcome = validateCertificate(new Scenario().responderMode(ResponderMode.CORRUPT_BASIC_RESPONSE));

        assertEquals(1, outcome.ocspRequests.size(), "OCSP responder must be queried");
        assertCorruptBasicResponseFailure(outcome.failure.get());
        assertNull(outcome.status.get());
        assertTrue(outcome.channelClosed, "Channel must be closed for a corrupt OCSP response");
        assertEquals(0, outcome.bytesReceived.get());
    }

    /**
     * Same as {@link #corruptBasicResponseFailsQueryAndClosesChannel()} but the application decides what to do,
     * so the channel stays open and it still has to be told about the failure and receive the bytes of the peer.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void corruptBasicResponseIsReportedWhenNotClosing() throws Exception {
        Outcome outcome = validateCertificate(new Scenario().responderMode(ResponderMode.CORRUPT_BASIC_RESPONSE)
                .closeAndThrowIfNotValid(false));

        assertEquals(1, outcome.ocspRequests.size(), "OCSP responder must be queried");
        assertCorruptBasicResponseFailure(outcome.failure.get());
        assertNull(outcome.status.get());
        assertFalse(outcome.channelClosed, "Channel must not be closed");
        assertEquals(SERVER_PAYLOAD_LENGTH, outcome.bytesReceived.get());
    }

    /**
     * The failure must be the one of decoding the corrupt {@code BasicOCSPResponse}. Just checking for an
     * {@link OCSPException} is not enough, as the failure of a query that timed out is one too and that would hide
     * a regression of the fix until the timeout kicks in.
     */
    private static void assertCorruptBasicResponseFailure(Throwable failure) {
        assertInstanceOf(OCSPException.class, failure);
        String message = failure.getMessage();
        assertNotNull(message);
        assertTrue(message.contains("problem decoding object"), message);
        assertFalse(message.contains("did not complete within"), message);
    }

    /**
     * A responder that accepts the request but never answers must not hold the connection back forever: the query
     * is failed once the configured timeout elapsed.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void unansweredQueryIsFailedAfterQueryTimeout() throws Exception {
        // Do not assert that the responder saw the request: the deadline starts with the handshake, so a long enough
        // stall of the JVM makes the query time out before the request was sent, which is fine for this test.
        Outcome outcome = validateCertificate(new Scenario().responderMode(ResponderMode.NEVER_RESPOND)
                .queryTimeoutMillis(500));

        assertInstanceOf(OCSPException.class, outcome.failure.get());
        assertTrue(outcome.failure.get().getMessage().contains("did not complete within 500ms"),
                outcome.failure.get().getMessage());
        assertNull(outcome.status.get());
        assertTrue(outcome.channelClosed, "Channel must be closed when the OCSP query timed out");
        assertEquals(0, outcome.bytesReceived.get());
    }

    @Test
    void queryTimeoutMustBePositive() {
        final IoTransport ioTransport = IoTransport.DEFAULT;
        final DnsNameResolver resolver = createDefaultResolver(ioTransport);
        try {
            assertThrows(IllegalArgumentException.class, new Executable() {
                @Override
                public void execute() {
                    new OcspServerCertificateValidator(true, false, ioTransport, resolver, 0);
                }
            });
        } finally {
            resolver.close();
        }
    }

    private static final int SERVER_PAYLOAD_LENGTH = 16;

    private static final class Outcome {
        CertAndKey issuer;
        final AtomicReference<OcspResponse.Status> status = new AtomicReference<OcspResponse.Status>();
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        final Queue<OCSPReq> ocspRequests = new ConcurrentLinkedQueue<OCSPReq>();
        final AtomicInteger bytesReceived = new AtomicInteger();
        final CountDownLatch payloadReceived = new CountDownLatch(1);
        volatile boolean channelClosed;
    }

    /**
     * Describes how {@link #validateCertificate(Scenario)} sets up the server, the OCSP responder and the
     * {@link OcspServerCertificateValidator}.
     */
    private static final class Scenario {
        private boolean forgedIssuerOnWire;
        private boolean includeSignerCertificate = true;
        private boolean passTrustManager = true;
        private boolean closeAndThrowIfNotValid = true;
        private long queryTimeoutMillis = DEFAULT_QUERY_TIMEOUT_MILLIS;
        private ResponderMode responderMode = ResponderMode.NORMAL;

        /**
         * The server sends a self-signed certificate, that did not issue its certificate, in place of the real
         * issuer, and the OCSP responses are signed with the key of that certificate, like an attacker would.
         * The responses do not include the certificate of the signer unless {@link #includeSignerCertificate()}.
         */
        Scenario forgedIssuerOnWire() {
            forgedIssuerOnWire = true;
            includeSignerCertificate = false;
            return this;
        }

        /**
         * The OCSP responses include the certificate of the signer.
         */
        Scenario includeSignerCertificate() {
            includeSignerCertificate = true;
            return this;
        }

        /**
         * Use the default trust manager of the JVM in the validator, which does not trust the private CA of the test,
         * instead of passing the {@link X509TrustManager} that trusts it.
         */
        Scenario defaultTrustManager() {
            passTrustManager = false;
            return this;
        }

        Scenario closeAndThrowIfNotValid(boolean closeAndThrowIfNotValid) {
            this.closeAndThrowIfNotValid = closeAndThrowIfNotValid;
            return this;
        }

        Scenario queryTimeoutMillis(long queryTimeoutMillis) {
            this.queryTimeoutMillis = queryTimeoutMillis;
            return this;
        }

        Scenario responderMode(ResponderMode responderMode) {
            this.responderMode = responderMode;
            return this;
        }
    }

    /**
     * Performs a TLS handshake against a local server whose certificate status is served by a local OCSP responder,
     * using {@link OcspServerCertificateValidator} as described by the given {@link Scenario}.
     */
    private static Outcome validateCertificate(final Scenario scenario) throws Exception {
        final Outcome outcome = new Outcome();
        final CountDownLatch latch = new CountDownLatch(1);
        EventLoopGroup eventLoopGroup = new NioEventLoopGroup();
        SslContext serverSslContext = null;
        SslContext clientSslContext = null;
        Channel ocspResponder = null;
        Channel tlsServer = null;
        Channel client = null;
        DnsNameResolver resolver = null;

        try {
            CertAndKey caRoot = buildCertificate("CN=TrustedRootCA", true, null);
            outcome.issuer = caRoot;

            // An attacker controlled self-signed certificate that is sent in place of the real issuer. It must not
            // have the subject of the real issuer: the JDK trust manager would then treat [leaf, forged] as a
            // correctly ordered chain issued by a trusted subject, validate it as sent and fail the handshake. With
            // a different subject it builds its own path to the real issuer, so the handshake succeeds and OCSP is
            // reached.
            CertAndKey forgedIssuer = null;
            if (scenario.forgedIssuerOnWire) {
                forgedIssuer = buildCertificate("CN=ForgedOcspIssuerCA", true, null,
                        new Extension(Extension.extendedKeyUsage, false,
                                new DEROctetString(new ExtendedKeyUsage(KeyPurposeId.id_kp_OCSPSigning))));
            }

            // Start a local OCSP responder so the test never leaves the loopback interface. In forged mode the
            // responses are signed with the key of the forged issuer.
            ocspResponder = startOcspResponder(eventLoopGroup, forgedIssuer != null ? forgedIssuer : caRoot,
                    scenario.includeSignerCertificate, outcome.ocspRequests, scenario.responderMode);
            CertAndKey serverCert = buildCertificate("CN=localhost", false, caRoot, ocspUrlExtension(ocspResponder));

            if (forgedIssuer != null) {
                serverSslContext = SslContextBuilder.forServer(new FixedChainKeyManager(
                        serverCert.keyPair.getPrivate(), serverCert.certificate, forgedIssuer.certificate)).build();
            } else {
                serverSslContext = SslContextBuilder.forServer(serverCert.keyPair.getPrivate(),
                        serverCert.certificate, caRoot.certificate).build();
            }
            final SslContext serverSslCtx = serverSslContext;
            tlsServer = new ServerBootstrap()
                    .group(eventLoopGroup)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(serverSslCtx.newHandler(ch.alloc()));
                            // Send something once the handshake is done, so we can tell if the validator holds back
                            // (and drops) the bytes of the peer, or forwards them.
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                @Override
                                public void userEventTriggered(ChannelHandlerContext ctx, Object evt)
                                        throws Exception {
                                    if (evt instanceof SslHandshakeCompletionEvent &&
                                            ((SslHandshakeCompletionEvent) evt).isSuccess()) {
                                        ctx.writeAndFlush(Unpooled.wrappedBuffer(new byte[SERVER_PAYLOAD_LENGTH]));
                                    }
                                    super.userEventTriggered(ctx, evt);
                                }
                            });
                        }
                    })
                    .bind(NetUtil.LOCALHOST4, 0)
                    .sync().channel();
            final int tlsPort = ((InetSocketAddress) tlsServer.localAddress()).getPort();

            // Trust the real issuer. A forged issuer with a different subject in the chain sent by the server is not
            // part of the trusted path, so the handshake succeeds even if the server sends it.
            KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
            trustStore.load(null, null);
            trustStore.setCertificateEntry("root", caRoot.certificate);
            TrustManagerFactory trustManagerFactory =
                    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustManagerFactory.init(trustStore);
            final X509TrustManager trustManager = (X509TrustManager) trustManagerFactory.getTrustManagers()[0];
            clientSslContext = SslContextBuilder.forClient()
                    .trustManager(trustManagerFactory)
                    .build();
            final SslContext clientSslCtx = clientSslContext;

            final OcspServerCertificateValidator validator;
            if (scenario.closeAndThrowIfNotValid && scenario.queryTimeoutMillis == DEFAULT_QUERY_TIMEOUT_MILLIS) {
                validator = scenario.passTrustManager ?
                        new OcspServerCertificateValidator(false, IoTransport.DEFAULT, trustManager) :
                        new OcspServerCertificateValidator(false);
            } else {
                resolver = createDefaultResolver(IoTransport.DEFAULT);
                validator = new OcspServerCertificateValidator(scenario.closeAndThrowIfNotValid, false,
                        IoTransport.DEFAULT, resolver, scenario.passTrustManager ? trustManager : null,
                        scenario.queryTimeoutMillis);
            }

            client = new Bootstrap()
                    .group(eventLoopGroup)
                    .channel(NioSocketChannel.class)
                    .option(ChannelOption.TCP_NODELAY, true)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(clientSslCtx.newHandler(ch.alloc(), "localhost", tlsPort));
                            ch.pipeline().addLast(validator);
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                    if (msg instanceof ByteBuf) {
                                        outcome.bytesReceived.addAndGet(((ByteBuf) msg).readableBytes());
                                        outcome.payloadReceived.countDown();
                                    }
                                    ReferenceCountUtil.release(msg);
                                }

                                @Override
                                public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                                    if (evt instanceof OcspValidationEvent) {
                                        OcspValidationEvent event = (OcspValidationEvent) evt;

                                        outcome.status.set(event.response().status());
                                        latch.countDown();
                                    }
                                }

                                @Override
                                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                    outcome.failure.compareAndSet(null, cause);
                                    latch.countDown();
                                }
                            });
                        }
                    })
                    .connect(NetUtil.LOCALHOST4, tlsPort)
                    .sync().channel();

            // Wait for maximum of 1 minute for Ocsp validation to happen
            assertTrue(latch.await(1, TimeUnit.MINUTES));

            if (scenario.closeAndThrowIfNotValid && outcome.status.get() != OcspResponse.Status.VALID) {
                // The validator closes the channel.
                assertTrue(client.closeFuture().await(10, TimeUnit.SECONDS), "Channel was not closed");
                outcome.channelClosed = true;
            } else {
                // The validator leaves the channel open and forwards the bytes of the peer once it is done.
                outcome.payloadReceived.await(10, TimeUnit.SECONDS);
                outcome.channelClosed = client.closeFuture().isDone();
            }
            return outcome;
        } finally {
            if (client != null) {
                client.close().syncUninterruptibly();
            }
            if (tlsServer != null) {
                tlsServer.close().syncUninterruptibly();
            }
            if (ocspResponder != null) {
                ocspResponder.close().syncUninterruptibly();
            }
            if (resolver != null) {
                resolver.close();
            }
            ReferenceCountUtil.release(clientSslContext);
            ReferenceCountUtil.release(serverSslContext);
            eventLoopGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    /**
     * Serves a single key and certificate chain exactly as given, without the chain validation a
     * {@link java.security.KeyStore} performs, so a server can send a chain an attacker would send.
     */
    private static final class FixedChainKeyManager extends X509ExtendedKeyManager {
        private static final String ALIAS = "server";

        private final PrivateKey key;
        private final X509Certificate[] chain;
        private final String keyAlgorithm;

        FixedChainKeyManager(PrivateKey key, X509Certificate... chain) {
            this.key = key;
            this.chain = chain.clone();
            keyAlgorithm = key.getAlgorithm();
        }

        private boolean matches(String keyType) {
            // Key types are for example "EC", "EC_EC" or "RSA", see OpenSslKeyMaterialManager.
            return keyType != null && (keyType.equals(keyAlgorithm) || keyType.startsWith(keyAlgorithm + '_'));
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers) {
            return null;
        }

        @Override
        public String chooseClientAlias(String[] keyTypes, Principal[] issuers, Socket socket) {
            return null;
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers) {
            return matches(keyType) ? new String[] { ALIAS } : null;
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
            return matches(keyType) ? ALIAS : null;
        }

        @Override
        public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
            return matches(keyType) ? ALIAS : null;
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            return ALIAS.equals(alias) ? chain.clone() : null;
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return ALIAS.equals(alias) ? key : null;
        }
    }
}
