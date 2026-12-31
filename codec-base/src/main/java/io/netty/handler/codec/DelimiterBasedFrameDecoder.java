/*
 * Copyright 2012 The Netty Project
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
package io.netty.handler.codec;

import static io.netty.util.internal.ObjectUtil.checkPositive;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.internal.ObjectUtil;

import java.util.List;

/**
 * A decoder that splits the received {@link ByteBuf}s by one or more
 * delimiters.  It is particularly useful for decoding the frames which ends
 * with a delimiter such as {@link Delimiters#nulDelimiter() NUL} or
 * {@linkplain Delimiters#lineDelimiter() newline characters}.
 *
 * <h3>Predefined delimiters</h3>
 * <p>
 * {@link Delimiters} defines frequently used delimiters for convenience' sake.
 *
 * <h3>Specifying more than one delimiter</h3>
 * <p>
 * {@link DelimiterBasedFrameDecoder} allows you to specify more than one
 * delimiter.  If more than one delimiter is found in the buffer, it chooses
 * the delimiter which produces the shortest frame.  For example, if you have
 * the following data in the buffer:
 * <pre>
 * +--------------+
 * | ABC\nDEF\r\n |
 * +--------------+
 * </pre>
 * a {@link DelimiterBasedFrameDecoder}({@link Delimiters#lineDelimiter() Delimiters.lineDelimiter()})
 * will choose {@code '\n'} as the first delimiter and produce two frames:
 * <pre>
 * +-----+-----+
 * | ABC | DEF |
 * +-----+-----+
 * </pre>
 * rather than incorrectly choosing {@code '\r\n'} as the first delimiter:
 * <pre>
 * +----------+
 * | ABC\nDEF |
 * +----------+
 * </pre>
 * <p>
 * When configured with exactly {@code '\r'}, {@code '\n'} and {@code '\r\n'} and stripping delimiters,
 * a CR immediately terminates the frame. A following LF is part of the same delimiter, even if it arrives
 * in the next buffer. When retaining delimiters, the first matching delimiter at the earliest position
 * wins as usual, since an LF arriving later cannot be appended to a frame already emitted with a CR.
 */
public class DelimiterBasedFrameDecoder extends ByteToMessageDecoder {

    /** Size of the first window searched when more than one delimiter is configured. */
    private static final int INITIAL_SCAN_WINDOW = 64;

    private final ByteBuf[] delimiters;
    private final int maxDelimiterLength;
    private final int maxFrameLength;
    private final boolean stripDelimiter;
    private final boolean failFast;
    private final boolean coalesceCrLf;
    private boolean skipLf;
    private boolean discardingTooLongFrame;
    private int tooLongFrameLength;
    /** Set only when decoding with "\n" and "\r\n" as the delimiter.  */
    private final LineBasedFrameDecoder lineBasedDecoder;
    /**
     * Last scan position, relative to the reader index, at which no delimiter could be found.
     * Resuming from this offset avoids rescanning the whole buffer from the reader index on
     * every {@link #decode(ChannelHandlerContext, ByteBuf)} call.
     */
    private int scanOffset;

    /**
     * Creates a new instance.
     *
     * @param maxFrameLength  the maximum length of the decoded frame.
     *                        A {@link TooLongFrameException} is thrown if
     *                        the length of the frame exceeds this value.
     * @param delimiter  the delimiter
     */
    public DelimiterBasedFrameDecoder(int maxFrameLength, ByteBuf delimiter) {
        this(maxFrameLength, true, delimiter);
    }

    /**
     * Creates a new instance.
     *
     * @param maxFrameLength  the maximum length of the decoded frame.
     *                        A {@link TooLongFrameException} is thrown if
     *                        the length of the frame exceeds this value.
     * @param stripDelimiter  whether the decoded frame should strip out the
     *                        delimiter or not
     * @param delimiter  the delimiter
     */
    public DelimiterBasedFrameDecoder(
            int maxFrameLength, boolean stripDelimiter, ByteBuf delimiter) {
        this(maxFrameLength, stripDelimiter, true, delimiter);
    }

