/*
 * Copyright 2019 The Netty Project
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

/**
 * An ack for a previously received {@link Http2SettingsFrame}.
 * <p>
 * <a href="https://www.rfc-editor.org/rfc/rfc9113.html#section-6.5.3">RFC 9113, Section 6.5.3</a>
 * requires settings to be acknowledged in order. This ACK applies to the earliest received
 * {@link Http2SettingsFrame} that has not yet been acknowledged.
 */
public interface Http2SettingsAckFrame extends Http2Frame {
    Http2SettingsAckFrame INSTANCE = new DefaultHttp2SettingsAckFrame();

    @Override
    String name();
}
