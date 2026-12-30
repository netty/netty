/*
 * Copyright 2024 The Netty Project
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
package io.netty.pkitesting;

import io.netty.pkitesting.CertificateBuilder.Algorithm;
import io.netty.pkitesting.CertificateBuilder.KeyUsage;
import io.netty.util.internal.PlatformDependent;

import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigInteger;
import java.security.KeyPair;
import java.security.NoSuchAlgorithmException;
import java.security.Provider;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertPathBuilder;
import java.security.cert.CertificateException;
import java.security.cert.PKIXBuilderParameters;
import java.security.cert.PKIXRevocationChecker;
import java.security.cert.TrustAnchor;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.OptionalInt;
import java.util.TreeSet;
import javax.net.ssl.CertPathTrustManagerParameters;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import javax.security.auth.x500.X500Principal;

import static java.time.temporal.ChronoUnit.DAYS;
import static java.time.temporal.ChronoUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class CertificateBuilderTest {
    private static final Instant NOW = Instant.now();
    private static final String SUBJECT = "CN=netty.io, O=Netty";
    private static final CertificateBuilder BASE = new CertificateBuilder()
            .notBefore(NOW.minus(1, DAYS))
            .notAfter(NOW.plus(1, DAYS))
            .subject(SUBJECT);
    private static final SecureRandom RNG = new SecureRandom();

    @ParameterizedTest
    @EnumSource
    void createCertOfEveryKeyType(Algorithm algorithm) throws Exception {
        // Assume that RSA 4096 and RSA 8192 work if the other RSA bit-widths work.
        // These big keys just take too long to test with.
        assumeTrue(algorithm != Algorithm.rsa4096 && algorithm != Algorithm.rsa8192);
        assumeTrue(algorithm.isSupported());
        assumeTrue(algorithm.supportSigning());

        X509Bundle bundle = BASE.copy()
                .algorithm(algorithm)
                .setIsCertificateAuthority(true)
                .buildSelfSigned();
        X509Certificate cert = bundle.getCertificate();
        assertTrue(bundle.isCertificateAuthority());
        assertTrue(bundle.isSelfSigned());
        assertThat(cert.getSubjectX500Principal()).isEqualTo(new X500Principal(SUBJECT));
    }

    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.MATCH_ANY, names = {"ed.*", "mlDsa.*", "slhDsa.*"})
    void signatureOidMustMatchPublicKeyOid(Algorithm algorithm) throws Exception {
        assumeTrue(algorithm.isSupported());

        X509Certificate cert = BASE.copy()
                .algorithm(algorithm)
                .setIsCertificateAuthority(true)
                .buildSelfSigned()
                .getCertificate();

        // These algorithms use the same OID for their public keys and their signatures.
        SubjectPublicKeyInfo keyInfo = SubjectPublicKeyInfo.getInstance(cert.getPublicKey().getEncoded());
        assertThat(cert.getSigAlgOID()).isEqualTo(keyInfo.getAlgorithm().getAlgorithm().getId());
    }

    @ParameterizedTest
    @EnumSource
    void createKeyPairOfEveryKeyType(Algorithm algorithm) throws Exception {
        // Assume that RSA 4096 and RSA 8192 work if the other RSA bit-widths work.
        // These big keys just take too long to test with.
        assumeTrue(algorithm != Algorithm.rsa4096 && algorithm != Algorithm.rsa8192);
        assumeTrue(algorithm.isSupported());

        KeyPair keyPair = algorithm.generateKeyPair(RNG, null);
        assertNotNull(keyPair);
        assertNotNull(keyPair.getPrivate());
        assertNotNull(keyPair.getPublic());
    }

    @ParameterizedTest
    @EnumSource(names = {"ecp256", "ecp384", "rsa2048", "rsa3072"})
    void createKeyPairWithProvider(Algorithm algorithm) throws Exception {
        assumeTrue(algorithm.isSupported());

        KeyPair keyPair = algorithm.generateKeyPair(RNG, new BouncyCastleProvider());
        assertNotNull(keyPair);
        assertNotNull(keyPair.getPrivate());
        assertNotNull(keyPair.getPublic());
    }

    @EnabledForJreRange(
            min = JRE.JAVA_24,
            disabledReason = "ML-KEM is only supported in Java 24 onwards")
    @ParameterizedTest
    @EnumSource(names = {"mlKem512", "mlKem768", "mlKem1024"})
    void createMlKemCerts(Algorithm algorithm) throws Exception {
        CertificateBuilder mlKemBuilder = BASE.copy()
                .algorithm(algorithm);

        // ML-KEM cannot be used to sign itself
        assertThrows(IllegalStateException.class, () -> {
            mlKemBuilder.copy().setIsCertificateAuthority(true).buildSelfSigned();
        });

        CertificateBuilder mlDsaBuilder = BASE.copy()
                .algorithm(Algorithm.mlDsa44);
        X509Bundle issuer = mlDsaBuilder
                .subject("CN=issuer.netty.io, O=Netty")
                .setIsCertificateAuthority(true)
                .buildSelfSigned();

        // ML-KEM can be signed by others
        X509Bundle mlKemBundle = mlKemBuilder.buildIssuedBy(issuer);

        X509Certificate cert = mlKemBundle.getCertificate();
        assertFalse(mlKemBundle.isCertificateAuthority());
        assertFalse(mlKemBundle.isSelfSigned());
        assertThat(cert.getSubjectX500Principal()).isEqualTo(new X500Principal(SUBJECT));

        // ML-KEM cannot sign others
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> {
            mlDsaBuilder.buildIssuedBy(mlKemBundle);
        });
        assertThat(e).hasMessageContaining("cannot be used for signing");
    }

    @ParameterizedTest
    @EnabledForJreRange(
            max = JRE.JAVA_11,
            disabledReason = "EdXxx are supported in recent Java version")
    @EnumSource(names = {"ed25519", "ed448"})
    void createEdCertsWithProvider(Algorithm algorithm) throws Exception {
        CertificateBuilder builder = BASE.copy()
                .algorithm(algorithm)
                .provider(new BouncyCastleJsseProvider());

        CertificateBuilder mlDsaBuilder = BASE.copy()
                .algorithm(Algorithm.rsa2048);
        X509Bundle issuer = mlDsaBuilder
                .subject("CN=issuer.netty.io, O=Netty")
                .setIsCertificateAuthority(true)
                .buildSelfSigned();

        // edXxx are not supported by BouncyCastleJsseProvider
        assertThrows(NoSuchAlgorithmException.class,
            () -> builder.buildIssuedBy(issuer));
    }

    @Test
    void createCertIssuedBySameAlgorithm() throws Exception {
        CertificateBuilder builder = BASE.copy().ecp256();
        X509Bundle root = builder.copy()
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign)
                .setIsCertificateAuthority(true)
                .buildSelfSigned();
        X509Bundle leaf = builder.copy()
                .subject("CN=leaf.netty.io, O=Netty")
                .buildIssuedBy(root);
        assertThat(leaf.getCertificate().getSubjectX500Principal()).isEqualTo(
                new X500Principal("CN=leaf.netty.io, O=Netty"));
        assertThat(leaf.getCertificate().getIssuerX500Principal()).isEqualTo(
                new X500Principal(SUBJECT));

        Signature signature = Signature.getInstance(leaf.getCertificate().getSigAlgName());
        signature.initVerify(root.getCertificate());
        signature.update(leaf.getCertificate().getTBSCertificate());
        assertTrue(signature.verify(leaf.getCertificate().getSignature()));
    }

    @Test
    void createCertIssuedByDifferentAlgorithmEcp384vsEcp256() throws Exception {
        X509Bundle root = BASE.copy()
                .algorithm(Algorithm.ecp384)
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign)
                .setIsCertificateAuthority(true)
                .buildSelfSigned();
        X509Bundle leaf = BASE.copy()
                .ecp256()
                .subject("CN=leaf.netty.io, O=Netty")
                .buildIssuedBy(root);
        assertThat(leaf.getCertificate().getSubjectX500Principal()).isEqualTo(
                new X500Principal("CN=leaf.netty.io, O=Netty"));
        assertThat(leaf.getCertificate().getIssuerX500Principal()).isEqualTo(
                new X500Principal(SUBJECT));

        Signature signature = Signature.getInstance(leaf.getCertificate().getSigAlgName());
        signature.initVerify(root.getCertificate());
        signature.update(leaf.getCertificate().getTBSCertificate());
        assertTrue(signature.verify(leaf.getCertificate().getSignature()));
    }

    @Test
    void createCertIssuedByDifferentAlgorithmEcp256vsRsa2048() throws Exception {
        X509Bundle root = BASE.copy()
                .ecp256()
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign)
                .setIsCertificateAuthority(true)
                .buildSelfSigned();
        X509Bundle leaf = BASE.copy()
                .rsa2048()
                .subject("CN=leaf.netty.io, O=Netty")
                .buildIssuedBy(root);
        assertThat(leaf.getCertificate().getSubjectX500Principal()).isEqualTo(
                new X500Principal("CN=leaf.netty.io, O=Netty"));
        assertThat(leaf.getCertificate().getIssuerX500Principal()).isEqualTo(
                new X500Principal(SUBJECT));

        Signature signature = Signature.getInstance(leaf.getCertificate().getSigAlgName());
        signature.initVerify(root.getCertificate());
        signature.update(leaf.getCertificate().getTBSCertificate());
        assertTrue(signature.verify(leaf.getCertificate().getSignature()));
    }

    @Test
    void createCertIssuedByDifferentAlgorithmEd25519vEcp256() throws Exception {
        X509Bundle root = BASE.copy()
                .algorithm(Algorithm.ed25519)
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign)
                .setIsCertificateAuthority(true)
                .buildSelfSigned();
        X509Bundle leaf = BASE.copy()
                .ecp256()
                .subject("CN=leaf.netty.io, O=Netty")
                .buildIssuedBy(root);
        assertThat(leaf.getCertificate().getSubjectX500Principal()).isEqualTo(
                new X500Principal("CN=leaf.netty.io, O=Netty"));
        assertThat(leaf.getCertificate().getIssuerX500Principal()).isEqualTo(
                new X500Principal(SUBJECT));

        Signature signature = Algorithms.signature(leaf.getCertificate().getSigAlgName(), null);
        signature.initVerify(root.getCertificate());
        signature.update(leaf.getCertificate().getTBSCertificate());
        assertTrue(signature.verify(leaf.getCertificate().getSignature()));
    }

    @Test
    void createCertIssuedByDifferentAlgorithmEd448vEcp256() throws Exception {
        X509Bundle root = BASE.copy()
                .algorithm(Algorithm.ed448)
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign)
                .setIsCertificateAuthority(true)
                .buildSelfSigned();
        X509Bundle leaf = BASE.copy()
                .ecp256()
                .subject("CN=leaf.netty.io, O=Netty")
                .buildIssuedBy(root);
        assertThat(leaf.getCertificate().getSubjectX500Principal()).isEqualTo(
                new X500Principal("CN=leaf.netty.io, O=Netty"));
        assertThat(leaf.getCertificate().getIssuerX500Principal()).isEqualTo(
                new X500Principal(SUBJECT));

        Signature signature = Algorithms.signature(leaf.getCertificate().getSigAlgName(), null);
        signature.initVerify(root.getCertificate());
        signature.update(leaf.getCertificate().getTBSCertificate());
        assertTrue(signature.verify(leaf.getCertificate().getSignature()));
    }

    @Test
    void createCertificateWithSans() throws Exception {
        X509Bundle root = BASE.copy()
                .setIsCertificateAuthority(true)
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign)
                .buildSelfSigned();
        X509Bundle leaf = BASE.copy()
                .subject("CN=leaf.netty.io")
                .addSanDirectoryName("CN=san.leaf.netty.io")
                .addSanDnsName("san-1.leaf.netty.io")
                .addSanDnsName("san-2.leaf.netty.io")
                .addSanIpAddress("192.0.2.1") // RFC 5737 example IP
                .addSanRfc822Name("san@netty.io")
                .addSanRegisteredId("1.2.840.113635.100.1.2.42")
                .addSanUriName("spiffe://netty.io/example/san")
                .addSanOtherName("1.2.840.113635.100.1.2.42", new byte[] {0x01, 0x01, 0x00})
                .buildIssuedBy(root);
        X509Certificate cert = leaf.getCertificate();
        assertEquals(new X500Principal("CN=leaf.netty.io"), cert.getSubjectX500Principal());
        List<List<?>> sans = new ArrayList<>(cert.getSubjectAlternativeNames());
        assertThat(sans).hasSize(8);
        assertThat(sans.get(0)).isEqualTo(Arrays.asList(4, "CN=san.leaf.netty.io"));
        assertThat(sans.get(1)).isEqualTo(Arrays.asList(2, "san-1.leaf.netty.io"));
        assertThat(sans.get(2)).isEqualTo(Arrays.asList(2, "san-2.leaf.netty.io"));
        assertThat(sans.get(3)).isEqualTo(Arrays.asList(7, "192.0.2.1"));
        assertThat(sans.get(4)).isEqualTo(Arrays.asList(1, "san@netty.io"));
        assertThat(sans.get(5)).isEqualTo(Arrays.asList(8, "1.2.840.113635.100.1.2.42"));
        assertThat(sans.get(6)).isEqualTo(Arrays.asList(6, "spiffe://netty.io/example/san"));
        assertThat(sans.get(7).get(0)).isEqualTo(0);
        if (PlatformDependent.javaVersion() >= 19) {
            assertThat(sans.get(7).get(1)).isEqualTo(new byte[] {
                    48, 17, 6, 10, 42, -122, 72, -122, -9, 99, 100, 1, 2, 42, -96, 3, 1, 1, 0 });
        } else {
            // Java versions older than 19 re-encode the value in an extra context-constructed tag, the {-96, 5} bit.
            assertThat(sans.get(7).get(1)).isEqualTo(new byte[] {
                    48, 19, 6, 10, 42, -122, 72, -122, -9, 99, 100, 1, 2, 42, -96, 5, -96, 3, 1, 1, 0 });
        }
        if (sans.get(7).size() > 2) {
            assertThat(sans.get(7).get(2)).isEqualTo("1.2.840.113635.100.1.2.42");
            assertThat(sans.get(7).get(3)).isEqualTo(new byte[]{0x01, 0x01, 0x00});
        }
    }

    @Test
    void createCertificteWithExtendedKeyUsage() throws Exception {
        CertificateBuilder builder = BASE.copy()
                .setIsCertificateAuthority(true)
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign)
                .addExtendedKeyUsage("1.2.840.113635.100.1.2.42");
        for (CertificateBuilder.ExtendedKeyUsage extendedKeyUsage : CertificateBuilder.ExtendedKeyUsage.values()) {
            builder.addExtendedKeyUsage(extendedKeyUsage);
        }
        X509Bundle bundle = builder.buildSelfSigned();
        TreeSet<String> expectedExtendedKeyUsage = new TreeSet<>();
        expectedExtendedKeyUsage.add("1.2.840.113635.100.1.2.42");
        for (CertificateBuilder.ExtendedKeyUsage extendedKeyUsage : CertificateBuilder.ExtendedKeyUsage.values()) {
            expectedExtendedKeyUsage.add(extendedKeyUsage.getOid());
        }
        List<String> actualExtendedKeyUsage = bundle.getCertificate().getExtendedKeyUsage();
        assertThat(actualExtendedKeyUsage).containsExactlyInAnyOrderElementsOf(expectedExtendedKeyUsage);
    }

    @Test
    void createCertificateWithOtherFields() throws Exception {
        X509Bundle root = BASE.copy()
                .setIsCertificateAuthority(true)
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign)
                .setPathLengthConstraint(OptionalInt.of(42))
                .serial(BigInteger.TEN)
                .buildSelfSigned();
        X509Certificate cert = root.getCertificate();
        assertThat(cert.getBasicConstraints()).isEqualTo(42);
        assertThat(cert.getSerialNumber()).isEqualTo(10);
        assertEquals(3, cert.getVersion());
        assertFalse(cert.hasUnsupportedCriticalExtension());
        assertThat(cert.getKeyUsage()).isEqualTo(
                new boolean[] {true, false, false, false, false, true, false, false, false});
        cert.checkValidity();
        assertThat(NOW.minus(1, DAYS).truncatedTo(SECONDS).toEpochMilli()).isEqualTo(cert.getNotBefore().getTime());
        assertThat(NOW.plus(1, DAYS).truncatedTo(SECONDS).toEpochMilli()).isEqualTo(cert.getNotAfter().getTime());
    }

    @ParameterizedTest
    @MethodSource("providers")
    void validCertificatesWithCrlMustPassValidation(Provider provider) throws Exception {
        X509Bundle root = BASE.copy()
                .setIsCertificateAuthority(true)
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign, KeyUsage.cRLSign)
                .buildSelfSigned();
        RevocationServer server = RevocationServer.getInstance();
        server.register(root, provider);
        X509Bundle cert = BASE.copy()
                .subject("CN=leaf.netty.io")
                .addCrlDistributionPoint(server.getCrlUri(root))
                .addExtendedKeyUsageClientAuth()
                .buildIssuedBy(root);

        X509TrustManager tm = getX509TrustManager(root);

        // Assert that this does not throw:
        tm.checkClientTrusted(cert.getCertificatePath(), "EC");
    }

    @ParameterizedTest
    @MethodSource("providers")
    void revokedCertificatesWithCrlMustFailValidation(Provider provider) throws Exception {
        X509Bundle root = BASE.copy()
                .setIsCertificateAuthority(true)
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign, KeyUsage.cRLSign)
                .buildSelfSigned();
        RevocationServer server = RevocationServer.getInstance();
        server.register(root, provider);
        X509Bundle cert = BASE.copy()
                .subject("CN=leaf.netty.io")
                .addCrlDistributionPoint(server.getCrlUri(root))
                .addExtendedKeyUsageClientAuth()
                .buildIssuedBy(root);
        server.revoke(cert, NOW);

        X509TrustManager tm = getX509TrustManager(root);

        // Assert that this does not throw:
        CertificateException ce = assertThrows(CertificateException.class,
                () -> tm.checkClientTrusted(cert.getCertificatePath(), "EC"));
        assertThat(ce).hasMessageContaining("Certificate has been revoked");
    }

    @Test
    void generateCertificateWithGivenPublicKey() throws Exception {
        X509Bundle root = BASE.copy()
                .setIsCertificateAuthority(true)
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign, KeyUsage.cRLSign)
                .buildSelfSigned();
        KeyPair keyPair = Algorithm.ecp256.generateKeyPair(new SecureRandom(), null);
        X509Bundle bundle = BASE.copy()
                .subject("CN=leaf.netty.io")
                .publicKey(keyPair.getPublic())
                .buildIssuedBy(root);
        assertThat(bundle.getKeyPair().getPublic()).isSameAs(keyPair.getPublic());
        assertThat(bundle.getKeyPair().getPrivate()).isNull();
        assertThrows(NullPointerException.class, () -> bundle.getPrivateKeyPEM());
    }

    @Test
    void generateCertificateWithGivenKeyPair() throws Exception {
        X509Bundle root = BASE.copy()
                .setIsCertificateAuthority(true)
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign, KeyUsage.cRLSign)
                .buildSelfSigned();
        KeyPair keyPair = Algorithm.ecp256.generateKeyPair(new SecureRandom(), null);
        X509Bundle bundle = BASE.copy()
                .subject("CN=leaf.netty.io")
                .keyPair(keyPair)
                .buildIssuedBy(root);
        assertThat(bundle.getKeyPair().getPublic()).isSameAs(keyPair.getPublic());
        assertThat(bundle.getKeyPair().getPrivate()).isSameAs(keyPair.getPrivate());
        assertNotNull(bundle.getPrivateKeyPEM());
    }

    @Test
    void authenticatingCrossSignedCertificate() throws Exception {
        CertificateBuilder caBuilder = BASE.copy()
                .setIsCertificateAuthority(true)
                .setKeyUsage(true, KeyUsage.digitalSignature, KeyUsage.keyCertSign, KeyUsage.cRLSign);

        // Roots. Different subjects.
        X509Bundle oldRoot = caBuilder.subject("CN=root-a").buildSelfSigned();
        X509Bundle newRoot = caBuilder.subject("CN=root-b").buildSelfSigned();

        // Intermediates. Same subject. Will be cross-signed.
        CertificateBuilder intermediateBuilder = caBuilder.copy().subject("CN=issuer.netty.io");
        X509Bundle oldIssuer = intermediateBuilder.buildIssuedBy(oldRoot);
        X509Bundle crossIssuer = intermediateBuilder.keyPair(oldIssuer.getKeyPair()).buildIssuedBy(newRoot);

        // Leaf. Cross-signed by cross-signed issuer.
        CertificateBuilder leafBuilder = BASE.copy().subject("CN=leaf.netty.io").addExtendedKeyUsageClientAuth();
        X509Bundle leaf = leafBuilder.buildIssuedBy(crossIssuer)
                .mergeIntermediates(leafBuilder.buildIssuedBy(oldIssuer));

        // This trust manager only knows about the old root. It will throw if it can't find a path to it.
        X509TrustManager oldRootTrustManager = (X509TrustManager) oldRoot.toTrustManager();
        oldRootTrustManager.checkClientTrusted(leaf.getCertificatePath(), "UNKNOWN");
    }

    private static X509TrustManager getX509TrustManager(X509Bundle root) throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        PKIXBuilderParameters params = new PKIXBuilderParameters(Collections.singleton(
                new TrustAnchor(root.getCertificate(), null)), null);

        // Explicitly add the revocation checker. We cannot use params.setRevocationEnabled(true) because
        // it will not do any online revocation checking, i.e. it will not do any network access.
        CertPathBuilder cpb = CertPathBuilder.getInstance("PKIX");
        PKIXRevocationChecker rc = (PKIXRevocationChecker) cpb.getRevocationChecker();
        params.addCertPathChecker(rc);

        tmf.init(new CertPathTrustManagerParameters(params));
        return (X509TrustManager) tmf.getTrustManagers()[0];
    }

    private static Provider[] providers() {
        return new Provider[] {
            null /* default */,
            new BouncyCastleJsseProvider()
        };
    }
}
