/*
 * Copyright 2016 The Netty Project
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

import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.SuppressJava6Requirement;

import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509KeyManager;
import javax.security.auth.x500.X500Principal;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;


/**
 * Manages key material for {@link OpenSslEngine}s and so set the right {@link PrivateKey}s and
 * {@link X509Certificate}s.
 */
final class OpenSslKeyMaterialManager {

    // Code in this class is inspired by code of conscrypts:
    // - https://android.googlesource.com/platform/external/
    //   conscrypt/+/master/src/main/java/org/conscrypt/OpenSSLEngineImpl.java
    // - https://android.googlesource.com/platform/external/
    //   conscrypt/+/master/src/main/java/org/conscrypt/SSLParametersImpl.java
    //
    static final String KEY_TYPE_RSA = "RSA";
    static final String KEY_TYPE_DH_RSA = "DH_RSA";
    static final String KEY_TYPE_EC = "EC";
    static final String KEY_TYPE_EC_EC = "EC_EC";
    static final String KEY_TYPE_EC_RSA = "EC_RSA";
    static final String KEY_TYPE_EDDSA = "EdDSA";
    // The JDK's key algorithm name for all ML-DSA parameter sets
    static final String KEY_TYPE_ML_DSA = "ML-DSA";

    // key type mappings for types.
    private static final Map<String, String> KEY_TYPES = new HashMap<String, String>();
    static {
        KEY_TYPES.put("RSA", KEY_TYPE_RSA);
        KEY_TYPES.put("DHE_RSA", KEY_TYPE_RSA);
        KEY_TYPES.put("ECDHE_RSA", KEY_TYPE_RSA);
        KEY_TYPES.put("ECDHE_ECDSA", KEY_TYPE_EC);
        KEY_TYPES.put("ECDH_RSA", KEY_TYPE_EC_RSA);
        KEY_TYPES.put("ECDH_ECDSA", KEY_TYPE_EC_EC);
        KEY_TYPES.put("DH_RSA", KEY_TYPE_DH_RSA);
    }

    private static final int TYPE_RSA     = 1;        // 000000001
    private static final int TYPE_DH_RSA  = 1 << 1;   // 000000010
    private static final int TYPE_EC      = 1 << 2;   // 000000100
    private static final int TYPE_EC_EC   = 1 << 3;   // 000001000
    private static final int TYPE_EC_RSA  = 1 << 4;   // 000010000
    private static final int TYPE_EDDSA   = 1 << 5;   // 000100000
    private static final int TYPE_ML_DSA_44 = 1 << 6; // 001000000
    private static final int TYPE_ML_DSA_65 = 1 << 7; // 010000000
    private static final int TYPE_ML_DSA_87 = 1 << 8; // 100000000
    private static final int TYPES_ML_DSA = TYPE_ML_DSA_44 | TYPE_ML_DSA_65 | TYPE_ML_DSA_87;

    // The DER encoding of the ML-DSA object identifiers (2.16.840.1.101.3.4.3.17-19) without their last byte, which
    // identifies the parameter set. See RFC 9881.
    private static final byte[] ML_DSA_OID_PREFIX = {
            0x06, 0x09, 0x60, (byte) 0x86, 0x48, 0x01, 0x65, 0x03, 0x04, 0x03
    };
    private static final byte ML_DSA_44_OID_LAST_BYTE = 0x11;
    private static final byte ML_DSA_65_OID_LAST_BYTE = 0x12;
    private static final byte ML_DSA_87_OID_LAST_BYTE = 0x13;

    private final OpenSslKeyMaterialProvider provider;
    private final boolean hasTmpDhKeys;

    OpenSslKeyMaterialManager(OpenSslKeyMaterialProvider provider, boolean hasTmpDhKeys) {
        this.provider = provider;
        this.hasTmpDhKeys = hasTmpDhKeys;
    }