    /**
     * Creates a new instance.
     *
     * @param maxFrameLength  the maximum length of the decoded frame.
     *                        A {@link TooLongFrameException} is thrown if
     *                        the length of the frame exceeds this value.
     * @param stripDelimiter  whether the decoded frame should strip out the
     *                        delimiter or not
     * @param failFast  If <tt>true</tt>, a {@link TooLongFrameException} is
     *                  thrown as soon as the decoder notices the length of the
     *                  frame will exceed <tt>maxFrameLength</tt> regardless of
     *                  whether the entire frame has been read.
     *                  If <tt>false</tt>, a {@link TooLongFrameException} is
     *                  thrown after the entire frame that exceeds
     *                  <tt>maxFrameLength</tt> has been read.
     * @param delimiter  the delimiter
     */
    public DelimiterBasedFrameDecoder(
            int maxFrameLength, boolean stripDelimiter, boolean failFast,
            ByteBuf delimiter) {
        this(maxFrameLength, stripDelimiter, failFast, new ByteBuf[] {
                delimiter.slice(delimiter.readerIndex(), delimiter.readableBytes())});
    }

    /**
     * Creates a new instance.
     *
     * @param maxFrameLength  the maximum length of the decoded frame.
     *                        A {@link TooLongFrameException} is thrown if
     *                        the length of the frame exceeds this value.
     * @param delimiters  the delimiters
     */
    public DelimiterBasedFrameDecoder(int maxFrameLength, ByteBuf... delimiters) {
        this(maxFrameLength, true, delimiters);
    }

    /**
     * Creates a new instance.
     *
     * @param maxFrameLength  the maximum length of the decoded frame.
     *                        A {@link TooLongFrameException} is thrown if
     *                        the length of the frame exceeds this value.
     * @param stripDelimiter  whether the decoded frame should strip out the
     *                        delimiter or not
     * @param delimiters  the delimiters
     */
    public DelimiterBasedFrameDecoder(
            int maxFrameLength, boolean stripDelimiter, ByteBuf... delimiters) {
        this(maxFrameLength, stripDelimiter, true, delimiters);
    }

    /**
     * Creates a new instance.
     *
     * @param maxFrameLength  the maximum length of the decoded frame.
     *                        A {@link TooLongFrameException} is thrown if
     *                        the length of the frame exceeds this value.
     * @param stripDelimiter  whether the decoded frame should strip out the
     *                        delimiter or not
     * @param failFast  If <tt>true</tt>, a {@link TooLongFrameException} is
     *                  thrown as soon as the decoder notices the length of the
     *                  frame will exceed <tt>maxFrameLength</tt> regardless of
     *                  whether the entire frame has been read.
     *                  If <tt>false</tt>, a {@link TooLongFrameException} is
     *                  thrown after the entire frame that exceeds
     *                  <tt>maxFrameLength</tt> has been read.
     * @param delimiters  the delimiters
     */
    public DelimiterBasedFrameDecoder(
            int maxFrameLength, boolean stripDelimiter, boolean failFast, ByteBuf... delimiters) {
        validateMaxFrameLength(maxFrameLength);
        ObjectUtil.checkNonEmpty(delimiters, "delimiters");

        if (isLineBased(delimiters) && !isSubclass()) {
            lineBasedDecoder = new LineBasedFrameDecoder(maxFrameLength, stripDelimiter, failFast);
            this.delimiters = null;
            this.maxDelimiterLength = 0;
            coalesceCrLf = false;
        } else {
            this.delimiters = new ByteBuf[delimiters.length];
            int maxDelimiterLength = 0;
            for (int i = 0; i < delimiters.length; i ++) {
                ByteBuf d = delimiters[i];
                validateDelimiter(d);
                this.delimiters[i] = d.slice(d.readerIndex(), d.readableBytes());
                maxDelimiterLength = Math.max(maxDelimiterLength, this.delimiters[i].readableBytes());
            }
            this.maxDelimiterLength = maxDelimiterLength;
            coalesceCrLf = stripDelimiter && hasAllLineDelimiters(this.delimiters);
            lineBasedDecoder = null;
        }
        this.maxFrameLength = maxFrameLength;
        this.stripDelimiter = stripDelimiter;
        this.failFast = failFast;
    }

