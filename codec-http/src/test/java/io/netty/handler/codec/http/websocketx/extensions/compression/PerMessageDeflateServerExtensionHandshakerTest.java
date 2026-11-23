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
package io.netty.handler.codec.http.websocketx.extensions.compression;

import static io.netty.handler.codec.http.websocketx.extensions.compression.
        PerMessageDeflateServerExtensionHandshaker.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.handler.codec.http.websocketx.extensions.WebSocketClientExtension;
import io.netty.handler.codec.http.websocketx.extensions.WebSocketServerExtension;
import io.netty.handler.codec.http.websocketx.extensions.WebSocketExtensionData;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class PerMessageDeflateServerExtensionHandshakerTest {

    @Test
    public void testNormalHandshake() {
        WebSocketServerExtension extension;
        WebSocketExtensionData data;
        Map<String, String> parameters;

        // initialize
        PerMessageDeflateServerExtensionHandshaker handshaker =
                new PerMessageDeflateServerExtensionHandshaker(0);

        // execute
        extension = handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, Collections.<String, String>emptyMap()));

        // test
        assertNotNull(extension);
        assertEquals(WebSocketServerExtension.RSV1, extension.rsv());
        assertInstanceOf(PerMessageDeflateDecoder.class, extension.newExtensionDecoder());
        assertInstanceOf(PerMessageDeflateEncoder.class, extension.newExtensionEncoder());

        // execute
        data = extension.newReponseData();

        assertEquals(PERMESSAGE_DEFLATE_EXTENSION, data.name());
        assertTrue(data.parameters().isEmpty());

        // initialize
        parameters = new HashMap<String, String>();
        parameters.put(CLIENT_MAX_WINDOW, null);
        parameters.put(CLIENT_NO_CONTEXT, null);

        // execute
        extension = handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, Collections.<String, String>emptyMap()));

        // test
        assertNotNull(extension);
        assertEquals(WebSocketServerExtension.RSV1, extension.rsv());
        assertInstanceOf(PerMessageDeflateDecoder.class, extension.newExtensionDecoder());
        assertInstanceOf(PerMessageDeflateEncoder.class, extension.newExtensionEncoder());

        // execute
        data = extension.newReponseData();

        // test
        assertEquals(PERMESSAGE_DEFLATE_EXTENSION, data.name());
        assertTrue(data.parameters().isEmpty());

        // initialize
        parameters = new HashMap<String, String>();
        parameters.put(SERVER_MAX_WINDOW, "12");
        parameters.put(SERVER_NO_CONTEXT, null);

        // execute
        extension = handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, parameters));

        // test
        assertNull(extension);
    }

    @Test
    public void testCustomHandshake() {
        WebSocketServerExtension extension;
        Map<String, String> parameters;
        WebSocketExtensionData data;

        // initialize
        PerMessageDeflateServerExtensionHandshaker handshaker =
                new PerMessageDeflateServerExtensionHandshaker(6, true, 10, true, true, 0);

        parameters = new HashMap<String, String>();
        parameters.put(CLIENT_MAX_WINDOW, null);
        parameters.put(SERVER_MAX_WINDOW, "12");
        parameters.put(CLIENT_NO_CONTEXT, null);
        parameters.put(SERVER_NO_CONTEXT, null);

        // execute
        extension = handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, parameters));

        // test
        assertNotNull(extension);
        assertEquals(WebSocketServerExtension.RSV1, extension.rsv());
        assertInstanceOf(PerMessageDeflateDecoder.class, extension.newExtensionDecoder());
        assertInstanceOf(PerMessageDeflateEncoder.class, extension.newExtensionEncoder());

        // execute
        data = extension.newReponseData();

        // test
        assertEquals(PERMESSAGE_DEFLATE_EXTENSION, data.name());
        assertTrue(data.parameters().containsKey(CLIENT_MAX_WINDOW));
        assertEquals("10", data.parameters().get(CLIENT_MAX_WINDOW));
        assertTrue(data.parameters().containsKey(SERVER_MAX_WINDOW));
        assertEquals("12", data.parameters().get(SERVER_MAX_WINDOW));
        assertTrue(data.parameters().containsKey(CLIENT_MAX_WINDOW));
        assertTrue(data.parameters().containsKey(SERVER_MAX_WINDOW));

        // initialize
        parameters = new HashMap<String, String>();
        parameters.put(SERVER_MAX_WINDOW, "12");
        parameters.put(SERVER_NO_CONTEXT, null);

        // execute
        extension = handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, parameters));

        // test
        assertNotNull(extension);
        assertEquals(WebSocketServerExtension.RSV1, extension.rsv());
        assertInstanceOf(PerMessageDeflateDecoder.class, extension.newExtensionDecoder());
        assertInstanceOf(PerMessageDeflateEncoder.class, extension.newExtensionEncoder());

        // execute
        data = extension.newReponseData();

        // test
        assertEquals(PERMESSAGE_DEFLATE_EXTENSION, data.name());
        assertEquals(2, data.parameters().size());
        assertTrue(data.parameters().containsKey(SERVER_MAX_WINDOW));
        assertEquals("12", data.parameters().get(SERVER_MAX_WINDOW));
        assertTrue(data.parameters().containsKey(SERVER_NO_CONTEXT));

        // initialize
        parameters = new HashMap<String, String>();

        // execute
        extension = handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, parameters));
        // test
        assertNotNull(extension);

        // execute
        data = extension.newReponseData();

        // test
        assertEquals(PERMESSAGE_DEFLATE_EXTENSION, data.name());
        assertTrue(data.parameters().isEmpty());
    }

    @Test
    public void testClientMaxWindowWithValue() {
        PerMessageDeflateServerExtensionHandshaker handshaker =
                new PerMessageDeflateServerExtensionHandshaker(6, true, 10, true, true, 0);

        Map<String, String> parameters = new HashMap<String, String>();
        parameters.put(CLIENT_MAX_WINDOW, "12");

        WebSocketServerExtension extension = handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, parameters));

        assertNotNull(extension);
        assertEquals(WebSocketServerExtension.RSV1, extension.rsv());

        WebSocketExtensionData data = extension.newReponseData();
        assertEquals(PERMESSAGE_DEFLATE_EXTENSION, data.name());
        // Server should use the client's requested value (12) not the preferred (10)
        assertTrue(data.parameters().containsKey(CLIENT_MAX_WINDOW));
        assertEquals("12", data.parameters().get(CLIENT_MAX_WINDOW));
    }

    @Test
    public void testClientMaxWindowWithInvalidValue() {
        PerMessageDeflateServerExtensionHandshaker handshaker =
                new PerMessageDeflateServerExtensionHandshaker(6, true, 10, true, true, 0);

        Map<String, String> parameters = new HashMap<String, String>();
        parameters.put(CLIENT_MAX_WINDOW, "7"); // Below MIN_WINDOW_SIZE (8)

        WebSocketServerExtension extension = handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, parameters));

        // Handshake should fail when client_max_window_bits is out of range
        assertNull(extension);
    }

    @Test
    public void testServerWindowSizeAdvertisedWhenLowerThanMax() {
        // Server prefers a 10-bit window; client didn't request server_max_window_bits.
        // RFC 7692 §7.1.2: server MAY include server_max_window_bits unilaterally.
        PerMessageDeflateServerExtensionHandshaker handshaker =
                new PerMessageDeflateServerExtensionHandshaker(6, false, MAX_WINDOW_SIZE,
                        false, false, 10, 8, 0);

        WebSocketServerExtension extension = handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION,
                        Collections.<String, String>emptyMap()));

        assertNotNull(extension);
        WebSocketExtensionData data = extension.newReponseData();
        assertTrue(data.parameters().containsKey(SERVER_MAX_WINDOW));
        assertEquals("10", data.parameters().get(SERVER_MAX_WINDOW));
    }

    @Test
    public void testServerWindowSizeCapsClientOffer() {
        // Server limit is 10. Client offers server_max_window_bits=12.
        // RFC 7692: server accepts with same or smaller value → 10.
        PerMessageDeflateServerExtensionHandshaker handshaker =
                new PerMessageDeflateServerExtensionHandshaker(6, true, MAX_WINDOW_SIZE,
                        false, false, 10, 8, 0);

        Map<String, String> parameters = new HashMap<String, String>();
        parameters.put(SERVER_MAX_WINDOW, "12");

        WebSocketServerExtension extension = handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, parameters));

        assertNotNull(extension);
        WebSocketExtensionData data = extension.newReponseData();
        assertEquals("10", data.parameters().get(SERVER_MAX_WINDOW));
    }

    @Test
    public void testServerWindowSizeHonorsSmallerClientOffer() {
        // Server limit is 12. Client offers server_max_window_bits=9. Server uses 9.
        PerMessageDeflateServerExtensionHandshaker handshaker =
                new PerMessageDeflateServerExtensionHandshaker(6, true, MAX_WINDOW_SIZE,
                        false, false, 12, 8, 0);

        Map<String, String> parameters = new HashMap<String, String>();
        parameters.put(SERVER_MAX_WINDOW, "9");

        WebSocketServerExtension extension = handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, parameters));

        assertNotNull(extension);
        WebSocketExtensionData data = extension.newReponseData();
        assertEquals("9", data.parameters().get(SERVER_MAX_WINDOW));
    }

    @Test
    public void testServerWindowSizeOutOfRangeRejected() {
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                new PerMessageDeflateServerExtensionHandshaker(6, true, MAX_WINDOW_SIZE,
                        false, false, 16, 8, 0);
            }
        });
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                new PerMessageDeflateServerExtensionHandshaker(6, true, MAX_WINDOW_SIZE,
                        false, false, 7, 8, 0);
            }
        });
    }

    @Test
    public void testMemLevelOutOfRangeRejected() {
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                new PerMessageDeflateServerExtensionHandshaker(6, true, MAX_WINDOW_SIZE,
                        false, false, MAX_WINDOW_SIZE, 10, 0);
            }
        });
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                new PerMessageDeflateServerExtensionHandshaker(6, true, MAX_WINDOW_SIZE,
                        false, false, MAX_WINDOW_SIZE, 0, 0);
            }
        });
    }

    @Test
    public void testEightBitClientWindowAccepted() {
        PerMessageDeflateServerExtensionHandshaker handshaker =
                new PerMessageDeflateServerExtensionHandshaker(6, true, 8, false, false, 0);
        WebSocketServerExtension extension = handshaker.handshakeExtension(new WebSocketExtensionData(
                PERMESSAGE_DEFLATE_EXTENSION, Collections.singletonMap(CLIENT_MAX_WINDOW, "8")));
        assertThat(extension).isNotNull();
        assertThat(extension.newReponseData().parameters()).containsEntry(CLIENT_MAX_WINDOW, "8");
    }

    @ParameterizedTest
    @ValueSource(ints = { 8, 9, 15 })
    public void testNegotiatedWindowCanCompress(int windowSize) throws Exception {
        PerMessageDeflateServerExtensionHandshaker server =
                new PerMessageDeflateServerExtensionHandshaker(6, true, MAX_WINDOW_SIZE, false, false, 0);
        PerMessageDeflateClientExtensionHandshaker client =
                new PerMessageDeflateClientExtensionHandshaker(6, true, windowSize, false, false, 0);
        WebSocketServerExtension serverExtension = server.handshakeExtension(client.newRequestData());
        assertThat(serverExtension).isNotNull();
        WebSocketClientExtension clientExtension = client.handshakeExtension(serverExtension.newReponseData());
        assertThat(clientExtension).isNotNull();
        if (windowSize != MAX_WINDOW_SIZE) {
            assertThat(serverExtension.newReponseData().parameters())
                    .containsEntry(SERVER_MAX_WINDOW, Integer.toString(windowSize));
        }
        DeflateWindowTestUtil.assertCanCompress(serverExtension, windowSize);
    }

    @Test
    public void testConfiguredEightBitServerWindow() throws Exception {
        PerMessageDeflateServerExtensionHandshaker server = new PerMessageDeflateServerExtensionHandshaker(
                6, true, MAX_WINDOW_SIZE, false, false, 8, DEFAULT_MEM_LEVEL, 0);
        WebSocketServerExtension extension = server.handshakeExtension(new WebSocketExtensionData(
                PERMESSAGE_DEFLATE_EXTENSION, Collections.singletonMap(SERVER_MAX_WINDOW, "15")));
        assertThat(extension.newReponseData().parameters()).containsEntry(SERVER_MAX_WINDOW, "8");
        DeflateWindowTestUtil.assertCanCompress(extension, 8);
    }

    @Test
    public void testServerMaxWindowBitsWithoutValueIsDeclined() {
        // RFC 7692 §7.1.2.1: server_max_window_bits in an offer must have a value.
        PerMessageDeflateServerExtensionHandshaker handshaker =
                new PerMessageDeflateServerExtensionHandshaker(6, true, MAX_WINDOW_SIZE,
                        false, false, 12, 8, 0);

        Map<String, String> parameters = new HashMap<String, String>();
        parameters.put(SERVER_MAX_WINDOW, null);

        WebSocketServerExtension extension = handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, parameters));

        assertNull(extension);
    }

    @Test
    public void testInvalidServerMaxWindowBitsIsDeclined() {
        for (String value : INVALID_WINDOW_BITS) {
            assertOfferDeclined(SERVER_MAX_WINDOW, value);
        }
    }

    @Test
    public void testInvalidClientMaxWindowBitsIsDeclined() {
        for (String value : INVALID_WINDOW_BITS) {
            assertOfferDeclined(CLIENT_MAX_WINDOW, value);
        }
    }

    @Test
    public void testValidMaxWindowBitsAreAccepted() {
        PerMessageDeflateServerExtensionHandshaker handshaker =
                new PerMessageDeflateServerExtensionHandshaker(6, true, MAX_WINDOW_SIZE,
                        false, false, 12, 8, 0);
        for (int bits = MIN_WINDOW_SIZE; bits <= MAX_WINDOW_SIZE; bits++) {
            Map<String, String> parameters = new HashMap<String, String>();
            parameters.put(SERVER_MAX_WINDOW, Integer.toString(bits));
            parameters.put(CLIENT_MAX_WINDOW, Integer.toString(bits));
            WebSocketServerExtension extension = handshaker.handshakeExtension(
                    new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, parameters));
            assertNotNull(extension, "window bits " + bits);
            // The configured server window caps the offer.
            assertEquals(Integer.toString(Math.min(bits, 12)),
                    extension.newReponseData().parameters().get(SERVER_MAX_WINDOW));
        }
    }

    // RFC 7692 §7.1.2: the value is 1*DIGIT, between 8 and 15, without leading zeroes.
    private static final String[] INVALID_WINDOW_BITS = {
            "abc", "", " ", "12 ", " 12", "+12", "-12", "012", "08", "0", "7", "16", "1.5", "0x0c",
            "99999999999", "\u0669", "\uFF11\uFF12" // Arabic-indic digit nine, full-width "12"
    };

    private static void assertOfferDeclined(String parameter, String value) {
        PerMessageDeflateServerExtensionHandshaker handshaker =
                new PerMessageDeflateServerExtensionHandshaker(6, true, MAX_WINDOW_SIZE,
                        false, false, 12, 8, 0);

        Map<String, String> parameters = new HashMap<String, String>();
        parameters.put(parameter, value);

        assertNull(handshaker.handshakeExtension(
                new WebSocketExtensionData(PERMESSAGE_DEFLATE_EXTENSION, parameters)));
    }
}
