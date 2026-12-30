/*
 * Copyright 2020 The Netty Project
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
package io.netty.handler.codec.quic;

/**
 * Generates and hands over the next stream id to use for a QUIC stream.
 */
final class QuicStreamIdGenerator {
    // RFC 9000 Section 2.1: Stream IDs are 62-bit integers (0 .. 2^62 - 1).
    static final long MAX_STREAM_ID = 0x3fffffffffffffffL;

    private long nextBidirectionalStreamId;
    private long nextUnidirectionalStreamId;

    QuicStreamIdGenerator(boolean server) {
        // See https://quicwg.org/base-drafts/rfc9000.html#name-stream-types-and-identifier
        this(server ? 1 : 0, server ? 3 : 2);
    }

    // Package-private for testing
    QuicStreamIdGenerator(long nextBidirectionalStreamId, long nextUnidirectionalStreamId) {
        this.nextBidirectionalStreamId = nextBidirectionalStreamId;
        this.nextUnidirectionalStreamId = nextUnidirectionalStreamId;
    }

    long nextStreamId(boolean bidirectional) {
        if (bidirectional) {
            long stream = nextBidirectionalStreamId;
            if (stream > MAX_STREAM_ID) {
                throw new IllegalStateException("No more bidirectional stream ids available");
            }
            nextBidirectionalStreamId += 4;
            return stream;
        }
        long stream = nextUnidirectionalStreamId;
        if (stream > MAX_STREAM_ID) {
            throw new IllegalStateException("No more unidirectional stream ids available");
        }
        nextUnidirectionalStreamId += 4;
        return stream;
    }

    /**
     * Rolls back the given {@code streamId} if it is the most recently allocated one of its
     * direction, so a failed stream creation does not permanently consume it. Returns
     * {@code true} if the rollback was done.
     */
    boolean rollbackStreamId(long streamId, boolean bidirectional) {
        if (streamId < 0) {
            return false;
        }
        if (bidirectional) {
            if (streamId == nextBidirectionalStreamId - 4) {
                nextBidirectionalStreamId = streamId;
                return true;
            }
        } else if (streamId == nextUnidirectionalStreamId - 4) {
            nextUnidirectionalStreamId = streamId;
            return true;
        }
        return false;
    }
}
