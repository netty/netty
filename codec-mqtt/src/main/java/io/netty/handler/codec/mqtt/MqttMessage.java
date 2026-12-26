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

import io.netty.handler.codec.DecoderResult;
import io.netty.util.internal.ObjectUtil;
import io.netty.util.internal.StringUtil;

/**
 * Base class for all MQTT message types.
 */
public class MqttMessage {

    // Bit layout of fixedHeaderFlags (8 bits):
    // bits 7..4: MqttMessageType.value() (1..15; 0 means no fixed header / null)
    // bit  3:    isDup (0x08)
    // bits 2..1: MqttQoS.ordinal() (0..3 -> 0x06)
    // bit  0:    isRetain (0x01)
    private final byte fixedHeaderFlags;
    private final int remainingLength;
    private MqttFixedHeader mqttFixedHeader;
    private final Object variableHeader;
    private final Object payload;
    private final DecoderResult decoderResult;

    // Constants for fixed-header only message types with all flags set to 0 (see
    // https://docs.oasis-open.org/mqtt/mqtt/v3.1.1/os/mqtt-v3.1.1-os.html#_Table_2.2_-)
    public static final MqttMessage PINGREQ = new MqttMessage(new MqttFixedHeader(MqttMessageType.PINGREQ, false,
            MqttQoS.AT_MOST_ONCE, false, 0));

    public static final MqttMessage PINGRESP = new MqttMessage(new MqttFixedHeader(MqttMessageType.PINGRESP, false,
            MqttQoS.AT_MOST_ONCE, false, 0));

    public static final MqttMessage DISCONNECT = new MqttMessage(new MqttFixedHeader(MqttMessageType.DISCONNECT, false,
            MqttQoS.AT_MOST_ONCE, false, 0));

    public MqttMessage(MqttFixedHeader mqttFixedHeader) {
        this(mqttFixedHeader, null, null);
    }

    public MqttMessage(MqttFixedHeader mqttFixedHeader, Object variableHeader) {
        this(mqttFixedHeader, variableHeader, null);
    }

    public MqttMessage(MqttFixedHeader mqttFixedHeader, Object variableHeader, Object payload) {
        this(mqttFixedHeader, variableHeader, payload, DecoderResult.SUCCESS);
    }

    public MqttMessage(
            MqttFixedHeader mqttFixedHeader,
            Object variableHeader,
            Object payload,
            DecoderResult decoderResult) {
        if (mqttFixedHeader != null) {
            this.fixedHeaderFlags = packFixedHeaderFlags(
                    mqttFixedHeader.messageType(),
                    mqttFixedHeader.isDup(),
                    mqttFixedHeader.qosLevel(),
                    mqttFixedHeader.isRetain());
            this.remainingLength = mqttFixedHeader.remainingLength();
        } else {
            this.fixedHeaderFlags = 0;
            this.remainingLength = 0;
        }
        this.mqttFixedHeader = mqttFixedHeader;
        this.variableHeader = variableHeader;
        this.payload = payload;
        this.decoderResult = decoderResult;
    }

    public MqttMessage(
            MqttMessageType messageType,
            boolean isDup,
            MqttQoS qosLevel,
            boolean isRetain,
            int remainingLength) {
        this(messageType, isDup, qosLevel, isRetain, remainingLength, null, null, DecoderResult.SUCCESS);
    }

    public MqttMessage(
            MqttMessageType messageType,
            boolean isDup,
            MqttQoS qosLevel,
            boolean isRetain,
            int remainingLength,
            Object variableHeader) {
        this(messageType, isDup, qosLevel, isRetain, remainingLength, variableHeader, null, DecoderResult.SUCCESS);
    }

    public MqttMessage(
            MqttMessageType messageType,
            boolean isDup,
            MqttQoS qosLevel,
            boolean isRetain,
            int remainingLength,
            Object variableHeader,
            Object payload) {
        this(messageType, isDup, qosLevel, isRetain, remainingLength, variableHeader, payload, DecoderResult.SUCCESS);
    }

    public MqttMessage(
            MqttMessageType messageType,
            boolean isDup,
            MqttQoS qosLevel,
            boolean isRetain,
            int remainingLength,
            Object variableHeader,
            Object payload,
            DecoderResult decoderResult) {
        this.fixedHeaderFlags = packFixedHeaderFlags(messageType, isDup, qosLevel, isRetain);
        this.remainingLength = remainingLength;
        this.variableHeader = variableHeader;
        this.payload = payload;
        this.decoderResult = decoderResult;
    }

    MqttMessage(
            byte fixedHeaderFlags,
            int remainingLength,
            MqttFixedHeader mqttFixedHeader,
            Object variableHeader,
            Object payload) {
        this.fixedHeaderFlags = fixedHeaderFlags;
        this.remainingLength = remainingLength;
        this.mqttFixedHeader = mqttFixedHeader;
        this.variableHeader = variableHeader;
        this.payload = payload;
        this.decoderResult = DecoderResult.SUCCESS;
    }

    private static byte packFixedHeaderFlags(
            MqttMessageType messageType, boolean isDup, MqttQoS qosLevel, boolean isRetain) {
        ObjectUtil.checkNotNull(messageType, "messageType");
        ObjectUtil.checkNotNull(qosLevel, "qosLevel");
        int flags = messageType.value() << 4;
        if (isDup) {
            flags |= 0x08;
        }
        flags |= qosLevel.ordinal() << 1;
        if (isRetain) {
            flags |= 0x01;
        }
        return (byte) flags;
    }

