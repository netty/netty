/*
 * Copyright 2017 The Netty Project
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
package io.netty.handler.codec.http2;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.AsciiString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.netty.handler.codec.http.HttpHeaderNames.CONNECTION;
import static io.netty.handler.codec.http.HttpHeaderNames.COOKIE;
import static io.netty.handler.codec.http.HttpHeaderNames.HOST;
import static io.netty.handler.codec.http.HttpHeaderNames.KEEP_ALIVE;
import static io.netty.handler.codec.http.HttpHeaderNames.PROXY_CONNECTION;
import static io.netty.handler.codec.http.HttpHeaderNames.TE;
import static io.netty.handler.codec.http.HttpHeaderNames.TRANSFER_ENCODING;
import static io.netty.handler.codec.http.HttpHeaderNames.UPGRADE;
import static io.netty.handler.codec.http.HttpHeaderValues.GZIP;
import static io.netty.handler.codec.http.HttpHeaderValues.TRAILERS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class HttpConversionUtilTest {

    @Test
    public void connectNoPath() throws Exception {
        String authority = "netty.io:80";
        Http2Headers headers = new DefaultHttp2Headers();
        headers.authority(authority);
        headers.method(HttpMethod.CONNECT.asciiName());
        HttpRequest request = HttpConversionUtil.toHttpRequest(0, headers, true);
        assertNotNull(request);
        assertEquals(authority, request.uri());
        assertEquals(authority, request.headers().get(HOST));

        // Regular CONNECT (RFC 9113) must not carry Extended CONNECT (RFC 8441) state.
        assertFalse(request.headers().contains(HttpConversionUtil.ExtensionHeaderNames.PROTOCOL.text()));
        assertFalse(request.headers().contains(HttpConversionUtil.ExtensionHeaderNames.PATH.text()));
    }

    @Test
    public void extendedConnectPreservesProtocolAndPathAsExtensionHeaders() throws Exception {
        String authority = "ws.example:443";
        Http2Headers headers = new DefaultHttp2Headers();
        headers.method(HttpMethod.CONNECT.asciiName());
        headers.authority(authority);
        headers.scheme("https");
        headers.path("/admin/ws");
        headers.add(Http2Headers.PseudoHeaderName.PROTOCOL.value(), "websocket");

        HttpRequest request = HttpConversionUtil.toHttpRequest(0, headers, true);
        assertNotNull(request);

        // The request-target/URI for a CONNECT request stays the authority, same as a regular CONNECT
        // request: this fix does not change wire-level CONNECT behavior.
        assertEquals(authority, request.uri());
        assertEquals(HttpMethod.CONNECT, request.method());
        assertEquals(authority, request.headers().get(HOST));

        // But the Extended CONNECT (RFC 8441) state, which changes CONNECT semantics such that ':authority'
        // must not be treated as an ordinary tunnel target, is preserved so it is not confused with a
        // regular CONNECT request once converted to an HTTP/1.x object.
        assertEquals("websocket",
                request.headers().get(HttpConversionUtil.ExtensionHeaderNames.PROTOCOL.text()));
        assertEquals("/admin/ws",
                request.headers().get(HttpConversionUtil.ExtensionHeaderNames.PATH.text()));
    }

    @Test
    public void extendedConnectAndRegularConnectProduceDifferentHttpObjectShape() throws Exception {
        String authority = "ws.example:443";

        Http2Headers regularConnect = new DefaultHttp2Headers();
        regularConnect.method(HttpMethod.CONNECT.asciiName());
        regularConnect.authority(authority);
        HttpRequest regularConnectRequest = HttpConversionUtil.toHttpRequest(0, regularConnect, true);

        Http2Headers extendedConnect = new DefaultHttp2Headers();
        extendedConnect.method(HttpMethod.CONNECT.asciiName());
        extendedConnect.authority(authority);
        extendedConnect.scheme("https");
        extendedConnect.path("/admin/ws");
        extendedConnect.add(Http2Headers.PseudoHeaderName.PROTOCOL.value(), "websocket");
        HttpRequest extendedConnectRequest = HttpConversionUtil.toHttpRequest(0, extendedConnect, true);

        // Both requests still have the same CONNECT method and request-target/Host, matching a regular
        // CONNECT allowlist that keys off of those alone.
        assertEquals(regularConnectRequest.method(), extendedConnectRequest.method());
        assertEquals(regularConnectRequest.uri(), extendedConnectRequest.uri());
        assertEquals(regularConnectRequest.headers().get(HOST), extendedConnectRequest.headers().get(HOST));

        // A protocol-aware policy can still tell them apart via the extension headers.
        assertFalse(regularConnectRequest.headers().contains(HttpConversionUtil.ExtensionHeaderNames.PROTOCOL.text()));
        assertTrue(extendedConnectRequest.headers().contains(HttpConversionUtil.ExtensionHeaderNames.PROTOCOL.text()));
    }

    @Test
    public void regularConnectDropsExtensionHeaderReceivedFromPeer() throws Exception {
        Http2Headers regularConnect = new DefaultHttp2Headers();
        regularConnect.method(HttpMethod.CONNECT.asciiName());
        regularConnect.authority("ws.example:443");
        regularConnect.add(HttpConversionUtil.ExtensionHeaderNames.PROTOCOL.text(), "websocket");
        HttpRequest regularConnectRequest = HttpConversionUtil.toHttpRequest(0, regularConnect, true);
        assertFalse(regularConnectRequest.headers().contains(HttpConversionUtil.ExtensionHeaderNames.PROTOCOL.text()));
    }

    @Test
    public void connectAuthorityFormUsesRequestTargetNotHost() throws Exception {
        boolean validateHeaders = true;
        HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.CONNECT, "trusted.example:443", validateHeaders);
        msg.headers().add(HOST, "attacker.example:443");

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, validateHeaders);

        assertEquals(HttpMethod.CONNECT.asciiName(), out.method());
        assertEquals(new AsciiString("trusted.example:443"), out.authority());
        assertNull(out.scheme());
        assertNull(out.path());
    }

    @Test
    public void connectAuthorityFormWithMatchingHostOmitsSchemeAndPath() throws Exception {
        boolean validateHeaders = true;
        HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.CONNECT, "trusted.example:443", validateHeaders);
        msg.headers().add(HOST, "trusted.example:443");

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, validateHeaders);

        assertEquals(HttpMethod.CONNECT.asciiName(), out.method());
        assertEquals(new AsciiString("trusted.example:443"), out.authority());
        assertNull(out.scheme());
        assertNull(out.path());
    }

    @Test
    public void connectAuthorityFormWithoutHostStillUsesRequestTarget() throws Exception {
        boolean validateHeaders = true;
        HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.CONNECT, "trusted.example:443", validateHeaders);

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, validateHeaders);

        assertEquals(HttpMethod.CONNECT.asciiName(), out.method());
        assertEquals(new AsciiString("trusted.example:443"), out.authority());
        assertNull(out.scheme());
        assertNull(out.path());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "trusted.example:443@attacker.example:443",
        "",
        "/",
        "http://www.example.com:80",
        "trusted.example:443/../attacker.example"
    })
    public void connectAuthorityFormInvalid(String uri) {
        final HttpRequest msg = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.CONNECT, uri);
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                HttpConversionUtil.toHttp2Headers(msg, true);
            }
        });
    }

    @Test
    public void toHttpRequestRejectsHttpsAuthorityWithUserInfo() {
        final Http2Headers headers = new DefaultHttp2Headers();
        headers.method(HttpMethod.GET.asciiName());
        headers.scheme(new AsciiString("https"));
        headers.authority(new AsciiString("trusted.example@attacker.example"));
        headers.path(new AsciiString("/admin"));

        Http2Exception exception = assertThrows(Http2Exception.class,
            new Executable() {
                @Override
                public void execute() throws Throwable {
                    HttpConversionUtil.toHttpRequest(3, headers, true);
                }
            });
        assertEquals(Http2Error.PROTOCOL_ERROR, exception.error());
    }

    @Test
    public void toHttpRequestRejectsHttpAuthorityWithUserInfo() {
        final Http2Headers headers = new DefaultHttp2Headers();
        headers.method(HttpMethod.GET.asciiName());
        headers.scheme(new AsciiString("http"));
        headers.authority(new AsciiString("trusted.example@attacker.example"));
        headers.path(new AsciiString("/admin"));

        Http2Exception exception = assertThrows(Http2Exception.class,
            new Executable() {
                @Override
                public void execute() throws Throwable {
                    HttpConversionUtil.toHttpRequest(3, headers, true);
                }
            });
        assertEquals(Http2Error.PROTOCOL_ERROR, exception.error());
    }

    @Test
    public void toFullHttpRequestRejectsAuthorityWithUserInfo() {
        final Http2Headers headers = new DefaultHttp2Headers();
        headers.method(HttpMethod.GET.asciiName());
        headers.scheme(new AsciiString("https"));
        headers.authority(new AsciiString("trusted.example@attacker.example"));
        headers.path(new AsciiString("/admin"));

        assertThrows(Http2Exception.class,
            new Executable() {
                @Override
                public void execute() throws Throwable {
                    HttpConversionUtil.toFullHttpRequest(3, headers, UnpooledByteBufAllocator.DEFAULT, true);
                }
            });
    }

    @Test
    public void toHttpRequestAllowsAuthorityWithoutUserInfo() throws Exception {
        Http2Headers headers = new DefaultHttp2Headers();
        headers.method(HttpMethod.GET.asciiName());
        headers.scheme(new AsciiString("https"));
        headers.authority(new AsciiString("trusted.example"));
        headers.path(new AsciiString("/admin"));

        HttpRequest request = HttpConversionUtil.toHttpRequest(3, headers, true);
        assertEquals("trusted.example", request.headers().get(HOST));
    }

    @Test
    public void toHttpRequestAllowsAuthorityWithExplicitPort() throws Exception {
        Http2Headers headers = new DefaultHttp2Headers();
        headers.method(HttpMethod.GET.asciiName());
        headers.scheme(new AsciiString("https"));
        headers.authority(new AsciiString("trusted.example:8443"));
        headers.path(new AsciiString("/admin"));

        HttpRequest request = HttpConversionUtil.toHttpRequest(3, headers, true);
        assertEquals("trusted.example:8443", request.headers().get(HOST));
    }

    @Test
    public void toHttpRequestAllowsIPv6AuthorityWithPort() throws Exception {
        Http2Headers headers = new DefaultHttp2Headers();
        headers.method(HttpMethod.GET.asciiName());
        headers.scheme(new AsciiString("https"));
        headers.authority(new AsciiString("[::1]:8443"));
        headers.path(new AsciiString("/admin"));

        HttpRequest request = HttpConversionUtil.toHttpRequest(3, headers, true);
        assertEquals("[::1]:8443", request.headers().get(HOST));
    }

    @ParameterizedTest
    @ValueSource(strings = {"https", "HTTPS", " https", "https\t",
            "http", "HTTP", " http", "http\t", "ftp", "foo"})
    public void toHttpRequestRejectsUserInfoForNonHttpScheme(String scheme) {
        // The HTTP/1.x Host header has no userinfo component for any scheme
        // (https://datatracker.ietf.org/doc/html/rfc9110#section-7.2), and the peer controls ":scheme",
        // so the check must not depend on it.
        // Value validation is disabled so that whitespace-padded schemes, as they may arrive from a decoder
        // without value validation, can be constructed.
        final Http2Headers headers = new DefaultHttp2Headers(true, false, 16);
        headers.method(HttpMethod.GET.asciiName());
        headers.scheme(new AsciiString(scheme));
        headers.authority(new AsciiString("trusted.example@attacker.example"));
        headers.path(new AsciiString("/admin"));

        Http2Exception exception = assertThrows(Http2Exception.class,
            new Executable() {
                @Override
                public void execute() throws Throwable {
                    HttpConversionUtil.toHttpRequest(3, headers, true);
                }
            });
        assertEquals(Http2Error.PROTOCOL_ERROR, exception.error());
    }

    @Test
    public void toHttpRequestRejectsUserInfoWithoutScheme() {
        final Http2Headers headers = new DefaultHttp2Headers();
        headers.method(HttpMethod.GET.asciiName());
        headers.authority(new AsciiString("trusted.example@attacker.example"));
        headers.path(new AsciiString("/admin"));

        Http2Exception exception = assertThrows(Http2Exception.class,
            new Executable() {
                @Override
                public void execute() throws Throwable {
                    HttpConversionUtil.toHttpRequest(3, headers, true);
                }
            });
        assertEquals(Http2Error.PROTOCOL_ERROR, exception.error());
    }

    @Test
    public void toHttpRequestRejectsHostHeaderWithUserInfo() {
        final Http2Headers headers = new DefaultHttp2Headers();
        headers.method(HttpMethod.GET.asciiName());
        headers.scheme(new AsciiString("http"));
        headers.add(HOST, new AsciiString("trusted.example@attacker.example"));
        headers.path(new AsciiString("/admin"));

        Http2Exception exception = assertThrows(Http2Exception.class,
                new Executable() {
                    @Override
                    public void execute() throws Throwable {
                        HttpConversionUtil.toHttpRequest(3, headers, true);
                    }
                });
        assertEquals(Http2Error.PROTOCOL_ERROR, exception.error());
    }

    @Test
    public void toHttpRequestRejectsUserInfoInConnectAuthority() {
        // CONNECT requests do not carry ":scheme", but ":authority" still becomes the Host header
        // (and the request-target), which is "uri-host [ ':' port ]" and so cannot contain '@'.
        final Http2Headers headers = new DefaultHttp2Headers();
        headers.method(HttpMethod.CONNECT.asciiName());
        headers.authority(new AsciiString("trusted.example@attacker.example:443"));

        Http2Exception exception = assertThrows(Http2Exception.class,
            new Executable() {
                @Override
                public void execute() throws Throwable {
                    HttpConversionUtil.toHttpRequest(3, headers, true);
                }
            });
        assertEquals(Http2Error.PROTOCOL_ERROR, exception.error());
    }

    @Test
    public void toFullHttpRequestRejectsUserInfoInConnectAuthority() {
        final Http2Headers headers = new DefaultHttp2Headers();
        headers.method(HttpMethod.CONNECT.asciiName());
        headers.authority(new AsciiString("trusted.example@attacker.example:443"));

        Http2Exception exception = assertThrows(Http2Exception.class,
            new Executable() {
                @Override
                public void execute() throws Throwable {
                    HttpConversionUtil.toFullHttpRequest(3, headers, UnpooledByteBufAllocator.DEFAULT, true);
                }
            });
        assertEquals(Http2Error.PROTOCOL_ERROR, exception.error());
    }

    @Test
    public void toFullHttpRequestRejectsUserInfoForNonHttpScheme() {
        final Http2Headers headers = new DefaultHttp2Headers();
        headers.method(HttpMethod.GET.asciiName());
        headers.scheme(new AsciiString("ftp"));
        headers.authority(new AsciiString("trusted.example@attacker.example"));
        headers.path(new AsciiString("/admin"));

        Http2Exception exception = assertThrows(Http2Exception.class,
            new Executable() {
                @Override
                public void execute() throws Throwable {
                    HttpConversionUtil.toFullHttpRequest(3, headers, UnpooledByteBufAllocator.DEFAULT, true);
                }
            });
        assertEquals(Http2Error.PROTOCOL_ERROR, exception.error());
    }

    @Test
    public void addHttp2ToHttpHeadersRejectsAuthorityWithUserInfo() {
        final Http2Headers headers = new DefaultHttp2Headers();
        headers.scheme(new AsciiString("foo"));
        headers.authority(new AsciiString("trusted.example@attacker.example"));

        Http2Exception exception = assertThrows(Http2Exception.class,
            new Executable() {
                @Override
                public void execute() throws Throwable {
                    HttpConversionUtil.addHttp2ToHttpHeaders(3, headers, new DefaultHttpHeaders(),
                    HttpVersion.HTTP_1_1, false, true);
                }
            });
        assertEquals(Http2Error.PROTOCOL_ERROR, exception.error());
    }

    @Test
    public void setHttp2AuthorityWithoutUserInfo() {
        Http2Headers headers = new DefaultHttp2Headers();

        HttpConversionUtil.setHttp2Authority("foo", headers);
        assertEquals(new AsciiString("foo"), headers.authority());
    }

    @Test
    public void setHttp2AuthorityWithUserInfo() {
        Http2Headers headers = new DefaultHttp2Headers();

        HttpConversionUtil.setHttp2Authority("info@foo", headers);
        assertEquals(new AsciiString("foo"), headers.authority());

        HttpConversionUtil.setHttp2Authority("@foo.bar", headers);
        assertEquals(new AsciiString("foo.bar"), headers.authority());
    }

    @Test
    public void setHttp2AuthorityNullOrEmpty() {
        Http2Headers headers = new DefaultHttp2Headers();

        HttpConversionUtil.setHttp2Authority(null, headers);
        assertNull(headers.authority());

        // https://datatracker.ietf.org/doc/html/rfc9113#section-8.3.1
        // Clients that generate HTTP/2 requests directly MUST use the ":authority" pseudo-header
        // field to convey authority information, unless there is no authority information to convey
        // (in which case it MUST NOT generate ":authority").
        // An intermediary that forwards a request over HTTP/2 MUST construct an ":authority" pseudo-header
        // field using the authority information from the control data of the original request, unless the
        // original request's target URI does not contain authority information
        // (in which case it MUST NOT generate ":authority").
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() {
                HttpConversionUtil.setHttp2Authority("", new DefaultHttp2Headers());
            }
        });
    }

    @Test
    public void setHttp2AuthorityWithEmptyAuthority() {
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                HttpConversionUtil.setHttp2Authority("info@", new DefaultHttp2Headers());
            }
        });
    }

    @Test
    public void stripTEHeaders() {
        HttpHeaders inHeaders = new DefaultHttpHeaders();
        inHeaders.add(TE, GZIP);
        Http2Headers out = new DefaultHttp2Headers();
        HttpConversionUtil.toHttp2Headers(inHeaders, out);
        assertTrue(out.isEmpty());
    }

    @Test
    public void stripTEHeadersExcludingTrailers() {
        HttpHeaders inHeaders = new DefaultHttpHeaders();
        inHeaders.add(TE, GZIP);
        inHeaders.add(TE, TRAILERS);
        Http2Headers out = new DefaultHttp2Headers();
        HttpConversionUtil.toHttp2Headers(inHeaders, out);
        assertSame(TRAILERS, out.get(TE));
    }

    @Test
    public void stripTEHeadersCsvSeparatedExcludingTrailers() {
        HttpHeaders inHeaders = new DefaultHttpHeaders();
        inHeaders.add(TE, GZIP + "," + TRAILERS);
        Http2Headers out = new DefaultHttp2Headers();
        HttpConversionUtil.toHttp2Headers(inHeaders, out);
        assertSame(TRAILERS, out.get(TE));
    }

    @Test
    public void stripTEHeadersCsvSeparatedAccountsForValueSimilarToTrailers() {
        HttpHeaders inHeaders = new DefaultHttpHeaders();
        inHeaders.add(TE, GZIP + "," + TRAILERS + "foo");
        Http2Headers out = new DefaultHttp2Headers();
        HttpConversionUtil.toHttp2Headers(inHeaders, out);
        assertFalse(out.contains(TE));
    }

    @Test
    public void stripTEHeadersAccountsForValueSimilarToTrailers() {
        HttpHeaders inHeaders = new DefaultHttpHeaders();
        inHeaders.add(TE, TRAILERS + "foo");
        Http2Headers out = new DefaultHttp2Headers();
        HttpConversionUtil.toHttp2Headers(inHeaders, out);
        assertFalse(out.contains(TE));
    }

    @Test
    public void stripTEHeadersAccountsForOWS() {
        HttpHeaders inHeaders = new DefaultHttpHeaders(false);
        inHeaders.add(TE, " " + TRAILERS + ' ');
        Http2Headers out = new DefaultHttp2Headers();
        HttpConversionUtil.toHttp2Headers(inHeaders, out);
        assertSame(TRAILERS, out.get(TE));
    }

    @Test
    public void stripConnectionHeadersAndNominees() {
        HttpHeaders inHeaders = new DefaultHttpHeaders();
        inHeaders.add(CONNECTION, "foo");
        inHeaders.add("foo", "bar");
        Http2Headers out = new DefaultHttp2Headers();
        HttpConversionUtil.toHttp2Headers(inHeaders, out);
        assertTrue(out.isEmpty());
    }

    @Test
    public void stripConnectionNomineesWithCsv() {
        HttpHeaders inHeaders = new DefaultHttpHeaders();
        inHeaders.add(CONNECTION, "foo,  bar");
        inHeaders.add("foo", "baz");
        inHeaders.add("bar", "qux");
        inHeaders.add("hello", "world");
        Http2Headers out = new DefaultHttp2Headers();
        HttpConversionUtil.toHttp2Headers(inHeaders, out);
        assertEquals(1, out.size());
        assertSame("world", out.get("hello"));
    }

    @Test
    public void cookieNoSpace() {
        final HttpHeaders inHeaders = new DefaultHttpHeaders();
        inHeaders.add(COOKIE, "one=foo;two=bar");
        final Http2Headers out = new DefaultHttp2Headers();
        HttpConversionUtil.toHttp2Headers(inHeaders, out);
        assertEquals("one=foo;two=bar", out.get(COOKIE)); // not split
    }

    @Test
    public void cookieTailSemicolon() {
        final HttpHeaders inHeaders = new DefaultHttpHeaders();
        inHeaders.add(COOKIE, "one=foo;");
        final Http2Headers out = new DefaultHttp2Headers();
        HttpConversionUtil.toHttp2Headers(inHeaders, out);
        assertEquals("one=foo;", out.get(COOKIE)); // not split
    }

    @Test
    public void cookieWithInvalidPartThrowsIllegalArgumentException() {
        final HttpHeaders inHeaders = new DefaultHttpHeaders();
        // The second part " two=bar" starts with a space, which the HTTP/2 header validation rejects.
        inHeaders.add(COOKIE, "one=foo;  two=bar");
        final Http2Headers out = new DefaultHttp2Headers(true);
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                HttpConversionUtil.toHttp2Headers(inHeaders, out);
            }
        });
    }

    @Test
    public void cookieNonAscii() {
        final HttpHeaders inHeaders = new DefaultHttpHeaders();
        inHeaders.add(COOKIE, "one=\uD83D\uDE43; two=ü");
        final Http2Headers out = new DefaultHttp2Headers();
        HttpConversionUtil.toHttp2Headers(inHeaders, out);
        assertSame("one=\uD83D\uDE43; two=ü", out.get(COOKIE)); // not split
    }

    @Test
    public void handlesRequest() throws Exception {
        boolean validateHeaders = true;
        HttpRequest msg = new DefaultHttpRequest(
            HttpVersion.HTTP_1_1, HttpMethod.GET, "http://example.com/path/to/something", validateHeaders);
        HttpHeaders inHeaders = msg.headers();
        inHeaders.add(CONNECTION, "foo,  bar");
        inHeaders.add("hello", "world");
        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, validateHeaders);
        assertEquals(new AsciiString("/path/to/something"), out.path());
        assertEquals(new AsciiString("http"), out.scheme());
        assertEquals(new AsciiString("example.com"), out.authority());
        assertEquals(HttpMethod.GET.asciiName(), out.method());
        assertEquals("world", out.get("hello"));
    }

    @Test
    public void handlesRequestWithDoubleSlashPath() throws Exception {
        boolean validateHeaders = true;
        HttpRequest msg = new DefaultHttpRequest(
            HttpVersion.HTTP_1_1, HttpMethod.GET, "//path/to/something", validateHeaders);
        HttpHeaders inHeaders = msg.headers();
        inHeaders.add(CONNECTION, "foo,  bar");
        inHeaders.add(HOST, "example.com");
        inHeaders.add(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), "http");
        inHeaders.add("hello", "world");
        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, validateHeaders);
        assertEquals(new AsciiString("//path/to/something"), out.path());
        assertEquals(new AsciiString("http"), out.scheme());
        assertEquals(new AsciiString("example.com"), out.authority());
        assertEquals(HttpMethod.GET.asciiName(), out.method());
    }

    @Test
    public void handlesAbsoluteRequestWhoseQueryHasUrlCharactersRejectedByJavaNetUri() {
        HttpRequest msg = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET,
                "https://bh.contextweb.com/bh/rtset?pid=558355&ev=1&us_privacy=${us_privacy}", true);

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, false);

        assertEquals(new AsciiString("/bh/rtset?pid=558355&ev=1&us_privacy=${us_privacy}"), out.path());
        assertEquals(new AsciiString("https"), out.scheme());
        assertEquals(new AsciiString("bh.contextweb.com"), out.authority());
        assertEquals(HttpMethod.GET.asciiName(), out.method());
    }

    @Test
    public void handlesAbsoluteRequestWhosePathHasUrlCharactersRejectedByJavaNetUri() {
        HttpRequest msg = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET,
                "http://example.com/orders/{id}/items|details?expand={details}#section", true);

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, false);

        assertEquals(new AsciiString("/orders/{id}/items|details?expand={details}#section"), out.path());
        assertEquals(new AsciiString("http"), out.scheme());
        assertEquals(new AsciiString("example.com"), out.authority());
    }

    @Test
    public void handlesAbsoluteRequestWithoutPathUsingVertxCompatiblePath() {
        HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://example.com?x=1#frag", true);

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, true);

        assertEquals(new AsciiString("/?x=1#frag"), out.path());
        assertEquals(new AsciiString("http"), out.scheme());
        assertEquals(new AsciiString("example.com"), out.authority());
    }

    @Test
    public void handlesAbsoluteRequestWithAuthorityOnlyUsingVertxCompatiblePath() {
        HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://example.com", true);

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, true);

        assertEquals(new AsciiString("/"), out.path());
        assertEquals(new AsciiString("http"), out.scheme());
        assertEquals(new AsciiString("example.com"), out.authority());
    }

    @Test
    public void handlesAbsoluteRequestWithoutPathWhoseQueryOrFragmentContainsSlash() {
        HttpRequest querySlash = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://example.com?next=/home", true);
        HttpRequest fragmentSlash = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://example.com#/home", true);

        assertEquals(new AsciiString("/?next=/home"),
                HttpConversionUtil.toHttp2Headers(querySlash, true).path());
        assertEquals(new AsciiString("/"), HttpConversionUtil.toHttp2Headers(fragmentSlash, true).path());
    }

    @Test
    public void handlesEmptyRequestTargetUsingLegacyEmptyPathFallback() {
        HttpRequest msg = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, "", true);
        msg.headers().add(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), "http");

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, true);

        assertEquals(new AsciiString("/"), out.path());
        assertEquals(new AsciiString("http"), out.scheme());
        assertNull(out.authority());
    }

    @Test
    public void handlesAbsoluteRequestWithMissingAuthorityUsingUriAuthority() {
        HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://?x=1#frag", true);

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, true);

        assertEquals(new AsciiString("/?x=1#frag"), out.path());
        assertEquals(new AsciiString("http"), out.scheme());
        assertNull(out.authority());
    }

    @Test
    public void handlesAbsoluteRequestWithEmptyQueryOrFragmentUsingVertxCompatiblePath() {
        HttpRequest emptyQuery = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://example.com/path?", true);
        HttpRequest emptyFragment = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://example.com/path#", true);
        HttpRequest emptyQueryWithFragment = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://example.com/path?#frag", true);
        HttpRequest queryWithEmptyFragment = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://example.com/path?x#", true);

        assertEquals(new AsciiString("/path"), HttpConversionUtil.toHttp2Headers(emptyQuery, true).path());
        assertEquals(new AsciiString("/path"), HttpConversionUtil.toHttp2Headers(emptyFragment, true).path());
        assertEquals(new AsciiString("/path#frag"),
                HttpConversionUtil.toHttp2Headers(emptyQueryWithFragment, true).path());
        assertEquals(new AsciiString("/path?x"),
                HttpConversionUtil.toHttp2Headers(queryWithEmptyFragment, true).path());
    }

    @Test
    public void absoluteFormRequestTargetAuthorityTakesPrecedenceOverConflictingHost() {
        HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://request-target.example/admin", true);
        msg.headers().add(HOST, "host-header.example");

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, true);

        assertEquals(new AsciiString("/admin"), out.path());
        assertEquals(new AsciiString("http"), out.scheme());
        assertEquals(new AsciiString("request-target.example"), out.authority());
    }

    @Test
    public void absoluteFormRequestTargetAuthorityMatchingHostIsUnaffected() {
        HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://example.com/admin", true);
        msg.headers().add(HOST, "example.com");

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, true);

        assertEquals(new AsciiString("/admin"), out.path());
        assertEquals(new AsciiString("http"), out.scheme());
        assertEquals(new AsciiString("example.com"), out.authority());
    }

    @Test
    public void originFormRequestStillUsesHostAsAuthority() {
        HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "/admin", true);
        msg.headers().add(HOST, "host-header.example");
        msg.headers().add(HttpConversionUtil.ExtensionHeaderNames.SCHEME.text(), "http");

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, true);

        assertEquals(new AsciiString("/admin"), out.path());
        assertEquals(new AsciiString("http"), out.scheme());
        assertEquals(new AsciiString("host-header.example"), out.authority());
    }

    @Test
    public void absoluteFormRequestTargetWithUserInfoStripsUserInfoFromAuthority() {
        HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://user:pass@request-target.example/admin", true);
        msg.headers().add(HOST, "host-header.example");

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, true);

        assertEquals(new AsciiString("request-target.example"), out.authority());
    }

    @Test
    public void absoluteFormRequestTargetWithIPv6LiteralTakesPrecedenceOverHost() {
        HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://[::1]:8080/admin", true);
        msg.headers().add(HOST, "host-header.example");

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, true);

        assertEquals(new AsciiString("[::1]:8080"), out.authority());
    }

    @Test
    public void absoluteFormRequestTargetWithExplicitPortTakesPrecedenceOverHost() {
        HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET, "http://request-target.example:8080/admin", true);
        msg.headers().add(HOST, "host-header.example");

        Http2Headers out = HttpConversionUtil.toHttp2Headers(msg, true);

        assertEquals(new AsciiString("request-target.example:8080"), out.authority());
    }

    @Test
    public void rejectsAbsoluteRequestWithMalformedAuthority() {
        final HttpRequest msg = new DefaultHttpRequest(
                HttpVersion.HTTP_1_1, HttpMethod.GET,
                "http://[bad host]/p?q={x}",
                new DefaultHttpHeaders(),
                false);

        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                HttpConversionUtil.toHttp2Headers(msg, false);
            }
        });
    }

    @Test
    public void addHttp2ToHttpHeadersCombinesCookies() throws Http2Exception {
        Http2Headers inHeaders = new DefaultHttp2Headers();
        inHeaders.add("yes", "no");
        inHeaders.add(COOKIE, "foo=bar");
        inHeaders.add(COOKIE, "bax=baz");

        HttpHeaders outHeaders = new DefaultHttpHeaders();

        HttpConversionUtil.addHttp2ToHttpHeaders(5, inHeaders, outHeaders, HttpVersion.HTTP_1_1, false, false);
        assertEquals("no", outHeaders.get("yes"));
        assertEquals("foo=bar; bax=baz", outHeaders.get(COOKIE.toString()));
    }

    @Test
    public void addHttp2ToHttpHeadersDeduplicatesMatchingAuthorityAndHost() throws Http2Exception {
        Http2Headers inHeaders = new DefaultHttp2Headers();
        inHeaders.authority("example.com");
        inHeaders.add(HOST, "example.com");

        HttpHeaders outHeaders = new DefaultHttpHeaders();

        HttpConversionUtil.addHttp2ToHttpHeaders(5, inHeaders, outHeaders, HttpVersion.HTTP_1_1, false, true);
        assertEquals(1, outHeaders.getAll(HOST).size());
        assertEquals("example.com", outHeaders.get(HOST));
    }

    @Test
    public void addHttp2ToHttpHeadersRejectsConflictingAuthorityAndHost() {
        final Http2Headers inHeaders = new DefaultHttp2Headers();
        inHeaders.authority("public.example.com");
        inHeaders.add(HOST, "internal-admin.local");

        final HttpHeaders outHeaders = new DefaultHttpHeaders();

        Http2Exception exception = assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Http2Exception {
                HttpConversionUtil.addHttp2ToHttpHeaders(5, inHeaders, outHeaders, HttpVersion.HTTP_1_1, false, true);
            }
        });
        assertEquals(Http2Error.PROTOCOL_ERROR, exception.error());
        // No Host header should have leaked through in an inconsistent state.
        assertFalse(outHeaders.contains(HOST) && outHeaders.getAll(HOST).size() > 1);
    }

    @Test
    public void connectionSpecificHeadersShouldBeRemoved() {
        HttpHeaders inHeaders = new DefaultHttpHeaders();
        inHeaders.add(CONNECTION, "keep-alive");
        inHeaders.add(HOST, "example.com");
        @SuppressWarnings("deprecation")
        AsciiString keepAlive = KEEP_ALIVE;
        inHeaders.add(keepAlive, "timeout=5, max=1000");
        @SuppressWarnings("deprecation")
        AsciiString proxyConnection = PROXY_CONNECTION;
        inHeaders.add(proxyConnection, "timeout=5, max=1000");
        inHeaders.add(TRANSFER_ENCODING, "chunked");
        inHeaders.add(UPGRADE, "h2c");

        Http2Headers outHeaders = new DefaultHttp2Headers();
        HttpConversionUtil.toHttp2Headers(inHeaders, outHeaders);

        assertFalse(outHeaders.contains(CONNECTION));
        assertFalse(outHeaders.contains(HOST));
        assertFalse(outHeaders.contains(keepAlive));
        assertFalse(outHeaders.contains(proxyConnection));
        assertFalse(outHeaders.contains(TRANSFER_ENCODING));
        assertFalse(outHeaders.contains(UPGRADE));
    }

    @Test
    public void http2ToHttpHeaderTest() throws Exception {
        Http2Headers http2Headers = new DefaultHttp2Headers();
        http2Headers.status("200");
        http2Headers.path("/meow"); // HTTP/2 Header response should not contain 'path' in response.
        http2Headers.set("cat", "meow");

        HttpHeaders httpHeaders = new DefaultHttpHeaders();
        HttpConversionUtil.addHttp2ToHttpHeaders(3, http2Headers, httpHeaders, HttpVersion.HTTP_1_1, false, true);
        assertFalse(httpHeaders.contains(HttpConversionUtil.ExtensionHeaderNames.PATH.text()));
        assertEquals("meow", httpHeaders.get("cat"));

        httpHeaders.clear();
        HttpConversionUtil.addHttp2ToHttpHeaders(3, http2Headers, httpHeaders, HttpVersion.HTTP_1_1, false, false);
        assertTrue(httpHeaders.contains(HttpConversionUtil.ExtensionHeaderNames.PATH.text()));
        assertEquals("meow", httpHeaders.get("cat"));
    }

    @Test
    public void toFullHttpRequestTestReleasesContentWithMissingMethod() {
        // missing method throws
        final DefaultHttp2Headers h2Headers = new DefaultHttp2Headers();

        final ByteBuf buffer = Unpooled.buffer();
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                HttpConversionUtil.toFullHttpRequest(2, h2Headers, buffer, true);
            }
        });
        assertEquals(0, buffer.refCnt());
    }

    @Test
    public void toFullHttpRequestTestReleasesContentWithIllegalMethod() {
        final DefaultHttp2Headers h2Headers = new DefaultHttp2Headers();
        h2Headers.path("/");
        // HttpUtil.validateRequestLineTokens throws
        h2Headers.method("invalid method");

        final ByteBuf buffer = Unpooled.buffer();
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                HttpConversionUtil.toFullHttpRequest(2, h2Headers, buffer, true);
            }
        });
        assertEquals(0, buffer.refCnt());
    }

    @Test
    public void toFullHttpRequestTestReleasesRequest() {
        final DefaultHttp2Headers h2Headers = new DefaultHttp2Headers(false);
        h2Headers.method("GET");
        h2Headers.path("/");
        // triggers a failure during header conversion after a DefaultFullHttpRequest is constructed
        h2Headers.add(":fake-pseudo", "value");

        final ByteBuf buffer = Unpooled.buffer();
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                HttpConversionUtil.toFullHttpRequest(2, h2Headers, buffer, true);
            }
        });
        assertEquals(0, buffer.refCnt());
    }

    @Test
    public void toFullHttpResponseTestReleasesContentWithIllegalStatus() {
        final DefaultHttp2Headers h2Headers = new DefaultHttp2Headers();
        h2Headers.status("101");

        final ByteBuf buffer = Unpooled.buffer();
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                HttpConversionUtil.toFullHttpResponse(2, h2Headers, buffer, true);
            }
        });
        assertEquals(0, buffer.refCnt());
    }

    @Test
    public void toFullHttpResponseTestReleasesResponse() {
        final DefaultHttp2Headers h2Headers = new DefaultHttp2Headers(false);
        h2Headers.status("200");
        // triggers a failure during header conversion after a DefaultFullHttpResponse is constructed
        h2Headers.add(":fake-pseudo", "value");

        final ByteBuf buffer = Unpooled.buffer();
        assertThrows(Http2Exception.class, new Executable() {
            @Override
            public void execute() throws Throwable {
                HttpConversionUtil.toFullHttpResponse(2, h2Headers, buffer, true);
            }
        });
        assertEquals(0, buffer.refCnt());
    }
}