    private static boolean hasAllLineDelimiters(ByteBuf[] delimiters) {
        if (delimiters.length != 3) {
            return false;
        }
        boolean cr = false;
        boolean lf = false;
        boolean crlf = false;
        for (ByteBuf delimiter : delimiters) {
            if (delimiter.capacity() == 1) {
                cr |= delimiter.getByte(0) == '\r';
                lf |= delimiter.getByte(0) == '\n';
            } else if (delimiter.capacity() == 2 && delimiter.getByte(0) == '\r' && delimiter.getByte(1) == '\n') {
                crlf = true;
            }
        }
        return cr && lf && crlf;
    }

    /** Returns true if the delimiters are "\n" and "\r\n".  */
    private static boolean isLineBased(final ByteBuf[] delimiters) {
        if (delimiters.length != 2) {
            return false;
        }
        ByteBuf a = delimiters[0];
        ByteBuf b = delimiters[1];
        if (a.capacity() < b.capacity()) {
            a = delimiters[1];
            b = delimiters[0];
        }
        return a.capacity() == 2 && b.capacity() == 1
                && a.getByte(0) == '\r' && a.getByte(1) == '\n'
                && b.getByte(0) == '\n';
    }

    /**
     * Return {@code true} if the current instance is a subclass of DelimiterBasedFrameDecoder
     */
    private boolean isSubclass() {
        return getClass() != DelimiterBasedFrameDecoder.class;
    }

