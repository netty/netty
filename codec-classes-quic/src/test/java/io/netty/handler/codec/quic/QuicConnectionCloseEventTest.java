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
package io.netty.handler.codec.quic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class QuicConnectionCloseEventTest {

    private static final byte[] EMPTY_REASON = new byte[0];

    @Test
    public void testIsTlsErrorWithinCryptoRange() {
        for (int code = 0x0100; code <= 0x01ff; code++) {
            QuicConnectionCloseEvent event = new QuicConnectionCloseEvent(false, code, EMPTY_REASON);
            assertTrue(event.isTlsError(), "Expected TLS error for code " + code);
            assertEquals(code - 0x0100, QuicConnectionCloseEvent.extractTlsError(code));
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { Integer.MIN_VALUE, -1, 0, 0x00ff, 0x0200, 0x0201, Integer.MAX_VALUE })
    public void testNonTlsErrorCodes(int code) {
        QuicConnectionCloseEvent event = new QuicConnectionCloseEvent(false, code, EMPTY_REASON);
        assertFalse(event.isTlsError());
        assertEquals(-1, QuicConnectionCloseEvent.extractTlsError(code));
    }

    @Test
    public void testApplicationCloseIsNeverTlsError() {
        QuicConnectionCloseEvent start = new QuicConnectionCloseEvent(true, 0x0100, EMPTY_REASON);
        QuicConnectionCloseEvent end = new QuicConnectionCloseEvent(true, 0x01ff, EMPTY_REASON);
        assertFalse(start.isTlsError());
        assertFalse(end.isTlsError());
    }
}
