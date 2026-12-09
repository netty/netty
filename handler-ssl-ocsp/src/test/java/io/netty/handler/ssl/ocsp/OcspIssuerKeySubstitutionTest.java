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
package io.netty.handler.ssl.ocsp;

import io.netty.pkitesting.CertificateBuilder;
import io.netty.pkitesting.X509Bundle;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.math.BigInteger;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.SignatureException;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPrivateKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Duplicate signature key selection: for an RSA signed certificate, a key pair can be computed whose public key
 * verifies the existing signature. A certificate that carries such a key and has the name of the real issuer must
 * not be used as the issuer, as its private key is known to the attacker.
 */
class OcspIssuerKeySubstitutionTest {

    private static final byte[] SHA256_DIGEST_INFO = {
            0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, (byte) 0x86, 0x48, 0x01, 0x65, 0x03, 0x04, 0x02, 0x01,
            0x05, 0x00, 0x04, 0x20 };
    private static final BigInteger TWO = BigInteger.valueOf(2);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final KeyPair ORIGINAL = rsaKeyPairHex(
        "9b5fe086abc8d28cb7bcf6300217c9ae01c2c4fa5bc8cc8f36e500e95b77ca2693608cdb53369e746b8890bb53cb2455ec51e238628" +
            "9607b6da06f94b17768196908dfd2784f61e468ffc9dcee515e21adaefaf5e818415f57c3ec2145e70289cf55ca22b995b7291a" +
            "458d3336a072458b221f8747b32e79217e31753b0396ff27349c6773df9d67cd0c89c1e415340308dfb06aa1afd70d9ba29c996" +
            "5b5fa931e877d7224052c4800fa7f69f3275fe30e43348650d77d877a546bb41e0bb8920f79955371bd7385f47ecab64cff02e0" +
            "8dff4eefe3bc9780af057b83be16ae7026493763a6f5437021510c7af4ef1ac0d0cb3bc569956cffe9f74e4285933b3b",
        "10001",
        "1db3d3f7dac22ee200c40a6a3e142f156937c3313b37a547618ea0c07ba068503c8f520e2197c8ede79ab9545e5df0c9ce3e0f19895" +
            "8cacd7db5146fa0077c2a936643677861708cda37bfeed0ce5448eaeb8f055083c68783ff2bd666871578a3deba202e4b3d3309" +
            "d72ef991e155470f248c536fb504d6da3cc616ab9bf192f3df2c5bfa467f3904517943efe8e5cadf312499d109380ac5a9b5ccf" +
            "c04cbaf3ee3994720a8efb67ca405b76c1342eee1eba948d87a2fe703f3156e5597f9c4c141b8cb0451e78a87ad35954707241f" +
            "00aa72ef4c3382c82db62acf9ac05b3f8d1d5432b7d48f4e25a90008902a826cedb8b60786df41f6354c35af91a625d9");
    private static final KeyPair FORGED = rsaKeyPairHex(
        "ce574a2ce1510a31ef0ffa0387282f002e6c2e4caeaff52d6061180a8d580180207423b0d47f8294a703c3835e7172b1b075e4c0b78" +
            "0a52b6d855d4a1cdc8e11d84ae5281d1753eae625b21dce2d70cb1aa5cb32fa92f84aced7cda419e440115a3c815c8ea3405f8e" +
            "a10947244fd3d6a38b6ec115a6ef30f62d1197d6c9601a58e98803001f1e73a4c1eaee42746144b17277c7ea732b1d798b8581c" +
            "5963b0af3889341ce641480caafced3cf7a1c9ea16944f62eef98e26aae6f1548ed8a222cd9233282a2784e08daf744d26208b2" +
            "6111d79307cf548f745d647856462432989808f33b1a2c104914ea5b4397fc52b7f79afcd762011e76dc6543426f9a5d",
        "37590bb2a34d05c862d397c6df3586cee67ee22721cd5185315836f9a56065f31b8292c07d4cb02e6d3e154f503e57002905f743275" +
            "23fe17a632451b1be08dad05cc5983465ac8ab7252fd3b1651a630ccf38cd2684554c6d466348b184cee5278e9dcfb5d4084e4b" +
            "02c499d3017820473180ed35d9cde3efb10cfec85c907a8e8d6b579835113f5583c4299b1e565840f4cdabfb6a72af731f735c4" +
            "3b8395813a64a8b1894530cc1e18c45f678482462383951b26ab943cc27c0704c78440b8db41b5abe0adfcb30c591408177f3b8" +
            "1ac2e949105af817097cdd31720e94824176f11c439f1ecb4587957012a5fb2eb7d074e45f092067d56b54608a91d715",
        "1edf6e189ea70c151395fad56f239a9e85a2a1dab87e58bbfb1e207103b15b81db38b82fe37e6efa4c93582793cb7fd3e31143895b2" +
            "3968fadd39e7a17e9ee9bc97261f4e42f595140bf70723e65ed5b32d28cb04a43b7ac4fd7d9a9d37e07eb4809af832e0c47fb15" +
            "3ecadfcb56d2641e42b46fbe62ff72199596feeea9c26f5adbb92c759bc09cf69e6c0fa86deb2d4468e8f9e38af7c0fef16e830" +
            "a902bbd43649a50eb76c82ec2fc9ef210ac2f24271c01ff18695721a9287da55f8c5dfbf167c53bf675dc5b9da57a0df49fdcb2" +
            "88ff9fa33cdd5ff602ef524fe221cfd52c803282f12b38df0577f238a029982733c8e07481354c39e0958ef8c8ff9f8d");
    private static final KeyPair LEAF_KEYS = rsaKeyPairHex(
        "e0f234c27c1344d08e7d769cb1a2d44d6909b76993a5a5c64f8649fb017e89c3d24f00b28ac40fbb87d866a2d65b874206f09108444" +
            "6ca8807c76f678536d2d6acfef27c569ef93c2e95c2f98c099a45b7ad3638daf8f7bf250fddaa2aef3e305334b59cdaad780baf" +
            "a998d33cbead62a41e95abafe03fc30d6714b6abbe0c8192ebb3080cfa5c9d90070ec6841252b6a072569efb73bea03ed6fe748" +
            "1173b97f0252863d18843633ae3064b6319d1aff3552698ab844dd03959b623e43a1ab6ecfd82471764ef0724272456e426ebfe" +
            "14a0e7bf9f09251eaeb5deb5a135e848526d85330617c545579bb4272d33216f04e51ff1c11e92adc3c0865fdc31a659",
        "10001",
        "42d856cb50799d6268656a20e83c9de01f0d8f1e658cbcf5705e548fad82ffc75c30b3e15a9126a7b097a2f052c8c229e1cc0d1d2ac" +
            "4ea9c7fcb4914b7267282eec7982150d04efa0e51dcadb16a8d18989b755871e1b8256a0b0bf0ec6f49c8ac812652e53cd5468b" +
            "bdd737367ee7213fea02ca112a8f68140c84c03fcaeb05eb7460f72b942f7122b18eadf66502117a38424dfc95d0a58e62a88f6" +
            "aea617640048ec9e5eb0d834c78ad81b4e48cf86c3dd3aaf173d61091a113199a76b9a468400540a71f7d3193a6c570138083dd" +
            "6c2c492b655a7c5ee5586d9c1b74742e4bf7998317b0ea6f1465da3f29d50eda0b7e149f41e24deabbfc8fc285ccd1dd");