    byte fixedHeaderFlags() {
        return fixedHeaderFlags;
    }

    MqttFixedHeader cachedFixedHeader() {
        return mqttFixedHeader;
    }

    /**
     * Returns the {@link MqttMessageType} from the fixed header, or {@code null} if this message has no fixed header.
     */
    public MqttMessageType messageType() {
        if (fixedHeaderFlags == 0) {
            MqttFixedHeader fh = fixedHeader();
            return fh != null ? fh.messageType() : null;
        }
        return MqttMessageType.valueOf((fixedHeaderFlags & 0xFF) >>> 4);
    }

    /**
     * Returns {@code true} if the DUP flag is set in the fixed header.
     */
    public boolean isDup() {
        if (fixedHeaderFlags == 0) {
            MqttFixedHeader fh = fixedHeader();
            return fh != null && fh.isDup();
        }
        return (fixedHeaderFlags & 0x08) != 0;
    }

    /**
     * Returns the {@link MqttQoS} level from the fixed header, or {@code null} if this message has no fixed header.
     */
    public MqttQoS qosLevel() {
        if (fixedHeaderFlags == 0) {
            MqttFixedHeader fh = fixedHeader();
            return fh != null ? fh.qosLevel() : null;
        }
        return MqttQoS.fromOrdinal((fixedHeaderFlags & 0x06) >>> 1);
    }

    /**
     * Returns {@code true} if the RETAIN flag is set in the fixed header.
     */
    public boolean isRetain() {
        if (fixedHeaderFlags == 0) {
            MqttFixedHeader fh = fixedHeader();
            return fh != null && fh.isRetain();
        }
        return (fixedHeaderFlags & 0x01) != 0;
    }

    /**
     * Returns the remaining length from the fixed header, or {@code 0} if this message has no fixed header.
     */
    public int remainingLength() {
        if (fixedHeaderFlags == 0) {
            MqttFixedHeader fh = fixedHeader();
            return fh != null ? fh.remainingLength() : 0;
        }
        return remainingLength;
    }

    int fixedHeaderByte1() {
        int flags = fixedHeaderFlags & 0xFF;
        if (flags != 0) {
            // MqttQoS.FAILURE has ordinal 3 (bits 0x06), while its wire value is 0x80 (low 8 bits of 0x80 << 1 is 0).
            if ((flags & 0x06) == 0x06) {
                return flags & ~0x06;
            }
            return flags;
        }
        MqttFixedHeader fh = fixedHeader();
        int ret = fh.messageType().value() << 4;
        if (fh.isDup()) {
            ret |= 0x08;
        }
        ret |= fh.qosLevel().value() << 1;
        if (fh.isRetain()) {
            ret |= 0x01;
        }
        return ret & 0xFF;
    }

    /**
     * Returns the {@link MqttFixedHeader} for this message, or {@code null} if this message has no fixed header.
     * <p>
     * When this message was constructed without an explicit {@link MqttFixedHeader} instance, calling this method
     * lazily allocates and caches an {@link MqttFixedHeader}. Prefer the direct accessors ({@link #messageType()},
     * {@link #isDup()}, {@link #qosLevel()}, {@link #isRetain()}, {@link #remainingLength()}) on hot paths to avoid
     * allocating an {@link MqttFixedHeader}.
     */
    public MqttFixedHeader fixedHeader() {
        MqttFixedHeader fixedHeader = this.mqttFixedHeader;
        if (fixedHeader == null && fixedHeaderFlags != 0) {
            fixedHeader = new MqttFixedHeader(
                    MqttMessageType.valueOf((fixedHeaderFlags & 0xFF) >>> 4),
                    (fixedHeaderFlags & 0x08) != 0,
                    MqttQoS.fromOrdinal((fixedHeaderFlags & 0x06) >>> 1),
                    (fixedHeaderFlags & 0x01) != 0,
                    remainingLength);
            this.mqttFixedHeader = fixedHeader;
        }
        return fixedHeader;
    }

    public Object variableHeader() {
        return variableHeader;
    }

    public Object payload() {
        return payload;
    }

    public DecoderResult decoderResult() {
        return decoderResult;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(StringUtil.simpleClassName(this))
            .append('[')
            .append("fixedHeader=");
        MqttFixedHeader fixedHeader = this.mqttFixedHeader;
        if (fixedHeader != null) {
            sb.append(fixedHeader);
        } else if (fixedHeaderFlags != 0) {
            sb.append("MqttFixedHeader[")
                .append("messageType=").append(MqttMessageType.valueOf((fixedHeaderFlags & 0xFF) >>> 4))
                .append(", isDup=").append((fixedHeaderFlags & 0x08) != 0)
                .append(", qosLevel=").append(MqttQoS.fromOrdinal((fixedHeaderFlags & 0x06) >>> 1))
                .append(", isRetain=").append((fixedHeaderFlags & 0x01) != 0)
                .append(", remainingLength=").append(remainingLength)
                .append(']');
        } else {
            fixedHeader = fixedHeader();
            if (fixedHeader != null) {
                sb.append(fixedHeader);
            }
        }
        return sb
            .append(", variableHeader=").append(variableHeader() != null ? variableHeader.toString() : "")
            .append(", payload=").append(payload() != null ? payload.toString() : "")
            .append(']')
            .toString();
    }
}
