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
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderResult;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class MqttMessageTest {

    private static final Field FIXED_HEADER_FIELD;

    static {
        try {
            FIXED_HEADER_FIELD = MqttMessage.class.getDeclaredField("mqttFixedHeader");
            FIXED_HEADER_FIELD.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static MqttFixedHeader cachedFixedHeader(MqttMessage message) {
        try {
            return (MqttFixedHeader) FIXED_HEADER_FIELD.get(message);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    public void testAllFixedHeaderCombinationsInlinedAndLazyCached() {
        int[] remainingLengths = {
                0, 1, 127, 128, 16383, 16384, 2097151, 2097152, 268435455, -1, Integer.MIN_VALUE, Integer.MAX_VALUE
        };
        for (MqttMessageType type : MqttMessageType.values()) {
            for (boolean isDup : new boolean[] { false, true }) {
                for (MqttQoS qos : MqttQoS.values()) {
                    for (boolean isRetain : new boolean[] { false, true }) {
                        for (int remainingLength : remainingLengths) {
                            MqttMessage inlined = new MqttMessage(type, isDup, qos, isRetain, remainingLength);
                            assertNull(cachedFixedHeader(inlined));

                            assertEquals(type, inlined.messageType());
                            assertEquals(isDup, inlined.isDup());
                            assertEquals(qos, inlined.qosLevel());
                            assertEquals(isRetain, inlined.isRetain());
                            assertEquals(remainingLength, inlined.remainingLength());
                            assertEquals(DecoderResult.SUCCESS, inlined.decoderResult());
                            assertNull(inlined.variableHeader());
                            assertNull(inlined.payload());

                            // Direct getters and toString() must not trigger MqttFixedHeader allocation.
                            String toStringBefore = inlined.toString();
                            assertNull(cachedFixedHeader(inlined));

                            // Calling fixedHeader() allocates and caches an equivalent MqttFixedHeader.
                            MqttFixedHeader materialized = inlined.fixedHeader();
                            assertNotNull(materialized);
                            assertSame(materialized, cachedFixedHeader(inlined));
                            assertSame(materialized, inlined.fixedHeader());
                            assertEquals(type, materialized.messageType());
                            assertEquals(isDup, materialized.isDup());
                            assertEquals(qos, materialized.qosLevel());
                            assertEquals(isRetain, materialized.isRetain());
                            assertEquals(remainingLength, materialized.remainingLength());

                            // toString() before and after fixedHeader() must be identical.
                            assertEquals(toStringBefore, inlined.toString());

                            // Existing MqttFixedHeader constructor preserves exact instance identity and getters.
                            MqttFixedHeader explicitHeader =
                                    new MqttFixedHeader(type, isDup, qos, isRetain, remainingLength);
                            MqttMessage legacy = new MqttMessage(explicitHeader);
                            assertSame(explicitHeader, cachedFixedHeader(legacy));
                            assertSame(explicitHeader, legacy.fixedHeader());
                            assertEquals(type, legacy.messageType());
                            assertEquals(isDup, legacy.isDup());
                            assertEquals(qos, legacy.qosLevel());
                            assertEquals(isRetain, legacy.isRetain());
                            assertEquals(remainingLength, legacy.remainingLength());
                            assertEquals(legacy.toString(), toStringBefore);
                            assertEquals(legacy.fixedHeaderByte1(), inlined.fixedHeaderByte1());
                        }
                    }
                }
            }
        }
    }

    @Test
    public void testNullChecksOnNewConstructors() {
        NullPointerException typeNpe = assertThrows(NullPointerException.class,
                () -> new MqttMessage(null, false, MqttQoS.AT_MOST_ONCE, false, 0));
        assertTrue(typeNpe.getMessage().contains("messageType"));

        NullPointerException qosNpe = assertThrows(NullPointerException.class,
                () -> new MqttMessage(MqttMessageType.PUBLISH, false, null, false, 0));
        assertTrue(qosNpe.getMessage().contains("qosLevel"));
    }

    @Test
    public void testNullFixedHeaderAndInvalidMessages() {
        MqttMessage nullHeaderMsg = new MqttMessage(null);
        assertNull(cachedFixedHeader(nullHeaderMsg));
        assertNull(nullHeaderMsg.fixedHeader());
        assertNull(nullHeaderMsg.messageType());
        assertNull(nullHeaderMsg.qosLevel());
        assertFalse(nullHeaderMsg.isDup());
        assertFalse(nullHeaderMsg.isRetain());
        assertEquals(0, nullHeaderMsg.remainingLength());
        assertEquals("MqttMessage[fixedHeader=, variableHeader=, payload=]", nullHeaderMsg.toString());

        RuntimeException cause = new RuntimeException("boom");
        MqttMessage invalidWithoutHeader = MqttMessageFactory.newInvalidMessage(cause);
        assertNull(invalidWithoutHeader.fixedHeader());
        assertNull(invalidWithoutHeader.messageType());
        assertNull(invalidWithoutHeader.qosLevel());
        assertFalse(invalidWithoutHeader.isDup());
        assertFalse(invalidWithoutHeader.isRetain());
        assertEquals(0, invalidWithoutHeader.remainingLength());
        assertTrue(invalidWithoutHeader.decoderResult().isFailure());
        assertSame(cause, invalidWithoutHeader.decoderResult().cause());

        MqttMessage invalidNullType = MqttMessageFactory.newInvalidMessage(
                null, false, null, false, 0, null, cause);
        assertNull(invalidNullType.fixedHeader());
        assertNull(invalidNullType.messageType());
        assertTrue(invalidNullType.decoderResult().isFailure());

        MqttMessage invalidWithHeader = MqttMessageFactory.newInvalidMessage(
                MqttMessageType.PUBLISH, true, MqttQoS.AT_LEAST_ONCE, true, 17, null, cause);
        assertNull(cachedFixedHeader(invalidWithHeader));
        assertEquals(MqttMessageType.PUBLISH, invalidWithHeader.messageType());
        assertTrue(invalidWithHeader.isDup());
        assertEquals(MqttQoS.AT_LEAST_ONCE, invalidWithHeader.qosLevel());
        assertTrue(invalidWithHeader.isRetain());
        assertEquals(17, invalidWithHeader.remainingLength());
        assertTrue(invalidWithHeader.decoderResult().isFailure());
        assertSame(cause, invalidWithHeader.decoderResult().cause());
        assertNull(cachedFixedHeader(invalidWithHeader));
        MqttFixedHeader lazyHeader = invalidWithHeader.fixedHeader();
        assertNotNull(lazyHeader);
        assertEquals(MqttMessageType.PUBLISH, lazyHeader.messageType());
        assertEquals(17, lazyHeader.remainingLength());
    }

    @Test
    public void testConstants() {
        assertNotNull(cachedFixedHeader(MqttMessage.PINGREQ));
        assertSame(MqttMessage.PINGREQ.fixedHeader(), MqttMessage.PINGREQ.fixedHeader());
        assertEquals(MqttMessageType.PINGREQ, MqttMessage.PINGREQ.messageType());
        assertFalse(MqttMessage.PINGREQ.isDup());
        assertEquals(MqttQoS.AT_MOST_ONCE, MqttMessage.PINGREQ.qosLevel());
        assertFalse(MqttMessage.PINGREQ.isRetain());
        assertEquals(0, MqttMessage.PINGREQ.remainingLength());

        assertNotNull(cachedFixedHeader(MqttMessage.PINGRESP));
        assertSame(MqttMessage.PINGRESP.fixedHeader(), MqttMessage.PINGRESP.fixedHeader());
        assertEquals(MqttMessageType.PINGRESP, MqttMessage.PINGRESP.messageType());

        assertNotNull(cachedFixedHeader(MqttMessage.DISCONNECT));
        assertSame(MqttMessage.DISCONNECT.fixedHeader(), MqttMessage.DISCONNECT.fixedHeader());
        assertEquals(MqttMessageType.DISCONNECT, MqttMessage.DISCONNECT.messageType());
    }

    @Test
    public void testPackageLevelNullThreeArgConstructorNotAmbiguous() {
        // Compile-time regression guard: calling MqttMessage(null, null, null) inside io.netty.handler.codec.mqtt
        // must unambiguously resolve to MqttMessage(MqttFixedHeader, Object, Object).
        MqttMessage msg = new MqttMessage(null, null, null);
        assertNull(msg.fixedHeader());
        assertNull(msg.messageType());
        assertNull(msg.variableHeader());
        assertNull(msg.payload());
    }

    @Test
    public void testPublishBuilderNullQosThrows() {
        NullPointerException npe = assertThrows(NullPointerException.class, () ->
                MqttMessageBuilders.publish()
                        .topicName("a/b")
                        .payload(Unpooled.EMPTY_BUFFER)
                        .build());
        assertTrue(npe.getMessage().contains("qosLevel"));
    }

    @Test
    public void testFactoryNullQosThrowsBeforeCast() {
        NullPointerException npe = assertThrows(NullPointerException.class, () ->
                MqttMessageFactory.newMessage(
                        MqttMessageType.CONNECT, false, null, false, 0, "not-a-variable-header", null));
        assertTrue(npe.getMessage().contains("qosLevel"));
    }

    @Test
    public void testDecoderErrorPathsFixedHeaderState() {
        // 1. Failure during decodeFixedHeader (PUBLISH with illegal QoS = 3: 0x36 0x00) -> no fixed header.
        EmbeddedChannel fixedHeaderErrCh = new EmbeddedChannel(new MqttDecoder());
        try {
            assertTrue(fixedHeaderErrCh.writeInbound(Unpooled.wrappedBuffer(new byte[] { 0x36, 0x00 })));
            MqttMessage failed = fixedHeaderErrCh.readInbound();
            assertNotNull(failed);
            assertTrue(failed.decoderResult().isFailure());
            assertNull(cachedFixedHeader(failed));
            assertNull(failed.fixedHeader());
            assertNull(failed.messageType());
            assertNull(failed.qosLevel());
            assertEquals(0, failed.remainingLength());
        } finally {
            fixedHeaderErrCh.finishAndReleaseAll();
        }

        // 2. Failure during decodeVariableHeader (PUBLISH QoS 0 with wildcard topic "a/+"):
        // fixed header fields are populated without eagerly allocating MqttFixedHeader.
        EmbeddedChannel varHeaderErrCh = new EmbeddedChannel(new MqttDecoder());
        try {
            // PUBLISH QoS 0 (0x30), remainingLength=5, topic length=3, topic="a/+"
            ByteBuf badPublish = Unpooled.wrappedBuffer(new byte[] { 0x30, 0x05, 0x00, 0x03, 'a', '/', '+' });
            assertTrue(varHeaderErrCh.writeInbound(badPublish));
            MqttMessage failed = varHeaderErrCh.readInbound();
            assertNotNull(failed);
            assertTrue(failed.decoderResult().isFailure());
            assertNull(cachedFixedHeader(failed));
            assertEquals(MqttMessageType.PUBLISH, failed.messageType());
            assertFalse(failed.isDup());
            assertEquals(MqttQoS.AT_MOST_ONCE, failed.qosLevel());
            assertFalse(failed.isRetain());
            assertEquals(5, failed.remainingLength());
            assertNull(cachedFixedHeader(failed));
            MqttFixedHeader lazy = failed.fixedHeader();
            assertNotNull(lazy);
            assertSame(lazy, failed.fixedHeader());
            assertEquals(MqttMessageType.PUBLISH, lazy.messageType());
            assertEquals(5, lazy.remainingLength());
        } finally {
            varHeaderErrCh.finishAndReleaseAll();
        }

        // 3. Failure during decodePayload (PINGREQ with non-zero remaining length 2):
        // fixed header fields are populated without eagerly allocating MqttFixedHeader.
        EmbeddedChannel payloadErrCh = new EmbeddedChannel(new MqttDecoder());
        try {
            ByteBuf badPingReq = Unpooled.wrappedBuffer(new byte[] { (byte) 0xC0, 0x02, 0x00, 0x00 });
            assertTrue(payloadErrCh.writeInbound(badPingReq));
            MqttMessage failed = payloadErrCh.readInbound();
            assertNotNull(failed);
            assertTrue(failed.decoderResult().isFailure());
            assertNull(cachedFixedHeader(failed));
            assertEquals(MqttMessageType.PINGREQ, failed.messageType());
            assertEquals(MqttQoS.AT_MOST_ONCE, failed.qosLevel());
            assertEquals(2, failed.remainingLength());
            assertNull(cachedFixedHeader(failed));
            MqttFixedHeader lazy = failed.fixedHeader();
            assertNotNull(lazy);
            assertEquals(MqttMessageType.PINGREQ, lazy.messageType());
            assertEquals(2, lazy.remainingLength());
        } finally {
            payloadErrCh.finishAndReleaseAll();
        }
    }

    @Test
    public void testSubclassOverridingFixedHeaderWithFailureQosAndPublishReplace() {
        final MqttFixedHeader failureQosHeader =
                new MqttFixedHeader(MqttMessageType.PUBLISH, true, MqttQoS.FAILURE, true, 10);
        MqttMessage subclassFailure = new MqttMessage(null) {
            @Override
            public MqttFixedHeader fixedHeader() {
                return failureQosHeader;
            }
        };
        MqttMessage normalFailure = new MqttMessage(MqttMessageType.PUBLISH, true, MqttQoS.FAILURE, true, 10);
        assertEquals(normalFailure.fixedHeaderByte1(), subclassFailure.fixedHeaderByte1());
        assertEquals(0x39, subclassFailure.fixedHeaderByte1());

        final MqttFixedHeader customPubHeader =
                new MqttFixedHeader(MqttMessageType.PUBLISH, true, MqttQoS.AT_LEAST_ONCE, false, 7);
        MqttPublishVariableHeader vh = new MqttPublishVariableHeader("a/b", 1);
        ByteBuf origBuf = Unpooled.copiedBuffer("abc", CharsetUtil.UTF_8);
        MqttPublishMessage customPublish = new MqttPublishMessage(null, vh, origBuf) {
            @Override
            public MqttFixedHeader fixedHeader() {
                return customPubHeader;
            }
        };
        try {
            MqttPublishMessage replaced = customPublish.replace(Unpooled.copiedBuffer("xyz", CharsetUtil.UTF_8));
            try {
                assertSame(customPubHeader, replaced.fixedHeader());
                assertEquals(MqttMessageType.PUBLISH, replaced.messageType());
                assertTrue(replaced.isDup());
                assertEquals(MqttQoS.AT_LEAST_ONCE, replaced.qosLevel());
                assertFalse(replaced.isRetain());
                assertEquals(7, replaced.remainingLength());
            } finally {
                replaced.release();
            }
        } finally {
            customPublish.release();
        }
    }

    @Test
    public void testSubclassesAndFactoryZeroFixedHeaderAllocation() {
        MqttConnectVariableHeader connectVh = new MqttConnectVariableHeader(
                MqttVersion.MQTT_3_1_1.protocolName(), MqttVersion.MQTT_3_1_1.protocolLevel(),
                false, false, false, 0, false, true, 60);
        MqttConnectPayload connectPayload = new MqttConnectPayload("client1", null, null, (byte[]) null, null, null);
        MqttConnectMessage connect = (MqttConnectMessage) MqttMessageFactory.newMessage(
                MqttMessageType.CONNECT, false, MqttQoS.AT_MOST_ONCE, false, 12, connectVh, connectPayload);
        assertNull(cachedFixedHeader(connect));
        assertEquals(MqttMessageType.CONNECT, connect.messageType());
        assertEquals(12, connect.remainingLength());

        MqttConnAckVariableHeader connAckVh =
                new MqttConnAckVariableHeader(MqttConnectReturnCode.CONNECTION_ACCEPTED, true);
        MqttConnAckMessage connAck = (MqttConnAckMessage) MqttMessageFactory.newMessage(
                MqttMessageType.CONNACK, false, MqttQoS.AT_MOST_ONCE, false, 2, connAckVh, null);
        assertNull(cachedFixedHeader(connAck));
        assertEquals(MqttMessageType.CONNACK, connAck.messageType());

        MqttMessageIdVariableHeader msgIdVh = MqttMessageIdVariableHeader.from(7);
        MqttSubscribePayload subPayload = new MqttSubscribePayload(
                Collections.singletonList(new MqttTopicSubscription("a/b", MqttQoS.AT_LEAST_ONCE)));
        MqttSubscribeMessage subscribe = (MqttSubscribeMessage) MqttMessageFactory.newMessage(
                MqttMessageType.SUBSCRIBE, false, MqttQoS.AT_LEAST_ONCE, false, 8, msgIdVh, subPayload);
        assertNull(cachedFixedHeader(subscribe));
        assertEquals(MqttMessageType.SUBSCRIBE, subscribe.messageType());
        assertEquals(MqttQoS.AT_LEAST_ONCE, subscribe.qosLevel());

        MqttSubAckPayload subAckPayload = new MqttSubAckPayload(1);
        MqttSubAckMessage subAck = (MqttSubAckMessage) MqttMessageFactory.newMessage(
                MqttMessageType.SUBACK, false, MqttQoS.AT_MOST_ONCE, false, 3, msgIdVh, subAckPayload);
        assertNull(cachedFixedHeader(subAck));
        assertEquals(MqttMessageType.SUBACK, subAck.messageType());

        MqttUnsubscribePayload unsubPayload = new MqttUnsubscribePayload(Collections.singletonList("a/b"));
        MqttUnsubscribeMessage unsubscribe = (MqttUnsubscribeMessage) MqttMessageFactory.newMessage(
                MqttMessageType.UNSUBSCRIBE, false, MqttQoS.AT_LEAST_ONCE, false, 7, msgIdVh, unsubPayload);
        assertNull(cachedFixedHeader(unsubscribe));
        assertEquals(MqttMessageType.UNSUBSCRIBE, unsubscribe.messageType());

        MqttUnsubAckPayload unsubAckPayload = new MqttUnsubAckPayload((short) 0);
        MqttUnsubAckMessage unsubAck = (MqttUnsubAckMessage) MqttMessageFactory.newMessage(
                MqttMessageType.UNSUBACK, false, MqttQoS.AT_MOST_ONCE, false, 3, msgIdVh, unsubAckPayload);
        assertNull(cachedFixedHeader(unsubAck));
        assertEquals(MqttMessageType.UNSUBACK, unsubAck.messageType());

        MqttUnsubAckMessage unsubAckNoPayload = new MqttUnsubAckMessage(
                MqttMessageType.UNSUBACK, false, MqttQoS.AT_MOST_ONCE, false, 2, msgIdVh);
        assertNull(cachedFixedHeader(unsubAckNoPayload));
        assertEquals(MqttMessageType.UNSUBACK, unsubAckNoPayload.messageType());

        MqttPubAckMessage pubAck = (MqttPubAckMessage) MqttMessageFactory.newMessage(
                MqttMessageType.PUBACK, false, MqttQoS.AT_MOST_ONCE, false, 2, msgIdVh, null);
        assertNull(cachedFixedHeader(pubAck));
        assertEquals(MqttMessageType.PUBACK, pubAck.messageType());

        ByteBuf content = Unpooled.copiedBuffer("hello", CharsetUtil.UTF_8);
        MqttPublishVariableHeader pubVh = new MqttPublishVariableHeader("t/1", 9);
        MqttPublishMessage publish = (MqttPublishMessage) MqttMessageFactory.newMessage(
                MqttMessageType.PUBLISH, true, MqttQoS.EXACTLY_ONCE, true, 11, pubVh, content);
        try {
            assertNull(cachedFixedHeader(publish));
            MqttPublishMessage dup = publish.duplicate();
            assertNull(cachedFixedHeader(publish));
            assertNull(cachedFixedHeader(dup));
            assertEquals(MqttMessageType.PUBLISH, dup.messageType());
            assertTrue(dup.isDup());
            assertEquals(MqttQoS.EXACTLY_ONCE, dup.qosLevel());
            assertTrue(dup.isRetain());
            assertEquals(11, dup.remainingLength());

            MqttPublishMessage copy = publish.copy();
            try {
                assertNull(cachedFixedHeader(publish));
                assertNull(cachedFixedHeader(copy));
                assertEquals(11, copy.remainingLength());
            } finally {
                copy.release();
            }

            MqttPublishMessage retainedDup = publish.retainedDuplicate();
            try {
                assertNull(cachedFixedHeader(publish));
                assertNull(cachedFixedHeader(retainedDup));
            } finally {
                retainedDup.release();
            }
        } finally {
            publish.release();
        }

        // MqttPublishMessage with null fixed header still supports duplicate()/replace().
        ByteBuf nullFhContent = Unpooled.copiedBuffer("x", CharsetUtil.UTF_8);
        MqttPublishMessage nullFhPublish = new MqttPublishMessage(null, pubVh, nullFhContent);
        try {
            MqttPublishMessage replaced = nullFhPublish.duplicate();
            assertNull(replaced.fixedHeader());
            assertNull(replaced.messageType());
        } finally {
            nullFhPublish.release();
        }
    }

    @Test
    public void testSubclassOverridingFixedHeader() {
        final MqttFixedHeader customHeader =
                new MqttFixedHeader(MqttMessageType.PINGREQ, false, MqttQoS.AT_MOST_ONCE, false, 0);
        MqttMessage subclassMsg = new MqttMessage(null) {
            @Override
            public MqttFixedHeader fixedHeader() {
                return customHeader;
            }
        };

        assertSame(customHeader, subclassMsg.fixedHeader());
        assertEquals(MqttMessageType.PINGREQ, subclassMsg.messageType());
        assertFalse(subclassMsg.isDup());
        assertEquals(MqttQoS.AT_MOST_ONCE, subclassMsg.qosLevel());
        assertFalse(subclassMsg.isRetain());
        assertEquals(0, subclassMsg.remainingLength());
        assertTrue(subclassMsg.toString().contains(customHeader.toString()));

        EmbeddedChannel ch = new EmbeddedChannel(MqttEncoder.INSTANCE, new MqttDecoder());
        try {
            assertTrue(ch.writeOutbound(subclassMsg));
            ByteBuf encoded = ch.readOutbound();
            assertNotNull(encoded);
            assertTrue(ch.writeInbound(encoded));
            MqttMessage decoded = ch.readInbound();
            assertNotNull(decoded);
            assertNull(cachedFixedHeader(decoded));
            assertEquals(MqttMessageType.PINGREQ, decoded.messageType());
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    public void testDecodeEncodeRoundTripWithoutFixedHeaderAllocation() {
        EmbeddedChannel ch = new EmbeddedChannel(MqttEncoder.INSTANCE, new MqttDecoder());
        try {
            // 1. CONNECT (MQTT 5)
            MqttConnectMessage connect = MqttMessageBuilders.connect()
                    .protocolVersion(MqttVersion.MQTT_5)
                    .clientId("zero-alloc-client")
                    .cleanSession(true)
                    .keepAlive(30)
                    .build();
            assertNull(cachedFixedHeader(connect));
            MqttMessage decodedConnect = roundTripAndVerifyNoFixedHeaderAlloc(ch, connect);
            assertInstanceOf(MqttConnectMessage.class, decodedConnect);
            assertEquals(MqttMessageType.CONNECT, decodedConnect.messageType());
            assertNull(cachedFixedHeader(decodedConnect));

            // 2. CONNACK
            MqttConnAckMessage connAck = MqttMessageBuilders.connAck()
                    .returnCode(MqttConnectReturnCode.CONNECTION_ACCEPTED)
                    .sessionPresent(false)
                    .build();
            assertNull(cachedFixedHeader(connAck));
            MqttMessage decodedConnAck = roundTripAndVerifyNoFixedHeaderAlloc(ch, connAck);
            assertInstanceOf(MqttConnAckMessage.class, decodedConnAck);
            assertEquals(MqttMessageType.CONNACK, decodedConnAck.messageType());
            assertNull(cachedFixedHeader(decodedConnAck));

            // 3. PUBLISH (QoS 1, retained=true)
            MqttPublishMessage publish = MqttMessageBuilders.publish()
                    .topicName("sensors/temperature")
                    .qos(MqttQoS.AT_LEAST_ONCE)
                    .retained(true)
                    .messageId(42)
                    .payload(Unpooled.copiedBuffer("21.5", CharsetUtil.UTF_8))
                    .build();
            assertNull(cachedFixedHeader(publish));
            MqttPublishMessage decodedPublish =
                    (MqttPublishMessage) roundTripAndVerifyNoFixedHeaderAlloc(ch, publish);
            try {
                assertNull(cachedFixedHeader(decodedPublish));
                assertEquals(MqttMessageType.PUBLISH, decodedPublish.messageType());
                assertFalse(decodedPublish.isDup());
                assertEquals(MqttQoS.AT_LEAST_ONCE, decodedPublish.qosLevel());
                assertTrue(decodedPublish.isRetain());
                assertTrue(decodedPublish.remainingLength() > 0);
                assertEquals("21.5", decodedPublish.payload().toString(CharsetUtil.UTF_8));
                assertNull(cachedFixedHeader(decodedPublish));

                // Re-encode the decoded message and verify still no MqttFixedHeader allocation.
                assertTrue(ch.writeOutbound(decodedPublish.retainedDuplicate()));
                ByteBuf reencoded = ch.readOutbound();
                assertNotNull(reencoded);
                reencoded.release();
                assertNull(cachedFixedHeader(decodedPublish));

                // Finally verify lazy materialization matches direct getters.
                MqttFixedHeader fh = decodedPublish.fixedHeader();
                assertNotNull(fh);
                assertEquals(decodedPublish.messageType(), fh.messageType());
                assertEquals(decodedPublish.isDup(), fh.isDup());
                assertEquals(decodedPublish.qosLevel(), fh.qosLevel());
                assertEquals(decodedPublish.isRetain(), fh.isRetain());
                assertEquals(decodedPublish.remainingLength(), fh.remainingLength());
            } finally {
                decodedPublish.release();
            }

            // 4. PUBACK
            MqttMessage pubAck = MqttMessageBuilders.pubAck().packetId(42).build();
            assertNull(cachedFixedHeader(pubAck));
            MqttMessage decodedPubAck = roundTripAndVerifyNoFixedHeaderAlloc(ch, pubAck);
            assertInstanceOf(MqttPubAckMessage.class, decodedPubAck);
            assertEquals(MqttMessageType.PUBACK, decodedPubAck.messageType());
            assertNull(cachedFixedHeader(decodedPubAck));

            // 5. SUBSCRIBE
            MqttSubscribeMessage subscribe = MqttMessageBuilders.subscribe()
                    .messageId(43)
                    .addSubscription(MqttQoS.AT_LEAST_ONCE, "sensors/#")
                    .build();
            assertNull(cachedFixedHeader(subscribe));
            MqttMessage decodedSub = roundTripAndVerifyNoFixedHeaderAlloc(ch, subscribe);
            assertInstanceOf(MqttSubscribeMessage.class, decodedSub);
            assertEquals(MqttMessageType.SUBSCRIBE, decodedSub.messageType());
            assertEquals(MqttQoS.AT_LEAST_ONCE, decodedSub.qosLevel());
            assertNull(cachedFixedHeader(decodedSub));

            // 6. SUBACK
            MqttSubAckMessage subAck = MqttMessageBuilders.subAck()
                    .packetId(43)
                    .addGrantedQos(MqttQoS.AT_LEAST_ONCE)
                    .build();
            assertNull(cachedFixedHeader(subAck));
            MqttMessage decodedSubAck = roundTripAndVerifyNoFixedHeaderAlloc(ch, subAck);
            assertInstanceOf(MqttSubAckMessage.class, decodedSubAck);
            assertEquals(MqttMessageType.SUBACK, decodedSubAck.messageType());
            assertNull(cachedFixedHeader(decodedSubAck));

            // 7. UNSUBSCRIBE
            MqttUnsubscribeMessage unsubscribe = MqttMessageBuilders.unsubscribe()
                    .messageId(44)
                    .addTopicFilter("sensors/#")
                    .build();
            assertNull(cachedFixedHeader(unsubscribe));
            MqttMessage decodedUnsub = roundTripAndVerifyNoFixedHeaderAlloc(ch, unsubscribe);
            assertInstanceOf(MqttUnsubscribeMessage.class, decodedUnsub);
            assertEquals(MqttMessageType.UNSUBSCRIBE, decodedUnsub.messageType());
            assertEquals(MqttQoS.AT_LEAST_ONCE, decodedUnsub.qosLevel());
            assertNull(cachedFixedHeader(decodedUnsub));

            // 8. UNSUBACK
            MqttUnsubAckMessage unsubAck = MqttMessageBuilders.unsubAck()
                    .packetId(44)
                    .addReasonCode((short) 0)
                    .build();
            assertNull(cachedFixedHeader(unsubAck));
            MqttMessage decodedUnsubAck = roundTripAndVerifyNoFixedHeaderAlloc(ch, unsubAck);
            assertInstanceOf(MqttUnsubAckMessage.class, decodedUnsubAck);
            assertEquals(MqttMessageType.UNSUBACK, decodedUnsubAck.messageType());
            assertNull(cachedFixedHeader(decodedUnsubAck));

            // 9. PINGREQ / PINGRESP
            MqttMessage pingReq = new MqttMessage(MqttMessageType.PINGREQ, false, MqttQoS.AT_MOST_ONCE, false, 0);
            MqttMessage decodedPingReq = roundTripAndVerifyNoFixedHeaderAlloc(ch, pingReq);
            assertEquals(MqttMessageType.PINGREQ, decodedPingReq.messageType());
            assertNull(cachedFixedHeader(decodedPingReq));

            MqttMessage pingResp = new MqttMessage(MqttMessageType.PINGRESP, false, MqttQoS.AT_MOST_ONCE, false, 0);
            MqttMessage decodedPingResp = roundTripAndVerifyNoFixedHeaderAlloc(ch, pingResp);
            assertEquals(MqttMessageType.PINGRESP, decodedPingResp.messageType());
            assertNull(cachedFixedHeader(decodedPingResp));

            // 10. AUTH (MQTT 5)
            MqttMessage auth = MqttMessageBuilders.auth().build();
            assertNull(cachedFixedHeader(auth));
            MqttMessage decodedAuth = roundTripAndVerifyNoFixedHeaderAlloc(ch, auth);
            assertEquals(MqttMessageType.AUTH, decodedAuth.messageType());
            assertNull(cachedFixedHeader(decodedAuth));

            // 11. DISCONNECT
            MqttMessage disconnect = MqttMessageBuilders.disconnect().build();
            assertNull(cachedFixedHeader(disconnect));
            MqttMessage decodedDisconnect = roundTripAndVerifyNoFixedHeaderAlloc(ch, disconnect);
            assertEquals(MqttMessageType.DISCONNECT, decodedDisconnect.messageType());
            assertNull(cachedFixedHeader(decodedDisconnect));
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    private static MqttMessage roundTripAndVerifyNoFixedHeaderAlloc(EmbeddedChannel ch, MqttMessage outbound) {
        assertTrue(ch.writeOutbound(outbound));
        assertNull(cachedFixedHeader(outbound));
        ByteBuf encoded = ch.readOutbound();
        assertNotNull(encoded);
        assertTrue(ch.writeInbound(encoded));
        MqttMessage decoded = ch.readInbound();
        assertNotNull(decoded);
        assertTrue(decoded.decoderResult().isSuccess());
        assertNull(cachedFixedHeader(decoded));
        return decoded;
    }
}
