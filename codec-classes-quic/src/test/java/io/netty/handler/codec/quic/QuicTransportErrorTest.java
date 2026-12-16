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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class QuicTransportErrorTest {

    @Test
    public void testValueOfStandardTransportErrors() {
        QuicTransportError[] expected = {
                QuicTransportError.NO_ERROR,
                QuicTransportError.INTERNAL_ERROR,
                QuicTransportError.CONNECTION_REFUSED,
                QuicTransportError.FLOW_CONTROL_ERROR,
                QuicTransportError.STREAM_LIMIT_ERROR,
                QuicTransportError.STREAM_STATE_ERROR,
                QuicTransportError.FINAL_SIZE_ERROR,
                QuicTransportError.FRAME_ENCODING_ERROR,
                QuicTransportError.TRANSPORT_PARAMETER_ERROR,
                QuicTransportError.CONNECTION_ID_LIMIT_ERROR,
                QuicTransportError.PROTOCOL_VIOLATION,
                QuicTransportError.INVALID_TOKEN,
                QuicTransportError.APPLICATION_ERROR,
                QuicTransportError.CRYPTO_BUFFER_EXCEEDED,
                QuicTransportError.KEY_UPDATE_ERROR,
                QuicTransportError.AEAD_LIMIT_REACHED,
                QuicTransportError.NO_VIABLE_PATH
        };
        for (int code = 0; code < expected.length; code++) {
            QuicTransportError error = QuicTransportError.valueOf(code);
            assertSame(expected[code], error);
            assertEquals(code, error.code());
            assertFalse(error.isCryptoError());
        }
    }

    @Test
    public void testValueOfCryptoErrors() {
        for (int code = 0x0100; code <= 0x01ff; code++) {
            QuicTransportError error = QuicTransportError.valueOf(code);
            assertEquals(code, error.code());
            assertEquals("CRYPTO_ERROR", error.name());
            assertTrue(error.isCryptoError());
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {
            Long.MIN_VALUE, -1L, 0x11L, 0x12L, 0xffL, 0x0200L, 0x0201L, 0x0210L, Long.MAX_VALUE
    })
    public void testValueOfRejectsUnknownErrorCodes(long code) {
        assertThrows(IllegalArgumentException.class, () -> QuicTransportError.valueOf(code));
    }
}
