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

package io.netty.handler.codec.mqtt;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import static io.netty.handler.codec.mqtt.MqttVersion.MQTT_3_1_1;
import static io.netty.handler.codec.mqtt.MqttVersion.MQTT_5;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

class MqttCodecVersionTest {
    // MQTT 5 adds a property length field even when CONNACK has no properties.
    private static final String CONNACK_3_1_1 = "20020000";
    private static final String CONNACK_5 = "2003000000";

    @Test
    void decoderDefaultDoesNotAffectEncoder() {
        EmbeddedChannel channel = new EmbeddedChannel(new MqttDecoder(MQTT_5), MqttEncoder.INSTANCE);
        try {
            assertDecodes(channel, CONNACK_5, MqttMessageType.CONNACK);
            assertDecodes(channel, "f000", MqttMessageType.AUTH);
            assertEncodesConnAck(channel, CONNACK_3_1_1);
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void encoderDefaultDoesNotAffectDecoder() {
        EmbeddedChannel channel = new EmbeddedChannel(new MqttEncoder(MQTT_5), new MqttDecoder());
        try {
            assertEncodesConnAck(channel, CONNACK_5);
            assertDecodes(channel, CONNACK_3_1_1, MqttMessageType.CONNACK);
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void publishWithoutConnectUsesMqtt5Properties() {
        EmbeddedChannel channel = new EmbeddedChannel(new MqttDecoder(1024, 23, true, MQTT_5), new MqttEncoder(MQTT_5));
        try {
            // QoS 0, topic "a", Payload Format Indicator set to 1, payload "x".
            String publish = "300700016102010178";
            assertThat(channel.writeInbound(Unpooled.wrappedBuffer(ByteBufUtil.decodeHexDump(publish)))).isTrue();
            MqttPublishMessage message = channel.readInbound();
            try {
                assertThat(message.variableHeader().properties().getProperty(MqttProperties.PAYLOAD_FORMAT_INDICATOR)
                        .value()).isEqualTo(1);
                assertThat(ByteBufUtil.hexDump(message.payload())).isEqualTo("78");
                assertThat(channel.writeOutbound(message.retain())).isTrue();
                assertEncodedPacket(channel, publish);
            } finally {
                message.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void connectOverridesBothDefaultsOnlyOnItsOwnChannel() {
        MqttEncoder encoder = new MqttEncoder(MQTT_5);
        EmbeddedChannel client = new EmbeddedChannel(encoder);
        EmbeddedChannel server = new EmbeddedChannel(new MqttDecoder(MQTT_5), encoder);
        try {
            MqttConnectMessage connect = MqttMessageBuilders.connect().protocolVersion(MQTT_3_1_1)
                    .clientId("client").build();
            assertThat(client.writeOutbound(connect)).isTrue();
            client.pipeline().addLast(new MqttDecoder(MQTT_5));
            assertDecodes(client, CONNACK_3_1_1, MqttMessageType.CONNACK);

            // The same encoder still uses its default until the server also sees CONNECT.
            assertEncodesConnAck(server, CONNACK_5);
            ByteBuf encodedConnect = client.readOutbound();
            assertThat(server.writeInbound(encodedConnect)).isTrue();
            MqttConnectMessage decoded = server.readInbound();
            assertThat(decoded.variableHeader().version()).isEqualTo(MQTT_3_1_1.protocolLevel());
            assertEncodesConnAck(server, CONNACK_3_1_1);
        } finally {
            server.finishAndReleaseAll();
            client.finishAndReleaseAll();
        }
    }

    @Test
    void defaultVersionMustNotBeNull() {
        assertThatNullPointerException().isThrownBy(() -> new MqttDecoder(null));
        assertThatNullPointerException().isThrownBy(() -> new MqttEncoder(null));
    }

    private static void assertDecodes(EmbeddedChannel channel, String packet, MqttMessageType type) {
        assertThat(channel.writeInbound(Unpooled.wrappedBuffer(ByteBufUtil.decodeHexDump(packet)))).isTrue();
        MqttMessage message = channel.readInbound();
        assertThat(message.decoderResult().isSuccess()).isTrue();
        assertThat(message.fixedHeader().messageType()).isEqualTo(type);
    }

    private static void assertEncodesConnAck(EmbeddedChannel channel, String expected) {
        assertThat(channel.writeOutbound(MqttMessageBuilders.connAck()
                .returnCode(MqttConnectReturnCode.CONNECTION_ACCEPTED).build())).isTrue();
        assertEncodedPacket(channel, expected);
    }

    private static void assertEncodedPacket(EmbeddedChannel channel, String expected) {
        ByteBuf packet = channel.readOutbound();
        try {
            assertThat(ByteBufUtil.hexDump(packet)).isEqualTo(expected);
        } finally {
            packet.release();
        }
    }
}
