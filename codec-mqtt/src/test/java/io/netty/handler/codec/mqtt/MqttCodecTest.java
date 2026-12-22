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

package io.netty.handler.codec.mqtt;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.EncoderException;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.mqtt.MqttReasonCodes.PubAck;
import io.netty.util.Attribute;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.internal.ThrowableUtil;
import io.netty.util.test.Fragmentations;
import io.netty.util.test.Fragmentations.Fragmentation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.stubbing.Answer;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.function.Consumer;

import static io.netty.handler.codec.mqtt.MqttProperties.AUTHENTICATION_DATA;
import static io.netty.handler.codec.mqtt.MqttProperties.AUTHENTICATION_METHOD;
import static io.netty.handler.codec.mqtt.MqttProperties.CONTENT_TYPE;
import static io.netty.handler.codec.mqtt.MqttProperties.MAXIMUM_PACKET_SIZE;
import static io.netty.handler.codec.mqtt.MqttProperties.MAXIMUM_QOS;
import static io.netty.handler.codec.mqtt.MqttProperties.PAYLOAD_FORMAT_INDICATOR;
import static io.netty.handler.codec.mqtt.MqttProperties.SESSION_EXPIRY_INTERVAL;
import static io.netty.handler.codec.mqtt.MqttProperties.SUBSCRIPTION_IDENTIFIER;
import static io.netty.handler.codec.mqtt.MqttProperties.USER_PROPERTY;
import static io.netty.handler.codec.mqtt.MqttProperties.WILL_DELAY_INTERVAL;
import static io.netty.handler.codec.mqtt.MqttQoS.AT_LEAST_ONCE;
import static io.netty.handler.codec.mqtt.MqttSubscriptionOption.RetainedHandlingPolicy.SEND_AT_SUBSCRIBE_IF_NOT_YET_EXISTS;
import static io.netty.handler.codec.mqtt.MqttTestUtils.validateProperties;
import static io.netty.handler.codec.mqtt.MqttTestUtils.validateSubscribePayload;
import static io.netty.handler.codec.mqtt.MqttTestUtils.validateUnsubscribePayload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for MqttEncoder and MqttDecoder.
 */
public class MqttCodecTest {

    private static final String CLIENT_ID = "RANDOM_TEST_CLIENT";
    private static final String WILL_TOPIC = "/my_will";
    private static final String WILL_MESSAGE = "gone";
    private static final String USER_NAME = "happy_user";
    private static final String PASSWORD = "123_or_no_pwd";
    private static final byte[] PASSWORD_BYTES = PASSWORD.getBytes(CharsetUtil.UTF_8);

    private static final int KEEP_ALIVE_SECONDS = 600;

    private static final ByteBufAllocator ALLOCATOR = new UnpooledByteBufAllocator(false);

    @Mock
    private final ChannelHandlerContext ctx = mock(ChannelHandlerContext.class);

    @Mock
    private final Channel channel = mock(Channel.class);

    @Mock
    private final Attribute<MqttVersion> versionAttrMock = mock(Attribute.class);

    private final List<Object> out = new ArrayList<>();

    private final MqttDecoder mqttDecoder = new MqttDecoder();

    @BeforeEach
    public void setup() {
        MockitoAnnotations.initMocks(this);
        when(ctx.channel()).thenReturn(channel);
        when(ctx.alloc()).thenReturn(ALLOCATOR);
        when(ctx.fireChannelRead(any())).then((Answer<ChannelHandlerContext>) invocation -> {
            out.add(invocation.getArguments()[0]);
            return ctx;
        });
        when(channel.attr(MqttCodecUtil.MQTT_VERSION_KEY)).thenReturn(versionAttrMock);
    }

    @AfterEach
    public void after() {
        clearOut();
    }

    private void clearOut() {
        for (Object o : out) {
            ReferenceCountUtil.release(o);
        }
        out.clear();
    }

    @Test
    public void testConnectMessageForMqtt31() throws Exception {
        final MqttConnectMessage message = createConnectMessage(MqttVersion.MQTT_3_1);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttConnectMessage decodedMessage = (MqttConnectMessage) out.get(0);

        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateConnectVariableHeader(message.variableHeader(), decodedMessage.variableHeader());
        validateConnectPayload(message.payload(), decodedMessage.payload());
    }

    @Test
    public void testConnectMessageForMqtt311() throws Exception {
        final MqttConnectMessage message = createConnectMessage(MqttVersion.MQTT_3_1_1);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttConnectMessage decodedMessage = (MqttConnectMessage) out.get(0);

        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateConnectVariableHeader(message.variableHeader(), decodedMessage.variableHeader());
        validateConnectPayload(message.payload(), decodedMessage.payload());
    }

    @Test
    public void testConnectMessageWithNonZeroReservedFlagForMqtt311() throws Exception {
        final MqttConnectMessage message = createConnectMessage(MqttVersion.MQTT_3_1_1);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        // Set the reserved flag in the CONNECT Packet to 1
        byteBuf.setByte(9, byteBuf.getByte(9) | 0x1);
        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        assertTrue(decodedMessage.decoderResult().isFailure());
        Throwable cause = decodedMessage.decoderResult().cause();
        assertInstanceOf(DecoderException.class, cause);
        assertEquals("non-zero reserved flag", cause.getMessage());
    }