    @Disabled("Only needed to generate test keys")
    @Test
    public void generateKeys() throws Exception {
        X509Bundle root = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.rsa2048)
            .subject("CN=TrustedRootCA")
            .setIsCertificateAuthority(true)
            .serial(new BigInteger("11111111", 10))
            .notBefore(Instant.EPOCH)
            .notAfter(Instant.EPOCH.plus(100 * 365, ChronoUnit.DAYS))
            .buildSelfSigned();
        X509Bundle leafBundle = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.rsa2048)
            .subject("CN=Leaf")
            .serial(new BigInteger("22222222", 10))
            .notBefore(Instant.EPOCH)
            .notAfter(Instant.EPOCH.plus(100 * 365, ChronoUnit.DAYS))
            .buildIssuedBy(root);
        X509Certificate leaf = leafBundle.getCertificate();
        assertEquals("SHA256withRSA", leaf.getSigAlgName());

        int k = leaf.getSignature().length;
        BigInteger s = new BigInteger(1, leaf.getSignature());
        BigInteger m = new BigInteger(1, pkcs1(MessageDigest.getInstance("SHA-256")
            .digest(leaf.getTBSCertificate()), k));

        BigInteger[] key = substituteKey(s, m, k * 8);
        BigInteger n = key[0];
        BigInteger e = key[1];
        BigInteger d = key[2];
        assertEquals(m, s.modPow(e, n));
        KeyPair forged = rsaKeyPair(n, e, d);
        assertNotEquals(root.getCertificate().getPublicKey(), forged.getPublic());
        KeyPair original = root.getKeyPair();
        KeyPair leafKeys = leafBundle.getKeyPair();

        System.out.println("private static final KeyPair ORIGINAL = rsaKeyPairHex(\"" +
            ((RSAPublicKey) original.getPublic()).getModulus().toString(16) + "\", \"" +
            ((RSAPublicKey) original.getPublic()).getPublicExponent().toString(16) + "\", \"" +
            ((RSAPrivateKey) original.getPrivate()).getPrivateExponent().toString(16) + "\");");
        System.out.println("private static final KeyPair FORGED = rsaKeyPairHex(\"" +
            ((RSAPublicKey) forged.getPublic()).getModulus().toString(16) + "\", \"" +
            ((RSAPublicKey) forged.getPublic()).getPublicExponent().toString(16) + "\", \"" +
            ((RSAPrivateKey) forged.getPrivate()).getPrivateExponent().toString(16) + "\");");
        System.out.println("private static final KeyPair LEAF_KEYS = rsaKeyPairHex(\"" +
            ((RSAPublicKey) leafKeys.getPublic()).getModulus().toString(16) + "\", \"" +
            ((RSAPublicKey) leafKeys.getPublic()).getPublicExponent().toString(16) + "\", \"" +
            ((RSAPrivateKey) leafKeys.getPrivate()).getPrivateExponent().toString(16) + "\");");
    }

    private static KeyPair rsaKeyPairHex(String modulus, String publicExponent, String privateExponent) {
        return rsaKeyPair(new BigInteger(modulus, 16),
            new BigInteger(publicExponent, 16),
            new BigInteger(privateExponent, 16));
    }

    private static KeyPair rsaKeyPair(BigInteger modulus, BigInteger publicExponent, BigInteger privateExponent) {
        try {
            KeyFactory rsa = KeyFactory.getInstance("RSA");
            PublicKey forgedPublic = rsa.generatePublic(new RSAPublicKeySpec(modulus, publicExponent));
            PrivateKey forgedPrivate = rsa.generatePrivate(new RSAPrivateKeySpec(modulus, privateExponent));
            return new KeyPair(forgedPublic, forgedPrivate);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @Timeout(value = 120, unit = TimeUnit.SECONDS)
    void findIssuerDoesNotAcceptSubstitutedRsaKey() throws Exception {
        X509Bundle root = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.rsa2048)
            .subject("CN=TrustedRootCA")
            .setIsCertificateAuthority(true)
            .serial(new BigInteger("11111111", 10))
            .notBefore(Instant.EPOCH)
            .notAfter(Instant.EPOCH.plus(100 * 365, ChronoUnit.DAYS))
            .keyPair(ORIGINAL)
            .buildSelfSigned();
        X509Bundle leafBundle = new CertificateBuilder()
            .algorithm(CertificateBuilder.Algorithm.rsa2048)
            .subject("CN=Leaf")
            .serial(new BigInteger("22222222", 10))
            .notBefore(Instant.EPOCH)
            .notAfter(Instant.EPOCH.plus(100 * 365, ChronoUnit.DAYS))
            .keyPair(LEAF_KEYS)
            .buildIssuedBy(root);
        X509Certificate leaf = leafBundle.getCertificate();
        assertEquals("SHA256withRSA", leaf.getSigAlgName());

        // The leaf signature verifies under the substituted key.
        try {
            leaf.verify(FORGED.getPublic());
        } catch (SignatureException ex) {
            // Disable this test on JDKs/Crypto Providers that reject overly large public exponents,
            // for instance Amazon Corretto Crypto Provider (ACCP).
            Assumptions.abort("Installed crypto provider disallow large public exponents.");
        }

        // A CA certificate with the real issuer name and the substituted key, self-signed with the matching
        // private key, so the attacker can sign anything with it.
        X500Name issuerName = X500Name.getInstance(leaf.getIssuerX500Principal().getEncoded());
        Date now = new Date();
        X509CertificateHolder forgedHolder = new JcaX509v3CertificateBuilder(issuerName, BigInteger.TEN,
                new Date(now.getTime() - 86400000L), new Date(now.getTime() + 86400000L), issuerName,
                FORGED.getPublic())
                .build(new JcaContentSignerBuilder("SHA256withRSA").build(FORGED.getPrivate()));
        X509Certificate forgedCa = new JcaX509CertificateConverter().getCertificate(forgedHolder);
        forgedCa.verify(FORGED.getPublic());

        // The certificate the attacker sent is not part of the path to the trust anchor, so it must not be returned.
        X509Certificate issuer = OcspClient.findIssuer(new Certificate[] { leaf, forgedCa },
                new X509Certificate[] { root.getCertificate() });
        assertThat(issuer).isEqualTo(root.getCertificate()).isNotEqualTo(forgedCa);
    }

    private static byte[] pkcs1(byte[] hash, int k) {
        byte[] em = new byte[k];
        int t = SHA256_DIGEST_INFO.length + hash.length;
        em[0] = 0;
        em[1] = 1;
        for (int i = 2; i < k - t - 1; i++) {
            em[i] = (byte) 0xff;
        }
        em[k - t - 1] = 0;
        System.arraycopy(SHA256_DIGEST_INFO, 0, em, k - t, SHA256_DIGEST_INFO.length);
        System.arraycopy(hash, 0, em, k - hash.length, hash.length);
        return em;
    }

    /**
     * Returns {n, e, d} with s^e = m mod n, n of exactly {@code bits} bits and n &gt; s, m.
     * n = p * q where p - 1 and q - 1 are 2 times a product of distinct ~24 bit primes, so discrete logs are cheap.
     */
    private static BigInteger[] substituteKey(BigInteger s, BigInteger m, int bits) {
        for (;;) {
            Set<BigInteger> used = new HashSet<BigInteger>();
            List<BigInteger> pf = new ArrayList<BigInteger>();
            BigInteger p = smoothPrime(bits / 2, s, m, used, pf);
            List<BigInteger> qf = new ArrayList<BigInteger>();
            BigInteger q = smoothPrime(bits / 2, s, m, used, qf);
            BigInteger n = p.multiply(q);
            if (n.bitLength() != bits || n.compareTo(s) <= 0 || n.compareTo(m) <= 0) {
                continue;
            }
            BigInteger xp = dlog(s, m, p, pf);
            BigInteger xq = dlog(s, m, q, qf);
            // e = xp mod (p - 1), e = xq mod (q - 1) / 2; parities agree because both are odd.
            BigInteger m1 = p.subtract(BigInteger.ONE);
            BigInteger m2 = q.subtract(BigInteger.ONE).shiftRight(1);
            BigInteger e = crt(xp, m1, xq.mod(m2), m2);
            BigInteger lambda = m1.multiply(m2);
            if (!e.gcd(lambda).equals(BigInteger.ONE)) {
                continue;
            }
            return new BigInteger[] { n, e, e.modInverse(lambda) };
        }
    }

    // p = 2 * prod(f) + 1 prime, s a generator mod p and m a non residue (so the log is odd).
    private static BigInteger smoothPrime(int bits, BigInteger s, BigInteger m, Set<BigInteger> used,
                                          List<BigInteger> factors) {
        for (;;) {
            factors.clear();
            BigInteger prod = TWO;
            while (prod.bitLength() < bits - 24) {
                BigInteger f = BigInteger.probablePrime(24, RANDOM);
                if (!used.contains(f) && !factors.contains(f)) {
                    factors.add(f);
                    prod = prod.multiply(f);
                }
            }
            BigInteger f = BigInteger.probablePrime(bits - prod.bitLength() + 1, RANDOM);
            if (used.contains(f) || factors.contains(f) || f.bitLength() < 3) {
                continue;
            }
            BigInteger p = prod.multiply(f).add(BigInteger.ONE);
            if (p.bitLength() != bits || !p.isProbablePrime(64)) {
                continue;
            }
            factors.add(f);
            BigInteger pm1 = p.subtract(BigInteger.ONE);
            if (s.modPow(pm1.shiftRight(1), p).equals(BigInteger.ONE) ||
                    m.modPow(pm1.shiftRight(1), p).equals(BigInteger.ONE)) {
                continue;
            }
            boolean generator = true;
            for (BigInteger g : factors) {
                if (s.modPow(pm1.divide(g), p).equals(BigInteger.ONE)) {
                    generator = false;
                    break;
                }
            }
            if (generator) {
                used.addAll(factors);
                return p;
            }
        }
    }

    // Pohlig-Hellman: x with s^x = m mod p, p - 1 = 2 * prod(factors), all distinct.
    private static BigInteger dlog(BigInteger s, BigInteger m, BigInteger p, List<BigInteger> factors) {
        BigInteger pm1 = p.subtract(BigInteger.ONE);
        BigInteger x = BigInteger.ONE; // odd, m is a non residue
        BigInteger mod = TWO;
        for (BigInteger f : factors) {
            BigInteger e = pm1.divide(f);
            BigInteger xf = bsgs(s.modPow(e, p), m.modPow(e, p), f, p);
            x = crt(x, mod, xf, f);
            mod = mod.multiply(f);
        }
        assertEquals(m.mod(p), s.modPow(x, p));
        return x;
    }

    private static BigInteger bsgs(BigInteger g, BigInteger h, BigInteger order, BigInteger p) {
        long n = order.longValue();
        long step = (long) Math.ceil(Math.sqrt(n));
        Map<BigInteger, Long> baby = new HashMap<BigInteger, Long>();
        BigInteger cur = BigInteger.ONE;
        for (long j = 0; j < step; j++) {
            baby.put(cur, j);
            cur = cur.multiply(g).mod(p);
        }
        BigInteger giant = g.modPow(BigInteger.valueOf(step), p).modInverse(p);
        cur = h;
        for (long i = 0; i <= step; i++) {
            Long j = baby.get(cur);
            if (j != null) {
                return BigInteger.valueOf(i * step + j).mod(order);
            }
            cur = cur.multiply(giant).mod(p);
        }
        throw new IllegalStateException("no log");
    }

    private static BigInteger crt(BigInteger a1, BigInteger m1, BigInteger a2, BigInteger m2) {
        BigInteger t = a2.subtract(a1).multiply(m1.modInverse(m2)).mod(m2);
        return a1.add(m1.multiply(t));
    }
}
