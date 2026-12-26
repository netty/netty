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

import java.nio.ByteOrder;

/**
 * Helpers for the {@code struct io_uring_recvmsg_out} that the kernel writes at the start of each buffer that it
 * selects for a multishot {@code IORING_OP_RECVMSG}. The buffer looks like this:
 * <pre>
 * | struct io_uring_recvmsg_out | name (msg_namelen) | control (msg_controllen) | payload |
 * </pre>
 * The size of the name and control areas is what we passed in the {@code msghdr} when we submitted the request, not
 * what the kernel wrote into them.
 */
final class RecvmsgOut {

    // struct io_uring_recvmsg_out { __u32 namelen; __u32 controllen; __u32 payloadlen; __u32 flags; }
    static final int SIZE = 16;
    private static final int OFFSETOF_NAMELEN = 0;
    private static final int OFFSETOF_CONTROLLEN = 4;
    private static final int OFFSETOF_PAYLOADLEN = 8;
    private static final int OFFSETOF_FLAGS = 12;

    private static final boolean LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    private RecvmsgOut() { }

    /**
     * The length of the name the kernel returned, which may be larger than the name area if the name was truncated.
     */
    static long nameLength(ByteBuf buffer) {
        return getUnsignedInt(buffer, OFFSETOF_NAMELEN);
    }

    /**
     * The length of the control messages the kernel returned.
     */
    static long controlLength(ByteBuf buffer) {
        return getUnsignedInt(buffer, OFFSETOF_CONTROLLEN);
    }

    /**
     * The length of the payload the kernel copied into the buffer.
     */
    static long payloadLength(ByteBuf buffer) {
        return getUnsignedInt(buffer, OFFSETOF_PAYLOADLEN);
    }

    /**
     * The {@code msg_flags} of the message, for example {@code MSG_TRUNC} if the payload did not fit.
     */
    static int flags(ByteBuf buffer) {
        return (int) getUnsignedInt(buffer, OFFSETOF_FLAGS);
    }

    /**
     * Returns the offset of the payload in the buffer.
     */
    static int payloadOffset(int nameAreaLength, int controlAreaLength) {
        return SIZE + nameAreaLength + controlAreaLength;
    }

    /**
     * Returns the length of the payload that we can use, or {@code -1} if the buffer is malformed.
     * <p>
     * Pure function of primitives so it can be unit tested in isolation.
     *
     * @param bufferLength      the number of bytes the kernel wrote into the buffer, as returned in the completion.
     * @param nameAreaLength    the length of the name area, as passed in the {@code msghdr}.
     * @param controlAreaLength the length of the control area, as passed in the {@code msghdr}.
     * @param payloadLength     the payload length the kernel returned in {@code struct io_uring_recvmsg_out}.
     */
    static int usablePayloadLength(int bufferLength, int nameAreaLength, int controlAreaLength,
                                   long payloadLength) {
        long offset = (long) SIZE + nameAreaLength + controlAreaLength;
        if (nameAreaLength < 0 || controlAreaLength < 0 || bufferLength < offset || payloadLength < 0) {
            return -1;
        }
        // Never use more than what is actually in the buffer.
        return (int) Math.min(bufferLength - offset, payloadLength);
    }

    private static long getUnsignedInt(ByteBuf buffer, int offset) {
        int index = buffer.readerIndex() + offset;
        return (LITTLE_ENDIAN ? buffer.getIntLE(index) : buffer.getInt(index)) & 0xFFFFFFFFL;
    }
}
