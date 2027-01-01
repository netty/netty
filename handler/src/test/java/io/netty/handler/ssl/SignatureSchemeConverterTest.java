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

import io.netty.internal.tcnative.AsyncSSLPrivateKeyMethod;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SignatureSchemeConverterTest {

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource({
            "rsa_pkcs1_sha1, 0x0201",
            "ecdsa_sha1, 0x0203",
            "rsa_pkcs1_sha256, 0x0401",
            "ecdsa_secp256r1_sha256, 0x0403",
            "rsa_pkcs1_sha384, 0x0501",
            "ecdsa_secp384r1_sha384, 0x0503",
            "rsa_pkcs1_sha512, 0x0601",
            "ecdsa_secp521r1_sha512, 0x0603",
            "rsa_pss_rsae_sha256, 0x0804",
            "rsa_pss_rsae_sha384, 0x0805",
            "rsa_pss_rsae_sha512, 0x0806",
            "ed25519, 0x0807",
            "ed448, 0x0808",
            "rsa_pss_pss_sha256, 0x0809",
            "rsa_pss_pss_sha384, 0x080a",
            "rsa_pss_pss_sha512, 0x080b",
            "mldsa44, 0x0904",
            "mldsa65, 0x0905",
            "mldsa87, 0x0906"
    })
    void convertsJavaNamesToSignatureSchemeValues(String javaName, String expected) {
        assertEquals(Integer.decode(expected), SignatureSchemeConverter.toOpenSsl(javaName));
    }

    @Test
    void unknownNamesAreReported() {
        assertEquals(-1, SignatureSchemeConverter.toOpenSsl("unknown"));
        assertEquals(-1, SignatureSchemeConverter.toOpenSsl("MLDSA65"));
    }

    @Test
    @EnabledIf("isNativeAvailable")
    void matchesTheValuesOfTheNativeLibrary() {
        assertEquals(AsyncSSLPrivateKeyMethod.SSL_SIGN_ECDSA_SECP256R1_SHA256,
                SignatureSchemeConverter.toOpenSsl("ecdsa_secp256r1_sha256"));
        assertEquals(AsyncSSLPrivateKeyMethod.SSL_SIGN_RSA_PSS_RSAE_SHA256,
                SignatureSchemeConverter.toOpenSsl("rsa_pss_rsae_sha256"));
        assertEquals(AsyncSSLPrivateKeyMethod.SSL_SIGN_ED25519, SignatureSchemeConverter.toOpenSsl("ed25519"));
        assertEquals(AsyncSSLPrivateKeyMethod.SSL_SIGN_ML_DSA_44, SignatureSchemeConverter.toOpenSsl("mldsa44"));
        assertEquals(AsyncSSLPrivateKeyMethod.SSL_SIGN_ML_DSA_65, SignatureSchemeConverter.toOpenSsl("mldsa65"));
        assertEquals(AsyncSSLPrivateKeyMethod.SSL_SIGN_ML_DSA_87, SignatureSchemeConverter.toOpenSsl("mldsa87"));
    }

    static boolean isNativeAvailable() {
        return OpenSsl.isBoringSSL();
    }
}