    @Test
    public void testConnectMessageNonZeroReservedBit0Mqtt311() throws Exception {
        final MqttConnectMessage message = createConnectMessage(MqttVersion.MQTT_3_1_1);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);
        byte firstByte = byteBuf.getByte(0);
        byteBuf.setByte(0, (byte) (firstByte | 1)); // set bit 0 to 1
        final List<Object> out = new LinkedList<>();
        mqttDecoder.decode(ctx, byteBuf, out);
        checkForSingleDecoderException(out);
    }

    @Test
    public void testConnectMessageNonZeroReservedBit1Mqtt311() throws Exception {
        final MqttConnectMessage message = createConnectMessage(MqttVersion.MQTT_3_1_1);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);
        byte firstByte = byteBuf.getByte(0);
        byteBuf.setByte(0, (byte) (firstByte | 2)); // set bit 1 to 1
        final List<Object> out = new LinkedList<>();
        mqttDecoder.decode(ctx, byteBuf, out);
        checkForSingleDecoderException(out);
    }

    @Test
    public void testConnectMessageNonZeroReservedBit2Mqtt311() throws Exception {
        final MqttConnectMessage message = createConnectMessage(MqttVersion.MQTT_3_1_1);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);
        byte firstByte = byteBuf.getByte(0);
        byteBuf.setByte(0, (byte) (firstByte | 4)); // set bit 2 to 1
        final List<Object> out = new LinkedList<>();
        mqttDecoder.decode(ctx, byteBuf, out);
        checkForSingleDecoderException(out);
    }

    @Test
    public void testConnectMessageNonZeroReservedBit3Mqtt311() throws Exception {
        final MqttConnectMessage message = createConnectMessage(MqttVersion.MQTT_3_1_1);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);
        byte firstByte = byteBuf.getByte(0);
        byteBuf.setByte(0, (byte) (firstByte | 8)); // set bit 3 to 1
        final List<Object> out = new LinkedList<>();
        mqttDecoder.decode(ctx, byteBuf, out);
        checkForSingleDecoderException(out);
    }

    @Test
    public void testConnectMessageForPassword311() throws Exception {
        assertFalse(createConnectMessage(MqttVersion.MQTT_3_1).toString().contains(Arrays.toString(PASSWORD_BYTES)));
    }

    @Test
    public void testConnectMessageForPassword5() throws Exception {
        assertFalse(createConnectMessage(MqttVersion.MQTT_5).toString().contains(Arrays.toString(PASSWORD_BYTES)));
    }

    @Test
    public void testSubscribeMessageNonZeroReservedBit0Mqtt311() throws Exception {
        final MqttSubscribeMessage message = createSubscribeMessage();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);
        byte firstByte = byteBuf.getByte(0);
        byteBuf.setByte(0, (byte) (firstByte | 1)); // set bit 1 to 0
        final List<Object> out = new LinkedList<>();
        mqttDecoder.decode(ctx, byteBuf, out);
        checkForSingleDecoderException(out);
    }

    @Test
    public void testSubscribeMessageZeroReservedBit1Mqtt311() throws Exception {
        final MqttSubscribeMessage message = createSubscribeMessage();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);
        byte firstByte = byteBuf.getByte(0);
        byteBuf.setByte(0, (byte) (firstByte & ~2)); // set bit 1 to 0
        final List<Object> out = new LinkedList<>();
        mqttDecoder.decode(ctx, byteBuf, out);
        checkForSingleDecoderException(out);
    }

    private void checkForSingleDecoderException(final List<Object> out) {
        assertEquals(1, out.size());
        assertThat(out.get(0)).isNotInstanceOf(MqttConnectMessage.class);
        MqttMessage result = (MqttMessage) out.get(0);
        assertInstanceOf(DecoderException.class, result.decoderResult().cause());
    }

    @Test
    public void testConnectMessagePasswordOnlyForMqtt31() throws Exception {
        final MqttConnectMessage message = createConnectMessage(
                MqttVersion.MQTT_3_1,
                null,
                PASSWORD,
                MqttProperties.NO_PROPERTIES,
                MqttProperties.NO_PROPERTIES);

        assertThrows(EncoderException.class, () -> MqttEncoder.doEncode(ctx, message));
    }

    @Test
    public void testConnectMessagePasswordOnlyForMqtt311() throws Exception {
        final MqttConnectMessage message = createConnectMessage(
                MqttVersion.MQTT_3_1_1,
                null,
                PASSWORD,
                MqttProperties.NO_PROPERTIES,
                MqttProperties.NO_PROPERTIES);

        assertThrows(EncoderException.class, () -> MqttEncoder.doEncode(ctx, message));
    }

    @Test
    public void testConnectMessagePasswordOnlyForMqtt5() throws Exception {
        final MqttConnectMessage message = createConnectMessage(
                MqttVersion.MQTT_5,
                null,
                PASSWORD,
                MqttProperties.NO_PROPERTIES,
                MqttProperties.NO_PROPERTIES);

        assertFalse(message.variableHeader().hasUserName());
        assertTrue(message.variableHeader().hasPassword());

        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttConnectMessage decodedMessage = (MqttConnectMessage) out.get(0);

        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateConnectVariableHeader(message.variableHeader(), decodedMessage.variableHeader());
        validateConnectPayload(message.payload(), decodedMessage.payload());
    }

    @Test
    public void testPublishMessageRemainingLengthTooLarge() throws Exception {
        // The remaining length is a Variable Byte Integer and so can not be larger than 268,435,455.
        // Re-use the same slice to not allocate that much memory.
        final ByteBuf chunk = Unpooled.buffer(1024 * 1024).writerIndex(1024 * 1024);
        final CompositeByteBuf payload = Unpooled.compositeBuffer(300);
        try {
            for (int i = 0; i < 257; i++) {
                payload.addComponent(true, chunk.retainedSlice());
            }
            final MqttPublishMessage message = MqttMessageBuilders.publish()
                    .topicName("/abc")
                    .qos(MqttQoS.AT_MOST_ONCE)
                    .payload(payload)
                    .build();

            assertThrows(EncoderException.class, () -> MqttEncoder.doEncode(ctx, message));
        } finally {
            payload.release();
            chunk.release();
        }
    }

    public static boolean threadMxBeanAvailable() {
        try {
            Class.forName("com.sun.management.ThreadMXBean");
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    @EnabledIf("threadMxBeanAvailable")
    @Test
    public void testSubAckWithHugeRemainingLengthDoesNotPreallocate() {
        // Remaining length of 268,435,453 + 2 bytes packet id, but no payload bytes sent.
        testAckWithHugeRemainingLengthDoesNotPreallocate((byte) 0x90);
    }

    @EnabledIf("threadMxBeanAvailable")
    @Test
    public void testUnsubAckWithHugeRemainingLengthDoesNotPreallocate() {
        testAckWithHugeRemainingLengthDoesNotPreallocate((byte) 0xB0);
    }

    private static void testAckWithHugeRemainingLengthDoesNotPreallocate(byte firstByte) {
        java.lang.management.ThreadMXBean bean = java.lang.management.ManagementFactory.getThreadMXBean();
        assumeTrue(bean instanceof com.sun.management.ThreadMXBean);
        com.sun.management.ThreadMXBean threadBean = (com.sun.management.ThreadMXBean) bean;
        assumeTrue(threadBean.isThreadAllocatedMemorySupported() && threadBean.isThreadAllocatedMemoryEnabled());

        EmbeddedChannel channel = new EmbeddedChannel(new MqttDecoder(268_435_455));
        try {
            ByteBuf packet = Unpooled.buffer();
            packet.writeByte(firstByte);
            packet.writeByte(0xFD).writeByte(0xFF).writeByte(0xFF).writeByte(0x7F);
            packet.writeShort(1);

            long threadId = Thread.currentThread().getId();
            long before = threadBean.getThreadAllocatedBytes(threadId);
            // The payload has not been received yet, so nothing must be decoded.
            assertFalse(channel.writeInbound(packet));
            long allocated = threadBean.getThreadAllocatedBytes(threadId) - before;
            assertNull(channel.readInbound());
            // The declared remaining length must not be used to preallocate memory.
            assertTrue(allocated < 16 * 1024 * 1024, "Allocated too much memory: " + allocated);
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void testSubscriptionIdentifierTooLarge() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_5);
        final MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.IntegerProperty(SUBSCRIPTION_IDENTIFIER, 268_435_456));
        final MqttMessage message = MqttMessageBuilders.pubAck()
                .packetId((short) 1)
                .reasonCode((byte) 0x80)
                .properties(props)
                .build();

        assertThrows(EncoderException.class, () -> MqttEncoder.doEncode(ctx, message));
    }

    @Test
    public void testSubscriptionIdentifierMaxValue() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_5);
        final MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.IntegerProperty(SUBSCRIPTION_IDENTIFIER, 268_435_455));
        final MqttMessage message = MqttMessageBuilders.pubAck()
                .packetId((short) 1)
                .reasonCode((byte) 0x80)
                .properties(props)
                .build();

        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);
        try {
            // fixed header (2 bytes), packet id (2), reason code (1), properties length (1),
            // property id (1) and the four bytes Variable Byte Integer
            assertEquals(2 + 2 + 1 + 1 + 1 + 4, byteBuf.readableBytes());
            assertEquals(2 + 1 + 1 + 1 + 4, byteBuf.getUnsignedByte(1));
        } finally {
            byteBuf.release();
        }
    }

    @Test
    public void testConnectMessageFieldTooLong() throws Exception {
        final MqttConnectMessage message = createConnectMessage(
                MqttVersion.MQTT_3_1_1,
                USER_NAME,
                longString(65536),
                MqttProperties.NO_PROPERTIES,
                MqttProperties.NO_PROPERTIES);

        assertThrows(EncoderException.class, () -> MqttEncoder.doEncode(ctx, message));
    }

    @Test
    public void testPublishMessageTopicNameTooLong() throws Exception {
        final MqttPublishMessage message = MqttMessageBuilders.publish()
                .topicName(longString(65536))
                .qos(MqttQoS.AT_MOST_ONCE)
                .payload(Unpooled.EMPTY_BUFFER)
                .build();

        assertThrows(EncoderException.class, () -> MqttEncoder.doEncode(ctx, message));
    }

    @Test
    public void testSubscribeMessageTopicFilterTooLong() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_3_1_1);
        // Without a length check the prefix length wraps to 4 and the trailing bytes
        // are decoded as an extra "#" subscription.
        final String topicFilter = "/abc" + "\u0000\u0000\u0001#" + longString(65536 - 4);
        final MqttSubscribeMessage message = MqttMessageBuilders.subscribe()
                .messageId(1)
                .addSubscription(MqttQoS.AT_LEAST_ONCE, topicFilter)
                .build();

        assertThrows(EncoderException.class, () -> MqttEncoder.doEncode(ctx, message));
    }

    @Test
    public void testSubscribeMessageMaxTopicFilterLength() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_3_1_1);
        final MqttSubscribeMessage message = MqttMessageBuilders.subscribe()
                .messageId(1)
                .addSubscription(MqttQoS.AT_LEAST_ONCE, longString(65535))
                .build();

        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);
        try {
            // fixed header (1 + 3 bytes remaining length) and message id
            assertEquals(65535, byteBuf.getUnsignedShort(6));
        } finally {
            byteBuf.release();
        }
    }

    @Test
    public void testUnsubscribeMessageTopicFilterTooLong() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_3_1_1);
        final MqttUnsubscribeMessage message = MqttMessageBuilders.unsubscribe()
                .messageId(1)
                .addTopicFilter(longString(65536))
                .build();

        assertThrows(EncoderException.class, () -> MqttEncoder.doEncode(ctx, message));
    }

    @Test
    public void testUserPropertyTooLong() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_5);
        final MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.UserProperty("key", longString(65536)));
        final MqttMessage message = MqttMessageBuilders.pubAck()
                .packetId((short) 1)
                .reasonCode((byte) 0x80)
                .properties(props)
                .build();

        assertThrows(EncoderException.class, () -> MqttEncoder.doEncode(ctx, message));
    }

    @Test
    public void testConnAckMessage() throws Exception {
        final MqttConnAckMessage message = createConnAckMessage();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttConnAckMessage decodedMessage = (MqttConnAckMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateConnAckVariableHeader(message.variableHeader(), decodedMessage.variableHeader());
    }

    @Test
    public void testPublishMessage() throws Exception {
        final MqttPublishMessage message = createPublishMessage();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttPublishMessage decodedMessage = (MqttPublishMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validatePublishVariableHeader(message.variableHeader(), decodedMessage.variableHeader());
        validatePublishPayload(message.payload(), decodedMessage.payload());
    }

    @Test
    public void testPublishMessageIncompleteVariableHeaderDoesNotUseCumulationSizeForTooLongCheck() throws Exception {
        // The leading PUBLISH is hand-crafted rather than going through MqttEncoder because the
        // bug under test only triggers when variable-header decoding asks for REPLAY mid-message,
        // which in turn requires a deliberately malformed packet (topic-name length prefix larger
        // than the bytes we actually supply). MqttEncoder only produces well-formed messages.
        final int maxBytesInMessage = 16;
        // bytes after the fixed header; < 128 so it fits in a 1-byte Variable Byte Integer.
        final int currentPacketRemainingLength = 10;
        // > the bytes we write below, so the decoder must REPLAY mid-variable-header.
        final int claimedTopicNameLength = 32;
        final int followingPingReqPackets = 3;
        EmbeddedChannel channel = new EmbeddedChannel(new MqttDecoder(maxBytesInMessage));
        ByteBuf byteBuf = ALLOCATOR.buffer();
        // Leading PUBLISH packet (incomplete - missing most of the topic name):
        // Fixed header byte 1: PUBLISH (type 3), DUP=0, QoS=0, RETAIN=0.
        byteBuf.writeByte(0x30);
        // Fixed header remaining-length, encoded as a Variable Byte Integer (single byte for values < 128).
        byteBuf.writeByte(currentPacketRemainingLength);
        // Variable header: 2-byte topic-name length prefix.
        byteBuf.writeShort(claimedTopicNameLength);
        // ... + only 8 of the 32 topic-name bytes the prefix claims (so the decoder will ask for REPLAY).
        byteBuf.writeZero(currentPacketRemainingLength - 2);
        // Trailing PINGREQ packets - the cumulation bytes that the buggy size check used to look at.
        // Each PINGREQ is just a 2-byte fixed header: 0xC0 (type 12, flags 0) and remaining-length 0.
        for (int i = 0; i < followingPingReqPackets; i++) {
            byteBuf.writeByte(0xC0);
            byteBuf.writeByte(0);
        }

        try {
            assertTrue(channel.writeInbound(byteBuf));
            MqttMessage decodedMessage = channel.readInbound();
            try {
                assertTrue(decodedMessage.decoderResult().isFailure());
                assertInstanceOf(TooLongFrameException.class, decodedMessage.decoderResult().cause());
            } finally {
                ReferenceCountUtil.release(decodedMessage);
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void testSetMaxBytesInMessageAppliesToSubsequentMessages() throws Exception {
        final int smallMaxBytesInMessage = 16;
        final int largeMaxBytesInMessage = 256;
        final byte[] payload = new byte[64]; // > smallMaxBytesInMessage, < largeMaxBytesInMessage

        final MqttDecoder decoder = new MqttDecoder(smallMaxBytesInMessage);
        assertEquals(smallMaxBytesInMessage, decoder.maxBytesInMessage());
        EmbeddedChannel channel = new EmbeddedChannel(decoder);
        try {
            decoder.setMaxBytesInMessage(largeMaxBytesInMessage);
            assertEquals(largeMaxBytesInMessage, decoder.maxBytesInMessage());

            // too large for the limit the decoder was constructed with, but accepted now it has been raised
            assertTrue(channel.writeInbound(encodePublish(payload)));
            MqttPublishMessage accepted = channel.readInbound();
            try {
                assertTrue(accepted.decoderResult().isSuccess());
                assertEquals(payload.length, accepted.payload().readableBytes());
            } finally {
                ReferenceCountUtil.release(accepted);
            }

            // Lowering it again rejects the same message. A rejection leaves the decoder in BAD_MESSAGE, where it
            // discards everything until the connection is closed, so this has to be the last thing asked of it.
            decoder.setMaxBytesInMessage(smallMaxBytesInMessage);
            assertTrue(channel.writeInbound(encodePublish(payload)));
            MqttMessage rejected = channel.readInbound();
            try {
                assertTrue(rejected.decoderResult().isFailure());
                assertInstanceOf(TooLongFrameException.class, rejected.decoderResult().cause());
            } finally {
                ReferenceCountUtil.release(rejected);
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void testSetMaxBytesInMessageRejectsNonPositive() {
        final MqttDecoder decoder = new MqttDecoder(16);
        assertThrows(IllegalArgumentException.class, () -> decoder.setMaxBytesInMessage(0));
        assertThrows(IllegalArgumentException.class, () -> decoder.setMaxBytesInMessage(-1));
        assertEquals(16, decoder.maxBytesInMessage());
    }

    /**
     * Encodes a QoS 0 PUBLISH whose total size is dominated by {@code payload}.
     */
    private static ByteBuf encodePublish(byte[] payload) {
        ByteBuf byteBuf = ALLOCATOR.buffer();
        byteBuf.writeByte(0x30); // PUBLISH, DUP=0, QoS=0, RETAIN=0
        byte[] topic = "t".getBytes(CharsetUtil.UTF_8);
        int remainingLength = 2 + topic.length + payload.length;
        do {
            int digit = remainingLength % 128;
            remainingLength /= 128;
            if (remainingLength > 0) {
                digit |= 0x80;
            }
            byteBuf.writeByte(digit);
        } while (remainingLength > 0);
        byteBuf.writeShort(topic.length);
        byteBuf.writeBytes(topic);
        byteBuf.writeBytes(payload);
        return byteBuf;
    }

    @Test
    public void testPublishMessageIncompleteVariableHeaderStillFailsWhenCurrentPacketTooLarge() throws Exception {
        // Same hand-crafting rationale as the test above: a malformed (incomplete-topic) PUBLISH
        // is needed so variable-header decoding asks for REPLAY, which is the code path under test.
        final int maxBytesInMessage = 16;
        // Declared packet size already exceeds the limit; the in-flight check must still flag it.
        final int currentPacketRemainingLength = maxBytesInMessage + 1;
        // > the bytes we write below, so the decoder still asks for REPLAY mid-variable-header.
        final int claimedTopicNameLength = 32;
        EmbeddedChannel channel = new EmbeddedChannel(new MqttDecoder(maxBytesInMessage));
        ByteBuf byteBuf = ALLOCATOR.buffer();
        // Fixed header byte 1: PUBLISH (type 3), all flags 0.
        byteBuf.writeByte(0x30);
        // Fixed header remaining-length Variable Byte Integer: 17 (still a single byte since < 128).
        byteBuf.writeByte(currentPacketRemainingLength);
        // Variable header: 2-byte topic-name length prefix claiming 32 bytes.
        byteBuf.writeShort(claimedTopicNameLength);
        // ... + 14 zero bytes - fewer than the 32 claimed, so the decoder will ask for REPLAY.
        byteBuf.writeZero(maxBytesInMessage - 2);

        try {
            assertTrue(channel.writeInbound(byteBuf));
            MqttMessage decodedMessage = channel.readInbound();
            try {
                assertTrue(decodedMessage.decoderResult().isFailure());
                assertInstanceOf(TooLongFrameException.class, decodedMessage.decoderResult().cause());
            } finally {
                ReferenceCountUtil.release(decodedMessage);
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void testConnectMessageWithPropertiesLengthExceedingRemainingLengthIsRejected() throws Exception {
        // Regression test: an MQTT 5 CONNECT whose fixed-header Remaining Length is small (and thus
        // passes the maxBytesInMessage check) must not be allowed to declare a Properties Length that
        // dwarfs it. Otherwise, the ReplayingDecoder would keep buffering network data toward the huge
        // Properties Length, bypassing maxBytesInMessage and exhausting memory. The decoder must reject
        // the frame instead of asking for REPLAY and buffering unboundedly.
        final int maxBytesInMessage = 8092;
        // Small Remaining Length, well under maxBytesInMessage, so the packet-size check passes.
        final int currentPacketRemainingLength = 16;
        EmbeddedChannel channel = new EmbeddedChannel(new MqttDecoder(maxBytesInMessage));
        ByteBuf byteBuf = ALLOCATOR.buffer();
        // Fixed header byte 1: CONNECT (type 1), all flags 0.
        byteBuf.writeByte(MqttMessageType.CONNECT.value() << 4);
        // Fixed header remaining-length Variable Byte Integer: 16 (single byte since < 128).
        byteBuf.writeByte(currentPacketRemainingLength);
        // Variable header: protocol name "MQTT".
        byteBuf.writeShort(4);
        byteBuf.writeBytes("MQTT".getBytes(CharsetUtil.UTF_8));
        // Protocol level 5 (MQTT 5), so properties are decoded.
        byteBuf.writeByte(5);
        // Connect flags: none set.
        byteBuf.writeByte(0);
        // Keep alive.
        byteBuf.writeShort(60);
        // Properties Length Variable Byte Integer claiming 268,435,455 - the 4-byte VBI maximum,
        // vastly larger than the 16-byte Remaining Length declared above.
        byteBuf.writeByte(0xFF);
        byteBuf.writeByte(0xFF);
        byteBuf.writeByte(0xFF);
        byteBuf.writeByte(0x7F);

        try {
            assertTrue(channel.writeInbound(byteBuf));
            MqttMessage decodedMessage = channel.readInbound();
            try {
                assertTrue(decodedMessage.decoderResult().isFailure());
                assertInstanceOf(TooLongFrameException.class, decodedMessage.decoderResult().cause());
            } finally {
                ReferenceCountUtil.release(decodedMessage);
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void testPubAckMessage() throws Exception {
        testMessageWithOnlyFixedHeaderAndMessageIdVariableHeader(MqttMessageType.PUBACK);
    }

    @Test
    public void testPubRecMessage() throws Exception {
        testMessageWithOnlyFixedHeaderAndMessageIdVariableHeader(MqttMessageType.PUBREC);
    }

    @Test
    public void testPubRelMessage() throws Exception {
        testMessageWithOnlyFixedHeaderAndMessageIdVariableHeader(MqttMessageType.PUBREL);
    }

    @Test
    public void testPubCompMessage() throws Exception {
        testMessageWithOnlyFixedHeaderAndMessageIdVariableHeader(MqttMessageType.PUBCOMP);
    }

    @Test
    public void testSubscribeMessage() throws Exception {
        final MqttSubscribeMessage message = createSubscribeMessage();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttSubscribeMessage decodedMessage = (MqttSubscribeMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateMessageIdVariableHeader(message.variableHeader(), decodedMessage.variableHeader());
        validateSubscribePayload(message.payload(), decodedMessage.payload());
    }

    @Test
    public void testSubAckMessage() throws Exception {
        final MqttSubAckMessage message = createSubAckMessage();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttSubAckMessage decodedMessage = (MqttSubAckMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateMessageIdVariableHeader(message.variableHeader(), decodedMessage.variableHeader());
        validateSubAckPayload(message.payload(), decodedMessage.payload());
    }

    @Test
    public void testSubAckMessageWithFailureInPayload() throws Exception {
        MqttFixedHeader mqttFixedHeader =
                new MqttFixedHeader(MqttMessageType.SUBACK, false, MqttQoS.AT_MOST_ONCE, false, 0);
        MqttMessageIdVariableHeader mqttMessageIdVariableHeader = MqttMessageIdVariableHeader.from(12345);
        MqttSubAckPayload mqttSubAckPayload = new MqttSubAckPayload(MqttQoS.FAILURE.value());
        MqttSubAckMessage message =
                new MqttSubAckMessage(mqttFixedHeader, mqttMessageIdVariableHeader, mqttSubAckPayload);

        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        MqttSubAckMessage decodedMessage = (MqttSubAckMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateMessageIdVariableHeader(message.variableHeader(), decodedMessage.variableHeader());
        validateSubAckPayload(message.payload(), decodedMessage.payload());
        assertEquals(1, decodedMessage.payload().grantedQoSLevels().size());
        assertEquals(MqttQoS.FAILURE, MqttQoS.valueOf(decodedMessage.payload().grantedQoSLevels().get(0)));
    }

    @Test
    public void testUnSubscribeMessage() throws Exception {
        final MqttUnsubscribeMessage message = createUnsubscribeMessage();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttUnsubscribeMessage decodedMessage = (MqttUnsubscribeMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateMessageIdVariableHeader(message.variableHeader(), decodedMessage.variableHeader());
        validateUnsubscribePayload(message.payload(), decodedMessage.payload());
    }

    @Test
    public void testUnsubAckMessage() throws Exception {
        testMessageWithOnlyFixedHeaderAndMessageIdVariableHeader(MqttMessageType.UNSUBACK);
    }

    @Test
    public void testPingReqMessage() throws Exception {
        testMessageWithOnlyFixedHeader(MqttMessage.PINGREQ);
    }

    @Test
    public void testPingRespMessage() throws Exception {
        testMessageWithOnlyFixedHeader(MqttMessage.PINGRESP);
    }

    @Test
    public void testDisconnectMessage() throws Exception {
        testMessageWithOnlyFixedHeader(MqttMessage.DISCONNECT);
    }

    @Test
    public void testPingReqWithNonZeroRemainingLengthIsRejected() throws Exception {
        // Regression for https://github.com/netty/netty/issues/16851: PINGREQ is a 2-byte
        // fixed-header-only packet (0xC0 0x00). The bytes below claim Remaining Length 2,
        // which makes the trailing 0xD0 0x00 part of the same (malformed) PINGREQ frame
        // rather than a separate PINGRESP. The decoder must reject this as one invalid
        // message rather than silently accept two.
        EmbeddedChannel channel = new EmbeddedChannel(new MqttDecoder());
        ByteBuf byteBuf = channel.alloc().buffer();
        // Fixed header byte 1: PINGREQ (type 12), all flags 0.
        byteBuf.writeByte(0xC0);
        // Remaining Length 2 - invalid per MQTT 3.1.1 / 5.0 spec (PINGREQ has no variable
        // header or payload, so Remaining Length must be 0).
        byteBuf.writeByte(0x02);
        // Two leftover bytes still inside the malformed packet's frame:
        byteBuf.writeByte(0xD0);
        byteBuf.writeByte(0x00);

        try {
            assertTrue(channel.writeInbound(byteBuf));
            MqttMessage first = channel.readInbound();
            try {
                assertTrue(first.decoderResult().isFailure(),
                        "expected a failed message for the malformed PINGREQ");
                assertInstanceOf(DecoderException.class, first.decoderResult().cause());
            } finally {
                ReferenceCountUtil.release(first);
            }
            // No second message: the trailing bytes belong to the malformed frame.
            assertNull(channel.readInbound());
        } finally {
            assertFalse(channel.finishAndReleaseAll());
        }
    }

    //All 0..F message type codes are valid in MQTT 5
    @Test
    public void testUnknownMessageType() throws Exception {

        final MqttMessage message = createMessageWithFixedHeader(MqttMessageType.PINGREQ);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        // setting an invalid message type (15, reserved and forbidden by MQTT 3.1.1 spec)
        byteBuf.setByte(0, 0xF0);
        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        assertTrue(decodedMessage.decoderResult().isFailure());
        Throwable cause = decodedMessage.decoderResult().cause();
        assertInstanceOf(DecoderException.class, cause);
        assertEquals("AUTH message requires at least MQTT 5", cause.getMessage());
    }

    private void verifyMessageTooLargeException(
        ByteBuf byteBuf, Consumer<MqttMessage> successfulMessageDecodingChecks) throws Exception {
        for (int i = 1; i < byteBuf.readableBytes(); i++) {
            try {
                MqttDecoder decoder = new MqttDecoder(i);
                ByteBuf dup = byteBuf.retainedDuplicate();
                decoder.channelRead(ctx, dup);

                assertEquals(1, out.size());
                assertEquals(0, dup.readableBytes());
                final MqttMessage decodedMessage = (MqttMessage) out.get(0);
                validateDecoderExceptionTooLargeMessage(decodedMessage);
            } catch (Throwable failure) {
                ThrowableUtil.addSuppressed(failure, new Exception(
                    "Size limit: " + i + " bytes of " + byteBuf.readableBytes()));
                throw failure;
            } finally {
                clearOut();
            }
        }

        // Boundary check
        MqttDecoder decoder = new MqttDecoder(byteBuf.readableBytes());
        decoder.channelRead(ctx, byteBuf);
        assertEquals(1, out.size());
        assertEquals(0, byteBuf.readableBytes());
        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        assertTrue(decodedMessage.decoderResult().isSuccess());
        successfulMessageDecodingChecks.accept(decodedMessage);
    }

    @Test
    public void testConnectMessageForMqtt31TooLarge() throws Exception {
        final MqttConnectMessage message = createConnectMessage(MqttVersion.MQTT_3_1);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        verifyMessageTooLargeException(byteBuf, decodedMessage -> {
            validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
            validateConnectVariableHeader(message.variableHeader(),
                (MqttConnectVariableHeader) decodedMessage.variableHeader());
            validateConnectPayload(message.payload(), ((MqttConnectMessage) decodedMessage).payload());
        });
    }

    @Test
    public void testConnectMessageForMqtt311TooLarge() throws Exception {
        final MqttConnectMessage message = createConnectMessage(MqttVersion.MQTT_3_1_1);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        verifyMessageTooLargeException(byteBuf, decodedMessage -> {
            validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
            validateConnectVariableHeader(message.variableHeader(),
                (MqttConnectVariableHeader) decodedMessage.variableHeader());
            validateConnectPayload(message.payload(), ((MqttConnectMessage) decodedMessage).payload());
        });
    }

    @Test
    public void testConnAckMessageTooLarge() throws Exception {
        final MqttConnAckMessage message = createConnAckMessage();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        verifyMessageTooLargeException(byteBuf, decodedMessage -> {
            validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
            validateConnAckVariableHeader(message.variableHeader(),
                (MqttConnAckVariableHeader) decodedMessage.variableHeader());
        });
    }

    @Test
    public void testPublishMessageTooLarge() throws Exception {
        final MqttPublishMessage message = createPublishMessage();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        verifyMessageTooLargeException(byteBuf, decodedMessage -> {
            validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
            validatePublishVariableHeader(message.variableHeader(),
                (MqttPublishVariableHeader) decodedMessage.variableHeader());
            validatePublishPayload(message.content(), ((MqttPublishMessage) decodedMessage).content());
        });
    }

    @Test
    public void testSubscribeMessageTooLarge() throws Exception {
        final MqttSubscribeMessage message = createSubscribeMessage();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        verifyMessageTooLargeException(byteBuf, decodedMessage -> {
            validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
            validateMessageIdVariableHeader(message.variableHeader(),
                (MqttMessageIdVariableHeader) decodedMessage.variableHeader());
        });
    }

    @Test
    public void testSubAckMessageTooLarge() throws Exception {
        final MqttSubAckMessage message = createSubAckMessage();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        verifyMessageTooLargeException(byteBuf, decodedMessage -> {
            validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
            validateMessageIdVariableHeader(message.variableHeader(),
                (MqttMessageIdVariableHeader) decodedMessage.variableHeader());
            validateSubAckPayload(message.payload(), ((MqttSubAckMessage) decodedMessage).payload());
        });
    }

    @Test
    public void testUnSubscribeMessageTooLarge() throws Exception {
        final MqttUnsubscribeMessage message = createUnsubscribeMessage();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        verifyMessageTooLargeException(byteBuf, decodedMessage -> {
            validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
            validateMessageIdVariableHeader(message.variableHeader(),
                (MqttMessageIdVariableHeader) decodedMessage.variableHeader());
            validateUnsubscribePayload(message.payload(), ((MqttUnsubscribeMessage) decodedMessage).payload());
        });
    }

    @Test
    public void testConnectMessageForMqtt5() throws Exception {
        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.IntegerProperty(SESSION_EXPIRY_INTERVAL, 10));
        props.add(new MqttProperties.StringProperty(AUTHENTICATION_METHOD, "Plain"));
        MqttProperties willProps = new MqttProperties();
        willProps.add(new MqttProperties.IntegerProperty(WILL_DELAY_INTERVAL, 100));
        final MqttConnectMessage message =
                createConnectMessage(MqttVersion.MQTT_5, USER_NAME, PASSWORD, props, willProps);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttConnectMessage decodedMessage = (MqttConnectMessage) out.get(0);

        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateConnectVariableHeader(message.variableHeader(), decodedMessage.variableHeader());
        validateConnectPayload(message.payload(), decodedMessage.payload());
    }

    @Test
    public void testConnAckMessageForMqtt5() throws Exception {
        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.IntegerProperty(SESSION_EXPIRY_INTERVAL, 10));
        props.add(new MqttProperties.IntegerProperty(MAXIMUM_QOS, 1));
        props.add(new MqttProperties.IntegerProperty(MAXIMUM_PACKET_SIZE, 1000));
        final MqttConnAckMessage message = createConnAckMessage(props);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttConnAckMessage decodedMessage = (MqttConnAckMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateConnAckVariableHeader(message.variableHeader(), decodedMessage.variableHeader());
    }

    @Test
    public void testPublishMessageForMqtt5() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_5);
        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.IntegerProperty(SUBSCRIPTION_IDENTIFIER, 10));
        props.add(new MqttProperties.IntegerProperty(SUBSCRIPTION_IDENTIFIER, 20));
        props.add(new MqttProperties.IntegerProperty(PAYLOAD_FORMAT_INDICATOR, 6));
        props.add(new MqttProperties.UserProperty("isSecret", "true"));
        props.add(new MqttProperties.UserProperty("tag", "firstTag"));
        props.add(new MqttProperties.UserProperty("tag", "secondTag"));
        assertEquals(2,
                props.getProperties(SUBSCRIPTION_IDENTIFIER).size());
        assertEquals(3,
                props.getProperties(USER_PROPERTY).size());
        assertEquals(3,
                ((MqttProperties.UserProperties) props.getProperty(USER_PROPERTY)).value.size());
        final MqttPublishMessage message = createPublishMessage(props);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttPublishMessage decodedMessage = (MqttPublishMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validatePublishVariableHeader(message.variableHeader(), decodedMessage.variableHeader());
        validatePublishPayload(message.payload(), decodedMessage.payload());
    }

    // See https://github.com/netty/netty MQTT 5 properties-length decoding.
    // When the MQTT 5 Property Length is >= 128 (so it is encoded as a multi-byte Variable Byte
    // Integer) AND the last property is a single-byte value property (e.g. PAYLOAD_FORMAT_INDICATOR),
    // decodeProperties() used to stop reading one Variable-Byte-Integer-length worth of content bytes
    // too early. Those unread property bytes (here 0x01 0x01) then leaked into the PUBLISH payload.
    @Test
    public void testPublishMqtt5MultiBytePropertiesLengthWithTrailingSingleByteProperty() throws Exception {
        final String expectedPayload = "{\"complete\":1}";
        EmbeddedChannel channel = new EmbeddedChannel(new MqttDecoder());
        try {
            // The MQTT version is read from a channel attribute set while decoding CONNECT. Without a
            // preceding MQTT 5 CONNECT, getMqttVersion() defaults to 3.1.1 and properties are never
            // decoded, so the PUBLISH must follow a CONNECT with protocol level 5 on the same channel.
            assertTrue(channel.writeInbound(newMqtt5Connect()));
            ReferenceCountUtil.release(channel.readInbound());

            // Build a properties block > 127 bytes (so its length needs a 2-byte VBI) using several
            // User Properties, with a single-byte PAYLOAD_FORMAT_INDICATOR as the very last property.
            ByteBuf properties = ALLOCATOR.buffer();
            int i = 0;
            while (properties.readableBytes() < 130) {
                properties.writeByte(USER_PROPERTY);
                writeMqttUtf8String(properties, "key" + i);
                writeMqttUtf8String(properties, "value-with-some-padding-" + i);
                i++;
            }
            properties.writeByte(PAYLOAD_FORMAT_INDICATOR); // 0x01
            properties.writeByte(0x01);                      // its single-byte value
            assertTrue(properties.readableBytes() >= 128); // 2-byte VBI trigger condition

            assertTrue(channel.writeInbound(newPublish("topic", properties, expectedPayload)));

            MqttPublishMessage decoded = channel.readInbound();
            try {
                assertFalse(decoded.decoderResult().isFailure(), String.valueOf(decoded.decoderResult().cause()));
                // The payload must be exactly the JSON, without the leaked 0x01 0x01 property bytes in front.
                assertEquals(expectedPayload, decoded.payload().toString(CharsetUtil.UTF_8));
                // ... and the PAYLOAD_FORMAT_INDICATOR must have been decoded as a property.
                assertNotNull(decoded.variableHeader().properties().getProperty(PAYLOAD_FORMAT_INDICATOR));
            } finally {
                ReferenceCountUtil.release(decoded);
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    // Control case: a properties block < 128 bytes (single-byte VBI length) with the single-byte
    // PAYLOAD_FORMAT_INDICATOR NOT last. This layout decodes correctly both before and after the fix.
    @Test
    public void testPublishMqtt5SingleBytePropertiesLengthIsUnaffected() throws Exception {
        final String expectedPayload = "{\"complete\":1}";
        EmbeddedChannel channel = new EmbeddedChannel(new MqttDecoder());
        try {
            assertTrue(channel.writeInbound(newMqtt5Connect()));
            ReferenceCountUtil.release(channel.readInbound());

            ByteBuf properties = ALLOCATOR.buffer();
            properties.writeByte(PAYLOAD_FORMAT_INDICATOR); // 0x01, placed first (not last)
            properties.writeByte(0x01);
            properties.writeByte(USER_PROPERTY);
            writeMqttUtf8String(properties, "tag");
            writeMqttUtf8String(properties, "value");
            assertTrue(properties.readableBytes() < 128); // single-byte VBI length

            assertTrue(channel.writeInbound(newPublish("topic", properties, expectedPayload)));

            MqttPublishMessage decoded = channel.readInbound();
            try {
                assertFalse(decoded.decoderResult().isFailure(), String.valueOf(decoded.decoderResult().cause()));
                assertEquals(expectedPayload, decoded.payload().toString(CharsetUtil.UTF_8));
                assertNotNull(decoded.variableHeader().properties().getProperty(PAYLOAD_FORMAT_INDICATOR));
            } finally {
                ReferenceCountUtil.release(decoded);
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void testPublishMqtt5PropertyLengthOverreadIsRejected() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(new MqttDecoder());
        try {
            assertTrue(channel.writeInbound(newMqtt5Connect()));
            ReferenceCountUtil.release(channel.readInbound());

            // 30 0a 00 01 61 02 03 00 03 78 79 7a
            ByteBuf malformed = channel.alloc().buffer();
            malformed.writeByte(0x30);      // PUBLISH, DUP=0, QoS=0, RETAIN=0
            malformed.writeByte(0x0a);      // Remaining Length = 10
            writeMqttUtf8String(malformed, "a"); // topic name "a"
            malformed.writeByte(0x02);      // Property Length = 2 (too short for what follows)
            malformed.writeByte(CONTENT_TYPE);   // 0x03: starts a Content Type string property
            malformed.writeByte(0x00);      // string length prefix, msb -- Properties section ends here
            malformed.writeByte(0x03);      // string length prefix lsb -- actually outside Property Length
            malformed.writeByte('x');
            malformed.writeByte('y');
            malformed.writeByte('z');

            assertTrue(channel.writeInbound(malformed));

            MqttMessage decoded = channel.readInbound();
            try {
                assertTrue(decoded.decoderResult().isFailure());
                assertInstanceOf(DecoderException.class, decoded.decoderResult().cause());
            } finally {
                ReferenceCountUtil.release(decoded);
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void testPublishMqtt5PropertyLengthCoveringFullStringIsAccepted() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel(new MqttDecoder());
        try {
            assertTrue(channel.writeInbound(newMqtt5Connect()));
            ReferenceCountUtil.release(channel.readInbound());

            // 30 0a 00 01 61 06 03 00 03 78 79 7a
            ByteBuf wellFormed = channel.alloc().buffer();
            wellFormed.writeByte(0x30);
            wellFormed.writeByte(0x0a);
            writeMqttUtf8String(wellFormed, "a");
            wellFormed.writeByte(0x06);      // Property Length = 6, covers the full Content Type string
            wellFormed.writeByte(CONTENT_TYPE);
            writeMqttUtf8String(wellFormed, "xyz");

            assertTrue(channel.writeInbound(wellFormed));

            MqttPublishMessage decoded = channel.readInbound();
            try {
                assertFalse(decoded.decoderResult().isFailure());
                assertEquals("a", decoded.variableHeader().topicName());
                assertEquals("xyz",
                    ((MqttProperties.StringProperty) decoded.variableHeader()
                        .properties().getProperty(CONTENT_TYPE)).value);
                assertEquals(0, decoded.payload().readableBytes());
            } finally {
                ReferenceCountUtil.release(decoded);
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    // Minimal well-formed MQTT 5 CONNECT (empty client id) whose only purpose is to make the decoder
    // record MQTT 5 for the channel so subsequent packets have their properties decoded.
    private static ByteBuf newMqtt5Connect() {
        ByteBuf variablePart = ALLOCATOR.buffer();
        writeMqttUtf8String(variablePart, "MQTT"); // protocol name
        variablePart.writeByte(5);                 // protocol level = MQTT 5
        variablePart.writeByte(0x02);              // connect flags: clean start
        variablePart.writeShort(0);                // keep alive
        variablePart.writeByte(0);                 // CONNECT properties length = 0
        writeMqttUtf8String(variablePart, "");     // empty client id (allowed for MQTT 5)

        ByteBuf connect = ALLOCATOR.buffer();
        connect.writeByte(0x10);                   // CONNECT, flags 0
        writeVariableByteInteger(connect, variablePart.readableBytes());
        connect.writeBytes(variablePart);
        variablePart.release();
        return connect;
    }

    // Builds a QoS 0 PUBLISH from a raw properties block and a UTF-8 payload. Releases propertiesContent.
    private static ByteBuf newPublish(String topic, ByteBuf propertiesContent, String payload) {
        ByteBuf variablePart = ALLOCATOR.buffer();
        writeMqttUtf8String(variablePart, topic);  // topic name (QoS 0 -> no packet id)
        writeVariableByteInteger(variablePart, propertiesContent.readableBytes()); // property length
        variablePart.writeBytes(propertiesContent);
        propertiesContent.release();
        variablePart.writeBytes(payload.getBytes(CharsetUtil.UTF_8));

        ByteBuf publish = ALLOCATOR.buffer();
        publish.writeByte(0x30);                    // PUBLISH, DUP=0, QoS=0, RETAIN=0
        writeVariableByteInteger(publish, variablePart.readableBytes());
        publish.writeBytes(variablePart);
        variablePart.release();
        return publish;
    }

    private static void writeMqttUtf8String(ByteBuf buffer, String value) {
        byte[] bytes = value.getBytes(CharsetUtil.UTF_8);
        buffer.writeShort(bytes.length);
        buffer.writeBytes(bytes);
    }

    private static void writeVariableByteInteger(ByteBuf buffer, int value) {
        do {
            int digit = value & 0x7F;
            value >>>= 7;
            if (value > 0) {
                digit |= 0x80;
            }
            buffer.writeByte(digit);
        } while (value > 0);
    }

    @Test
    public void testPubAckMessageForMqtt5() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_5);
        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.IntegerProperty(PAYLOAD_FORMAT_INDICATOR, 6));
        //0x87 - Not Authorized
        final MqttMessage message = createPubAckMessage((byte) 0x87, props);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validatePubReplyVariableHeader((MqttPubReplyMessageVariableHeader) message.variableHeader(),
                (MqttPubReplyMessageVariableHeader) decodedMessage.variableHeader());
    }

    @Test
    public void testPubAckMessageSkipCodeForMqtt5() throws Exception {
        //Code 0 (Success) and no properties - skip encoding code and properties
        final MqttMessage message = createPubAckMessage((byte) 0, MqttProperties.NO_PROPERTIES);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validatePubReplyVariableHeader((MqttPubReplyMessageVariableHeader) message.variableHeader(),
                (MqttPubReplyMessageVariableHeader) decodedMessage.variableHeader());
    }

    @Test
    public void testPubAckMessageWithUserPropertyAndSuccessForMqtt5() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_5);

        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.UserProperty("traceId", "abc"));
        final MqttMessage message = createPubAckMessage((byte) 0, props);
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validatePubReplyVariableHeader((MqttPubReplyMessageVariableHeader) message.variableHeader(),
                (MqttPubReplyMessageVariableHeader) decodedMessage.variableHeader());
    }

    @Test
    public void testSubAckMessageForMqtt5() throws Exception {
        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.IntegerProperty(PAYLOAD_FORMAT_INDICATOR, 6));
        final MqttSubAckMessage message = createSubAckMessage(new int[] {1, 2, 0, 0x87 /* not authorized */});
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttSubAckMessage decodedMessage = (MqttSubAckMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validatePacketIdAndPropertiesVariableHeader(
                (MqttMessageIdAndPropertiesVariableHeader) message.variableHeader(),
                (MqttMessageIdAndPropertiesVariableHeader) decodedMessage.variableHeader());
        validateSubAckPayload(message.payload(), decodedMessage.payload());
        assertArrayEquals(new Integer[] {1, 2, 0, 0x80},
                decodedMessage.payload().grantedQoSLevels().toArray());
    }

    @Test
    public void testSubscribeMessageForMqtt5() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_5);

        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.IntegerProperty(PAYLOAD_FORMAT_INDICATOR, 6));
        final MqttSubscribeMessage message = MqttMessageBuilders.subscribe()
                .messageId((short) 1)
                .properties(props)
                .addSubscription("/topic", new MqttSubscriptionOption(AT_LEAST_ONCE,
                        true,
                        true,
                        SEND_AT_SUBSCRIBE_IF_NOT_YET_EXISTS))
                .build();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());
        final MqttSubscribeMessage decodedMessage = (MqttSubscribeMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        final MqttMessageIdAndPropertiesVariableHeader expectedHeader =
                (MqttMessageIdAndPropertiesVariableHeader) message.variableHeader();
        final MqttMessageIdAndPropertiesVariableHeader actualHeader =
                (MqttMessageIdAndPropertiesVariableHeader) decodedMessage.variableHeader();
        validatePacketIdAndPropertiesVariableHeader(expectedHeader, actualHeader);
        validateSubscribePayload(message.payload(), decodedMessage.payload());
    }

    @Test
    public void testSubscribeMessageMqtt5EncodeAsMqtt3() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_3_1_1);

        //Set parameters only available in MQTT5 to see if they're dropped when encoding as MQTT3
        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.IntegerProperty(PAYLOAD_FORMAT_INDICATOR, 6));
        final MqttSubscribeMessage message = MqttMessageBuilders.subscribe()
                .messageId((short) 1)
                .properties(props)
                .addSubscription("/topic", new MqttSubscriptionOption(AT_LEAST_ONCE,
                        true,
                        true,
                        SEND_AT_SUBSCRIBE_IF_NOT_YET_EXISTS))
                .build();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());
        final MqttSubscribeMessage decodedMessage = (MqttSubscribeMessage) out.get(0);

        final MqttSubscribeMessage expectedMessage = MqttMessageBuilders.subscribe()
                .messageId((short) 1)
                .addSubscription("/topic", MqttSubscriptionOption.onlyFromQos(AT_LEAST_ONCE))
                .build();
        validateFixedHeaders(expectedMessage.fixedHeader(), decodedMessage.fixedHeader());
        final MqttMessageIdAndPropertiesVariableHeader expectedHeader =
                (MqttMessageIdAndPropertiesVariableHeader) expectedMessage.variableHeader();
        final MqttMessageIdAndPropertiesVariableHeader actualHeader =
                (MqttMessageIdAndPropertiesVariableHeader) decodedMessage.variableHeader();
        validatePacketIdAndPropertiesVariableHeader(expectedHeader, actualHeader);
        validateSubscribePayload(expectedMessage.payload(), decodedMessage.payload());
    }

    @Test
    public void testUnsubAckMessageForMqtt5() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_5);

        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.IntegerProperty(PAYLOAD_FORMAT_INDICATOR, 6));
        final MqttUnsubAckMessage message = MqttMessageBuilders.unsubAck()
                .packetId((short) 1)
                .properties(props)
                .addReasonCode((short) 0x83)
                .build();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttUnsubAckMessage decodedMessage = (MqttUnsubAckMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validatePacketIdAndPropertiesVariableHeader(
                (MqttMessageIdAndPropertiesVariableHeader) message.variableHeader(),
                (MqttMessageIdAndPropertiesVariableHeader) decodedMessage.variableHeader());
        assertEquals(message.payload().unsubscribeReasonCodes(),
                decodedMessage.payload().unsubscribeReasonCodes());
    }

    @Test
    public void testUnsubAckMessageForMqtt311DropsReasonCodes() throws Exception {
        // MQTT 3.1.1 UNSUBACK has no properties and no payload. Even when a caller populates
        // properties / reason codes (for example via MqttMessageBuilders), the encoder must
        // strip them so the wire format remains valid for 3.1.1 (Remaining Length must be 2).
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_3_1_1);

        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.IntegerProperty(PAYLOAD_FORMAT_INDICATOR, 6));
        final MqttUnsubAckMessage message = MqttMessageBuilders.unsubAck()
                .packetId((short) 1)
                .properties(props)
                .addReasonCode((short) 0x83)
                .build();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        // Fixed header (1 byte) + Remaining Length (0x02) + Packet Identifier (2 bytes) = 4 bytes.
        assertEquals(4, byteBuf.readableBytes());
        assertEquals(MqttMessageType.UNSUBACK.value() << 4, byteBuf.getByte(0) & 0xF0);
        assertEquals(2, byteBuf.getByte(1));
        assertEquals(1, byteBuf.getUnsignedShort(2));

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttUnsubAckMessage decodedMessage = (MqttUnsubAckMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateMessageIdVariableHeader(
                message.variableHeader(),
                decodedMessage.variableHeader());
        assertTrue(decodedMessage.payload() == null
                || decodedMessage.payload().unsubscribeReasonCodes().isEmpty());
    }

    @Test
    public void testDisconnectMessageForMqtt5() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_5);

        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.IntegerProperty(SESSION_EXPIRY_INTERVAL, 6));
        final MqttMessage message = MqttMessageBuilders.disconnect()
                .reasonCode((byte) 0x96) // Message rate too high
                .properties(props)
                .build();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());
        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateReasonCodeAndPropertiesVariableHeader(
                (MqttReasonCodeAndPropertiesVariableHeader) message.variableHeader(),
                (MqttReasonCodeAndPropertiesVariableHeader) decodedMessage.variableHeader());
    }

    @Test
    public void testDisconnectMessageSkipCodeForMqtt5() throws Exception {
        //code 0 and no properties - skip encoding code and properties
        final MqttMessage message = MqttMessageBuilders.disconnect()
                .reasonCode((byte) 0) // ok
                .properties(MqttProperties.NO_PROPERTIES)
                .build();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());
        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateReasonCodeAndPropertiesVariableHeader(
                (MqttReasonCodeAndPropertiesVariableHeader) message.variableHeader(),
                (MqttReasonCodeAndPropertiesVariableHeader) decodedMessage.variableHeader());
    }

    @Test
    public void testDisconnectMessageWithUserPropertyAndSuccessForMqtt5() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_5);

        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.UserProperty("traceId", "abc"));
        final MqttMessage message = MqttMessageBuilders.disconnect()
                .reasonCode((byte) 0)
                .properties(props)
                .build();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());
        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateReasonCodeAndPropertiesVariableHeader(
                (MqttReasonCodeAndPropertiesVariableHeader) message.variableHeader(),
                (MqttReasonCodeAndPropertiesVariableHeader) decodedMessage.variableHeader());
    }

    @Test
    public void testAuthMessageForMqtt5() throws Exception {
        when(versionAttrMock.get()).thenReturn(MqttVersion.MQTT_5);

        MqttProperties props = new MqttProperties();
        props.add(new MqttProperties.BinaryProperty(AUTHENTICATION_DATA, "secret".getBytes(CharsetUtil.UTF_8)));
        final MqttMessage message = MqttMessageBuilders.auth()
                .reasonCode((byte) 0x18) // Continue authentication
                .properties(props)
                .build();
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());
        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateReasonCodeAndPropertiesVariableHeader(
                (MqttReasonCodeAndPropertiesVariableHeader) message.variableHeader(),
                (MqttReasonCodeAndPropertiesVariableHeader) decodedMessage.variableHeader());
    }

    @Test
    public void testMqttVersionDetection() throws Exception {
        clearInvocations(versionAttrMock);
        //Encode CONNECT message so that encoder would initialize its version
        final MqttConnectMessage connectMessage = createConnectMessage(MqttVersion.MQTT_5);
        ByteBuf connectByteBuf = MqttEncoder.doEncode(ctx, connectMessage);

        verify(versionAttrMock, times(1)).set(MqttVersion.MQTT_5);
        clearInvocations(versionAttrMock);

        mqttDecoder.channelRead(ctx, connectByteBuf);

        verify(versionAttrMock, times(1)).set(MqttVersion.MQTT_5);

        assertEquals(out.size(), 1, out.size());

        final MqttConnectMessage decodedConnectMessage = (MqttConnectMessage) out.get(0);

        validateFixedHeaders(connectMessage.fixedHeader(), decodedConnectMessage.fixedHeader());
        validateConnectVariableHeader(connectMessage.variableHeader(), decodedConnectMessage.variableHeader());
        validateConnectPayload(connectMessage.payload(), decodedConnectMessage.payload());

        verifyNoMoreInteractions(versionAttrMock);
    }

    @Test
    void testUnknownMessagePayload() throws Exception {
        MqttMessage message = createPubAckMessage(PubAck.SUCCESS.byteValue(), null);

        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);
        byteBuf.writeBytes("whatever".getBytes(CharsetUtil.UTF_8));

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(2, out.size());

        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validatePubReplyVariableHeader((MqttPubReplyMessageVariableHeader) message.variableHeader(),
                                       (MqttPubReplyMessageVariableHeader) decodedMessage.variableHeader());
        assertNull(decodedMessage.payload());

        final MqttMessage failedMessage = (MqttMessage) out.get(1);
        assertNull(failedMessage.fixedHeader());
        assertNull(failedMessage.variableHeader());
        assertNull(failedMessage.payload());
        assertTrue(failedMessage.decoderResult().isFailure());
    }

    private void testMessageWithOnlyFixedHeader(MqttMessage message) throws Exception {
        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(1, out.size());

        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
    }

    private void testMessageWithOnlyFixedHeaderAndMessageIdVariableHeader(MqttMessageType messageType)
            throws Exception {
        MqttMessage message = createMessageWithFixedHeaderAndMessageIdVariableHeader(messageType);

        ByteBuf byteBuf = MqttEncoder.doEncode(ctx, message);

        mqttDecoder.channelRead(ctx, byteBuf);

        assertEquals(out.size(), 1, out.size());

        final MqttMessage decodedMessage = (MqttMessage) out.get(0);
        validateFixedHeaders(message.fixedHeader(), decodedMessage.fixedHeader());
        validateMessageIdVariableHeader(
                (MqttMessageIdVariableHeader) message.variableHeader(),
                (MqttMessageIdVariableHeader) decodedMessage.variableHeader());
    }

    // Factory methods of different MQTT
    // Message types to help testing

    private static MqttMessage createMessageWithFixedHeader(MqttMessageType messageType) {
        return new MqttMessage(new MqttFixedHeader(messageType, false, MqttQoS.AT_MOST_ONCE, false, 0));
    }

    private static MqttMessage createMessageWithFixedHeaderAndMessageIdVariableHeader(MqttMessageType messageType) {
        MqttFixedHeader mqttFixedHeader =
                new MqttFixedHeader(
                        messageType,
                        false,
                        messageType == MqttMessageType.PUBREL ? MqttQoS.AT_LEAST_ONCE : MqttQoS.AT_MOST_ONCE,
                        false,
                        0);
        MqttMessageIdVariableHeader mqttMessageIdVariableHeader = MqttMessageIdVariableHeader.from(12345);
        return new MqttMessage(mqttFixedHeader, mqttMessageIdVariableHeader);
    }

    private static String longString(int length) {
        char[] chars = new char[length];
        Arrays.fill(chars, 'a');
        return new String(chars);
    }

    private static MqttConnectMessage createConnectMessage(MqttVersion mqttVersion) {
        return createConnectMessage(mqttVersion,
                USER_NAME,
                PASSWORD,
                MqttProperties.NO_PROPERTIES,
                MqttProperties.NO_PROPERTIES);
    }

    private static MqttConnectMessage createConnectMessage(MqttVersion mqttVersion,
                                                           String username,
                                                           String password,
                                                           MqttProperties properties,
                                                           MqttProperties willProperties) {
        return MqttMessageBuilders.connect()
                .clientId(CLIENT_ID)
                .protocolVersion(mqttVersion)
                .username(username)
                .password(password.getBytes(CharsetUtil.UTF_8))
                .properties(properties)
                .willRetain(true)
                .willQoS(MqttQoS.AT_LEAST_ONCE)
                .willFlag(true)
                .willTopic(WILL_TOPIC)
                .willMessage(WILL_MESSAGE.getBytes(CharsetUtil.UTF_8))
                .willProperties(willProperties)
                .cleanSession(true)
                .keepAlive(KEEP_ALIVE_SECONDS)
                .build();
    }

    private static MqttConnAckMessage createConnAckMessage() {
        return createConnAckMessage(MqttProperties.NO_PROPERTIES);
    }

    private static MqttConnAckMessage createConnAckMessage(MqttProperties properties) {
        return MqttMessageBuilders.connAck()
                .returnCode(MqttConnectReturnCode.CONNECTION_ACCEPTED)
                .properties(properties)
                .sessionPresent(true)
                .build();
    }

    private static MqttPublishMessage createPublishMessage() {
        return createPublishMessage(MqttProperties.NO_PROPERTIES);
    }

    private static MqttPublishMessage createPublishMessage(MqttProperties properties) {
        MqttFixedHeader mqttFixedHeader =
                new MqttFixedHeader(MqttMessageType.PUBLISH, false, MqttQoS.AT_LEAST_ONCE, true, 0);
        MqttPublishVariableHeader mqttPublishVariableHeader = new MqttPublishVariableHeader("/abc",
                1234,
                properties);
        ByteBuf payload = ALLOCATOR.buffer();
        payload.writeBytes("whatever".getBytes(CharsetUtil.UTF_8));
        return new MqttPublishMessage(mqttFixedHeader, mqttPublishVariableHeader, payload);
    }

    private static MqttSubscribeMessage createSubscribeMessage() {
        MqttFixedHeader mqttFixedHeader =
                new MqttFixedHeader(MqttMessageType.SUBSCRIBE, false, MqttQoS.AT_LEAST_ONCE, false, 0);
        MqttMessageIdVariableHeader mqttMessageIdVariableHeader = MqttMessageIdVariableHeader.from(12345);

        List<MqttTopicSubscription> topicSubscriptions = new LinkedList<>();
        topicSubscriptions.add(new MqttTopicSubscription("/abc", MqttQoS.AT_LEAST_ONCE));
        topicSubscriptions.add(new MqttTopicSubscription("/def", MqttQoS.AT_LEAST_ONCE));
        topicSubscriptions.add(new MqttTopicSubscription("/xyz", MqttQoS.EXACTLY_ONCE));

        MqttSubscribePayload mqttSubscribePayload = new MqttSubscribePayload(topicSubscriptions);
        return new MqttSubscribeMessage(mqttFixedHeader, mqttMessageIdVariableHeader, mqttSubscribePayload);
    }

    private static MqttSubAckMessage createSubAckMessage() {
        return createSubAckMessage(new int[] {1, 2, 0});
    }

    private static MqttSubAckMessage createSubAckMessage(int[] reasonCodes) {
        MqttFixedHeader mqttFixedHeader =
                new MqttFixedHeader(MqttMessageType.SUBACK, false, MqttQoS.AT_MOST_ONCE, false, 0);
        MqttMessageIdVariableHeader mqttMessageIdVariableHeader = MqttMessageIdVariableHeader.from(12345);
        MqttSubAckPayload mqttSubAckPayload = new MqttSubAckPayload(reasonCodes);
        return new MqttSubAckMessage(mqttFixedHeader, mqttMessageIdVariableHeader, mqttSubAckPayload);
    }

    private static MqttUnsubscribeMessage createUnsubscribeMessage() {
        MqttFixedHeader mqttFixedHeader =
                new MqttFixedHeader(MqttMessageType.UNSUBSCRIBE, false, MqttQoS.AT_LEAST_ONCE, false, 0);
        MqttMessageIdVariableHeader mqttMessageIdVariableHeader = MqttMessageIdVariableHeader.from(12345);

        List<String> topics = new LinkedList<>();
        topics.add("/abc");
        topics.add("/def");
        topics.add("/xyz");

        MqttUnsubscribePayload mqttUnsubscribePayload = new MqttUnsubscribePayload(topics);
        return new MqttUnsubscribeMessage(mqttFixedHeader, mqttMessageIdVariableHeader, mqttUnsubscribePayload);
    }

    private MqttMessage createPubAckMessage(byte reasonCode, MqttProperties properties) {
        return MqttMessageBuilders.pubAck()
                .packetId((short) 1)
                .reasonCode(reasonCode)
                .properties(properties)
                .build();
    }

    // Helper methods to compare expected and actual
    // MQTT messages

    private static void validateFixedHeaders(MqttFixedHeader expected, MqttFixedHeader actual) {
        assertEquals(expected.messageType(), actual.messageType());
        assertEquals(expected.qosLevel(), actual.qosLevel());
    }

    private static void validateConnectVariableHeader(
            MqttConnectVariableHeader expected,
            MqttConnectVariableHeader actual) {
        assertEquals(expected.name(), actual.name());
        assertEquals(expected.keepAliveTimeSeconds(), actual.keepAliveTimeSeconds());
        assertEquals(expected.version(), actual.version());
        assertEquals(expected.version(), actual.version());
        validateProperties(expected.properties(), actual.properties());
        assertEquals(expected.willQos(), actual.willQos());

        assertEquals(expected.hasUserName(), actual.hasUserName());
        assertEquals(expected.hasPassword(), actual.hasPassword());
        assertEquals(expected.isCleanSession(), actual.isCleanSession());
        assertEquals(expected.isWillFlag(), actual.isWillFlag());
        assertEquals(expected.isWillRetain(), actual.isWillRetain());
    }

    private static void validateConnectPayload(MqttConnectPayload expected, MqttConnectPayload actual) {
        assertEquals(expected.clientIdentifier(), actual.clientIdentifier());
        assertEquals(expected.userName(), actual.userName());
        assertEquals(expected.password(), actual.password());
        assertArrayEquals(expected.passwordInBytes(), actual.passwordInBytes());
        assertEquals(expected.willMessage(), actual.willMessage());
        assertArrayEquals(expected.willMessageInBytes(), actual.willMessageInBytes());
        assertEquals(expected.willTopic(), actual.willTopic());
        validateProperties(expected.willProperties(), actual.willProperties());
    }

    private static void validateConnAckVariableHeader(
            MqttConnAckVariableHeader expected,
            MqttConnAckVariableHeader actual) {
        assertEquals(expected.connectReturnCode(), actual.connectReturnCode());
    }

    private static void validatePublishVariableHeader(
            MqttPublishVariableHeader expected,
            MqttPublishVariableHeader actual) {
        assertEquals(expected.topicName(), actual.topicName());
        assertEquals(expected.packetId(), actual.packetId());
        validateProperties(expected.properties(), actual.properties());
    }

    private static void validatePublishPayload(ByteBuf expected, ByteBuf actual) {
        assertEquals(0, expected.compareTo(actual));
    }

    private static void validateMessageIdVariableHeader(
            MqttMessageIdVariableHeader expected,
            MqttMessageIdVariableHeader actual) {
        assertEquals(expected.messageId(), actual.messageId());
    }

    private static void validateSubAckPayload(MqttSubAckPayload expected, MqttSubAckPayload actual) {
        assertArrayEquals(expected.reasonCodes().toArray(), actual.reasonCodes().toArray());
        assertArrayEquals(expected.grantedQoSLevels().toArray(), actual.grantedQoSLevels().toArray());
    }

   private static void validateDecoderExceptionTooLargeMessage(MqttMessage message) {
        assertNull(message.payload());
        assertTrue(message.decoderResult().isFailure());
        Throwable cause = message.decoderResult().cause();
        assertInstanceOf(TooLongFrameException.class, cause);
    }

    private static void validatePubReplyVariableHeader(
            MqttPubReplyMessageVariableHeader expected,
            MqttPubReplyMessageVariableHeader actual) {
        assertEquals(expected.messageId(), actual.messageId());
        assertEquals(expected.reasonCode(), actual.reasonCode());

        final MqttProperties expectedProps = expected.properties();
        final MqttProperties actualProps = actual.properties();
        validateProperties(expectedProps, actualProps);
    }

    private void validatePacketIdAndPropertiesVariableHeader(MqttMessageIdAndPropertiesVariableHeader expected,
                                                              MqttMessageIdAndPropertiesVariableHeader actual) {
        assertEquals(expected.messageId(), actual.messageId());
        final MqttProperties expectedProps = expected.properties();
        final MqttProperties actualProps = actual.properties();
        validateProperties(expectedProps, actualProps);
    }

    private void validateReasonCodeAndPropertiesVariableHeader(MqttReasonCodeAndPropertiesVariableHeader expected,
                                                             MqttReasonCodeAndPropertiesVariableHeader actual) {
        assertEquals(expected.reasonCode(), actual.reasonCode());
        final MqttProperties expectedProps = expected.properties();
        final MqttProperties actualProps = actual.properties();
        validateProperties(expectedProps, actualProps);
    }

    /**
     * Builds a minimal MQTT 3.1.1 CONNECT packet whose ClientId field contains the supplied
     * raw bytes (length prefix is computed automatically). Protocol = "MQTT", level = 4,
     * clean-session flag set, keepalive 60.
     */
    private static ByteBuf buildConnectWithClientIdBytes(byte[] clientIdBytes) {
        ByteBuf buf = Unpooled.buffer();
        // variable header (10 bytes) + ClientId field (2 + N bytes); test packets stay small,
        // so a single-byte Remaining Length is sufficient.
        int remainingLength = 10 + 2 + clientIdBytes.length;
        buf.writeByte(0x10); // CONNECT
        buf.writeByte(remainingLength);
        // Variable header
        buf.writeShort(4);
        buf.writeBytes(new byte[] {'M', 'Q', 'T', 'T'});
        buf.writeByte(0x04); // protocol level (MQTT 3.1.1)
        buf.writeByte(0x02); // clean session
        buf.writeShort(60);  // keep alive
        // Payload: ClientId
        buf.writeShort(clientIdBytes.length);
        buf.writeBytes(clientIdBytes);
        return buf;
    }

    private static MqttMessage decodeUtf8TestPacket(MqttDecoder decoder, ByteBuf in) {
        EmbeddedChannel channel = new EmbeddedChannel(decoder);
        try {
            channel.writeInbound(in);
            return channel.readInbound();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private static void assertMalformedUtf8(MqttMessage msg) {
        assertNotNull(msg);
        assertTrue(msg.decoderResult().isFailure(), "expected decoder failure but got: " + msg);
        assertInstanceOf(DecoderException.class, msg.decoderResult().cause());
    }

    @Test
    public void invalidTwoByteUtf8SequenceIsRejectedByDefault() {
        // 0xC3 must be followed by a 10xxxxxx continuation byte; 0x28 is not.
        ByteBuf packet = buildConnectWithClientIdBytes(new byte[] {(byte) 0xC3, 0x28});
        assertMalformedUtf8(decodeUtf8TestPacket(new MqttDecoder(), packet));
    }

    @Test
    public void truncatedMultibyteUtf8SequenceIsRejected() {
        // Lone 0xC3 with no continuation byte at all (string ends mid-sequence).
        ByteBuf packet = buildConnectWithClientIdBytes(new byte[] {(byte) 0xC3});
        assertMalformedUtf8(decodeUtf8TestPacket(new MqttDecoder(), packet));
    }

    @Test
    public void overlongNullUtf8EncodingIsRejected() {
        // 0xC0 0x80 is the (invalid) Modified-UTF-8 overlong encoding of U+0000.
        ByteBuf packet = buildConnectWithClientIdBytes(new byte[] {(byte) 0xC0, (byte) 0x80});
        assertMalformedUtf8(decodeUtf8TestPacket(new MqttDecoder(), packet));
    }

    @Test
    public void isolatedHighSurrogateUtf8IsRejected() {
        // 0xED 0xA0 0x80 = U+D800, an unpaired UTF-16 high surrogate; not valid UTF-8.
        ByteBuf packet = buildConnectWithClientIdBytes(new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80});
        assertMalformedUtf8(decodeUtf8TestPacket(new MqttDecoder(), packet));
    }

    @Test
    public void fiveByteOverlongUtf8SequenceIsRejected() {
        // 0xF8 starts a 5-byte sequence which is not allowed by RFC 3629.
        ByteBuf packet = buildConnectWithClientIdBytes(
                new byte[] {(byte) 0xF8, (byte) 0x88, (byte) 0x80, (byte) 0x80, (byte) 0x80});
        assertMalformedUtf8(decodeUtf8TestPacket(new MqttDecoder(), packet));
    }

    @Test
    public void embeddedNullCharacterInUtf8StringIsRejected() {
        // U+0000 must cause Malformed Packet.
        ByteBuf packet = buildConnectWithClientIdBytes(new byte[] {'a', 0x00, 'b'});
        assertMalformedUtf8(decodeUtf8TestPacket(new MqttDecoder(), packet));
    }

    @Test
    public void wellFormedMultibyteUtf8IsAccepted() {
        byte[] cid = {'h', 'e', 'l', 'l', 'o'};
        ByteBuf packet = buildConnectWithClientIdBytes(cid);
        MqttMessage msg = decodeUtf8TestPacket(new MqttDecoder(), packet);
        assertNotNull(msg);
        try {
            assertTrue(msg.decoderResult().isSuccess(),
                    "expected success but got: " + msg.decoderResult().cause());
            assertInstanceOf(MqttConnectMessage.class, msg);
            assertEquals("hello", ((MqttConnectMessage) msg).payload().clientIdentifier());
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    @Test
    public void emptyClientIdIsAcceptedUnderStrictUtf8() {
        ByteBuf packet = buildConnectWithClientIdBytes(new byte[0]);
        MqttMessage msg = decodeUtf8TestPacket(new MqttDecoder(), packet);
        assertNotNull(msg);
        try {
            assertTrue(msg.decoderResult().isSuccess());
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    @Test
    public void legacyModeAcceptsMalformedUtf8AsReplacementChar() {
        ByteBuf packet = buildConnectWithClientIdBytes(new byte[] {(byte) 0xC3, 0x28});
        MqttDecoder lenient = new MqttDecoder(8 * 1024 * 1024, 23, false);
        MqttMessage msg = decodeUtf8TestPacket(lenient, packet);
        assertNotNull(msg);
        try {
            assertTrue(msg.decoderResult().isSuccess(),
                    "lenient mode should accept malformed UTF-8");
            assertInstanceOf(MqttConnectMessage.class, msg);
            String cid = ((MqttConnectMessage) msg).payload().clientIdentifier();
            assertNotNull(cid);
            // java.lang.String inserts U+FFFD for malformed input. Exact length is JDK
            // implementation defined; just make sure decoding did not throw.
            assertTrue(cid.indexOf('\uFFFD') >= 0 || cid.length() > 0,
                    "expected replacement char or non-empty result");
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    @Test
    public void legacyModeAcceptsEmbeddedNullCharacter() {
        ByteBuf packet = buildConnectWithClientIdBytes(new byte[] {'a', 0x00, 'b'});
        MqttDecoder lenient = new MqttDecoder(8 * 1024 * 1024, 23, false);
        MqttMessage msg = decodeUtf8TestPacket(lenient, packet);
        assertNotNull(msg);
        try {
            assertTrue(msg.decoderResult().isSuccess());
            assertEquals("a\u0000b", ((MqttConnectMessage) msg).payload().clientIdentifier());
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    @ParameterizedTest
    @EnumSource(MqttVersion.class)
    public void encodeConnectMessageWithNulInClientIdIsRejected(MqttVersion version) {
        final MqttConnectMessage message = MqttMessageBuilders.connect()
                .clientId("client\u0000id")
                .protocolVersion(version)
                .cleanSession(true)
                .keepAlive(KEEP_ALIVE_SECONDS)
                .build();
        assertThrows(MqttIdentifierRejectedException.class, () -> MqttEncoder.doEncode(ctx, message));
    }

    @ParameterizedTest
    @EnumSource(MqttVersion.class)
    public void encodeConnectMessageWithNulInWillTopicIsRejected(MqttVersion version) {
        final MqttConnectMessage message = MqttMessageBuilders.connect()
                .clientId(CLIENT_ID)
                .protocolVersion(version)
                .willFlag(true)
                .willQoS(MqttQoS.AT_LEAST_ONCE)
                .willTopic("will\u0000topic")
                .willMessage(WILL_MESSAGE.getBytes(CharsetUtil.UTF_8))
                .cleanSession(true)
                .keepAlive(KEEP_ALIVE_SECONDS)
                .build();
        assertThrows(MqttIdentifierRejectedException.class, () -> MqttEncoder.doEncode(ctx, message));
    }

    @ParameterizedTest
    @EnumSource(MqttVersion.class)
    public void encodeConnectMessageWithNulInUserNameIsRejected(MqttVersion version) {
        final MqttConnectMessage message = MqttMessageBuilders.connect()
                .clientId(CLIENT_ID)
                .protocolVersion(version)
                .username("user\u0000name")
                .password(PASSWORD_BYTES)
                .cleanSession(true)
                .keepAlive(KEEP_ALIVE_SECONDS)
                .build();
        assertThrows(MqttIdentifierRejectedException.class, () -> MqttEncoder.doEncode(ctx, message));
    }

    @Test
    public void encodePublishMessageWithNulInTopicIsRejected() {
        MqttFixedHeader fixedHeader =
                new MqttFixedHeader(MqttMessageType.PUBLISH, false, MqttQoS.AT_LEAST_ONCE, false, 0);
        MqttPublishVariableHeader variableHeader = new MqttPublishVariableHeader("home/\u0000/sensor", 1);
        ByteBuf payload = ALLOCATOR.buffer();
        payload.writeBytes("data".getBytes(CharsetUtil.UTF_8));
        MqttPublishMessage message = new MqttPublishMessage(fixedHeader, variableHeader, payload);
        try {
            assertThrows(MqttIdentifierRejectedException.class, () -> MqttEncoder.doEncode(ctx, message));
        } finally {
            payload.release();
        }
    }
    /**
     * Builds a minimal MQTT 3.1.1 CONNECT packet with the Will Flag set and the supplied Will Topic.
     * Will QoS is 0, clean-session flag set, keepalive 60. Test packets stay small, so a single-byte
     * Remaining Length is sufficient.
     */
    private static ByteBuf buildConnectWithWillTopic(String willTopic) {
        final byte[] clientIdBytes = CLIENT_ID.getBytes(CharsetUtil.UTF_8);
        final byte[] willTopicBytes = willTopic.getBytes(CharsetUtil.UTF_8);
        final byte[] willMessageBytes = WILL_MESSAGE.getBytes(CharsetUtil.UTF_8);
        ByteBuf buf = Unpooled.buffer();
        buf.writeByte(0x10); // CONNECT
        buf.writeByte(10 + 2 + clientIdBytes.length + 2 + willTopicBytes.length + 2 + willMessageBytes.length);
        // Variable header
        buf.writeShort(4);
        buf.writeBytes(new byte[] {'M', 'Q', 'T', 'T'});
        buf.writeByte(0x04); // protocol level (MQTT 3.1.1)
        buf.writeByte(0x06); // clean session + will flag, will QoS 0
        buf.writeShort(60);  // keep alive
        // Payload: ClientId, Will Topic, Will Message
        buf.writeShort(clientIdBytes.length);
        buf.writeBytes(clientIdBytes);
        buf.writeShort(willTopicBytes.length);
        buf.writeBytes(willTopicBytes);
        buf.writeShort(willMessageBytes.length);
        buf.writeBytes(willMessageBytes);
        return buf;
    }

    @ParameterizedTest
    @ValueSource(strings = {"#", "+", "sport/tennis/#", "sport/+/player1"})
    public void decodeConnectMessageWithWildcardInWillTopicIsRejected(String willTopic) {
        MqttMessage msg = decodeUtf8TestPacket(new MqttDecoder(), buildConnectWithWillTopic(willTopic));
        assertNotNull(msg);
        try {
            assertTrue(msg.decoderResult().isFailure(), "expected decoder failure but got: " + msg);
            assertInstanceOf(DecoderException.class, msg.decoderResult().cause());
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    @Test
    public void lenientDecoderRejectsWildcardInWillTopic() {
        MqttDecoder lenient = new MqttDecoder(8 * 1024 * 1024, 23, false);
        MqttMessage msg = decodeUtf8TestPacket(lenient, buildConnectWithWillTopic("#"));
        assertNotNull(msg);
        try {
            assertTrue(msg.decoderResult().isFailure(), "expected decoder failure but got: " + msg);
            assertInstanceOf(DecoderException.class, msg.decoderResult().cause());
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }

    @Test
    public void decodeConnectMessageWithWillTopicIsAccepted() {
        MqttMessage msg = decodeUtf8TestPacket(new MqttDecoder(), buildConnectWithWillTopic(WILL_TOPIC));
        assertNotNull(msg);
        try {
            assertTrue(msg.decoderResult().isSuccess(),
                    "expected success but got: " + msg.decoderResult().cause());
            assertInstanceOf(MqttConnectMessage.class, msg);
            assertEquals(WILL_TOPIC, ((MqttConnectMessage) msg).payload().willTopic());
        } finally {
            ReferenceCountUtil.release(msg);
        }
    }
    @Test
    public void testMqtt5MessagesRegardlessOfHowInputIsFragmented() {
        byte[] wire = encodeMqtt5(mqtt5Session());

        for (Fragmentation fragmentation : Fragmentations.of(wire)) {
            EmbeddedChannel decoderChannel = new EmbeddedChannel(new MqttDecoder());
            for (byte[] chunk : fragmentation.chunks()) {
                decoderChannel.writeInbound(Unpooled.wrappedBuffer(chunk));
            }
            List<MqttMessage> decoded = new ArrayList<>();
            MqttMessage message;
            while ((message = decoderChannel.readInbound()) != null) {
                assertTrue(message.decoderResult().isSuccess(), fragmentation + ": " + message.decoderResult());
                decoded.add(message);
            }
            assertFalse(decoderChannel.finish());
            assertEquals(6, decoded.size(), fragmentation.toString());
            // Encoding the decoded messages must reproduce the input exactly, so no field was lost or changed.
            assertArrayEquals(wire, encodeMqtt5(decoded), fragmentation.toString());
        }
    }

    @Test
    public void testTooLargeMessageIsRejectedRegardlessOfHowInputIsFragmented() {
        MqttMessage publish = MqttMessageBuilders.publish()
                .topicName("too/large")
                .qos(AT_LEAST_ONCE)
                .messageId(1)
                .payload(Unpooled.wrappedBuffer(new byte[300]))
                .build();
        int connectLength = encodeMqtt5(Collections.singletonList(connectMessage())).length;
        byte[] wire = encodeMqtt5(Arrays.asList(connectMessage(), publish));

        // The message must be rejected once its fixed header says it is too large, without waiting for the rest
        // of it: here only the fixed header (3 bytes) and one more byte of the PUBLISH have arrived.
        EmbeddedChannel earlyChannel = new EmbeddedChannel(new MqttDecoder(256));
        earlyChannel.writeInbound(Unpooled.wrappedBuffer(wire, 0, connectLength + 4));
        ReferenceCountUtil.release(earlyChannel.readInbound());
        MqttMessage rejected = earlyChannel.readInbound();
        assertNotNull(rejected);
        assertInstanceOf(TooLongFrameException.class, rejected.decoderResult().cause());
        assertFalse(earlyChannel.finish());

        for (Fragmentation fragmentation : Fragmentations.of(wire)) {
            EmbeddedChannel decoderChannel = new EmbeddedChannel(new MqttDecoder(256));
            for (byte[] chunk : fragmentation.chunks()) {
                decoderChannel.writeInbound(Unpooled.wrappedBuffer(chunk));
            }
            MqttMessage connect = decoderChannel.readInbound();
            assertTrue(connect.decoderResult().isSuccess(), fragmentation.toString());
            MqttMessage tooLarge = decoderChannel.readInbound();
            assertNotNull(tooLarge, fragmentation.toString());
            assertInstanceOf(TooLongFrameException.class, tooLarge.decoderResult().cause(), fragmentation.toString());
            ReferenceCountUtil.release(tooLarge);
            assertNull(decoderChannel.readInbound(), fragmentation.toString());
            assertFalse(decoderChannel.finish());
        }
    }

    private static List<MqttMessage> mqtt5Session() {
        MqttProperties publishProperties = new MqttProperties();
        publishProperties.add(new MqttProperties.IntegerProperty(MqttProperties.TOPIC_ALIAS, 3));
        publishProperties.add(new MqttProperties.StringProperty(CONTENT_TYPE, "text/plain"));
        publishProperties.add(new MqttProperties.UserProperty("key", "value"));
        MqttProperties pubAckProperties = new MqttProperties();
        pubAckProperties.add(new MqttProperties.StringProperty(MqttProperties.REASON_STRING, "no subscribers"));
        byte[] payload = new byte[200];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) i;
        }
        return Arrays.asList(
                connectMessage(),
                MqttMessageBuilders.publish()
                        .topicName("sensors/temperature")
                        .qos(AT_LEAST_ONCE)
                        .messageId(7)
                        .properties(publishProperties)
                        // Long enough that the remaining length takes two bytes.
                        .payload(Unpooled.wrappedBuffer(payload))
                        .build(),
                MqttMessageBuilders.pubAck()
                        .packetId(7)
                        .reasonCode((byte) 0x10)
                        .properties(pubAckProperties)
                        .build(),
                MqttMessageBuilders.subscribe()
                        .messageId(8)
                        .addSubscription(AT_LEAST_ONCE, "sensors/#")
                        .build(),
                new MqttMessage(new MqttFixedHeader(MqttMessageType.PINGREQ, false, MqttQoS.AT_MOST_ONCE, false, 0)),
                MqttMessageBuilders.disconnect()
                        .reasonCode((byte) 0x04)
                        .build());
    }

    private static MqttMessage connectMessage() {
        MqttProperties connectProperties = new MqttProperties();
        connectProperties.add(new MqttProperties.IntegerProperty(SESSION_EXPIRY_INTERVAL, 3600));
        connectProperties.add(new MqttProperties.IntegerProperty(MqttProperties.RECEIVE_MAXIMUM, 20));
        connectProperties.add(new MqttProperties.UserProperty("client", "fragmentation-test"));
        return MqttMessageBuilders.connect()
                .protocolVersion(MqttVersion.MQTT_5)
                .clientId("fragmented-client")
                .cleanSession(true)
                .keepAlive(30)
                .properties(connectProperties)
                .build();
    }

    private static byte[] encodeMqtt5(List<MqttMessage> messages) {
        EmbeddedChannel encoderChannel = new EmbeddedChannel(MqttEncoder.INSTANCE);
        encoderChannel.attr(MqttCodecUtil.MQTT_VERSION_KEY).set(MqttVersion.MQTT_5);
        for (MqttMessage message : messages) {
            assertTrue(encoderChannel.writeOutbound(message));
        }
        CompositeByteBuf encoded = Unpooled.compositeBuffer();
        try {
            ByteBuf buf;
            while ((buf = encoderChannel.readOutbound()) != null) {
                encoded.addComponent(true, buf);
            }
            assertFalse(encoderChannel.finish());
            return ByteBufUtil.getBytes(encoded);
        } finally {
            encoded.release();
        }
    }
}
