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

/**
 * Convert the signature scheme names used by {@link javax.net.ssl.SSLParameters#getSignatureSchemes()} to the
 * {@code SignatureScheme} values (see the IANA TLS SignatureScheme registry) that are used by the native library.
 */
final class SignatureSchemeConverter {

    /**
     * Returns the {@code SignatureScheme} value of the given name, or {@code -1} if the name is not known.
     */
    static int toOpenSsl(String name) {
        switch (name) {
            case "rsa_pkcs1_sha1":
                return 0x0201;
            case "ecdsa_sha1":
                return 0x0203;
            case "rsa_pkcs1_sha256":
                return 0x0401;
            case "ecdsa_secp256r1_sha256":
                return 0x0403;
            case "rsa_pkcs1_sha384":
                return 0x0501;
            case "ecdsa_secp384r1_sha384":
                return 0x0503;
            case "rsa_pkcs1_sha512":
                return 0x0601;
            case "ecdsa_secp521r1_sha512":
                return 0x0603;
            case "rsa_pss_rsae_sha256":
                return 0x0804;
            case "rsa_pss_rsae_sha384":
                return 0x0805;
            case "rsa_pss_rsae_sha512":
                return 0x0806;
            case "ed25519":
                return 0x0807;
            case "ed448":
                return 0x0808;
            case "rsa_pss_pss_sha256":
                return 0x0809;
            case "rsa_pss_pss_sha384":
                return 0x080a;
            case "rsa_pss_pss_sha512":
                return 0x080b;
            case "mldsa44":
                return 0x0904;
            case "mldsa65":
                return 0x0905;
            case "mldsa87":
                return 0x0906;
            default:
                return -1;
        }
    }

    private SignatureSchemeConverter() { }
}
