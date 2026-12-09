/*
 * Copyright 2021 The Netty Project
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

import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import javax.net.ssl.SSLEngine;

final class BoringSSLKeylogCallback {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(BoringSSLKeylogCallback.class);

    private final QuicheQuicSslEngineMap engineMap;
    private final BoringSSLKeylog keylog;

    BoringSSLKeylogCallback(QuicheQuicSslEngineMap engineMap, BoringSSLKeylog keylog) {
        this.engineMap = engineMap;
        this.keylog = keylog;
    }

    @SuppressWarnings("unused")
    void logKey(long ssl, String key) {
        SSLEngine engine = engineMap.get(ssl);
        if (engine != null) {
            try {
                keylog.logKey(engine, key);
            } catch (Throwable cause) {
                // The keylog is provided by the user. Don't let the exception propagate to the native code, as it is
                // called while BoringSSL processes the handshake and so it would break the handshake.
                logger.warn("Exception thrown by {}.logKey(...)", keylog.getClass().getName(), cause);
            }
        }
    }
}
