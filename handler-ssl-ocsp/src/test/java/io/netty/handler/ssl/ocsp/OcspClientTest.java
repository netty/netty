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

import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.pkitesting.CertificateBuilder;
import io.netty.pkitesting.X509Bundle;
import io.netty.resolver.dns.DnsNameResolver;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.Promise;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.DEROctetString;
import org.bouncycastle.asn1.ocsp.OCSPObjectIdentifiers;
import org.bouncycastle.asn1.ocsp.OCSPResponse;
import org.bouncycastle.asn1.ocsp.OCSPResponseStatus;
import org.bouncycastle.asn1.ocsp.ResponseBytes;
import org.bouncycastle.asn1.x509.AccessDescription;
import org.bouncycastle.asn1.x509.AuthorityInformationAccess;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder;
import org.bouncycastle.cert.ocsp.BasicOCSPResp;
import org.bouncycastle.cert.ocsp.BasicOCSPRespBuilder;
import org.bouncycastle.cert.ocsp.CertificateID;
import org.bouncycastle.cert.ocsp.CertificateStatus;
import org.bouncycastle.cert.ocsp.OCSPException;
import org.bouncycastle.cert.ocsp.OCSPReq;
import org.bouncycastle.cert.ocsp.OCSPRespBuilder;
import org.bouncycastle.cert.ocsp.Req;
import org.bouncycastle.cert.ocsp.RespID;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.netty.handler.ssl.ocsp.OcspServerCertificateValidator.createDefaultResolver;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OcspClientTest extends AbstractOcspTest {

    @Test
    void simpleOcspQueryTest() throws Exception {
        X509Bundle caRoot = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .subject("CN=TrustedRootCA")
                .setIsCertificateAuthority(true)
                .buildSelfSigned();

        EventLoopGroup serverGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try {
            // Start a local OCSP responder so the test never leaves the loopback interface.
            Channel server = new ServerBootstrap()
                    .group(serverGroup)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new HttpServerCodec(), new HttpObjectAggregator(64 * 1024),
                                    new LocalOcspResponder(caRoot));
                        }
                    })
                    .bind(new InetSocketAddress(NetUtil.LOCALHOST4, 0))
                    .sync().channel();
            try {
                int port = ((InetSocketAddress) server.localAddress()).getPort();
                GeneralName ocspName = new GeneralName(GeneralName.uniformResourceIdentifier,
                        "http://127.0.0.1:" + port + '/');
                AuthorityInformationAccess aia = new AuthorityInformationAccess(
                        new AccessDescription(AccessDescription.id_ad_ocsp, ocspName));
                X509Bundle serverCert = new CertificateBuilder()
                        .algorithm(CertificateBuilder.Algorithm.rsa2048)
                        .subject("CN=TargetServer")
                        .addExtensionOctetString("1.3.6.1.5.5.7.1.1", false, aia.getEncoded())
                        .buildIssuedBy(caRoot);

                IoTransport transport = createDefaultTransport();
                DnsNameResolver resolver = createDefaultResolver(transport);
                try {
                    Promise<BasicOCSPResp> promise = transport.eventLoop().newPromise();
                    OcspClient.query(serverCert.getCertificate(), caRoot.getCertificate(), true,
                            transport, resolver, promise);
                    BasicOCSPResp basicOCSPResp = promise.get(10, TimeUnit.SECONDS);

                    // 'null' means certificate is valid
                    assertNull(basicOCSPResp.getResponses()[0].getCertStatus());
                } finally {
                    resolver.close();
                }
            } finally {
                server.close().sync();
            }
        } finally {
            serverGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    /**
     * Once the promise handed to the query is completed (for example because the caller timed out), the connection
     * to the responder must be closed instead of being kept around until the HTTP exchange times out on its own.
     */
    @Test
    void completingThePromiseClosesTheConnectionToTheResponder() throws Exception {
        X509Bundle caRoot = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .subject("CN=TrustedRootCA")
                .setIsCertificateAuthority(true)
                .buildSelfSigned();

        final CountDownLatch requestReceived = new CountDownLatch(1);
        final CountDownLatch connectionClosed = new CountDownLatch(1);
        EventLoopGroup serverGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try {
            // A responder that accepts the request but never answers it.
            Channel server = new ServerBootstrap()
                    .group(serverGroup)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline().addLast(new HttpServerCodec(), new HttpObjectAggregator(64 * 1024),
                                    new SimpleChannelInboundHandler<FullHttpRequest>() {
                                        @Override
                                        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest msg) {
                                            requestReceived.countDown();
                                        }

                                        @Override
                                        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                                            connectionClosed.countDown();
                                            super.channelInactive(ctx);
                                        }
                                    });
                        }
                    })
                    .bind(new InetSocketAddress(NetUtil.LOCALHOST4, 0))
                    .sync().channel();
            try {
                int port = ((InetSocketAddress) server.localAddress()).getPort();
                GeneralName ocspName = new GeneralName(GeneralName.uniformResourceIdentifier,
                        "http://127.0.0.1:" + port + '/');
                AuthorityInformationAccess aia = new AuthorityInformationAccess(
                        new AccessDescription(AccessDescription.id_ad_ocsp, ocspName));
                X509Bundle serverCert = new CertificateBuilder()
                        .algorithm(CertificateBuilder.Algorithm.rsa2048)
                        .subject("CN=TargetServer")
                        .addExtensionOctetString("1.3.6.1.5.5.7.1.1", false, aia.getEncoded())
                        .buildIssuedBy(caRoot);

                IoTransport transport = createDefaultTransport();
                DnsNameResolver resolver = createDefaultResolver(transport);
                try {
                    Promise<BasicOCSPResp> promise = transport.eventLoop().newPromise();
                    OcspClient.query(serverCert.getCertificate(), caRoot.getCertificate(), true,
                            transport, resolver, promise);
                    assertTrue(requestReceived.await(10, TimeUnit.SECONDS), "The responder was not queried");

                    // Give up, like OcspServerCertificateValidator does when the query takes too long.
                    assertTrue(promise.tryFailure(new OCSPException("gave up")));

                    // The HTTP exchange has its own timeout of 10 seconds, so the connection being closed well
                    // before that is the effect of the promise completing.
                    assertTrue(connectionClosed.await(5, TimeUnit.SECONDS),
                            "The connection to the responder must be closed when the promise is completed");
                } finally {
                    resolver.close();
                }
            } finally {
                server.close().sync();
            }
        } finally {
            serverGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    /**
     * Minimal OCSP responder. It answers every request with a signed {@code good} status for the requested
     * certificate and echoes the nonce.
     */
    private static final class LocalOcspResponder extends SimpleChannelInboundHandler<FullHttpRequest> {
        private final X509Bundle issuer;

        LocalOcspResponder(X509Bundle issuer) {
            this.issuer = issuer;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) throws Exception {
            assertThat(request.method()).isEqualTo(HttpMethod.POST);
            assertThat(request.headers().get(HttpHeaderNames.CONTENT_TYPE)).isEqualTo("application/ocsp-request");

            byte[] requestBytes = new byte[request.content().readableBytes()];
            request.content().readBytes(requestBytes);
            OCSPReq ocspReq = new OCSPReq(requestBytes);

            X509CertificateHolder issuerHolder = new JcaX509CertificateHolder(issuer.getCertificate());
            BasicOCSPRespBuilder respBuilder = new BasicOCSPRespBuilder(new RespID(issuerHolder.getSubject()));
            for (Req req : ocspReq.getRequestList()) {
                respBuilder.addResponse(req.getCertID(), CertificateStatus.GOOD);
            }
            Extension nonce = ocspReq.getExtension(OCSPObjectIdentifiers.id_pkix_ocsp_nonce);
            if (nonce != null) {
                respBuilder.setResponseExtensions(new Extensions(nonce));
            }
            ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA")
                    .build(issuer.getKeyPair().getPrivate());
            BasicOCSPResp basicResp = respBuilder.build(
                    signer, new X509CertificateHolder[] { issuerHolder }, new Date());
            byte[] encoded = new OCSPRespBuilder().build(OCSPRespBuilder.SUCCESSFUL, basicResp).getEncoded();

            FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                    Unpooled.wrappedBuffer(encoded));
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/ocsp-response");
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, encoded.length);
            ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            cause.printStackTrace();
            ctx.close();
        }
    }

    @Test
    void validateSignatureWithIncludedChainSucceeds() throws Exception {
        X509Bundle rootIssuer = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .subject("CN=SomeRootCA")
                .setIsCertificateAuthority(true)
                .buildSelfSigned();

        X509Bundle intermediateIssuer = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .subject("CN=SomeIntermediateCA")
                .setIsCertificateAuthority(true)
                .buildIssuedBy(rootIssuer);

        X509Bundle ocspResponder = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .subject("CN=SomeOCSPResponder")
                .addExtendedKeyUsageOcspSigning()
                .buildIssuedBy(intermediateIssuer);

        // Create actual OCSP response with the responder's certificate
        X509CertificateHolder responderHolder = new JcaX509CertificateHolder(ocspResponder.getCertificate());
        X509CertificateHolder intermediateHolder = new JcaX509CertificateHolder(intermediateIssuer.getCertificate());

        // Create a minimal BasicOCSPResp that contains the certificate chain
        BasicOCSPResp resp = createBasicOcspResponse(
                ocspResponder,
                new X509CertificateHolder[]{responderHolder, intermediateHolder}
        );

        assertDoesNotThrow(() -> OcspClient.validateSignature(resp, intermediateIssuer.getCertificate()));
    }

    @Test
    void validateSignatureWithInvalidChainThrows() throws Exception {
        // Build an unrelated responder chain so nothing is signed by the provided issuer (using RSA)
        X509Bundle issuerBundle = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .subject("CN=Issuer")
                .setIsCertificateAuthority(true)
                .buildSelfSigned();

        // Different CA
        X509Bundle otherRoot = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .subject("CN=SomeRootCA")
                .setIsCertificateAuthority(true)
                .buildSelfSigned();

        X509Bundle otherIntermediate = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .subject("CN=SomeIntermediateCA")
                .setIsCertificateAuthority(true)
                .buildIssuedBy(otherRoot);

        X509Bundle otherResponder = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .subject("CN=SomeResponder")
                .buildIssuedBy(otherIntermediate);

        X509CertificateHolder responderHolder = new JcaX509CertificateHolder(otherResponder.getCertificate());
        X509CertificateHolder intermediateHolder = new JcaX509CertificateHolder(otherIntermediate.getCertificate());

        // Create actual OCSP response with untrusted chain
        BasicOCSPResp resp = createBasicOcspResponse(
                otherResponder,
                new X509CertificateHolder[]{responderHolder, intermediateHolder}
        );

        assertThrows(OCSPException.class, () ->
                OcspClient.validateSignature(resp, issuerBundle.getCertificate())
        );
    }

    @Test
    void findIssuerReturnsTrustAnchorThatIssuedLeaf() throws Exception {
        X509Bundle root = ecRoot("CN=TrustedRootCA");
        X509Bundle leaf = ecLeaf("CN=Leaf", root);

        assertThat(OcspClient.findIssuer(leaf.getCertificatePathWithRoot(), anchors(root)))
            .isEqualTo(root.getCertificate());
        assertThat(OcspClient.findIssuer(new Certificate[] { leaf.getCertificate() }, anchors(root)))
            .isEqualTo(root.getCertificate());
    }

    @Test
    void findIssuerReturnsIntermediateThatIssuedLeaf() throws Exception {
        X509Bundle root = ecRoot("CN=TrustedRootCA");
        X509Bundle intermediate = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.ecp256)
            .subject("CN=IntermediateCA")
            .setIsCertificateAuthority(true)
            .buildIssuedBy(root);
        X509Bundle leaf = ecLeaf("CN=Leaf", intermediate);

        assertThat(OcspClient.findIssuer(leaf.getCertificatePath(), anchors(root)))
            .isEqualTo(intermediate.getCertificate());
    }

    @Test
    void findIssuerRejectsIntermediateThatWasNotSent() throws Exception {
        X509Bundle root = ecRoot("CN=TrustedRootCA");
        X509Bundle intermediate = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.ecp256)
            .subject("CN=IntermediateCA")
            .setIsCertificateAuthority(true)
            .buildIssuedBy(root);
        X509Bundle leaf = ecLeaf("CN=Leaf", intermediate);

        assertThatThrownBy(() -> OcspClient.findIssuer(
            new Certificate[] { leaf.getCertificate() }, anchors(root)))
            .isInstanceOf(CertificateException.class);
    }

    @Test
    void findIssuerIgnoresUnrelatedCertificateAtPositionOne() throws Exception {
        X509Bundle root = ecRoot("CN=TrustedRootCA");
        X509Bundle leaf = ecLeaf("CN=Leaf", root);
        X509Bundle forged = ecRoot("CN=ForgedCA");

        assertThat(OcspClient.findIssuer(
            new Certificate[] { leaf.getCertificate(), forged.getCertificate() }, anchors(root)))
            .isEqualTo(root.getCertificate());
    }

    @Test
    void findIssuerIgnoresCertificateWithSameNameButDifferentKey() throws Exception {
        X509Bundle root = ecRoot("CN=TrustedRootCA");
        X509Bundle leaf = ecLeaf("CN=Leaf", root);
        // Same subject as the real issuer, but not the key that signed the leaf.
        X509Bundle impostor = ecRoot("CN=TrustedRootCA");

        assertThat(OcspClient.findIssuer(
            new Certificate[] { leaf.getCertificate(), impostor.getCertificate() }, anchors(root)))
            .isEqualTo(root.getCertificate());
    }

    @Test
    void findIssuerRejectsIssuerThatIsNotTrusted() throws Exception {
        X509Bundle root = ecRoot("CN=TrustedRootCA");
        X509Bundle leaf = ecLeaf("CN=Leaf", root);
        X509Bundle otherRoot = ecRoot("CN=OtherRootCA");

        // The chain contains the real issuer, but it is not what the trust manager trusts.
        assertThatThrownBy(() -> OcspClient.findIssuer(leaf.getCertificatePathWithRoot(), anchors(otherRoot)))
            .isInstanceOf(CertificateException.class);
    }

    @Test
    void findIssuerRejectsMissingTrustAnchors() throws Exception {
        X509Bundle root = ecRoot("CN=TrustedRootCA");
        X509Bundle leaf = ecLeaf("CN=Leaf", root);

        assertThatThrownBy(() -> OcspClient.findIssuer(leaf.getCertificatePathWithRoot(), new X509Certificate[0]))
            .isInstanceOf(CertificateException.class);
    }

    @Test
    void findIssuerRejectsTrustAnchorAsEndEntityCertificate() throws Exception {
        X509Bundle root = ecRoot("CN=TrustedRootCA");

        assertThatThrownBy(() -> OcspClient.findIssuer(new Certificate[] { root.getCertificate() }, anchors(root)))
            .isInstanceOf(CertificateException.class);
    }

    private static X509Bundle ecRoot(String subject) throws Exception {
        return new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.ecp256)
            .subject(subject)
            .setIsCertificateAuthority(true)
            .buildSelfSigned();
    }

    private static X509Bundle ecLeaf(String subject, X509Bundle issuer) throws Exception {
        return new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.ecp256)
            .subject(subject)
            .buildIssuedBy(issuer);
    }

    private static X509Certificate[] anchors(X509Bundle... roots) {
        X509Certificate[] anchors = new X509Certificate[roots.length];
        for (int i = 0; i < roots.length; i++) {
            anchors[i] = roots[i].getCertificate();
        }
        return anchors;
    }

    @Test
    void validateDelegateResponderWithoutEkuMustThrow() throws Exception {
        X509Bundle caRoot = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.rsa2048)
            .subject("CN=TrustedRootCA")
            .setIsCertificateAuthority(true)
            .buildSelfSigned();

        X509Bundle badActorCert = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.rsa2048)
            .subject("CN=BadActorServer")
            .buildIssuedBy(caRoot);

        X509CertificateHolder badActorHolder = new JcaX509CertificateHolder(badActorCert.getCertificate());

        BasicOCSPResp forgedResponse = createBasicOcspResponse(
            badActorCert,
            new X509CertificateHolder[]{badActorHolder}
        );

        assertThatThrownBy(() -> OcspClient.validateSignature(forgedResponse, caRoot.getCertificate()))
            .isInstanceOf(OCSPException.class)
            .hasMessageContaining("OCSP Responder is not authorized to sign OCSP responses");
    }

    @Test
    void validateDirectResponderWithoutEkuMustNotThrow() throws Exception {
        X509Bundle caRoot = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.rsa2048)
            .subject("CN=TrustedRootCA")
            .setIsCertificateAuthority(true)
            .buildSelfSigned();

        BasicOCSPResp response = createBasicOcspResponse(
            caRoot,
            new X509CertificateHolder[]{new JcaX509CertificateHolder(caRoot.getCertificate())}
        );

        assertDoesNotThrow(() -> OcspClient.validateSignature(response, caRoot.getCertificate()));
    }

    @Test
    void validateSignatureWithReissuedIssuerCertificateSucceeds() throws Exception {
        X509Bundle caRoot = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.rsa2048)
            .subject("CN=TrustedRootCA")
            .setIsCertificateAuthority(true)
            .buildSelfSigned();

        X509Bundle reissuedCaRoot = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.rsa2048)
            .subject("CN=TrustedRootCA")
            .setIsCertificateAuthority(true)
            .keyPair(caRoot.getKeyPair())
            .buildIssuedBy(caRoot);

        assertThat(caRoot.getCertificate()).isNotEqualTo(reissuedCaRoot.getCertificate());

        X509CertificateHolder reissuedHolder = new JcaX509CertificateHolder(reissuedCaRoot.getCertificate());
        BasicOCSPResp resp = createBasicOcspResponse(reissuedCaRoot, new X509CertificateHolder[]{reissuedHolder});

        assertDoesNotThrow(() -> OcspClient.validateSignature(resp, caRoot.getCertificate()));
    }

    @Test
    void validateSignatureWithIndirectlyIssuedResponderThrows() throws Exception {
        X509Bundle caRoot = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.rsa2048)
            .subject("CN=TrustedRootCA")
            .setIsCertificateAuthority(true)
            .buildSelfSigned();

        // Chains up to caRoot, but did not issue the certificate in question.
        X509Bundle intermediateCa = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.rsa2048)
            .subject("CN=SomeIntermediateCA")
            .setIsCertificateAuthority(true)
            .buildIssuedBy(caRoot);

        X509Bundle indirectResponder = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.rsa2048)
            .subject("CN=IndirectOCSPResponder")
            .addExtendedKeyUsageOcspSigning()
            .buildIssuedBy(intermediateCa);

        X509CertificateHolder responderHolder = new JcaX509CertificateHolder(indirectResponder.getCertificate());
        X509CertificateHolder intermediateHolder = new JcaX509CertificateHolder(intermediateCa.getCertificate());

        BasicOCSPResp forgedResponse = createBasicOcspResponse(indirectResponder,
            new X509CertificateHolder[]{responderHolder, intermediateHolder});

        assertThrows(OCSPException.class,
            () -> OcspClient.validateSignature(forgedResponse, caRoot.getCertificate()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"unrelated-certificate", "non-basic-response-type", "null-response-bytes"})
    void testCertIdBypass(String scenario) throws Exception {
        X509Bundle caRoot = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .subject("CN=TrustedRootCA")
                .setIsCertificateAuthority(true)
                .buildSelfSigned();

        GeneralName ocspName = new GeneralName(GeneralName.uniformResourceIdentifier, "http://localhost/");
        AuthorityInformationAccess aia = new AuthorityInformationAccess(
                new AccessDescription(AccessDescription.id_ad_ocsp, ocspName));
        X509Bundle targetCert = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .subject("CN=TargetServer")
                .addExtensionOctetString("1.3.6.1.5.5.7.1.1", false, aia.getEncoded())
                .buildIssuedBy(caRoot);

        byte[] forgedResponseEncoded = forgedResponse(scenario, caRoot);
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        try {
            IoTransport transport = IoTransport.create(group.next(), () -> {
                NioSocketChannel channel = new NioSocketChannel();
                channel.pipeline().addFirst(new ChannelOutboundHandlerAdapter() {
                    @Override
                    public void connect(ChannelHandlerContext ctx, SocketAddress remoteAddress,
                                        SocketAddress localAddress, ChannelPromise promise) {
                        promise.setSuccess();

                        ctx.executor().execute(() -> {
                            ctx.pipeline().fireChannelActive();
                            DefaultFullHttpResponse httpResponse = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                                    HttpResponseStatus.OK, Unpooled.wrappedBuffer(forgedResponseEncoded));
                            httpResponse.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/ocsp-response");
                            httpResponse.headers().set(HttpHeaderNames.CONTENT_LENGTH,
                                    httpResponse.content().readableBytes());

                            ctx.pipeline().fireChannelRead(httpResponse);
                        });
                    }
                });
                return channel;
            }, NioDatagramChannel::new);

            DnsNameResolver resolver = OcspServerCertificateValidator.createDefaultResolver(transport);
            Promise<BasicOCSPResp> promise = transport.eventLoop().newPromise();
            OcspClient.query(
                    targetCert.getCertificate(), caRoot.getCertificate(), false,
                    transport, resolver, promise);

            promise.await();

            assertFalse(promise.isSuccess());
            resolver.close();
        } finally {
            group.shutdownGracefully();
        }
    }

    private static byte[] forgedResponse(String scenario, X509Bundle caRoot) throws Exception {
        if ("non-basic-response-type".equals(scenario)) {
            ResponseBytes responseBytes = new ResponseBytes(
                                       new ASN1ObjectIdentifier("1.2.3.4.5"),
                    new DEROctetString(new byte[]{ 0x30, 0x00 }));
                        return new OCSPResponse(new OCSPResponseStatus(OCSPResponseStatus.SUCCESSFUL), responseBytes)
                                        .getEncoded();
        }
        if ("null-response-bytes".equals(scenario)) {
            return new OCSPResponse(new OCSPResponseStatus(OCSPResponseStatus.UNAUTHORIZED), null).getEncoded();
        }
        X509CertificateHolder caHolder = new JcaX509CertificateHolder(caRoot.getCertificate());
        BasicOCSPResp forgedBasicResp = createBasicOcspResponse(caRoot, new X509CertificateHolder[]{caHolder});
        return new OCSPRespBuilder().build(OCSPRespBuilder.SUCCESSFUL, forgedBasicResp).getEncoded();
    }

    private static BasicOCSPResp createBasicOcspResponse(X509Bundle responderBundle,
                                                         X509CertificateHolder[] certChain) throws Exception {
        X509Bundle dummyCert = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.rsa2048)
                .subject("CN=DummyCert")
                .setIsCertificateAuthority(true)
                .buildSelfSigned();

        // Create certificate ID for OCSP response
        CertificateID certId = new CertificateID(
                new JcaDigestCalculatorProviderBuilder().build().get(CertificateID.HASH_SHA1),
                new JcaX509CertificateHolder(dummyCert.getCertificate()),
                dummyCert.getCertificate().getSerialNumber()
        );

        // Create response builder with responder ID based on certificate
        X509CertificateHolder responderHolder = new JcaX509CertificateHolder(responderBundle.getCertificate());
        RespID respID = new RespID(responderHolder.getSubject());

        BasicOCSPRespBuilder respBuilder = new BasicOCSPRespBuilder(respID);

        // Add response for the certificate (status: good)
        respBuilder.addResponse(certId, CertificateStatus.GOOD);

        // Build and sign the response with the responder's private key
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA")
                .build(responderBundle.getKeyPair().getPrivate());

        return respBuilder.build(signer, certChain, new Date());
    }
}
