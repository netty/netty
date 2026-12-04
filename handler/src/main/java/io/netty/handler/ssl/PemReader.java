/*
 * Copyright 2014 The Netty Project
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
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.base64.Base64;
import io.netty.util.CharsetUtil;
import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.KeyException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a PEM file and converts it into a list of DERs so that they are imported into a {@link KeyStore} easily.
 */
final class PemReader {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(PemReader.class);

    // The patterns below are written so that matching is linear in the size of the input, as the PEM data may be
    // supplied by an untrusted party (ReDoS, CWE-1333):
    //  - We do not start with an unbounded "-+" as this makes Matcher.find(...) quadratic for a long run of '-'
    //    (every start offset in the run is tried and consumes the rest of the run). Instead we match the keyword
    //    and require that it is directly preceded by a '-' via a lookbehind. The leading dashes are not needed
    //    by the callers, only the end of the match is used.
    //  - The label between the keyword and the closing dashes is first checked with a lookahead and then consumed
    //    with a possessive quantifier, so there is no backtracking over every occurrence of the label text.
    //
    // The certificate patterns capture the label so we can allowlist plain "CERTIFICATE" blocks only. Other labels
    // such as OpenSSL's "TRUSTED CERTIFICATE" carry additional data (X509_CERT_AUX trust settings) that we can not
    // honor, so these blocks are skipped instead of being silently turned into unrestricted trust anchors.
    private static final String CERTIFICATE_LABEL = "CERTIFICATE";
    private static final Pattern CERT_HEADER = Pattern.compile(
            "(?<=-)BEGIN\\s(?=[^-\\r\\n]*CERTIFICATE)([^-\\r\\n]*+)-++\\s++");
    private static final Pattern CERT_FOOTER = Pattern.compile(
            "(?<=-)END\\s(?=[^-\\r\\n]*CERTIFICATE)([^-\\r\\n]*+)-++\\s*+");
    private static final Pattern KEY_HEADER = Pattern.compile(
            "(?<=-)BEGIN\\s(?=[^-\\r\\n]*PRIVATE\\s+KEY)[^-\\r\\n]*+-++\\s++");
    private static final Pattern KEY_FOOTER = Pattern.compile(
            "(?<=-)END\\s(?=[^-\\r\\n]*PRIVATE\\s+KEY)[^-\\r\\n]*+-++\\s*+");
    private static final Pattern BODY = Pattern.compile("[a-z0-9+/=][a-z0-9+/=\\r\\n]*", Pattern.CASE_INSENSITIVE);

    static ByteBuf[] readCertificates(File file) throws CertificateException {
        try {
            InputStream in = new FileInputStream(file);

            try {
                return readCertificates(in);
            } finally {
                safeClose(in);
            }
        } catch (FileNotFoundException e) {
            throw new CertificateException("could not find certificate file: " + file);
        }
    }

    static ByteBuf[] readCertificates(InputStream in) throws CertificateException {
        String content;
        try {
            content = readContent(in);
        } catch (IOException e) {
            throw new CertificateException("failed to read certificate input stream", e);
        }

        List<ByteBuf> certs = new ArrayList<ByteBuf>();
        Matcher m = CERT_HEADER.matcher(content);
        List<String> skippedLabels = new ArrayList<String>();
        int start = 0;
        try {
            for (;;) {
                if (!m.find(start)) {
                    break;
                }
                String headerLabel = m.group(1).trim();
                // Here and below it's necessary to save the position as it is reset
                // after calling usePattern() on Android due to a bug.
                //
                // See https://issuetracker.google.com/issues/293206296
                start = m.end();
                m.usePattern(BODY);
                if (!m.find(start)) {
                    break;
                }

                ByteBuf base64 = Unpooled.copiedBuffer(m.group(0), CharsetUtil.US_ASCII);
                try {
                    start = m.end();
                    m.usePattern(CERT_FOOTER);
                    if (!m.find(start)) {
                        // Certificate is incomplete.
                        break;
                    }
                    String footerLabel = m.group(1).trim();
                    if (CERTIFICATE_LABEL.equals(headerLabel) && CERTIFICATE_LABEL.equals(footerLabel)) {
                        ByteBuf der = Base64.decode(base64);
                        certs.add(der);
                    } else {
                        skippedLabels.add(CERTIFICATE_LABEL.equals(headerLabel) ? footerLabel : headerLabel);
                    }
                } finally {
                    base64.release();
                }

                start = m.end();
                m.usePattern(CERT_HEADER);
            }
        } catch (Throwable e) {
            for (ByteBuf cert : certs) {
                cert.release();
            }
            PlatformDependent.throwException(e);
        }

        if (!skippedLabels.isEmpty()) {
            logger.warn("Skipped {} PEM block(s) with unsupported label(s) {}. Only 'BEGIN CERTIFICATE' blocks are " +
                    "supported as OpenSSL trust settings (e.g. 'TRUSTED CERTIFICATE') can not be honored.",
                    skippedLabels.size(), skippedLabels);
        }

        if (certs.isEmpty()) {
            if (!skippedLabels.isEmpty()) {
                throw new CertificateException("found no certificates in input stream (skipped PEM block(s) with " +
                        "unsupported label(s) " + skippedLabels + ")");
            }
            throw new CertificateException("found no certificates in input stream");
        }

        return certs.toArray(new ByteBuf[0]);
    }

    static ByteBuf readPrivateKey(File file) throws KeyException {
        try {
            InputStream in = new FileInputStream(file);

            try {
                return readPrivateKey(in);
            } finally {
                safeClose(in);
            }
        } catch (FileNotFoundException e) {
            throw new KeyException("could not find key file: " + file);
        }
    }

    static ByteBuf readPrivateKey(InputStream in) throws KeyException {
        String content;
        try {
            content = readContent(in);
        } catch (IOException e) {
            throw new KeyException("failed to read key input stream", e);
        }
        int start = 0;
        Matcher m = KEY_HEADER.matcher(content);
        if (!m.find(start)) {
            throw keyNotFoundException();
        }
        start = m.end();
        m.usePattern(BODY);
        if (!m.find(start)) {
            throw keyNotFoundException();
        }

        ByteBuf base64 = Unpooled.copiedBuffer(m.group(0), CharsetUtil.US_ASCII);
        try {
            start = m.end();
            m.usePattern(KEY_FOOTER);
            if (!m.find(start)) {
                // Key is incomplete.
                throw keyNotFoundException();
            }
            return Base64.decode(base64);
        } finally {
            base64.release();
        }
    }

    private static KeyException keyNotFoundException() {
        return new KeyException("could not find a PKCS #8 private key in input stream" +
                " (see https://netty.io/wiki/sslcontextbuilder-and-private-key.html for more information)");
    }

    private static String readContent(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[8192];
            for (;;) {
                int ret = in.read(buf);
                if (ret < 0) {
                    break;
                }
                out.write(buf, 0, ret);
            }
            return out.toString(CharsetUtil.US_ASCII.name());
        } finally {
            safeClose(out);
        }
    }

    private static void safeClose(InputStream in) {
        try {
            in.close();
        } catch (IOException e) {
            logger.warn("Failed to close a stream.", e);
        }
    }

    private static void safeClose(OutputStream out) {
        try {
            out.close();
        } catch (IOException e) {
            logger.warn("Failed to close a stream.", e);
        }
    }

    private PemReader() { }
}
