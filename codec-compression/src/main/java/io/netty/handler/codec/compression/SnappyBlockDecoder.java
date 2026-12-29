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
package io.netty.handler.codec.compression;

import io.netty.buffer.ByteBuf;

/**
 * Decodes the interior of a contiguous block. Stops at an element boundary so the
 * streaming decoder can handle the tail, partial input and uncommon tag formats.
 * <p>
 * The low two bits of a Snappy tag select a literal (00) or a copy from previously
 * decoded output (01, 10, 11). We call the three copy forms COPY_1, COPY_2 and COPY_4
 * after the number of bytes following the tag that encode the backward offset.
 * COPY_1 also stores the high three offset bits in the tag itself.
 * See <a href="https://github.com/google/snappy/blob/main/format_description.txt">Snappy format, section 2.2</a>.
 */
final class SnappyBlockDecoder {
    // A one-byte tag, up to seven literal bytes, then a four-byte tag load.
    private static final int MIN_INPUT = 1 + 7 + 4;
    // Snappy has reserved the declared output length. Allow a full eight-byte store
    // even after a seven-byte literal. Only the actual lengths advance the output cursor.
    private static final int MIN_OUTPUT = 7 + 8;

    // Index by the unsigned tag byte. Mask the little-endian bytes following the tag
    // with the upper 16 bits of the entry, then add the offset bits from the entry.
    //
    //          bits 31..16 (trailer mask)   bits 10..8 (offset)   bits 7..0 (length)
    // COPY_1           0x00ff                  tag bits 7..5         4 + tag bits 4..2
    // COPY_2           0xffff                       0                1 + tag bits 7..2
    //
    // For example, COPY_1 with tag 0x3d and trailer 0x2c copies 11 bytes
    // from offset 0x100 + 0x2c. COPY_4 has a zero entry so the offset check
    // leaves the tag for the streaming decoder, which reads all four offset bytes.
    private static final int[] COPY = new int[256];

    static {
        for (int tag = 0; tag < COPY.length; tag++) {
            if ((tag & 3) == 1) {
                COPY[tag] = 0xff0000 | (tag & 0xe0) << 3 | (4 + (tag >> 2 & 7));
            } else if ((tag & 3) == 2) {
                COPY[tag] = 0xffff0000 | (1 + (tag >> 2));
            }
        }
    }

    private SnappyBlockDecoder() { }

    static boolean canDecode(ByteBuf in, ByteBuf out, int length) {
        int remaining = in.readableBytes();
        // Leave incompressible blocks (typically one large literal) to the streaming decoder.
        return remaining >= MIN_INPUT && remaining < length && length >= MIN_OUTPUT &&
                in != out && !out.isReadOnly() && in.isContiguous() && out.isContiguous();
    }

    static int decode(ByteBuf in, ByteBuf out, int length) {
        int ip = in.readerIndex();
        int base = out.writerIndex();
        int op = base;
        int end = in.writerIndex();
        while (ip <= end - MIN_INPUT && op - base <= length - MIN_OUTPUT) {
            long indices = decodeShortLiteralsAndCopies(in, ip, out, op, end, length);
            ip = (int) (indices >>> 32);
            op = (int) indices;
            // A complemented cursor requests a fresh fast-path guard. A nonnegative
            // cursor points to a literal, a fallback element or the tail.
            if (ip < 0) {
                ip = ~ip;
                continue;
            }
            if (ip > end - MIN_INPUT || op - base > length - MIN_OUTPUT) {
                break;
            }

            // Handle long or consecutive literals here. Leave unsupported or invalid copies to Snappy.
            int word = in.getIntLE(ip);
            int tag = word & 0xff;
            if ((tag & 3) != 0) {
                break;
            }
            int literal = 1 + (tag >>> 2);
            int data = ip + 1;
            if (literal > 60) {
                int extra = literal - 60;
                if (extra > 2) {
                    break;
                }
                data += extra;
                literal = 1 + (word >>> 8 & (extra == 1 ? 0xff : 0xffff));
            }
            if (literal > end - data || literal > length - (op - base)) {
                break;
            }
            in.getBytes(data, out, op, literal);
            ip = data + literal;
            op += literal;
        }
        in.readerIndex(ip);
        out.writerIndex(op);
        return op - base;
    }

