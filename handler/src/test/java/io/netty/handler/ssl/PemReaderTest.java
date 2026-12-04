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
package io.netty.handler.ssl;

import io.netty.buffer.ByteBuf;
import io.netty.util.CharsetUtil;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.ByteArrayInputStream;
import java.security.KeyException;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class PemReaderTest {
    private static final String CA_BODY =
            "MIIBhTCCASugAwIBAgIUNaUTTs2faenxSK/7nGAbTHrZnUYwCgYIKoZIzj0EAwIw\n" +
            "GDEWMBQGA1UEAwwNTmV0dHkgVGVzdCBDQTAeFw0yNjExMjYwODQwNTNaFw0zNjEx\n" +
            "MjMwODQwNTNaMBgxFjAUBgNVBAMMDU5ldHR5IFRlc3QgQ0EwWTATBgcqhkjOPQIB\n" +
            "BggqhkjOPQMBBwNCAAS0q16jzOr+wS2iRS1QAbzlsEmpszFsdXK5mjKCwmo6Nk1J\n" +
            "DJCI0S2EJbnshX2u+X6wbqXcHLK7RlcBXufNzFpKo1MwUTAdBgNVHQ4EFgQUfdSz\n" +
            "NHQD4xOt1vHbpiRDaLnMKcowHwYDVR0jBBgwFoAUfdSzNHQD4xOt1vHbpiRDaLnM\n" +
            "KcowDwYDVR0TAQH/BAUwAwEB/zAKBggqhkjOPQQDAgNIADBFAiBKRhCMlA9XeyO5\n" +
            "IMQv7ORllIxnIRjyBWI45Zn1tlC9vQIhANcMTCEx4DB07nIBHpTLLmonEG/ZFj9F\n";

    private static final String CA =
            "-----BEGIN CERTIFICATE-----\n" +
            CA_BODY +
            "vYlnvQ4fLsoV\n" +
            "-----END CERTIFICATE-----\n";

    // Generated with: openssl x509 -in ca.pem -trustout -addreject serverAuth
    // The DER encoded certificate is followed by an X509_CERT_AUX structure that rejects serverAuth.
    private static final String TRUSTED_CA_REJECT_SERVER_AUTH =
            "-----BEGIN TRUSTED CERTIFICATE-----\n" +
            CA_BODY +
            "vYlnvQ4fLsoVMAygCgYIKwYBBQUHAwE=\n" +
            "-----END TRUSTED CERTIFICATE-----\n";

    // Same content as above but with a "CERTIFICATE" label, so the trust settings show up as trailing data.
    private static final String CA_WITH_TRAILING_DATA =
            "-----BEGIN CERTIFICATE-----\n" +
            CA_BODY +
            "vYlnvQ4fLsoVMAygCgYIKwYBBQUHAwE=\n" +
            "-----END CERTIFICATE-----\n";

    private static ByteArrayInputStream in(String pem) {
        return new ByteArrayInputStream(pem.getBytes(CharsetUtil.US_ASCII));
    }

    @Test
    public void trustedCertificateBlocksAreSkipped() throws Exception {
        ByteBuf[] bufs = PemReader.readCertificates(in(TRUSTED_CA_REJECT_SERVER_AUTH + CA));
        try {
            assertThat(bufs.length).isEqualTo(1);
        } finally {
            for (ByteBuf buf : bufs) {
                buf.release();
            }
        }

        X509Certificate[] certs = SslContext.toX509Certificates(in(CA + TRUSTED_CA_REJECT_SERVER_AUTH));
        assertThat(certs).hasSize(1);
        assertThat(certs[0].getSubjectX500Principal().getName()).isEqualTo("CN=Netty Test CA");
    }

    @Test
    public void onlyTrustedCertificateBlocksMustFail() {
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                PemReader.readCertificates(in(TRUSTED_CA_REJECT_SERVER_AUTH));
            }
        })
                .isInstanceOf(CertificateException.class)
                .hasMessageContaining("found no certificates")
                .hasMessageContaining("TRUSTED CERTIFICATE");
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                SslContextBuilder.forClient().trustManager(in(TRUSTED_CA_REJECT_SERVER_AUTH));
            }
        })
                .isInstanceOf(IllegalArgumentException.class)
                .hasCauseInstanceOf(CertificateException.class);
    }

    @Test
    public void trailingDataAfterCertificateMustFail() {
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                SslContext.toX509Certificates(in(CA_WITH_TRAILING_DATA));
            }
        })
                .isInstanceOf(CertificateException.class)
                .hasMessageContaining("Unexpected data");
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() throws Throwable {
                SslContext.toX509Certificates(in(CA + CA_WITH_TRAILING_DATA));
            }
        })
                .isInstanceOf(CertificateException.class)
                .hasMessageContaining("Unexpected data");
    }

    @Test
    public void mustBeAbleToReadMultipleCertificates() throws Exception {
        byte[] certs = ("-----BEGIN CERTIFICATE-----\n" +
                "MIICqjCCAZKgAwIBAgIIEaz8uuDHTcIwDQYJKoZIhvcNAQELBQAwFDESMBAGA1UEAwwJbG9jYWxo\n" +
                "b3N0MCAXDTIxMDYxNjE3MjYyOFoYDzk5OTkxMjMxMjM1OTU5WjAUMRIwEAYDVQQDDAlsb2NhbGhv\n" +
                "c3QwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQCVjENomtpMqHkg1yJ/uYZgSWmf/0Gb\n" +
                "U4yMDf30muPvMYb3gO6peEnoXa2b0WDOjLbLrcltp1YdjTlLhRRTYgDo9TAvHoUdoMGlTnfQtQne\n" +
                "2o+/92bnlZTroRIjUT0lqSxQ6UNXcOi9tNqVD4tML3vk20fudwBur8Plx+3hOhM/v64GbV46k06+\n" +
                "AblrFwBt9u6V0uIVtvgraOd+NgL4yNf594uND30mbB7Q7xe/Y6DiPhI6cVI/CbLlXVwKLvC5OziS\n" +
                "JKZ7svP0K3DBRxk+dOD9pg4SdaAEQVtR734ZlDh1XJ+mZssuDDda3NGZAjpCU4rkeV/J3Tr5KKMD\n" +
                "g3NEOmifAgMBAAEwDQYJKoZIhvcNAQELBQADggEBABejZGeRNCyPdIqac6cyAf99JPp5OySEMWHU\n" +
                "QXVCHEbQ8Eh6hsmrXSEaZS2zy/5dixPb5Rin0xaX5fqZdfLIUc0Mw/zXV/RiOIjrtUKez15Ko/4K\n" +
                "ONyxELjUq+SaJx2C1UcKEMfQBeq7O6XO60CLQ2AtVozmvJU9pt4KYQv0Kr+br3iNFpRuR43IYHyx\n" +
                "HP7QsD3L3LEqIqW/QtYEnAAngZofUiq0XELh4GB0L8DbcSJIxfZmYagFl7c2go9OZPD14mlaTnMV\n" +
                "Pjd+OkwMif5T7v+r+KVSmDSMQwa+NfW+V6Xngg5/bN3kWHdw9qFQGANojl9wsRVN/B3pu3Cc2XFD\n" +
                "MmQ=\n" +
                "-----END CERTIFICATE-----\n" +
                "-----BEGIN CERTIFICATE-----\n" +
                "MIICqjCCAZKgAwIBAgIIIsUS6UkDau4wDQYJKoZIhvcNAQELBQAwFDESMBAGA1UEAwwJbG9jYWxo\n" +
                "b3N0MCAXDTIxMDYxNjE3MjYyOFoYDzk5OTkxMjMxMjM1OTU5WjAUMRIwEAYDVQQDDAlsb2NhbGhv\n" +
                "c3QwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQCTZmahFZXB0Dv3N8t6gfXTeqhTxRng\n" +
                "mIBBPmrbZBODrZm06vrR5KNhxB2FhWIq1Yu8xXXv8sO+PaO2Sw/h6TeslRJ4EkrNd9zmYhT2cJvP\n" +
                "d1CtkX5EHyMZRUKj7Eg4eUO1k/+JnhMmaY+nUAG7fCtvs8pS9SEXbEqYW7S4AQ1oopbCAMqQekly\n" +
                "KCdnjGlVhXwL2Lj2rr/uw1Fc2+WvY/leQGo0rbIqoc7OSAktsP+MXI6iQ1RWJOec15V6iFRzcdE3\n" +
                "Q4ODSMZ/R8wm9DH+4hkeQNPMbcc1wlvVZpDZ/FZegr1XimcYcJr2AoAQf3Xe1yFKAtBMXCjCIGm8\n" +
                "veCQ+xeHAgMBAAEwDQYJKoZIhvcNAQELBQADggEBAGyV+dib2MdpenbntKk7PdZEx+/vNl9cEpwL\n" +
                "BfWmQN/j2RmHUxrUM+PVkLTgyCq8okdCKqCvraKwBkF6vlzp4u5CL4L323z+/uxAi6pzbcWnG1EH\n" +
                "JpSkf1OhTUFu6UhLfpg3XqeiIujYdVZTpHr7KHVLRYUSQPprt4HjLZeCIg4P2pZ0yQ3SEBhVed89\n" +
                "GMj/+O4jjvuZv5NQc57NpMIrE9fNINczLG1CPTgnhvqMP42W6ahBuexQUe4gP+jmB/BZmBYKoauU\n" +
                "mPBKruq3mNuoXtbHufv5I7CFVXNgJ0/aT+lvEkQ4IlCIcJyvTgyUTOQVbqDp+SswymAIRowaRdxa\n" +
                "7Ss=\n" +
                "-----END CERTIFICATE-----\n").getBytes(CharsetUtil.US_ASCII);
        ByteArrayInputStream in = new ByteArrayInputStream(certs);
        ByteBuf[] bufs = PemReader.readCertificates(in);
        in.close();
        assertThat(bufs.length).isEqualTo(2);
        for (ByteBuf buf : bufs) {
            buf.release();
        }
    }

    @Test
    public void mustBeAbleToReadPrivateKey() throws Exception {
        byte[] key = ("-----BEGIN PRIVATE KEY-----\n" +
                "MIICqjCCAZKgAwIBAgIIEaz8uuDHTcIwDQYJKoZIhvcNAQELBQAwFDESMBAGA1UEAwwJbG9jYWxo\n" +
                "b3N0MCAXDTIxMDYxNjE3MjYyOFoYDzk5OTkxMjMxMjM1OTU5WjAUMRIwEAYDVQQDDAlsb2NhbGhv\n" +
                "c3QwggEiMA0GCSqGSIb3DQEBAQUAA4IBDwAwggEKAoIBAQCVjENomtpMqHkg1yJ/uYZgSWmf/0Gb\n" +
                "U4yMDf30muPvMYb3gO6peEnoXa2b0WDOjLbLrcltp1YdjTlLhRRTYgDo9TAvHoUdoMGlTnfQtQne\n" +
                "2o+/92bnlZTroRIjUT0lqSxQ6UNXcOi9tNqVD4tML3vk20fudwBur8Plx+3hOhM/v64GbV46k06+\n" +
                "AblrFwBt9u6V0uIVtvgraOd+NgL4yNf594uND30mbB7Q7xe/Y6DiPhI6cVI/CbLlXVwKLvC5OziS\n" +
                "JKZ7svP0K3DBRxk+dOD9pg4SdaAEQVtR734ZlDh1XJ+mZssuDDda3NGZAjpCU4rkeV/J3Tr5KKMD\n" +
                "g3NEOmifAgMBAAEwDQYJKoZIhvcNAQELBQADggEBABejZGeRNCyPdIqac6cyAf99JPp5OySEMWHU\n" +
                "QXVCHEbQ8Eh6hsmrXSEaZS2zy/5dixPb5Rin0xaX5fqZdfLIUc0Mw/zXV/RiOIjrtUKez15Ko/4K\n" +
                "ONyxELjUq+SaJx2C1UcKEMfQBeq7O6XO60CLQ2AtVozmvJU9pt4KYQv0Kr+br3iNFpRuR43IYHyx\n" +
                "HP7QsD3L3LEqIqW/QtYEnAAngZofUiq0XELh4GB0L8DbcSJIxfZmYagFl7c2go9OZPD14mlaTnMV\n" +
                "Pjd+OkwMif5T7v+r+KVSmDSMQwa+NfW+V6Xngg5/bN3kWHdw9qFQGANojl9wsRVN/B3pu3Cc2XFD\n" +
                "MmQ=\n" +
                "-----END PRIVATE KEY-----\n").getBytes(CharsetUtil.US_ASCII);
        ByteArrayInputStream in = new ByteArrayInputStream(key);
        ByteBuf buf = PemReader.readPrivateKey(in);
        in.close();
        assertThat(buf.readableBytes()).isEqualTo(686);
        buf.release();
    }

    // The inputs used by the ReDoS tests below would take minutes or longer with the previous quadratic patterns,
    // while parsing them now takes a few milliseconds. The timeout is only there so a regression fails the test
    // instead of hanging the build, so it is deliberately very generous.
    private static final Duration REDOS_TIMEOUT = Duration.ofSeconds(30);
    private static final int REDOS_SIZE = 256 * 1024;

    private static String repeat(String s, int times) {
        StringBuilder sb = new StringBuilder(s.length() * times);
        for (int i = 0; i < times; i++) {
            sb.append(s);
        }
        return sb.toString();
    }

    private static void assertCertificatesRejectedQuickly(final String pem) {
        assertTimeoutPreemptively(REDOS_TIMEOUT, new Executable() {
            @Override
            public void execute() {
                assertThrows(CertificateException.class, new Executable() {
                    @Override
                    public void execute() throws Throwable {
                        PemReader.readCertificates(new ByteArrayInputStream(pem.getBytes(CharsetUtil.US_ASCII)));
                    }
                });
            }
        });
    }

    private static void assertKeyRejectedQuickly(final String pem) {
        assertTimeoutPreemptively(REDOS_TIMEOUT, new Executable() {
            @Override
            public void execute() {
                assertThrows(KeyException.class, new Executable() {
                    @Override
                    public void execute() throws Throwable {
                        PemReader.readPrivateKey(new ByteArrayInputStream(pem.getBytes(CharsetUtil.US_ASCII)));
                    }
                });
            }
        });
    }

    @Test
    public void longRunOfDashesMustNotBeQuadratic() {
        String pem = repeat("-", REDOS_SIZE);
        assertCertificatesRejectedQuickly(pem);
        assertKeyRejectedQuickly(pem);
    }

    @Test
    public void longRunOfDashesAfterBodyMustNotBeQuadratic() {
        // Valid header and body, but the footer is replaced by a long run of dashes.
        assertCertificatesRejectedQuickly(
                "-----BEGIN CERTIFICATE-----\nMIIB\n" + repeat("-", REDOS_SIZE));
        assertKeyRejectedQuickly(
                "-----BEGIN PRIVATE KEY-----\nMIIB\n" + repeat("-", REDOS_SIZE));
    }

    @Test
    public void longRunOfDashesAfterHeaderLabelMustNotBeQuadratic() {
        assertCertificatesRejectedQuickly("-----BEGIN CERTIFICATE" + repeat("-", REDOS_SIZE));
        assertKeyRejectedQuickly("-----BEGIN PRIVATE KEY" + repeat("-", REDOS_SIZE));
    }

    @Test
    public void repeatedLabelTextMustNotBeQuadratic() {
        assertCertificatesRejectedQuickly("-----BEGIN " + repeat("CERTIFICATE", REDOS_SIZE / 11));
        assertKeyRejectedQuickly("-----BEGIN " + repeat("PRIVATE KEY", REDOS_SIZE / 11));
        assertCertificatesRejectedQuickly("-----BEGIN CERTIFICATE-----\nMIIB\n-----END " +
                repeat("CERTIFICATE", REDOS_SIZE / 11));
    }

    @Test
    public void repeatedBeginMustNotBeQuadratic() {
        assertCertificatesRejectedQuickly(repeat("-----BEGIN ", REDOS_SIZE / 11));
        assertKeyRejectedQuickly(repeat("-----BEGIN ", REDOS_SIZE / 11));
        assertCertificatesRejectedQuickly(repeat("BEGIN ", REDOS_SIZE / 6));
    }

    @Test
    public void headerWithManyDashesMustStillBeAccepted() throws Exception {
        // Dashes are not limited to the usual five, make sure we still accept arbitrary many of them.
        String dashes = repeat("-", 1000);
        ByteBuf[] certs = PemReader.readCertificates(new ByteArrayInputStream((dashes + "BEGIN CERTIFICATE" +
                dashes + "\nMIIB\n" + dashes + "END CERTIFICATE" + dashes + "\n").getBytes(CharsetUtil.US_ASCII)));
        try {
            assertThat(certs).hasSize(1);
        } finally {
            for (ByteBuf cert : certs) {
                cert.release();
            }
        }
        ByteBuf key = PemReader.readPrivateKey(new ByteArrayInputStream((dashes + "BEGIN PRIVATE KEY" +
                dashes + "\nMIIB\n" + dashes + "END PRIVATE KEY" + dashes + "\n").getBytes(CharsetUtil.US_ASCII)));
        key.release();
    }

    @Test
    public void headerMustStartWithDash() {
        assertCertificatesRejectedQuickly("BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----\n");
        assertKeyRejectedQuickly("BEGIN PRIVATE KEY-----\nMIIB\n-----END PRIVATE KEY-----\n");
    }

    @Test
    public void labelsMustBeStillRecognized() throws Exception {
        ByteBuf[] certs = PemReader.readCertificates(new ByteArrayInputStream(
                "-----BEGIN CERTIFICATE-----\r\nMIIB\r\n-----END CERTIFICATE-----".getBytes(CharsetUtil.US_ASCII)));
        try {
            assertThat(certs).hasSize(1);
        } finally {
            for (ByteBuf cert : certs) {
                cert.release();
            }
        }
        // Other labels that contain CERTIFICATE must still be recognized as certificate blocks by the patterns, but
        // they are not accepted as only plain CERTIFICATE blocks are used. They are reported as skipped.
        for (final String label : Arrays.asList("TRUSTED CERTIFICATE", "X509 CERTIFICATE")) {
            assertThatThrownBy(new ThrowingCallable() {
                @Override
                public void call() throws Throwable {
                    PemReader.readCertificates(new ByteArrayInputStream(("-----BEGIN " + label +
                            "-----\r\nMIIB\r\n-----END " + label + "-----").getBytes(CharsetUtil.US_ASCII)));
                }
            })
                    .isInstanceOf(CertificateException.class)
                    .hasMessageContaining("skipped")
                    .hasMessageContaining(label);
        }
        for (String label : Arrays.asList("PRIVATE KEY", "RSA PRIVATE KEY", "ENCRYPTED PRIVATE KEY")) {
            PemReader.readPrivateKey(new ByteArrayInputStream(("-----BEGIN " + label +
                    "-----\r\nMIIB\r\n-----END " + label + "-----").getBytes(CharsetUtil.US_ASCII))).release();
        }
        assertCertificatesRejectedQuickly("-----BEGIN PUBLIC KEY-----\nMIIB\n-----END PUBLIC KEY-----\n");
    }
}