    void setKeyMaterialServerSide(ReferenceCountedOpenSslEngine engine) throws SSLException {
        // TLS 1.3 cipher suites don't carry an authentication method, so choose the key type from the peer's
        // signature algorithms instead. This is consistent with what OpenJDK does:
        // https://github.com/openjdk/jdk/blob/jdk-26-ga/
        // src/java.base/share/classes/sun/security/ssl/CertificateMessage.java#L995-L1029
        if (engine.isTLSv13() && PlatformDependent.javaVersion() >= 7) {
            if (setKeyMaterialServerSideTLS13(engine)) {
                return;
            }
        }

        String[] authMethods = engine.authMethods();
        if (authMethods.length == 0) {
            throw new SSLHandshakeException("Unable to find key material");
        }

        // authMethods may contain duplicates or may result in the same type
        // but call chooseServerAlias(...) may be expensive. So let's ensure
        // we filter out duplicates.
        Set<String> typeSet = new HashSet<String>(KEY_TYPES.size());
        for (String authMethod : authMethods) {
            String type = KEY_TYPES.get(authMethod);
            if (type != null && typeSet.add(type)) {
                String alias = chooseServerAlias(engine, type);
                if (alias != null) {
                    // We found a match... let's set the key material and return.
                    setKeyMaterial(engine, alias);
                    return;
                }
            }
        }
        if (hasTmpDhKeys && authMethods.length == 1 &&
                ("DH_anon".equals(authMethods[0]) || "ECDH_anon".equals(authMethods[0]))) {
            return; // These auth methods don't require certificates.
        }
        throw new SSLHandshakeException("Unable to find key material for auth method(s): "
                + Arrays.toString(authMethods));
    }

    @SuppressJava6Requirement(reason = "guarded by java version check")
    private boolean setKeyMaterialServerSideTLS13(ReferenceCountedOpenSslEngine engine) throws SSLException {
        if (engine.getHandshakeSession() instanceof ExtendedSSLSession) {
            ExtendedSSLSession session = (ExtendedSSLSession) engine.getHandshakeSession();
            int seenTypes = 0;
            for (String algorithm : session.getPeerSupportedSignatureAlgorithms()) {
                int typeBit = resolveSignatureAlgorithmKeyTypeBit(algorithm);
                if (typeBit == 0 || (seenTypes & typeBit) != 0) {
                    continue;
                }

                seenTypes |= typeBit; // mark as seen

                String alias = chooseServerAlias(engine, keyTypeString(typeBit));
                // Key managers can only be asked for an ML-DSA key, not for one with a specific parameter set, so
                // skip a key with a parameter set the peer didn't ask for
                if (alias != null && (typeBit & TYPES_ML_DSA) != 0 && mlDsaKeyTypeBit(alias) != typeBit) {
                    alias = null;
                }
                if (alias != null) {
                    setKeyMaterial(engine, alias);
                    return true;
                }
            }
        }
        return false;
    }

    private static int resolveSignatureAlgorithmKeyTypeBit(String algorithm) {
        if ("Ed25519".equals(algorithm) || "Ed448".equals(algorithm)) {
            return TYPE_EDDSA;
        }
        if (algorithm.endsWith("withECDSA")) {
            return TYPE_EC;
        }
        if (algorithm.endsWith("withRSA")) {
            return TYPE_RSA;
        }
        switch (algorithm) {
            case "ML-DSA-44":
                return TYPE_ML_DSA_44;
            case "ML-DSA-65":
                return TYPE_ML_DSA_65;
            case "ML-DSA-87":
                return TYPE_ML_DSA_87;
            default:
                return 0;
        }
    }

    /**
     * Returns the ML-DSA key type bit for the parameter set of the given alias's public key, or {@code 0} if it isn't
     * an ML-DSA key.
     */
    private int mlDsaKeyTypeBit(String alias) {
        X509Certificate[] chain = provider.keyManager().getCertificateChain(alias);
        if (chain == null || chain.length == 0) {
            return 0;
        }
        return mlDsaKeyTypeBit(chain[0].getPublicKey());
    }