    // Keep the variable-length literal handling out of the inner loop. Return both local
    // cursors in one long so we only publish the ByteBuf indices when the fast path ends.
    private static long decodeShortLiteralsAndCopies(ByteBuf in, int ip, ByteBuf out, int op,
                                                     int end, int length) {
        // The writer index stays at the block start until decode publishes op. Reading it here
        // helped C2 on JDK 25 hoist output buffer metadata loads out of the copy loop.
        int base = out.writerIndex();
        long header = in.getLongLE(ip);
        do {
            int word = (int) header;
            int tag = word & 0xff;
            if ((tag & 3) == 0) {
                int literal = 1 + (tag >>> 2);
                if (literal > 7) {
                    break;
                }
                // Copy the literal straight from the header. Subsequent output overwrites any extra bytes.
                out.setLongLE(op, header >>> 8);
                op += literal;
                ip += literal + 1;
                // COPY_1 and COPY_2 need at most three bytes including the tag.
                // After a literal of up to four bytes they are already in the header.
                word = literal <= 4 ? (int) (header >>> ((literal + 1) << 3)) : in.getIntLE(ip);
                tag = word & 0xff;
            }

            // A second literal has a zero entry. Let the offset check return it to the outer loop.
            // Reloading the header here can keep C2 from hoisting buffer checks out of the loop.
            int entry = COPY[tag];
            int offset = (word >>> 8 & entry >>> 16) + (entry & 0x700);
            int src = op - offset;
            if (offset == 0 || src < base) {
                break;
            }
            // For COPY_1 and COPY_2 the low bits also give the number of offset bytes.
            int nextIp = ip + 1 + (tag & 3);
            // Keep this load before the history copy so the two can overlap.
            // Moving it after the copy caused more register spills with C2 on JDK 25 (x86-64).
            // At the input tail the loop guard discards the placeholder header.
            header = nextIp <= end - MIN_INPUT ? in.getLongLE(nextIp) : 0;
            // Delaying count extraction until after the header load also reduced stack reloads.
            int count = entry & 0xff;
            if (count > length - (op - base)) {
                break;
            }
            ip = nextIp;
            if (count <= 8 && offset >= 8) {
                // The entire source word is already decoded. A word transfer avoids the
                // bulk copy call that C2 can emit for getBytes with a runtime length.
                out.setLongLE(op, out.getLongLE(src));
            } else if (offset >= 8 && offset >= count) {
                // Disjoint ranges allow a single bulk transfer.
                out.getBytes(src, out, op, count);
            } else {
                // Handle small offsets and overlapping copies outside the inner loop.
                return finishCopy(out, ip, op, offset, count);
            }
            op += count;
        } while (ip <= end - MIN_INPUT && op - base <= length - MIN_OUTPUT);
        return (long) ip << 32 | op;
    }

    private static long finishCopy(ByteBuf out, int ip, int op, int offset, int count) {
        if (offset < 8) {
            repeat(out, op, offset, count);
        } else {
            copy(out, op, offset, count);
        }
        return (long) ~ip << 32 | (op + count);
    }

    private static void repeat(ByteBuf out, int op, int offset, int count) {
        if (offset == 1) {
            long pattern = out.getUnsignedByte(op - 1) * 0x0101010101010101L;
            // Clamp the final word's start to zero for short runs. C2 can use a conditional move here.
            int last = Math.max(0, count - 8);
            for (int i = 0; i < last; i += 8) {
                out.setLongLE(op + i, pattern);
            }
            out.setLongLE(op + last, pattern);
            return;
        }
        // For offsets 2..7 a word load would read ahead of the decoded output.
        // Copy forward so each byte is available as soon as the pattern repeats.
        for (int i = 0; i < count; i++) {
            out.setByte(op + i, out.getByte(op + i - offset));
        }
    }

    private static void copy(ByteBuf out, int op, int offset, int count) {
        int src = op - offset;
        // A back-reference can extend into the bytes it produces. After each full
        // period the same bytes can be reused.
        while (count > offset) {
            out.getBytes(src, out, op, offset);
            op += offset;
            count -= offset;
        }
        out.getBytes(src, out, op, count);
    }
}