    @Override
    protected final void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
        Object decoded = decode(ctx, in);
        if (decoded != null) {
            out.add(decoded);
        }
    }

    /**
     * Create a frame out of the {@link ByteBuf} and return it.
     *
     * @param   ctx             the {@link ChannelHandlerContext} which this {@link ByteToMessageDecoder} belongs to
     * @param   buffer          the {@link ByteBuf} from which to read data
     * @return  frame           the {@link ByteBuf} which represent the frame or {@code null} if no frame could
     *                          be created.
     */
    protected Object decode(ChannelHandlerContext ctx, ByteBuf buffer) throws Exception {
        if (lineBasedDecoder != null) {
            return lineBasedDecoder.decode(ctx, buffer);
        }
        if (skipLf && buffer.isReadable()) {
            skipLf = false;
            if (buffer.getByte(buffer.readerIndex()) == '\n') {
                buffer.skipBytes(1);
            }
        }
        // Try all delimiters and choose the delimiter which yields the shortest frame.
        int minFrameLength = Integer.MAX_VALUE;
        ByteBuf minDelim = null;
        final int readableBytes = buffer.readableBytes();
        // Searching every delimiter through the whole remaining buffer would cost O(readableBytes) per delimiter
        // even if another delimiter matches right at the start, which is quadratic when many small frames are
        // contained in one large buffer. With more than one delimiter we therefore search in windows that double in
        // size, so the work done is bounded by the length of the frame we find rather than by the buffer size.
        long window = delimiters.length == 1 ? readableBytes : Math.max(INITIAL_SCAN_WINDOW, maxDelimiterLength);
        int from = scanOffset;
        while (from < readableBytes) {
            // Extend the region by maxDelimiterLength - 1 so a delimiter that starts inside the window but ends
            // after it is still found.
            int end = (int) Math.min(readableBytes, from + window + maxDelimiterLength - 1);
            ByteBuf region = buffer.slice(buffer.readerIndex() + from, end - from);
            for (ByteBuf delim: delimiters) {
                int index = ByteBufUtil.indexOf(delim, region);
                if (index >= 0 && from + index < minFrameLength) {
                    minFrameLength = from + index;
                    minDelim = delim;
                }
            }
            if (minDelim != null && (end == readableBytes || minFrameLength < from + window)) {
                // All matches that start before the current minimum are guaranteed to be inside the region.
                break;
            }
            // Either nothing was found, or the only matches start in the overlap and another delimiter might
            // match earlier. Continue with the next window, which will find those matches again.
            minFrameLength = Integer.MAX_VALUE;
            minDelim = null;
            from = (int) Math.min(readableBytes, from + window);
            window = Math.min(window << 1, Integer.MAX_VALUE);
        }

        if (minDelim != null) {
            // A delimiter was found; the next decode() call starts scanning fresh data only.
            scanOffset = 0;
            int minDelimLength = minDelim.capacity();
            if (coalesceCrLf && minDelimLength == 1 && minDelim.getByte(0) == '\r') {
                // Consume the entire CRLF even when CR was specified first, including for discarded frames.
                int next = buffer.readerIndex() + minFrameLength + 1;
                if (next == buffer.writerIndex()) {
                    skipLf = true;
                } else if (buffer.getByte(next) == '\n') {
                    minDelimLength++;
                }
            }
            ByteBuf frame;

            if (discardingTooLongFrame) {
                // We've just finished discarding a very large frame.
                // Go back to the initial state.
                discardingTooLongFrame = false;
                buffer.skipBytes(minFrameLength + minDelimLength);

                int tooLongFrameLength = this.tooLongFrameLength;
                this.tooLongFrameLength = 0;
                if (!failFast) {
                    fail(tooLongFrameLength);
                }
                return null;
            }

            if (minFrameLength > maxFrameLength) {
                // Discard read frame.
                buffer.skipBytes(minFrameLength + minDelimLength);
                fail(minFrameLength);
                return null;
            }

            if (stripDelimiter) {
                frame = buffer.readRetainedSlice(minFrameLength);
                buffer.skipBytes(minDelimLength);
            } else {
                frame = buffer.readRetainedSlice(minFrameLength + minDelimLength);
            }

            return frame;
        } else {
            // The buffer may end with the first bytes of a delimiter whose remaining bytes were not received yet.
            // They are neither counted as part of the frame nor discarded.
            int frameBytes = readableBytes - partialDelimiterLength(buffer);
            if (!discardingTooLongFrame) {
                if (frameBytes > maxFrameLength) {
                    // Discard the content of the buffer until a delimiter is found.
                    tooLongFrameLength = frameBytes;
                    buffer.skipBytes(frameBytes);
                    discardingTooLongFrame = true;
                    scanOffset = 0;
                    if (failFast) {
                        fail(tooLongFrameLength);
                    }
                } else {
                    // No delimiter found yet. Remember how far we've already scanned so the next
                    // call doesn't rescan bytes that cannot possibly contain the start of a match.
                    scanOffset = Math.max(0, readableBytes - maxDelimiterLength + 1);
                }
            } else {
                // Still discarding the buffer since a delimiter is not found.
                tooLongFrameLength += frameBytes;
                buffer.skipBytes(frameBytes);
                scanOffset = 0;
            }
            return null;
        }
    }

    /**
     * Returns the length of the longest suffix of the readable bytes that is the beginning of a delimiter.
     */
    private int partialDelimiterLength(ByteBuf buffer) {
        int readableBytes = buffer.readableBytes();
        int partialLength = 0;
        for (ByteBuf delim: delimiters) {
            for (int length = Math.min(delim.capacity() - 1, readableBytes); length > partialLength; length--) {
                if (ByteBufUtil.equals(buffer, buffer.writerIndex() - length, delim, 0, length)) {
                    partialLength = length;
                    break;
                }
            }
        }
        return partialLength;
    }

    private void fail(long frameLength) {
        if (frameLength > 0) {
            throw new TooLongFrameException(
                            "frame length exceeds " + maxFrameLength +
                            ": " + frameLength + " - discarded");
        } else {
            throw new TooLongFrameException(
                            "frame length exceeds " + maxFrameLength +
                            " - discarding");
        }
    }

    private static void validateDelimiter(ByteBuf delimiter) {
        ObjectUtil.checkNotNull(delimiter, "delimiter");
        if (!delimiter.isReadable()) {
            throw new IllegalArgumentException("empty delimiter");
        }
    }

    private static void validateMaxFrameLength(int maxFrameLength) {
        checkPositive(maxFrameLength, "maxFrameLength");
    }
}
