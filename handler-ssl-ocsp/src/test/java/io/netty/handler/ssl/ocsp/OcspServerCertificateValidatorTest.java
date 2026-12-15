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
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandshakeCompletionEvent;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;
import io.netty.pkitesting.CertificateBuilder;
import io.netty.pkitesting.X509Bundle;
import io.netty.resolver.dns.DnsNameResolver;
import io.netty.util.NetUtil;
import io.netty.util.ReferenceCountUtil;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.ocsp.OCSPObjectIdentifiers;
import org.bouncycastle.asn1.ocsp.OCSPResponse;
import org.bouncycastle.asn1.ocsp.OCSPResponseStatus;
import org.bouncycastle.asn1.ocsp.ResponseBytes;
import org.bouncycastle.asn1.x509.AccessDescription;
import org.bouncycastle.asn1.x509.AuthorityInformationAccess;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder;
import org.bouncycastle.cert.ocsp.BasicOCSPResp;
import org.bouncycastle.cert.ocsp.BasicOCSPRespBuilder;
import org.bouncycastle.cert.ocsp.CertificateID;
import org.bouncycastle.cert.ocsp.CertificateStatus;
import org.bouncycastle.cert.ocsp.OCSPException;
import org.bouncycastle.cert.ocsp.OCSPReq;
import org.bouncycastle.cert.ocsp.OCSPResp;
import org.bouncycastle.cert.ocsp.OCSPRespBuilder;
import org.bouncycastle.cert.ocsp.RespID;
import org.bouncycastle.cert.ocsp.RevokedStatus;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static io.netty.handler.ssl.ocsp.OcspServerCertificateValidator.createDefaultResolver;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OcspServerCertificateValidatorTest extends AbstractOcspTest {

    // Same as the default of OcspServerCertificateValidator.
    private static final long DEFAULT_QUERY_TIMEOUT_MILLIS = 10000;

    private static final String OID_AUTHORITY_INFORMATION_ACCESS = "1.3.6.1.5.5.7.1.1";

    /**
     * Well within the 15 minutes of clock skew that the validator tolerates by default.
     */
    private static final int SERVER_PAYLOAD_LENGTH = 8;
    private static final long FRESH_THIS_UPDATE_AGE_MILLIS = TimeUnit.MINUTES.toMillis(1);

    /**
     * Far outside the 15 minutes of clock skew that the validator tolerates by default.
     */
    private static final long STALE_THIS_UPDATE_AGE_MILLIS = TimeUnit.HOURS.toMillis(2);

    /**
     * A response age that is unremarkable for a real CA, but far outside the clock skew tolerance.
     */
    private static final long OLD_THIS_UPDATE_AGE_MILLIS = TimeUnit.DAYS.toMillis(7);

    private static final long NEXT_UPDATE_AHEAD_MILLIS = TimeUnit.HOURS.toMillis(1);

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
     * Full round trip over plain HTTP against a local OCSP responder: a good, fresh response with a
     * {@code nextUpdate} must result in a {@link OcspResponse.Status#VALID} verdict and an open channel.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void connectUsingHttpAndValidateCertificateUsingOcspTest() throws Exception {
        ResponseSpec responseSpec = new ResponseSpec(
            false /*revoked*/, FRESH_THIS_UPDATE_AGE_MILLIS, NEXT_UPDATE_AHEAD_MILLIS);
        validateCertificate(responseSpec, outcome -> {
            assertEquals(1, outcome.ocspRequests, "OCSP responder must be queried");
            assertTrue(outcome.verdictReceived, "Must deliver verdict to the application");
            assertEquals(OcspResponse.Status.VALID, outcome.status);
            assertNull(outcome.failure);
            assertFalse(outcome.channelClosedFuture.isDone(), "Channel must not be closed");
            assertEquals(SERVER_PAYLOAD_LENGTH, outcome.bytesReceived);
        });
    }

    /**
     * A revoked certificate is revoked regardless of its nextUpdate field.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void revokedCertificateIsReportedWhenResponseHasNextUpdate() throws Exception {
        ResponseSpec responseSpec = new ResponseSpec(
            true /*revoked*/, FRESH_THIS_UPDATE_AGE_MILLIS, NEXT_UPDATE_AHEAD_MILLIS);
        validateCertificate(responseSpec, outcome -> {
            assertEquals(1, outcome.ocspRequests, "OCSP responder must be queried");
            assertTrue(outcome.verdictReceived, "Must deliver verdict to the application");
            assertEquals(OcspResponse.Status.REVOKED, outcome.status);
            assertTrue(outcome.channelClosedFuture.awaitUninterruptibly(10, TimeUnit.SECONDS),
                "Channel must be closed for a REVOKED certificate");
            assertInstanceOf(OCSPException.class, outcome.failure);
            assertEquals(0, outcome.bytesReceived);
        });
    }

    /**
     * With {@code closeAndThrowIfNotValid} disabled the application decides what to do with a revoked certificate,
     * so it must receive the verdict and all the bytes the peer sent, unmodified.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void revokedCertificateDeliversAllBytesWhenNotClosing() throws Exception {
        ResponseSpec responseSpec = new ResponseSpec(
            true /*revoked*/, FRESH_THIS_UPDATE_AGE_MILLIS, NEXT_UPDATE_AHEAD_MILLIS);
        validateCertificate(responseSpec, false, outcome -> {
            assertEquals(1, outcome.ocspRequests, "OCSP responder must be queried");
            assertTrue(outcome.verdictReceived, "Must deliver verdict to the application");
            assertEquals(OcspResponse.Status.REVOKED, outcome.status);
            assertNull(outcome.failure);
            assertFalse(outcome.channelClosedFuture.isDone(), "Channel must not be closed");
            assertEquals(SERVER_PAYLOAD_LENGTH, outcome.bytesReceived);
        });
    }

    /**
     * The nextUpdate field is OPTIONAL (RFC 6960 section 4.2.1).
     * When it is omitted the validator must still tell the application what happened, either by firing an
     * {@link OcspValidationEvent} or by firing an exception.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void revokedCertificateIsReportedWhenResponseHasNoNextUpdate() throws Exception {
        validateCertificate(new ResponseSpec(true, FRESH_THIS_UPDATE_AGE_MILLIS, null), outcome -> {
            assertEquals(1, outcome.ocspRequests, "OCSP responder must be queried");
            assertTrue(outcome.verdictReceived,
                "OCSP validation result was silently dropped: neither an OcspValidationEvent nor an exception " +
                    "was delivered for an OCSP response without 'nextUpdate'");
            // Whatever the verdict is, the revoked certificate must never be reported as valid.
            assertNotEquals(OcspResponse.Status.VALID, outcome.status);
            assertEquals(0, outcome.bytesReceived);
        });
    }

    /**
     * RFC 6960 section 4.2.2.1: an absent {@code nextUpdate} means newer information is available all the time,
     * so such a response is current rather than unusable.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void recentResponseWithoutNextUpdateIsAccepted() throws Exception {
        validateCertificate(new ResponseSpec(false, FRESH_THIS_UPDATE_AGE_MILLIS, null), outcome -> {
            assertEquals(1, outcome.ocspRequests, "OCSP responder must be queried");
            assertTrue(outcome.verdictReceived, "Must deliver verdict to the application");
            assertEquals(OcspResponse.Status.VALID, outcome.status);
            assertNull(outcome.failure);
            assertEquals(SERVER_PAYLOAD_LENGTH, outcome.bytesReceived);
        });
    }

    /**
     * RFC 6960 section 3.2 (5): {@code thisUpdate} must be "sufficiently recent". With {@code nextUpdate} absent
     * it is the only bound on the age of the response, and so the only thing preventing replay of an old but
     * genuinely signed response.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void staleResponseWithoutNextUpdateIsRejected() throws Exception {
        validateCertificate(new ResponseSpec(false, STALE_THIS_UPDATE_AGE_MILLIS, null), outcome -> {
            assertEquals(1, outcome.ocspRequests, "OCSP responder must be queried");
            assertNotEquals(OcspResponse.Status.VALID, outcome.status,
                "Must not accept an out-of-date OCSP response without 'nextUpdate' as valid");
            assertNotNull(outcome.failure, "No exception was delivered for an out-of-date OCSP response");
            assertTrue(outcome.channelClosedFuture.awaitUninterruptibly(10, TimeUnit.SECONDS),
                "Channel was not closed for an out-of-date OCSP response");
            assertEquals(0, outcome.bytesReceived);
        });
    }

    /**
     * A present {@code nextUpdate} extends the validity interval past {@code thisUpdate}, which is what keeps the
     * age bound from rejecting the long-lived responses that real CAs serve.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void oldResponseWithValidNextUpdateIsAccepted() throws Exception {
        ResponseSpec responseSpec = new ResponseSpec(
            false, OLD_THIS_UPDATE_AGE_MILLIS, NEXT_UPDATE_AHEAD_MILLIS);
        validateCertificate(responseSpec, outcome -> {
            assertEquals(1, outcome.ocspRequests, "OCSP responder must be queried");
            assertTrue(outcome.verdictReceived, "Must deliver verdict to the application");
            assertEquals(OcspResponse.Status.VALID, outcome.status,
                "A response that is still within its nextUpdate window was not accepted");
            assertNull(outcome.failure);
            assertEquals(SERVER_PAYLOAD_LENGTH, outcome.bytesReceived);
        });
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
        ResponseSpec responseSpec = new ResponseSpec(
            false, FRESH_THIS_UPDATE_AGE_MILLIS, NEXT_UPDATE_AHEAD_MILLIS).forgedIssuerOnWire();
        validateCertificate(responseSpec, outcome -> {
            assertNotEquals(OcspResponse.Status.VALID, outcome.status);
            assertEquals(1, outcome.ocspRequests, "OCSP responder must be queried with the real issuer");
            assertInstanceOf(OCSPException.class, outcome.failure);
            assertTrue(outcome.channelClosedFuture.awaitUninterruptibly(10, TimeUnit.SECONDS),
                "Channel was not closed for a forged OCSP response");
            assertEquals(0, outcome.bytesReceived);
        });
    }

    /**
     * An OCSP response with a well-formed outer {@code OCSPResp} envelope but a corrupt inner
     * {@code BasicOCSPResponse} must fail the query right away instead of leaving the connection waiting for a
     * verdict that is never delivered.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void corruptBasicResponseFailsQueryAndClosesChannel() throws Exception {
        ResponseSpec responseSpec = ResponseSpec.corruptBasicResponse();
        validateCertificate(responseSpec, outcome -> {
            assertEquals(1, outcome.ocspRequests, "OCSP responder must be queried");
            assertTrue(outcome.verdictReceived,
                "The validator never reported the outcome of a corrupt OCSP response");
            assertCorruptBasicResponseFailure(outcome.failure);
            assertNull(outcome.status);
            assertTrue(outcome.channelClosedFuture.awaitUninterruptibly(10, TimeUnit.SECONDS),
                "Channel must be closed for a corrupt OCSP response");
            assertEquals(0, outcome.bytesReceived);
        });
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
        ResponseSpec responseSpec = new ResponseSpec(
            false, FRESH_THIS_UPDATE_AGE_MILLIS, NEXT_UPDATE_AHEAD_MILLIS).forgedIssuerOnWire()
            .includeSignerCertificate();
        validateCertificate(responseSpec, outcome -> {
            assertNotEquals(OcspResponse.Status.VALID, outcome.status);
            assertEquals(1, outcome.ocspRequests, "OCSP responder must be queried with the real issuer");
            assertInstanceOf(OCSPException.class, outcome.failure);
            assertTrue(outcome.channelClosedFuture.awaitUninterruptibly(10, TimeUnit.SECONDS),
                "Channel was not closed for a forged OCSP response");
            assertEquals(0, outcome.bytesReceived);
        });
    }

    /**
     * Same as {@link #corruptBasicResponseFailsQueryAndClosesChannel()} but the application decides what to do,
     * so the channel stays open and it still has to be told about the failure and receive the bytes of the peer.
     */
    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void corruptBasicResponseIsReportedWhenNotClosing() throws Exception {
        validateCertificate(ResponseSpec.corruptBasicResponse(), false, outcome -> {
            assertEquals(1, outcome.ocspRequests, "OCSP responder must be queried");
            assertTrue(outcome.verdictReceived,
                "The validator never reported the outcome of a corrupt OCSP response");
            assertCorruptBasicResponseFailure(outcome.failure);
            assertFalse(outcome.channelClosedFuture.isDone(), "Channel must not be closed");
            assertEquals(SERVER_PAYLOAD_LENGTH, outcome.bytesReceived);
        });
    }

    /**
     * The failure must be the one of decoding the corrupt {@code BasicOCSPResponse}. Just checking for an
     * {@link OCSPException} is not enough, as the failure of a query that timed out is one too and that would hide
     * a regression of the fix until the timeout kicks in.
     */
    private static void assertCorruptBasicResponseFailure(Throwable failure) {
        assertInstanceOf(OCSPException.class, failure);
        assertThat(failure)
                .hasMessageContaining("problem decoding object")
                .hasMessageNotContaining("did not complete within");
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
        validateCertificate(ResponseSpec.neverRespond(), true, 500, outcome -> {
            assertTrue(outcome.verdictReceived, "The validator never reported the timed out OCSP query");
            assertInstanceOf(OCSPException.class, outcome.failure);
            assertThat(outcome.failure).hasMessageContaining("did not complete within 500ms");
            assertNull(outcome.status);
            assertTrue(outcome.channelClosedFuture.awaitUninterruptibly(10, TimeUnit.SECONDS),
                "Channel must be closed when the OCSP query timed out");
            assertEquals(0, outcome.bytesReceived);
        });
    }

    @Test
    void queryTimeoutMustBePositive() {
        IoTransport ioTransport = createDefaultTransport();
        DnsNameResolver resolver = createDefaultResolver(ioTransport);
        try {
            assertThrows(IllegalArgumentException.class, () -> new OcspServerCertificateValidator(
                    true, false, ioTransport, resolver, 0));
        } finally {
            resolver.close();
        }
    }

    /**
     * Performs a TLS handshake against a local server whose certificate status is served by a local OCSP
     * responder, using {@link OcspServerCertificateValidator} with {@code closeAndThrowIfNotValid} enabled,
     * and collects what the application was told.
     *
     * @param spec describes the OCSP response the responder will serve
     * @param assertions the assertions to verify on the {@link ValidationOutcome}
     */
    private void validateCertificate(ResponseSpec spec, Consumer<ValidationOutcome> assertions) throws Exception {
        validateCertificate(spec, true, assertions);
    }

    private void validateCertificate(ResponseSpec spec, boolean closeAndThrowIfNotValid,
                                     Consumer<ValidationOutcome> assertions) throws Exception {
        validateCertificate(spec, closeAndThrowIfNotValid, DEFAULT_QUERY_TIMEOUT_MILLIS, assertions);
    }

    private void validateCertificate(ResponseSpec spec, boolean closeAndThrowIfNotValid, long queryTimeoutMillis,
                                     Consumer<ValidationOutcome> assertions) throws Exception {
        final X509Bundle issuer = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.ecp256)
                .subject("CN=OcspIssuerCA")
                .setIsCertificateAuthority(true)
                .buildSelfSigned();

        final IoTransport ioTransport = createDefaultTransport();
        final DnsNameResolver dnsNameResolver = createDefaultResolver(ioTransport);
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
        SslContext serverSslContext = null;
        SslContext clientSslContext = null;
        Channel ocspResponder = null;
        Channel tlsServer = null;
        Channel client = null;
        final AtomicReference<Channel> acceptedServerChannel = new AtomicReference<Channel>();
        try {
            final AtomicReference<X509Bundle> responseSigner = new AtomicReference<X509Bundle>();
            final AtomicInteger ocspRequests = new AtomicInteger();

            // Local OCSP responder. Like a real responder, or an attacker, it answers for the CertID it is asked about.
            ocspResponder = new ServerBootstrap()
                    .group(group)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ChannelPipeline pipeline = ch.pipeline();
                            pipeline.addLast(new HttpServerCodec());
                            pipeline.addLast(new HttpObjectAggregator(64 * 1024));
                            pipeline.addLast(new SimpleChannelInboundHandler<FullHttpRequest>() {
                                @Override
                                protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest msg)
                                        throws Exception {
                                    ocspRequests.incrementAndGet();
                                    if (spec.neverRespond) {
                                        return;
                                    }
                                    OCSPReq request = new OCSPReq(ByteBufUtil.getBytes(msg.content()));
                                    CertificateID certificateId = request.getRequestList()[0].getCertID();
                                    FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                                            HttpResponseStatus.OK,
                                            Unpooled.wrappedBuffer(
                                                    ocspResponse(certificateId, responseSigner.get(), spec)));
                                    response.headers()
                                            .set(HttpHeaderNames.CONTENT_TYPE, "application/ocsp-response")
                                            .set(HttpHeaderNames.CONTENT_LENGTH,
                                                    response.content().readableBytes());
                                    ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
                                }
                            });
                        }
                    })
                    .bind(NetUtil.LOCALHOST4, 0)
                    .sync()
                    .channel();
            int ocspPort = ((InetSocketAddress) ocspResponder.localAddress()).getPort();

            // The server certificate points at our local OCSP responder using the AIA extension.
            GeneralName ocspUri = new GeneralName(GeneralName.uniformResourceIdentifier,
                    "http://" + NetUtil.LOCALHOST4.getHostAddress() + ':' + ocspPort + '/');
            AuthorityInformationAccess aia = new AuthorityInformationAccess(
                    new AccessDescription(AccessDescription.id_ad_ocsp, ocspUri));
            X509Bundle serverBundle = new CertificateBuilder()
                    .algorithm(CertificateBuilder.Algorithm.ecp256)
                    .subject("CN=localhost")
                    .addSanDnsName("localhost")
                    .addExtendedKeyUsageServerAuth()
                    .addExtensionOctetString(OID_AUTHORITY_INFORMATION_ACCESS, false, aia.getEncoded())
                    .buildIssuedBy(issuer);

            // An attacker controlled self-signed certificate that is sent in place of the real issuer. It must not have
            // the subject of the real issuer: the JDK trust manager would then treat [leaf, forged] as a correctly
            // ordered chain issued by a trusted subject, validate it as sent and fail the handshake. With a different
            // subject it builds its own path to the real issuer, so the handshake succeeds and OCSP is reached.
            final X509Bundle forgedIssuer = spec.forgedIssuerOnWire ? new CertificateBuilder()
                    .algorithm(CertificateBuilder.Algorithm.ecp256)
                    .subject("CN=ForgedOcspIssuerCA")
                    .setIsCertificateAuthority(true)
                    .addExtendedKeyUsageOcspSigning()
                    .buildSelfSigned() : null;
            // In forged mode the responses are signed with the key of the forged issuer, like an attacker on the
            // network path to the OCSP responder would.
            responseSigner.set(forgedIssuer != null ? forgedIssuer : issuer);

            if (forgedIssuer != null) {
                serverSslContext = SslContextBuilder.forServer(new FixedChainKeyManager(
                        serverBundle.getKeyPair().getPrivate(),
                        serverBundle.getCertificate(), forgedIssuer.getCertificate())).build();
            } else {
                serverSslContext = SslContextBuilder.forServer(serverBundle.getKeyPair().getPrivate(),
                        serverBundle.getCertificatePathWithRoot()).build();
            }
            final SslContext serverSslCtx = serverSslContext;
            tlsServer = new ServerBootstrap()
                    .group(group)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            acceptedServerChannel.set(ch);
                            ch.pipeline().addLast(serverSslCtx.newHandler(ch.alloc()));
                            // Write back some bytes so we can validate if these are discarded or not.
                            ch.writeAndFlush(ch.alloc().buffer(SERVER_PAYLOAD_LENGTH).writeZero(SERVER_PAYLOAD_LENGTH));
                        }
                    })
                    .bind(NetUtil.LOCALHOST4, 0)
                    .sync()
                    .channel();
            final int tlsPort = ((InetSocketAddress) tlsServer.localAddress()).getPort();

            // Trust the real issuer. A forged issuer with a different subject in the chain sent by the server is not
            // part of the trusted path, so the handshake succeeds even if the server sends it.
            TrustManagerFactory trustManagerFactory = issuer.toTrustManagerFactory();
            final X509TrustManager trustManager = (X509TrustManager) trustManagerFactory.getTrustManagers()[0];
            clientSslContext = SslContextBuilder.forClient()
                    .trustManager(trustManagerFactory)
                    .build();
            final SslContext clientSslCtx = clientSslContext;

            final ValidationOutcome outcome = new ValidationOutcome();
            final CountDownLatch verdictLatch = new CountDownLatch(1);
            final CountDownLatch sslEventLatch = new CountDownLatch(1);
            client = new Bootstrap()
                    .group(group)
                    .channel(NioSocketChannel.class)
                    .option(ChannelOption.TCP_NODELAY, true)
                    .handler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ChannelPipeline pipeline = ch.pipeline();
                            pipeline.addLast(clientSslCtx.newHandler(ch.alloc(), "localhost", tlsPort));
                            pipeline.addLast(new OcspServerCertificateValidator(
                                    closeAndThrowIfNotValid, false, ioTransport, dnsNameResolver,
                                    trustManager, queryTimeoutMillis));
                            pipeline.addLast(new ChannelInboundHandlerAdapter() {
                                @Override
                                public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
                                    if (evt instanceof OcspValidationEvent) {
                                        outcome.status = ((OcspValidationEvent) evt).response().status();
                                        verdictLatch.countDown();
                                    }
                                    if (evt instanceof SslHandshakeCompletionEvent) {
                                        sslEventLatch.countDown();
                                    }
                                    ctx.fireUserEventTriggered(evt);
                                }

                                @Override
                                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                                    if (outcome.failure == null) {
                                        outcome.failure = cause;
                                    }
                                    verdictLatch.countDown();
                                }

                                @Override
                                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                    if (msg instanceof ByteBuf) {
                                        outcome.bytesReceived += ((ByteBuf) msg).readableBytes();
                                    }
                                    ReferenceCountUtil.release(msg);
                                }
                            });
                        }
                    })
                    .connect(NetUtil.LOCALHOST4, tlsPort)
                    .sync()
                    .channel();
            outcome.verdictReceived = verdictLatch.await(20, TimeUnit.SECONDS);
            outcome.channelClosedFuture = client.closeFuture();
            // Wait until the channel was closed or the payload of the server was delivered, so assertions on the
            // received bytes are not racy.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!outcome.channelClosedFuture.isDone() && outcome.bytesReceived < SERVER_PAYLOAD_LENGTH &&
                    System.nanoTime() < deadline) {
                Thread.sleep(10);
            }
            outcome.ocspRequests = ocspRequests.get();
            assertTrue(sslEventLatch.await(10, TimeUnit.SECONDS));
            assertions.accept(outcome);
        } finally {
            if (client != null) {
                client.close().syncUninterruptibly();
            }
            // The server-side child channel accepted for the TLS connection is independent of the listening
            // socket, so closing 'tlsServer' below does not close it. It must be closed explicitly here so that
            // its SSLEngine (and the key material cached by 'serverSslContext') is released deterministically,
            // instead of racing the tight timeout on the 'group' shutdown further down.
            Channel acceptedChannel = acceptedServerChannel.get();
            if (acceptedChannel != null) {
                acceptedChannel.close().syncUninterruptibly();
            }
            if (tlsServer != null) {
                tlsServer.close().syncUninterruptibly();
            }
            if (ocspResponder != null) {
                ocspResponder.close().syncUninterruptibly();
            }
            dnsNameResolver.close();
            ReferenceCountUtil.release(clientSslContext);
            ReferenceCountUtil.release(serverSslContext);
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    /**
     * Build a signed OCSP response for the certificate identified by the given {@link CertificateID}, as described by
     * the given {@link ResponseSpec}. The response is identified by and signed with the key of {@code signer}, and
     * includes the certificate of {@code signer} if {@link ResponseSpec#includeSignerCertificate()} was called.
     */
    private static byte[] ocspResponse(CertificateID certificateId, X509Bundle signer,
                                       ResponseSpec spec) throws Exception {
        if (spec.corruptBasicResponse) {
            // The outer OCSPResponse is valid and announces a BasicOCSPResponse, but the bytes of the latter are
            // garbage. OCSPResp.getResponseObject() fails with an OCSPException for this.
            ResponseBytes responseBytes = new ResponseBytes(OCSPObjectIdentifiers.id_pkix_ocsp_basic,
                    new DEROctetString(new byte[] { 0x01, 0x02, 0x03, 0x04 }));
            return new OCSPResp(new OCSPResponse(
                    new OCSPResponseStatus(OCSPResponseStatus.SUCCESSFUL), responseBytes)).getEncoded();
        }
        JcaX509CertificateHolder signerHolder = new JcaX509CertificateHolder(signer.getCertificate());

        long now = System.currentTimeMillis();
        Date thisUpdate = new Date(now - spec.thisUpdateAgeMillis);
        Date nextUpdate = spec.nextUpdateOffsetMillis == null ? null :
                new Date(now + spec.nextUpdateOffsetMillis);
        CertificateStatus status = spec.revoked ?
                new RevokedStatus(new Date(now - TimeUnit.DAYS.toMillis(1))) : CertificateStatus.GOOD;

        BasicOCSPRespBuilder builder = new BasicOCSPRespBuilder(new RespID(signerHolder.getSubject()));
        builder.addResponse(certificateId, status, thisUpdate, nextUpdate);

        ContentSigner contentSigner = new JcaContentSignerBuilder("SHA256withECDSA")
                .build(signer.getKeyPair().getPrivate());
        X509CertificateHolder[] certificates = spec.signerCertificateIncluded ?
                new X509CertificateHolder[] { signerHolder } : null;
        BasicOCSPResp basicResponse = builder.build(contentSigner, certificates, new Date(now));
        return new OCSPRespBuilder().build(OCSPRespBuilder.SUCCESSFUL, basicResponse).getEncoded();
    }

    /**
     * Describes the OCSP response the test responder should serve.
     */
    private static final class ResponseSpec {
        private final boolean revoked;
        private final long thisUpdateAgeMillis;
        private final Long nextUpdateOffsetMillis;
        private boolean forgedIssuerOnWire;
        private boolean signerCertificateIncluded;
        private final boolean corruptBasicResponse;
        private final boolean neverRespond;

        /**
         * A {@link ResponseSpec} for a responder that accepts the request but never answers.
         */
        static ResponseSpec neverRespond() {
            return new ResponseSpec(false, 0, null, false, true);
        }

        /**
         * A {@link ResponseSpec} that serves a {@code SUCCESSFUL} response which carries a corrupt
         * {@code BasicOCSPResponse}.
         */
        static ResponseSpec corruptBasicResponse() {
            return new ResponseSpec(false, 0, null, true, false);
        }

        /**
         * @param revoked                if {@code true} the certificate is reported as {@code REVOKED},
         *                               otherwise as {@code GOOD}
         * @param thisUpdateAgeMillis    how long ago {@code thisUpdate} is
         * @param nextUpdateOffsetMillis how far ahead of now {@code nextUpdate} is; a negative value puts it in
         *                               the past, and {@code null} omits the OPTIONAL field entirely
         */
        ResponseSpec(boolean revoked, long thisUpdateAgeMillis, Long nextUpdateOffsetMillis) {
            this(revoked, thisUpdateAgeMillis, nextUpdateOffsetMillis, false, false);
        }

        private ResponseSpec(boolean revoked, long thisUpdateAgeMillis, Long nextUpdateOffsetMillis,
                             boolean corruptBasicResponse, boolean neverRespond) {
            this.revoked = revoked;
            this.thisUpdateAgeMillis = thisUpdateAgeMillis;
            this.nextUpdateOffsetMillis = nextUpdateOffsetMillis;
            this.corruptBasicResponse = corruptBasicResponse;
            this.neverRespond = neverRespond;
        }

        /**
         * The server sends a self-signed certificate that did not issue its certificate in place of the real issuer,
         * and the OCSP responses are signed with the key of that certificate.
         */
        ResponseSpec forgedIssuerOnWire() {
            forgedIssuerOnWire = true;
            return this;
        }

        /**
         * The OCSP responses include the certificate of the signer, so it is presented as the responder certificate.
         */
        ResponseSpec includeSignerCertificate() {
            signerCertificateIncluded = true;
            return this;
        }
    }

    private static final class ValidationOutcome {
        volatile OcspResponse.Status status;
        volatile Throwable failure;
        volatile boolean verdictReceived;
        volatile ChannelFuture channelClosedFuture;
        volatile int ocspRequests;
        volatile int bytesReceived;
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
            String algorithm = key.getAlgorithm();
            keyAlgorithm = "ECDSA".equals(algorithm) ? "EC" : algorithm;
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
