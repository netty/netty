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

import io.netty.channel.unix.Buffer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests for {@link CmsgHdr#readUdpGroSegmentSize(ByteBuffer, int, long)} with control messages as the kernel writes
 * them, including malformed ones.
 */
public class IoUringUdpGroCmsgTest {

    private ByteBuffer cmsg;
    private int dataOffset;

    @BeforeAll
    public static void loadJNI() {
        assumeTrue(IoUring.isAvailable());
    }

    @BeforeEach
    public void setUp() {
        cmsg = Buffer.allocateDirectWithNativeOrder(Native.CMSG_SPACE_FOR_FD);
        long address = Buffer.memoryAddress(cmsg);
        dataOffset = (int) (Native.cmsghdrData(address) - address);
    }

    private void writeCmsg(long cmsgLen, int level, int type, int data) {
        if (Native.SIZEOF_SIZE_T == 4) {
            cmsg.putInt(Native.CMSG_OFFSETOF_CMSG_LEN, (int) cmsgLen);
        } else {
            cmsg.putLong(Native.CMSG_OFFSETOF_CMSG_LEN, cmsgLen);
        }
        cmsg.putInt(Native.CMSG_OFFSETOF_CMSG_LEVEL, level);
        cmsg.putInt(Native.CMSG_OFFSETOF_CMSG_TYPE, type);
        cmsg.putInt(dataOffset, data);
    }

    @Test
    public void testValidCmsg() {
        writeCmsg(Native.CMSG_LEN_FOR_FD, Native.SOL_UDP, Native.UDP_GRO, 1472);
        assertEquals(1472, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Native.CMSG_LEN_FOR_FD));
        // The kernel reports the aligned length if there is more than one control message.
        assertEquals(1472, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Native.CMSG_SPACE_FOR_FD));
    }

    @Test
    public void testNoCmsg() {
        writeCmsg(Native.CMSG_LEN_FOR_FD, Native.SOL_UDP, Native.UDP_GRO, 1472);
        // The kernel did not return any control message, so whatever is in the buffer must be ignored.
        assertEquals(0, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, 0));
        assertEquals(0, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Native.CMSG_LEN_FOR_FD - 1));
    }

    @Test
    public void testOtherCmsg() {
        writeCmsg(Native.CMSG_LEN_FOR_FD, Native.SOL_SOCKET, Native.UDP_GRO, 1472);
        assertEquals(0, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Native.CMSG_LEN_FOR_FD));
        writeCmsg(Native.CMSG_LEN_FOR_FD, Native.SOL_UDP, Native.UDP_SEGMENT, 1472);
        assertEquals(0, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Native.CMSG_LEN_FOR_FD));
    }

    @Test
    public void testMalformedCmsgLen() {
        // cmsg_len is too small for the data.
        writeCmsg(Native.CMSG_LEN_FOR_FD - 1, Native.SOL_UDP, Native.UDP_GRO, 1472);
        assertEquals(0, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Native.CMSG_LEN_FOR_FD));
        // cmsg_len is larger than what the kernel told us it wrote.
        writeCmsg(Native.CMSG_LEN_FOR_FD + 1, Native.SOL_UDP, Native.UDP_GRO, 1472);
        assertEquals(0, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Native.CMSG_LEN_FOR_FD));
        // cmsg_len is huge.
        writeCmsg(Long.MAX_VALUE, Native.SOL_UDP, Native.UDP_GRO, 1472);
        assertEquals(0, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Native.CMSG_LEN_FOR_FD));
    }

    @Test
    public void testControlLengthLargerThanBuffer() {
        // We must never read beyond our buffer, whatever msg_controllen says.
        writeCmsg(Native.CMSG_SPACE_FOR_FD + 8, Native.SOL_UDP, Native.UDP_GRO, 1472);
        assertEquals(0, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Long.MAX_VALUE));
        writeCmsg(Native.CMSG_LEN_FOR_FD, Native.SOL_UDP, Native.UDP_GRO, 1472);
        assertEquals(1472, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Long.MAX_VALUE));
    }

    @Test
    public void testInvalidSegmentSize() {
        writeCmsg(Native.CMSG_LEN_FOR_FD, Native.SOL_UDP, Native.UDP_GRO, 0);
        assertEquals(0, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Native.CMSG_LEN_FOR_FD));
        writeCmsg(Native.CMSG_LEN_FOR_FD, Native.SOL_UDP, Native.UDP_GRO, -1);
        assertEquals(0, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Native.CMSG_LEN_FOR_FD));
        writeCmsg(Native.CMSG_LEN_FOR_FD, Native.SOL_UDP, Native.UDP_GRO, 0x10000);
        assertEquals(0, CmsgHdr.readUdpGroSegmentSize(cmsg, dataOffset, Native.CMSG_LEN_FOR_FD));
    }
}
