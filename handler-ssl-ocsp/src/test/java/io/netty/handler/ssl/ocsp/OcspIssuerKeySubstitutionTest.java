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

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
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
import java.security.spec.RSAPrivateKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Duplicate signature key selection: for an RSA signed certificate, a key pair can be computed whose public key
 * verifies the existing signature. A certificate that carries such a key and has the name of the real issuer must
 * not be used as the issuer, as its private key is known to the attacker.
 */
class OcspIssuerKeySubstitutionTest {

    private static final Date NOT_BEFORE = new Date(0L);
    private static final Date NOT_AFTER = new Date(100 * 365 * 86400000L);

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
        "f278064ee8872e1e146ffcfddcb1a3917dd48b7733528f34311538af2d0d8b0c5ed1bb7a6b533ab97a774ec34b5692c1dda5" +
            "715a624665da7148de559a4e5cc2f0479a1a69b6228a11ed96b5445a0a9f3ac67c064a1fe628de96e165b88fb64fa87b93df" +
            "499a8791fa6f6acc0aa4911b7a12aa64c267943057e408b19b48ead220537c5877a4b118a1f8333b1d79b3c48c898c4f7c24" +
            "8d5f69855334b04c267dfd8354d5b446b439fafe7b1a97ef510400b0c35c276f09340826311b3db955ea6ec8ea0ac8da8f38" +
            "c10b636e559fc7d3d7ac1a0a2f261b31e9c38f514717f17f1a40bc4049819c7fa8e0de81fc479d116b4d59d8026f447ac017" +
            "ac3c3b357705",
        "52772dcfeb65d27caf77f81b7d6f881fc45a50731e307c24dd918835c62be6174bbef573c845d39e3242630a5d989022e961" +
            "1bf298705296da97024cad2003114ddce8ab8c8ccd0021e307ecef50eedc56285a87245ead5383e570c011b63b9462c891c3" +
            "3cfe2e13c5eda7618a93a1312d03861e676d323aff040f0a9c124f4b5d5ba0435e0e4832ba0c71ddd34e7d5b9a472463f61c" +
            "437559dfcd1ea775b2c998b46d0d404ace1dc8582bed6e1bb1fd2dcf0d1c8f9a79a15ef73202afc0b04a937d806aee73d9ab" +
            "30d1aa714ff57fdec640cec27db1c66f0134390060fb958baadc26f807b3a551615e2a2ef55840d4b4caf0bd692a8ea95967" +
            "d489a4f63b01",
        "50342ab327cbac67dc4a974ea22b9897098a9be4e099a74fe45b711b465b4e0e5ce1ec98e428774426e10f08dee84efeccd6" +
            "475e773cf93c46bc229fe23d2b0543ed5c8dc1ca7e6590ec2d42d738715af4fb5a602aecd8b72e1a103152eab2a91f5878af" +
            "136ccf02222247fb3f60d757fc483a8f3c6bc9843ba5e03fc41729a4ba6e0d787116935efb6886a1e25c127e5310fd2e8cfe" +
            "7d30acefaa19d6565f64a8ffd48646e40402d32b4ae65dc4e4ee83dfbbabe04e13b715d3e5025a3ab8a539cf8b6ef46beb14" +
            "3bf6587e1c34924f2cac394be8ed241fc072a4d6e77b5228b661ed4f1f6136455ca6f2c04d8adec4feccfe557d415bf6c1c1" +
            "ddb9403d3fe7");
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

    /**
     * Only needed to generate the {@code FORGED} key pair above: it verifies the signature of the leaf certificate
     * that is built by {@link #leaf(X509Certificate)}, so it must be regenerated if anything about it changes.
     */
    @Disabled("Only needed to generate test keys")
    @Test
    public void generateKeys() throws Exception {
        X509Certificate leaf = leaf(root());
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

        System.out.println("private static final KeyPair FORGED = rsaKeyPairHex(\"" +
            n.toString(16) + "\", \"" + e.toString(16) + "\", \"" + d.toString(16) + "\");");
    }

    /**
     * A deterministic self-signed CA certificate for {@link #ORIGINAL}.
     */
    private static X509Certificate root() throws Exception {
        X500Name name = new X500Name("CN=TrustedRootCA");
        X509CertificateHolder holder = new JcaX509v3CertificateBuilder(name, new BigInteger("11111111", 10),
                NOT_BEFORE, NOT_AFTER, name, ORIGINAL.getPublic())
                .addExtension(Extension.basicConstraints, true, new BasicConstraints(true))
                .build(new JcaContentSignerBuilder("SHA256withRSA").build(ORIGINAL.getPrivate()));
        return new JcaX509CertificateConverter().getCertificate(holder);
    }

    /**
     * A deterministic end-entity certificate for {@link #LEAF_KEYS}, issued by {@link #ORIGINAL}.
     */
    private static X509Certificate leaf(X509Certificate root) throws Exception {
        X509CertificateHolder holder = new JcaX509v3CertificateBuilder(
                X500Name.getInstance(root.getSubjectX500Principal().getEncoded()), new BigInteger("22222222", 10),
                NOT_BEFORE, NOT_AFTER, new X500Name("CN=Leaf"), LEAF_KEYS.getPublic())
                .addExtension(Extension.basicConstraints, true, new BasicConstraints(false))
                .build(new JcaContentSignerBuilder("SHA256withRSA").build(ORIGINAL.getPrivate()));
        return new JcaX509CertificateConverter().getCertificate(holder);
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
        X509Certificate root = root();
        X509Certificate leaf = leaf(root);
        assertEquals("SHA256withRSA", leaf.getSigAlgName());
        // The root is what the test trusts, make sure the hardcoded key is the one that signed the leaf.
        leaf.verify(root.getPublicKey());

        // The leaf signature verifies under the substituted key.
        try {
            leaf.verify(FORGED.getPublic());
        } catch (SignatureException ex) {
            // Disable this test on JDKs/Crypto Providers that reject overly large public exponents,
            // for instance Amazon Corretto Crypto Provider (ACCP).
            Assumptions.abort("Installed crypto provider disallow large public exponents.");
        }
        assertNotEquals(root.getPublicKey(), FORGED.getPublic());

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
                new X509Certificate[] { root });
        assertEquals(root, issuer);
        assertNotEquals(forgedCa, issuer);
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
