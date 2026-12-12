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
import io.netty.channel.ChannelHandlerContext;

import java.io.Closeable;

import static io.netty.util.internal.ObjectUtil.checkNotNull;

/**
 * Parses HTTP/2 frames without a channel. Use one parser per direction of a connection and feed it
 * frames in wire order, starting at the first frame in that direction. Skip the 24-byte client
 * connection preface string on the client-to-server path. The parser maintains HPACK state
 * and assembles header blocks across calls. It does not manage stream lifecycles, enforce
 * flow control, acknowledge frames or apply received settings.
 * <p>
 * For example, to observe stream IDs in a buffer of complete frames while preserving the original buffer:
 * <pre>{@code
 * try (Http2FrameParser parser = new Http2FrameParser(new Http2FrameObserver() {
 *     @Override
 *     public void onHeadersRead(int streamId, Http2Headers headers, int padding, boolean endOfStream) {
 *         System.out.println(streamId);
 *     }
 * })) {
 *     parser.parse(frames.asReadOnly());
 * }
 * }</pre>
 */
public final class Http2FrameParser implements Closeable {
    private final DefaultHttp2FrameReader reader = new DefaultHttp2FrameReader();
    private final Http2FrameListener listener;

    /**
     * Creates a parser with the default limits and header validation enabled.
     *
     * @param observer receives callbacks on the thread calling {@link #parse(ByteBuf)}
     */
    public Http2FrameParser(Http2FrameObserver observer) {
        listener = new ObserverListener(checkNotNull(observer, "observer"));
    }

    /**
     * When observing a connection, account for limits negotiated by the opposite endpoint.
     *
     * @return the frame size and header decoding configuration for this direction
     */
    public Http2FrameReader.Configuration configuration() {
        return reader.configuration();
    }

    /**
     * Parses all available frames, advancing the reader index of {@code input}. The caller owns the
     * input and must preserve any unread bytes, appending more data before the next call. A frame header
     * may be consumed before its payload is available. Do not call this method concurrently or recursively.
     *
     * After a stream error, parsing can resume with the remaining input. Discard the parser after
     * a connection error or an unchecked exception.
     *
     * @param input the accumulated frame bytes
     * @throws Http2Exception if parsing or an observer callback fails
     */
    public void parse(ByteBuf input) throws Http2Exception {
        reader.readFrame(null, input, listener);
    }

    /** Releases any partially assembled header block. */
    @Override
    public void close() {
        reader.close();
    }

    private static final class ObserverListener implements Http2FrameListener {
        private final Http2FrameObserver observer;

        ObserverListener(Http2FrameObserver observer) {
            this.observer = observer;
        }

        @Override
        public int onDataRead(ChannelHandlerContext ctx, int streamId, ByteBuf data, int padding, boolean endOfStream)
                throws Http2Exception {
            int bytes = data.readableBytes() + padding;
            observer.onDataRead(streamId, data, padding, endOfStream);
            return bytes;
        }

        @Override
        public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers, int padding,
                boolean endOfStream) throws Http2Exception {
            observer.onHeadersRead(streamId, headers, padding, endOfStream);
        }

        @Override
        public void onHeadersRead(ChannelHandlerContext ctx, int streamId, Http2Headers headers, int streamDependency,
                short weight, boolean exclusive, int padding, boolean endOfStream) throws Http2Exception {
            observer.onHeadersRead(streamId, headers, streamDependency, weight, exclusive, padding, endOfStream);
        }

        @Override
        public void onPriorityRead(ChannelHandlerContext ctx, int streamId, int streamDependency, short weight,
                boolean exclusive) throws Http2Exception {
            observer.onPriorityRead(streamId, streamDependency, weight, exclusive);
        }

        @Override
        public void onRstStreamRead(ChannelHandlerContext ctx, int streamId, long errorCode) throws Http2Exception {
            observer.onRstStreamRead(streamId, errorCode);
        }

        @Override
        public void onSettingsAckRead(ChannelHandlerContext ctx) throws Http2Exception {
            observer.onSettingsAckRead();
        }

        @Override
        public void onSettingsRead(ChannelHandlerContext ctx, Http2Settings settings) throws Http2Exception {
            observer.onSettingsRead(settings);
        }

        @Override
        public void onPingRead(ChannelHandlerContext ctx, long data) throws Http2Exception {
            observer.onPingRead(data);
        }

        @Override
        public void onPingAckRead(ChannelHandlerContext ctx, long data) throws Http2Exception {
            observer.onPingAckRead(data);
        }

        @Override
        public void onPushPromiseRead(ChannelHandlerContext ctx, int streamId, int promisedStreamId,
                Http2Headers headers, int padding) throws Http2Exception {
            observer.onPushPromiseRead(streamId, promisedStreamId, headers, padding);
        }

        @Override
        public void onGoAwayRead(ChannelHandlerContext ctx, int lastStreamId, long errorCode, ByteBuf debugData)
                throws Http2Exception {
            observer.onGoAwayRead(lastStreamId, errorCode, debugData);
        }

        @Override
        public void onWindowUpdateRead(ChannelHandlerContext ctx, int streamId, int windowSizeIncrement)
                throws Http2Exception {
            observer.onWindowUpdateRead(streamId, windowSizeIncrement);
        }

        @Override
        public void onUnknownFrame(ChannelHandlerContext ctx, byte frameType, int streamId, Http2Flags flags,
                ByteBuf payload) throws Http2Exception {
            observer.onUnknownFrame(frameType, streamId, flags, payload);
        }
    }
}
