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
package io.netty.channel.uring;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

import java.nio.ByteOrder;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tests for {@link RecvmsgOut}. This test never touches the {@link Native} class, so it runs without the io_uring
 * native library.
 */
// The module is compiled with release 9 (see the module's pom.xml), so it can't be loaded on a Java 8 runtime.
@EnabledForJreRange(min = JRE.JAVA_9)
public class RecvmsgOutTest {

    // sizeof(struct sockaddr_in6) and CMSG_SPACE(sizeof(int)) on 64-bit Linux.
    private static final int NAME_AREA = 28;
    private static final int CONTROL_AREA = 24;
    private static final int HEADER = RecvmsgOut.SIZE + NAME_AREA + CONTROL_AREA;

    @Test
    public void testPayloadOffset() {
        assertEquals(HEADER, RecvmsgOut.payloadOffset(NAME_AREA, CONTROL_AREA));
    }

    @Test
    public void testUsablePayloadLength() {
        assertEquals(100, RecvmsgOut.usablePayloadLength(HEADER + 100, NAME_AREA, CONTROL_AREA, 100));
        // A zero-sized datagram.
        assertEquals(0, RecvmsgOut.usablePayloadLength(HEADER, NAME_AREA, CONTROL_AREA, 0));
        // Never more than what is actually in the buffer, whatever the kernel claims.
        assertEquals(100, RecvmsgOut.usablePayloadLength(HEADER + 100, NAME_AREA, CONTROL_AREA, 0xFFFFFFFFL));
        // Less payload than the buffer holds.
        assertEquals(10, RecvmsgOut.usablePayloadLength(HEADER + 100, NAME_AREA, CONTROL_AREA, 10));
    }

    @Test
    public void testMalformedBuffer() {
        // The buffer is too small for the header, name and control areas.
        assertEquals(-1, RecvmsgOut.usablePayloadLength(HEADER - 1, NAME_AREA, CONTROL_AREA, 0));
        assertEquals(-1, RecvmsgOut.usablePayloadLength(0, NAME_AREA, CONTROL_AREA, 0));
        assertEquals(-1, RecvmsgOut.usablePayloadLength(-1, NAME_AREA, CONTROL_AREA, 0));
        assertEquals(-1, RecvmsgOut.usablePayloadLength(HEADER, NAME_AREA, CONTROL_AREA, -1));
        assertEquals(-1, RecvmsgOut.usablePayloadLength(HEADER, -1, CONTROL_AREA, 0));
        assertEquals(-1, RecvmsgOut.usablePayloadLength(HEADER, NAME_AREA, -1, 0));
        // Areas so large that the offset overflows an int must not be accepted.
        assertEquals(-1, RecvmsgOut.usablePayloadLength(Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, 0));
    }

    @Test
    public void testReadHeader() {
        ByteBuf buffer = Unpooled.buffer(HEADER);
        try {
            // Skip a few bytes, so we also test that we read relative to the reader index.
            buffer.writeZero(3).readerIndex(3);
            boolean littleEndian = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
            for (long value : new long[] { 28, 20, 0xFFFFFFFFL, 0x20 }) {
                if (littleEndian) {
                    buffer.writeIntLE((int) value);
                } else {
                    buffer.writeInt((int) value);
                }
            }
            assertEquals(28, RecvmsgOut.nameLength(buffer));
            assertEquals(20, RecvmsgOut.controlLength(buffer));
            // An unsigned value, so it must not become negative.
            assertEquals(0xFFFFFFFFL, RecvmsgOut.payloadLength(buffer));
            assertEquals(0x20, RecvmsgOut.flags(buffer));
        } finally {
            buffer.release();
        }
    }
}
