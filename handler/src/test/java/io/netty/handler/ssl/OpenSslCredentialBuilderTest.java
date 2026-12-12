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

import io.netty.pkitesting.CertificateBuilder;
import io.netty.pkitesting.X509Bundle;
import io.netty.util.test.LeakPresenceExtension;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Unit tests for {@link OpenSslCredentialBuilder}.
 */
@ExtendWith(LeakPresenceExtension.class)
public class OpenSslCredentialBuilderTest {

    private static X509Bundle cert;

    @BeforeAll
    public static void setUp() throws Exception {
        assumeTrue(OpenSslCredential.isAvailable());

        // Create RSA certificate
        cert = new CertificateBuilder()
                .subject("cn=rsa.localhost")
                .setIsCertificateAuthority(true)
                .buildSelfSigned();
    }

    @Test
    public void testBuildWithAllOptions() throws Exception {
        // Create trust anchor ID bytes using BouncyCastle's ASN1ObjectIdentifier for proper DER encoding
        ASN1ObjectIdentifier oid = new ASN1ObjectIdentifier("1.3.6.1.4.1.11129.9.10"); // Google's taiWE1
        byte[] trustAnchorId = oid.getEncoded();

        OpenSslCredential credential = OpenSslCredentialBuilder
                .forX509(cert.getKeyPair().getPrivate(), cert.getCertificate())
                .trustAnchorId(trustAnchorId)
                .mustMatchIssuer(true)
                .build();

        assertNotNull(credential);
        credential.release();
    }

    // A CertificatePropertyList holding a single trust_anchor_id property for the relative OID 32473.1
    private static final byte[] CERTIFICATE_PROPERTIES = {
            0x00, 0x08, 0x00, 0x00, 0x00, 0x04, (byte) 0x81, (byte) 0xFD, 0x59, 0x01
    };

    @Test
    public void testBuildWithCertificateProperties() throws Exception {
        OpenSslCredential credential = OpenSslCredentialBuilder
                .forX509(cert.getKeyPair().getPrivate(), cert.getCertificate())
                .certificateProperties(CERTIFICATE_PROPERTIES)
                .mustMatchIssuer(true)
                .build();

        assertNotNull(credential);
        credential.release();
    }

    @Test
    public void testEmptyCertificatePropertiesRejected() throws Exception {
        OpenSslCredentialBuilder builder = OpenSslCredentialBuilder
                .forX509(cert.getKeyPair().getPrivate(), cert.getCertificate());

        assertThrows(IllegalArgumentException.class, () -> builder.certificateProperties(new byte[0]));
    }

    @Test
    public void testMalformedCertificatePropertiesRejected() throws Exception {
        OpenSslCredentialBuilder builder = OpenSslCredentialBuilder
                .forX509(cert.getKeyPair().getPrivate(), cert.getCertificate())
                // the length prefix claims four bytes but only one follows
                .certificateProperties(new byte[] { 0x00, 0x04, 0x00 });

        assertThrows(IllegalStateException.class, () -> builder.build());
    }

    @Test
    public void testCertificatePropertiesAndTrustAnchorIdRejected() throws Exception {
        OpenSslCredentialBuilder builder = OpenSslCredentialBuilder
                .forX509(cert.getKeyPair().getPrivate(), cert.getCertificate())
                .certificateProperties(CERTIFICATE_PROPERTIES)
                .trustAnchorId(new byte[] { (byte) 0x81, (byte) 0xFD, 0x59, 0x01 });

        assertThrows(IllegalStateException.class, () -> builder.build());
    }
}
