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
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.ssl.ocsp.OcspTestUtil.CertAndKey;
import io.netty.resolver.dns.DnsNameResolver;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.Promise;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder;
import org.bouncycastle.cert.ocsp.BasicOCSPResp;
import org.bouncycastle.cert.ocsp.BasicOCSPRespBuilder;
import org.bouncycastle.cert.ocsp.CertificateID;
import org.bouncycastle.cert.ocsp.CertificateStatus;
import org.bouncycastle.cert.ocsp.OCSPException;
import org.bouncycastle.cert.ocsp.RespID;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaDigestCalculatorProviderBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.netty.handler.ssl.ocsp.OcspServerCertificateValidator.createDefaultResolver;
import static io.netty.handler.ssl.ocsp.OcspTestUtil.buildCertificate;
import static io.netty.handler.ssl.ocsp.OcspTestUtil.ocspUrlExtension;
import static io.netty.handler.ssl.ocsp.OcspTestUtil.startOcspResponder;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OcspClientTest {

    @Test
    void simpleOcspQueryTest() throws Exception {
        CertAndKey caRoot = buildCertificate("CN=TrustedRootCA", true, null);

        EventLoopGroup serverGroup = new NioEventLoopGroup(1);
        try {
            // Start a local OCSP responder so the test never leaves the loopback interface.
            Channel server = startOcspResponder(serverGroup, caRoot);
            try {
                CertAndKey serverCert = buildCertificate("CN=TargetServer", false, caRoot,
                        ocspUrlExtension(server));

                DnsNameResolver resolver = createDefaultResolver(IoTransport.DEFAULT);
                try {
                    Promise<BasicOCSPResp> promise = IoTransport.DEFAULT.eventLoop().newPromise();
                    OcspClient.query(serverCert.certificate, caRoot.certificate, true,
                            IoTransport.DEFAULT, resolver, promise);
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
        CertAndKey caRoot = buildCertificate("CN=TrustedRootCA", true, null);

        final CountDownLatch requestReceived = new CountDownLatch(1);
        final CountDownLatch connectionClosed = new CountDownLatch(1);
        EventLoopGroup serverGroup = new NioEventLoopGroup(1);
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
                    .bind(NetUtil.LOCALHOST4, 0)
                    .sync().channel();
            try {
                CertAndKey serverCert = buildCertificate("CN=TargetServer", false, caRoot,
                        ocspUrlExtension(server));

                DnsNameResolver resolver = createDefaultResolver(IoTransport.DEFAULT);
                try {
                    Promise<BasicOCSPResp> promise = IoTransport.DEFAULT.eventLoop().newPromise();
                    OcspClient.query(serverCert.certificate, caRoot.certificate, true,
                            IoTransport.DEFAULT, resolver, promise);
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

    @Test
    void validateSignatureWithInvalidChainThrows() throws Exception {
        // Build an unrelated responder chain so nothing is signed by the provided issuer (using RSA)
        final CertAndKey issuerBundle = buildCertificate("CN=Issuer", true, null);

        // Different CA
        CertAndKey otherRoot = buildCertificate("CN=SomeRootCA", true, null);
        CertAndKey otherIntermediate = buildCertificate("CN=SomeIntermediateCA", true, otherRoot);
        CertAndKey otherResponder = buildCertificate("CN=SomeResponder", false, otherIntermediate);

        X509CertificateHolder responderHolder = new JcaX509CertificateHolder(otherResponder.certificate);
        X509CertificateHolder intermediateHolder = new JcaX509CertificateHolder(otherIntermediate.certificate);

        // Create actual OCSP response with untrusted chain
        final BasicOCSPResp resp = createBasicOcspResponse(
                otherResponder,
                new X509CertificateHolder[]{responderHolder, intermediateHolder}
        );

        assertThrows(OCSPException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                OcspClient.validateSignature(resp, issuerBundle.certificate);
            }
        });
    }

    @Test
    void findIssuerReturnsTrustAnchorThatIssuedLeaf() throws Exception {
        CertAndKey root = buildCertificate("CN=TrustedRootCA", true, null);
        CertAndKey leaf = buildCertificate("CN=Leaf", false, root);

        assertEquals(root.certificate, OcspClient.findIssuer(
                new Certificate[] { leaf.certificate, root.certificate }, anchors(root)));
        assertEquals(root.certificate, OcspClient.findIssuer(
                new Certificate[] { leaf.certificate }, anchors(root)));
    }

    @Test
    void findIssuerReturnsIntermediateThatIssuedLeaf() throws Exception {
        CertAndKey root = buildCertificate("CN=TrustedRootCA", true, null);
        CertAndKey intermediate = buildCertificate("CN=IntermediateCA", true, root);
        CertAndKey leaf = buildCertificate("CN=Leaf", false, intermediate);

        assertEquals(intermediate.certificate, OcspClient.findIssuer(
                new Certificate[] { leaf.certificate, intermediate.certificate }, anchors(root)));
    }

    @Test
    void findIssuerRejectsIntermediateThatWasNotSent() throws Exception {
        CertAndKey root = buildCertificate("CN=TrustedRootCA", true, null);
        CertAndKey intermediate = buildCertificate("CN=IntermediateCA", true, root);
        final CertAndKey leaf = buildCertificate("CN=Leaf", false, intermediate);
        final X509Certificate[] anchors = anchors(root);

        assertThrows(CertificateException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                OcspClient.findIssuer(new Certificate[] { leaf.certificate }, anchors);
            }
        });
    }

    @Test
    void findIssuerIgnoresUnrelatedCertificateAtPositionOne() throws Exception {
        CertAndKey root = buildCertificate("CN=TrustedRootCA", true, null);
        CertAndKey leaf = buildCertificate("CN=Leaf", false, root);
        CertAndKey forged = buildCertificate("CN=ForgedCA", true, null);

        assertEquals(root.certificate, OcspClient.findIssuer(
                new Certificate[] { leaf.certificate, forged.certificate }, anchors(root)));
    }

    @Test
    void findIssuerIgnoresCertificateWithSameNameButDifferentKey() throws Exception {
        CertAndKey root = buildCertificate("CN=TrustedRootCA", true, null);
        CertAndKey leaf = buildCertificate("CN=Leaf", false, root);
        // Same subject as the real issuer, but not the key that signed the leaf.
        CertAndKey impostor = buildCertificate("CN=TrustedRootCA", true, null);

        assertEquals(root.certificate, OcspClient.findIssuer(
                new Certificate[] { leaf.certificate, impostor.certificate }, anchors(root)));
    }

    @Test
    void findIssuerRejectsIssuerThatIsNotTrusted() throws Exception {
        CertAndKey root = buildCertificate("CN=TrustedRootCA", true, null);
        final CertAndKey leaf = buildCertificate("CN=Leaf", false, root);
        final X509Certificate[] anchors = anchors(buildCertificate("CN=OtherRootCA", true, null));
        final X509Certificate rootCertificate = root.certificate;

        // The chain contains the real issuer, but it is not what the trust manager trusts.
        assertThrows(CertificateException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                OcspClient.findIssuer(new Certificate[] { leaf.certificate, rootCertificate }, anchors);
            }
        });
    }

    @Test
    void findIssuerRejectsMissingTrustAnchors() throws Exception {
        CertAndKey root = buildCertificate("CN=TrustedRootCA", true, null);
        final CertAndKey leaf = buildCertificate("CN=Leaf", false, root);
        final X509Certificate rootCertificate = root.certificate;

        assertThrows(CertificateException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                OcspClient.findIssuer(new Certificate[] { leaf.certificate, rootCertificate },
                        new X509Certificate[0]);
            }
        });
    }

    @Test
    void findIssuerRejectsTrustAnchorAsEndEntityCertificate() throws Exception {
        final CertAndKey root = buildCertificate("CN=TrustedRootCA", true, null);
        final X509Certificate[] anchors = anchors(root);

        assertThrows(CertificateException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                OcspClient.findIssuer(new Certificate[] { root.certificate }, anchors);
            }
        });
    }

    private static X509Certificate[] anchors(CertAndKey... roots) {
        X509Certificate[] anchors = new X509Certificate[roots.length];
        for (int i = 0; i < roots.length; i++) {
            anchors[i] = roots[i].certificate;
        }
        return anchors;
    }

    private static BasicOCSPResp createBasicOcspResponse(CertAndKey responderBundle,
                                                         X509CertificateHolder[] certChain) throws Exception {
        CertAndKey dummyCert = buildCertificate("CN=DummyCert", true, null);

        // Create certificate ID for OCSP response
        CertificateID certId = new CertificateID(
                new JcaDigestCalculatorProviderBuilder().build().get(CertificateID.HASH_SHA1),
                new JcaX509CertificateHolder(dummyCert.certificate),
                dummyCert.certificate.getSerialNumber()
        );

        // Create response builder with responder ID based on certificate
        X509CertificateHolder responderHolder = new JcaX509CertificateHolder(responderBundle.certificate);
        RespID respID = new RespID(responderHolder.getSubject());

        BasicOCSPRespBuilder respBuilder = new BasicOCSPRespBuilder(respID);

        // Add response for the certificate (status: good)
        respBuilder.addResponse(certId, CertificateStatus.GOOD);

        // Build and sign the response with the responder's private key
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA")
                .build(responderBundle.keyPair.getPrivate());

        return respBuilder.build(signer, certChain, new Date());
    }
}
