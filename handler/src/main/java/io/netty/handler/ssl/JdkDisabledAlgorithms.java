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

import io.netty.util.internal.EmptyArrays;
import io.netty.util.internal.SystemPropertyUtil;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.security.Security;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Evaluates the {@code jdk.tls.disabledAlgorithms} <strong>security</strong> property (see
 * {@link Security#getProperty(String)}) so the OpenSSL based implementations can honor it in a similar way
 * as the JDK's {@link javax.net.ssl.SSLEngine} does.
 * <p>
 * Evaluating the property can be turned off by setting the system property
 * {@value #RESPECT_PROPERTY} to {@code false}.
 * <p>
 * Only plain, unconditional entries are supported: protocol names (e.g. {@code TLSv1}), algorithm names that
 * are a component of a cipher suite name (e.g. {@code RC4}, {@code 3DES_EDE_CBC}, {@code anon}), the standard names
 * the JDK uses for the key exchange and MAC algorithms of a cipher suite (e.g. {@code DH}, {@code SHA1},
 * {@code HmacSHA256}) and cipher suite names with {@code '*'} wildcards (e.g. {@code TLS_RSA_*}). Entries with
 * constraints (e.g. {@code RSA keySize < 1024}) or directives (e.g. {@code include ...}) contain whitespace and are
 * ignored (and logged on debug level) as they can not be evaluated from the name alone. Named groups (e.g.
 * {@code x25519}) are not supported either, so a group that is disabled in the JDK can still be negotiated.
 * <p>
 * The matching is stricter than the one of the JDK in one respect: an entry that is a component of a cipher suite
 * name (e.g. {@code AES_128}, {@code SHA} or {@code CHACHA20}) disables all cipher suites that contain it, while the
 * JDK ignores such names.
 * <p>
 * The property is read when {@link #current()} is called (once per {@code SslContext}), so a value set via
 * {@link Security#setProperty(String, String)} before the context is created is honored, even if the OpenSSL classes
 * were initialized earlier.
 */
final class JdkDisabledAlgorithms {

    private static final InternalLogger logger = InternalLoggerFactory.getInstance(JdkDisabledAlgorithms.class);

    static final String PROPERTY = "jdk.tls.disabledAlgorithms";

    /**
     * System property that allows to opt out of honoring the security property by the OpenSSL based implementations,
     * which is done by default.
     */
    static final String RESPECT_PROPERTY = "io.netty.handler.ssl.openssl.respectJdkDisabledAlgorithms";
    private static final boolean RESPECT = SystemPropertyUtil.getBoolean(RESPECT_PROPERTY, true);

    private static final String[] DH_ALIASES = { "dh", "diffiehellman" };
    private static final String[] DH_DSS_ALIASES = { "dh", "diffiehellman", "dsa" };
    private static final String[] MD5_ALIASES = { "hmacmd5" };
    // The JDK also uses SHA-256 as the PRF hash of the *_SHA cipher suites.
    private static final String[] SHA_ALIASES = { "sha1", "sha-1", "hmacsha1", "sha256", "sha-256", "hmacsha256" };
    private static final String[] SHA256_ALIASES = { "sha-256", "hmacsha256" };
    private static final String[] SHA384_ALIASES = { "sha-384", "hmacsha384" };

    // The most recently parsed value of the security property. Security.getProperty(...) returns the same String
    // instance as long as the property is not changed, so the identity of the value is enough to detect a change.
    private static volatile JdkDisabledAlgorithms cached;
    private static final JdkDisabledAlgorithms NONE = new JdkDisabledAlgorithms(null);

    private final String source;
    private final Set<String> disabled;
    // The disabled algorithms enclosed in '_' (e.g. "_rc4_"), so they can be matched against a '_' delimited cipher
    // suite name without allocating.
    private final String[] delimitedDisabled;
    // Cipher suite name patterns that contain '*' wildcards, in lower case.
    private final String[] wildcards;

    JdkDisabledAlgorithms(String value) {
        source = value;
        Set<String> plain = new HashSet<String>();
        List<String> patterns = new ArrayList<String>();
        parse(value, plain, patterns);
        disabled = plain.isEmpty() ? Collections.<String>emptySet() : plain;
        delimitedDisabled = new String[plain.size()];
        int i = 0;
        for (String algorithm : plain) {
            delimitedDisabled[i++] = '_' + algorithm + '_';
        }
        wildcards = patterns.isEmpty() ? EmptyArrays.EMPTY_STRINGS : patterns.toArray(EmptyArrays.EMPTY_STRINGS);
    }

    /**
     * Returns the algorithms that are currently disabled via the {@code jdk.tls.disabledAlgorithms} security property.
     */
    static JdkDisabledAlgorithms current() {
        if (!RESPECT) {
            return NONE;
        }
        String value = read();
        JdkDisabledAlgorithms current = cached;
        // Compare by identity on purpose, see the comment on the cached field.
        if (current != null && current.source == value) {
            return current;
        }
        current = new JdkDisabledAlgorithms(value);
        cached = current;
        return current;
    }

    private static String read() {
        try {
            return Security.getProperty(PROPERTY);
        } catch (Throwable cause) {
            // For example a SecurityException.
            logger.debug("Unable to read the security property '{}'", PROPERTY, cause);
            return null;
        }
    }

    private static void parse(String value, Set<String> plain, List<String> patterns) {
        if (value == null) {
            return;
        }
        String unquoted = value;
        // Same as the JDK, the value may be enclosed in double quotes.
        if (unquoted.length() >= 2 && unquoted.charAt(0) == '"' && unquoted.charAt(unquoted.length() - 1) == '"') {
            unquoted = unquoted.substring(1, unquoted.length() - 1);
        }
        for (String entry : unquoted.split(",")) {
            String algorithm = entry.trim();
            if (algorithm.isEmpty()) {
                continue;
            }
            if (containsWhitespace(algorithm)) {
                // Constraint or directive, we can only handle plain names.
                logger.debug("Ignoring the entry '{}' of the security property '{}' as it has a constraint or is a " +
                        "directive, which is not supported", algorithm, PROPERTY);
                continue;
            }
            algorithm = algorithm.toLowerCase(Locale.ROOT);
            if (algorithm.startsWith("ssl_")) {
                // SSL_ and TLS_ prefixed names refer to the same cipher suite.
                algorithm = "tls_" + algorithm.substring(4);
            }
            if (algorithm.indexOf('*') >= 0) {
                // Same as the JDK, only cipher suites starting with TLS_ are allowed to have wildcard characters.
                if (algorithm.startsWith("tls_")) {
                    patterns.add(algorithm);
                } else {
                    logger.debug("Ignoring the entry '{}' of the security property '{}' as only cipher suites " +
                            "may have wildcards", algorithm, PROPERTY);
                }
                continue;
            }
            plain.add(algorithm);
        }
    }

    private static boolean containsWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns {@code true} if no algorithm that can be evaluated is disabled.
     */
    boolean isEmpty() {
        return disabled.isEmpty() && wildcards.length == 0;
    }

    boolean isProtocolDisabled(String protocol) {
        return protocol != null && !disabled.isEmpty() && disabled.contains(protocol.toLowerCase(Locale.ROOT));
    }

    /**
     * Returns {@code true} if the given cipher suite is disabled. Both the JSSE / standard Java name (e.g.
     * {@code TLS_RSA_WITH_RC4_128_SHA}) and the OpenSSL name (e.g. {@code AES128-SHA}) are supported.
     * <p>
     * A cipher suite is disabled if it matches a wildcard pattern, or if it contains a disabled algorithm as one of
     * its {@code '_'} separated components or as one of the standard algorithm names the JDK decomposes a cipher suite
     * into.
     */
    boolean isCipherSuiteDisabled(String cipherSuite) {
        if (isEmpty()) {
            return false;
        }
        String name = cipherSuite.toLowerCase(Locale.ROOT);
        if (name.startsWith("ssl_")) {
            // SSL_ and TLS_ prefixed names refer to the same cipher suite.
            name = "tls_" + name.substring(4);
        } else if (!name.startsWith("tls_")) {
            // Might be an OpenSSL name, we need to evaluate the Java name as that is what the property is based on.
            String javaName = CipherSuiteConverter.toJava(cipherSuite, "TLS");
            if (javaName != null) {
                name = javaName.toLowerCase(Locale.ROOT);
            }
        }
        return isJavaCipherSuiteDisabled(name);
    }

    private boolean isJavaCipherSuiteDisabled(String name) {
        for (String pattern : wildcards) {
            if (matchesWildcard(pattern, name)) {
                return true;
            }
        }
        if (disabled.isEmpty()) {
            return false;
        }
        // Add a delimiter to both sides so we can match components, including multi-part ones like 3DES_EDE_CBC,
        // without matching a part of a component (DES vs 3DES, ECDH vs ECDHE).
        String delimited = '_' + name + '_';
        for (String algorithm : delimitedDisabled) {
            if (delimited.contains(algorithm)) {
                return true;
            }
        }
        // The JDK also decomposes a cipher suite into the standard names of its algorithms, which do not necessarily
        // match a component of the cipher suite name.
        return containsDisabled(keyExchangeAliases(name)) || containsDisabled(macAliases(name)) ||
                isCipherAliasDisabled(delimited);
    }

    private boolean containsDisabled(String[] aliases) {
        for (String alias : aliases) {
            if (disabled.contains(alias)) {
                return true;
            }
        }
        return false;
    }

    private static String[] keyExchangeAliases(String name) {
        int with = name.indexOf("_with_");
        if (with <= 4) {
            // TLSv1.3 cipher suites have no key exchange component.
            return EmptyArrays.EMPTY_STRINGS;
        }
        String keyExchange = name.substring(4, with);
        if (keyExchange.startsWith("dh")) {
            // DH, DHE, DH_anon, ... are all DiffieHellman. This does not include ECDH(E).
            return keyExchange.endsWith("dss") ? DH_DSS_ALIASES : DH_ALIASES;
        }
        return EmptyArrays.EMPTY_STRINGS;
    }

    // The delimited name is expected, see isJavaCipherSuiteDisabled(...).
    private boolean isCipherAliasDisabled(String delimited) {
        if (delimited.contains("_3des_ede_cbc_") && disabled.contains("desede")) {
            return true;
        }
        if (delimited.contains("_chacha20_poly1305_") && disabled.contains("chacha20-poly1305")) {
            return true;
        }
        if (delimited.contains("_null_") && disabled.contains("c_null")) {
            return true;
        }
        // The JDK transformations of the CBC and GCM ciphers end with NoPadding (e.g. AES/CBC/NoPadding). This does not
        // include ChaCha20-Poly1305, whose transformation is just ChaCha20-Poly1305, so the JDK keeps these suites
        // enabled if NoPadding is disabled.
        return (delimited.contains("_cbc_") || delimited.contains("_gcm_")) && disabled.contains("nopadding");
    }

    private static String[] macAliases(String name) {
        int idx = name.lastIndexOf('_');
        String mac = idx == -1 ? name : name.substring(idx + 1);
        // Also used for the PRF / hash of AEAD cipher suites.
        switch (mac) {
            case "md5":
                return MD5_ALIASES;
            case "sha":
                return SHA_ALIASES;
            case "sha256":
                return SHA256_ALIASES;
            case "sha384":
                return SHA384_ALIASES;
            default:
                return EmptyArrays.EMPTY_STRINGS;
        }
    }

    // Both arguments are expected to be lower case.
    private static boolean matchesWildcard(String pattern, String name) {
        int p = 0;
        int n = 0;
        int starIdx = -1;
        int matchIdx = 0;
        while (n < name.length()) {
            if (p < pattern.length() && pattern.charAt(p) == '*') {
                starIdx = p++;
                matchIdx = n;
            } else if (p < pattern.length() && pattern.charAt(p) == name.charAt(n)) {
                p++;
                n++;
            } else if (starIdx != -1) {
                p = starIdx + 1;
                n = ++matchIdx;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') {
            p++;
        }
        return p == pattern.length();
    }
}
