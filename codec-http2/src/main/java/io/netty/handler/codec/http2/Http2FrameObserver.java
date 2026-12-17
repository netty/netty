/*
 * Copyright 2026 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License, version 2.0 (the
 * "License"); you may not use this file except in compliance with the License. You may obtain a
 * copy of the License at:
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package io.netty.handler.codec.http2;

import io.netty.buffer.ByteBuf;

/**
 * Receives frames synchronously from an {@link Http2FrameParser}. Override the callbacks of interest.
 * All {@link ByteBuf} arguments are borrowed views of the input. Do not release them. Copy their contents
 * before returning if they must survive reuse of the input buffer.
 * <p>
 * Header blocks are delivered once, after the last {@code CONTINUATION} frame, if any.
 * Padding counts include the pad length field when present.
 */
public interface Http2FrameObserver {

    /**
     * Receives the unpadded payload of a {@code DATA} frame.
     *
     * @param streamId the stream identifier
     * @param data the application data
     * @param padding the number of padding bytes
     * @param endOfStream {@code true} if the sender ends the stream with this frame
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onDataRead(int streamId, ByteBuf data, int padding, boolean endOfStream) throws Http2Exception {
    }

    /**
     * Receives a complete {@code HEADERS} block.
     *
     * @param streamId the stream identifier
     * @param headers the decoded headers
     * @param padding the number of padding bytes
     * @param endOfStream {@code true} if the sender ends the stream with this frame
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onHeadersRead(int streamId, Http2Headers headers, int padding, boolean endOfStream)
            throws Http2Exception {
    }

    /**
     * Receives a {@code HEADERS} block with priority information. By default this delegates to
     * {@link #onHeadersRead(int, Http2Headers, int, boolean)}.
     *
     * @param streamId the stream identifier
     * @param headers the decoded headers
     * @param streamDependency the parent stream identifier, or zero for the root
     * @param weight the stream weight, from 1 to 256
     * @param exclusive {@code true} for an exclusive dependency
     * @param padding the number of padding bytes
     * @param endOfStream {@code true} if the sender ends the stream with this frame
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onHeadersRead(int streamId, Http2Headers headers, int streamDependency, short weight,
                               boolean exclusive, int padding, boolean endOfStream) throws Http2Exception {
        onHeadersRead(streamId, headers, padding, endOfStream);
    }

    /**
     * Receives a {@code PRIORITY} frame.
     *
     * @param streamId the stream identifier
     * @param streamDependency the parent stream identifier, or zero for the root
     * @param weight the stream weight, from 1 to 256
     * @param exclusive {@code true} for an exclusive dependency
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onPriorityRead(int streamId, int streamDependency, short weight, boolean exclusive)
            throws Http2Exception {
    }

    /**
     * Receives a {@code RST_STREAM} frame.
     *
     * @param streamId the stream identifier
     * @param errorCode the unsigned HTTP/2 error code
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onRstStreamRead(int streamId, long errorCode) throws Http2Exception {
    }

    /**
     * Receives a {@code SETTINGS} acknowledgment.
     *
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onSettingsAckRead() throws Http2Exception {
    }

    /**
     * Receives the settings advertised by the sender.
     *
     * @param settings the advertised settings
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onSettingsRead(Http2Settings settings) throws Http2Exception {
    }

    /**
     * Receives a {@code PING} frame.
     *
     * @param data the opaque eight-byte payload
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onPingRead(long data) throws Http2Exception {
    }

    /**
     * Receives a {@code PING} acknowledgment.
     *
     * @param data the opaque eight-byte payload
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onPingAckRead(long data) throws Http2Exception {
    }

    /**
     * Receives a complete {@code PUSH_PROMISE} block.
     *
     * @param streamId the stream identifier
     * @param promisedStreamId the identifier reserved for the promised stream
     * @param headers the decoded headers
     * @param padding the number of padding bytes
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onPushPromiseRead(int streamId, int promisedStreamId, Http2Headers headers, int padding)
            throws Http2Exception {
    }

    /**
     * Receives a {@code GOAWAY} frame and its optional debug data.
     *
     * @param lastStreamId the last stream the sender might have processed
     * @param errorCode the unsigned HTTP/2 error code
     * @param debugData the optional debug payload
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onGoAwayRead(int lastStreamId, long errorCode, ByteBuf debugData) throws Http2Exception {
    }

    /**
     * Receives a {@code WINDOW_UPDATE} frame for a stream or the connection (stream ID zero).
     *
     * @param streamId the stream identifier, or zero for the connection
     * @param windowSizeIncrement the increase in the flow control window
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onWindowUpdateRead(int streamId, int windowSizeIncrement) throws Http2Exception {
    }

    /**
     * Receives a frame of an unrecognized type.
     *
     * @param frameType the type from the frame header
     * @param streamId the stream identifier, or zero for the connection
     * @param flags the flags from the frame header
     * @param payload the frame payload
     * @throws Http2Exception if the observer rejects the frame
     */
    default void onUnknownFrame(byte frameType, int streamId, Http2Flags flags, ByteBuf payload) throws Http2Exception {
    }
}