    // Package-private for testing
    static int mlDsaKeyTypeBit(PublicKey publicKey) {
        byte[] encoded = publicKey.getEncoded();
        if (encoded == null) {
            return 0;
        }
        // SubjectPublicKeyInfo ::= SEQUENCE { algorithm AlgorithmIdentifier, subjectPublicKey BIT STRING }
        // The AlgorithmIdentifier's OID follows the two SEQUENCE headers, which take at most 6 bytes for keys of this
        // size, so it's enough to look for it near the start.
        int searchLimit = Math.min(encoded.length - ML_DSA_OID_PREFIX.length - 1, 8);
        for (int offset = 0; offset <= searchLimit; offset++) {
            if (startsWith(encoded, offset, ML_DSA_OID_PREFIX)) {
                switch (encoded[offset + ML_DSA_OID_PREFIX.length]) {
                    case ML_DSA_44_OID_LAST_BYTE:
                        return TYPE_ML_DSA_44;
                    case ML_DSA_65_OID_LAST_BYTE:
                        return TYPE_ML_DSA_65;
                    case ML_DSA_87_OID_LAST_BYTE:
                        return TYPE_ML_DSA_87;
                    default:
                        return 0;
                }
            }
        }
        return 0;
    }

    private static boolean startsWith(byte[] bytes, int offset, byte[] prefix) {
        for (int i = 0; i < prefix.length; i++) {
            if (bytes[offset + i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static String keyTypeString(int typeBit) {
        switch (typeBit) {
            case TYPE_RSA: return KEY_TYPE_RSA;
            case TYPE_DH_RSA: return KEY_TYPE_DH_RSA;
            case TYPE_EC: return KEY_TYPE_EC;
            case TYPE_EC_EC: return KEY_TYPE_EC_EC;
            case TYPE_EC_RSA: return KEY_TYPE_EC_RSA;
            case TYPE_EDDSA: return KEY_TYPE_EDDSA;
            case TYPE_ML_DSA_44:
            case TYPE_ML_DSA_65:
            case TYPE_ML_DSA_87:
                return KEY_TYPE_ML_DSA;
            default: return null;
        }
    }

    void setKeyMaterialClientSide(ReferenceCountedOpenSslEngine engine, String[] keyTypes,
                                  X500Principal[] issuer) throws SSLException {
        String alias = chooseClientAlias(engine, keyTypes, issuer);
        // Only try to set the keymaterial if we have a match. This is also consistent with what OpenJDK does:
        // https://hg.openjdk.java.net/jdk/jdk11/file/76072a077ee1/
        // src/java.base/share/classes/sun/security/ssl/CertificateRequest.java#l362
        if (alias != null) {
            setKeyMaterial(engine, alias);
        }
    }

    private void setKeyMaterial(ReferenceCountedOpenSslEngine engine, String alias) throws SSLException {
        OpenSslKeyMaterial keyMaterial = null;
        try {
            keyMaterial = provider.chooseKeyMaterial(engine.alloc, alias);
            if (keyMaterial == null) {
                return;
            }
            engine.setKeyMaterial(keyMaterial);
        } catch (SSLException e) {
            throw e;
        } catch (Exception e) {
            throw new SSLException(e);
        } finally {
            if (keyMaterial != null) {
                keyMaterial.release();
            }
        }
    }
    private String chooseClientAlias(ReferenceCountedOpenSslEngine engine,
                                       String[] keyTypes, X500Principal[] issuer) {
        X509KeyManager manager = provider.keyManager();
        if (manager instanceof X509ExtendedKeyManager) {
            return ((X509ExtendedKeyManager) manager).chooseEngineClientAlias(keyTypes, issuer, engine);
        }
        return manager.chooseClientAlias(keyTypes, issuer, null);
    }

    private String chooseServerAlias(ReferenceCountedOpenSslEngine engine, String type) {
        X509KeyManager manager = provider.keyManager();
        if (manager instanceof X509ExtendedKeyManager) {
            return ((X509ExtendedKeyManager) manager).chooseEngineServerAlias(type, null, engine);
        }
        return manager.chooseServerAlias(type, null, null);
    }
}
