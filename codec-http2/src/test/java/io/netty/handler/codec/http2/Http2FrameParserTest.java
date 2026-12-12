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
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static io.netty.handler.codec.http2.Http2CodecUtil.DEFAULT_MAX_FRAME_SIZE;
import static io.netty.handler.codec.http2.Http2CodecUtil.writeFrameHeader;
import static io.netty.handler.codec.http2.Http2FrameTypes.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class Http2FrameParserTest {
    private ByteBuf input;

    @BeforeEach
    void allocateInput() {
        input = ByteBufAllocator.DEFAULT.buffer();
    }

    @AfterEach
    void releaseInput() {
        assertThat(input.release()).isTrue();
    }

    @Test
    void parsesOneByteAtATimeAndPreservesDynamicTableAcrossStreams() throws Http2Exception {
        // Literal with incremental indexing (x: y), split inside the field representation.
        writeFrameHeader(input, 3, HEADERS, new Http2Flags().endOfStream(true), 1);
        input.writeByte(0x40).writeByte(1).writeByte('x');
        writeFrameHeader(input, 2, CONTINUATION, new Http2Flags().endOfHeaders(true), 1);
        input.writeByte(1).writeByte('y');
        // Reference the first dynamic entry (index 62) on a different stream.
        writeFrameHeader(input, 1, HEADERS, new Http2Flags().endOfHeaders(true), 3);
        input.writeByte(0xbe);

        List<Integer> streams = new ArrayList<Integer>();
        ByteBuf pending = input.alloc().buffer();
        try (Http2FrameParser parser = new Http2FrameParser(new Http2FrameObserver() {
            @Override
            public void onHeadersRead(int streamId, Http2Headers headers, int padding, boolean endOfStream) {
                assertThat(headers.get("x").toString()).isEqualTo("y");
                assertThat(endOfStream).isEqualTo(streamId == 1);
                streams.add(streamId);
            }
        })) {
            while (input.isReadable()) {
                pending.writeByte(input.readByte());
                parser.parse(pending);
                pending.discardReadBytes();
            }
            assertThat(pending.isReadable()).isFalse();
            assertThat(streams).containsExactly(1, 3);
        } finally {
            pending.release();
        }
    }

    @Test
    void observesPaddedDataWithoutChangingForwardedBytes() throws Http2Exception {
        writeFrameHeader(input, 4, DATA, new Http2Flags().paddingPresent(true).endOfStream(true), 3);
        input.writeByte(1).writeShort(42).writeZero(1);
        byte[] original = ByteBufUtil.getBytes(input);
        List<Integer> values = new ArrayList<Integer>();
        try (Http2FrameParser parser = new Http2FrameParser(new Http2FrameObserver() {
            @Override
            public void onDataRead(int streamId, ByteBuf data, int padding, boolean endOfStream) {
                assertThat(streamId).isEqualTo(3);
                assertThat(padding).isEqualTo(2);
                assertThat(endOfStream).isTrue();
                assertThat(data.readableBytes()).isEqualTo(2);
                values.add(data.readUnsignedShort());
            }
        })) {
            parser.parse(input.asReadOnly());
        }
        assertThat(values).containsExactly(42);
        assertThat(input.readerIndex()).isZero();
        assertThat(ByteBufUtil.getBytes(input)).containsExactly(original);
    }

    @Test
    void assemblesPriorityHeadersAndPushPromise() throws Http2Exception {
        writeFrameHeader(input, 6, HEADERS, new Http2Flags().priorityPresent(true), 3);
        input.writeInt(0x80000001).writeByte(15).writeByte(0x82);
        writeFrameHeader(input, 1, CONTINUATION, new Http2Flags().endOfHeaders(true), 3);
        input.writeByte(0x84);
        writeFrameHeader(input, 5, PUSH_PROMISE, new Http2Flags(), 3);
        input.writeInt(2).writeByte(0x82);
        writeFrameHeader(input, 1, CONTINUATION, new Http2Flags().endOfHeaders(true), 3);
        input.writeByte(0x84);

        List<Integer> streams = new ArrayList<Integer>();
        try (Http2FrameParser parser = new Http2FrameParser(new Http2FrameObserver() {
            @Override
            public void onHeadersRead(int streamId, Http2Headers headers, int dependency, short weight,
                                      boolean exclusive, int padding, boolean endOfStream) throws Http2Exception {
                assertThat(dependency).isEqualTo(1);
                assertThat(weight).isEqualTo((short) 16);
                assertThat(exclusive).isTrue();
                Http2FrameObserver.super.onHeadersRead(streamId, headers, dependency, weight, exclusive, padding,
                        endOfStream);
            }

            @Override
            public void onHeadersRead(int streamId, Http2Headers headers, int padding, boolean endOfStream) {
                assertThat(headers.method().toString()).isEqualTo("GET");
                assertThat(headers.path().toString()).isEqualTo("/");
                streams.add(streamId);
            }

            @Override
            public void onPushPromiseRead(int streamId, int promisedStreamId, Http2Headers headers, int padding) {
                assertThat(streamId).isEqualTo(3);
                assertThat(headers.path().toString()).isEqualTo("/");
                streams.add(promisedStreamId);
            }
        })) {
            parser.parse(input);
        }
        assertThat(streams).containsExactly(3, 2);
    }

    @Test
    void reportsControlAndExtensionFramesInOrder() throws Http2Exception {
        Http2Flags flags = new Http2Flags();
        Http2Flags ack = new Http2Flags().ack(true);
        writeFrameHeader(input, 6, SETTINGS, flags, 0);
        input.writeShort(Http2CodecUtil.SETTINGS_MAX_FRAME_SIZE).writeInt(32768);
        writeFrameHeader(input, 0, SETTINGS, ack, 0);
        writeFrameHeader(input, 8, PING, flags, 0);
        input.writeLong(42);
        writeFrameHeader(input, 8, PING, ack, 0);
        input.writeLong(43);
        writeFrameHeader(input, 5, PRIORITY, flags, 3);
        input.writeInt(1).writeByte(0);
        writeFrameHeader(input, 4, WINDOW_UPDATE, flags, 0);
        input.writeInt(100);
        writeFrameHeader(input, 4, RST_STREAM, flags, 3);
        input.writeInt(8);
        writeFrameHeader(input, 1, (byte) 99, ack, 1);
        input.writeByte(7);
        writeFrameHeader(input, 9, GO_AWAY, flags, 0);
        input.writeInt(3).writeInt(2).writeByte(9);

        List<String> events = new ArrayList<String>();
        try (Http2FrameParser parser = new Http2FrameParser(new Http2FrameObserver() {
            @Override
            public void onSettingsRead(Http2Settings settings) {
                events.add("settings " + settings.maxFrameSize());
            }

            @Override
            public void onSettingsAckRead() {
                events.add("settings ack");
            }

            @Override
            public void onPingRead(long data) {
                events.add("ping " + data);
            }

            @Override
            public void onPingAckRead(long data) {
                events.add("ping ack " + data);
            }

            @Override
            public void onPriorityRead(int streamId, int dependency, short weight, boolean exclusive) {
                events.add("priority " + streamId + " " + dependency + " " + weight + " " + exclusive);
            }

            @Override
            public void onWindowUpdateRead(int streamId, int increment) {
                events.add("window " + streamId + " " + increment);
            }

            @Override
            public void onRstStreamRead(int streamId, long errorCode) {
                events.add("reset " + streamId + " " + errorCode);
            }

            @Override
            public void onUnknownFrame(byte type, int streamId, Http2Flags flags, ByteBuf payload) {
                events.add("unknown " + type + " " + streamId + " " + flags.value() + " " + payload.readByte());
            }

            @Override
            public void onGoAwayRead(int lastStreamId, long errorCode, ByteBuf data) {
                events.add("goaway " + lastStreamId + " " + errorCode + " " + data.readByte());
            }
        })) {
            parser.parse(input);
            assertThat(input.isReadable()).isFalse();
            assertThat(parser.configuration().frameSizePolicy().maxFrameSize()).isEqualTo(DEFAULT_MAX_FRAME_SIZE);
        }
        assertThat(events).containsExactly("settings 32768", "settings ack", "ping 42", "ping ack 43",
                "priority 3 1 1 false", "window 0 100", "reset 3 8", "unknown 99 1 1 7", "goaway 3 2 9");
    }

    @Test
    void propagatesObserverFailureWithoutConsumingTheNextFrame() {
        writeFrameHeader(input, 0, SETTINGS, new Http2Flags(), 0);
        int nextFrame = input.writerIndex();
        writeFrameHeader(input, 8, PING, new Http2Flags(), 0);
        input.writeLong(42);

        Http2Exception failure = new Http2Exception(Http2Error.INTERNAL_ERROR);
        try (Http2FrameParser parser = new Http2FrameParser(new Http2FrameObserver() {
            @Override
            public void onSettingsRead(Http2Settings settings) throws Http2Exception {
                throw failure;
            }
        })) {
            assertThat(catchThrowableOfType(Http2Exception.class, () -> parser.parse(input))).isSameAs(failure);
            assertThat(input.readerIndex()).isEqualTo(nextFrame);
        }
    }

    @Test
    void canContinueAfterStreamError() throws Http2Exception {
        writeFrameHeader(input, 4, WINDOW_UPDATE, new Http2Flags(), 1);
        input.writeInt(0);
        writeFrameHeader(input, 0, DATA, new Http2Flags().endOfStream(true), 3);
        List<Integer> streams = new ArrayList<Integer>();
        try (Http2FrameParser parser = new Http2FrameParser(new Http2FrameObserver() {
            @Override
            public void onDataRead(int streamId, ByteBuf data, int padding, boolean endOfStream) {
                streams.add(streamId);
            }
        })) {
            Http2Exception.StreamException error =
                    catchThrowableOfType(Http2Exception.StreamException.class, () -> parser.parse(input));
            assertThat(error.streamId()).isEqualTo(1);
            assertThat(error.error()).isEqualTo(Http2Error.PROTOCOL_ERROR);
            parser.parse(input);
        }
        assertThat(streams).containsExactly(3);
    }

    @Test
    void rejectsOversizedFrameBeforePayloadArrives() {
        writeFrameHeader(input, DEFAULT_MAX_FRAME_SIZE + 1, DATA, new Http2Flags(), 1);
        try (Http2FrameParser parser = new Http2FrameParser(new Http2FrameObserver() { })) {
            Http2Exception error = catchThrowableOfType(Http2Exception.class, () -> parser.parse(input));
            assertThat(error.error()).isEqualTo(Http2Error.FRAME_SIZE_ERROR);
        }
    }

    @Test
    void rejectsWrongContinuationStreamAndClosesIncompleteBlock() throws Http2Exception {
        writeFrameHeader(input, 1, HEADERS, new Http2Flags(), 1);
        input.writeByte(0x82);
        try (Http2FrameParser parser = new Http2FrameParser(new Http2FrameObserver() { })) {
            parser.parse(input);
            input.clear();
            writeFrameHeader(input, 0, CONTINUATION, new Http2Flags().endOfHeaders(true), 3);
            Http2Exception error = catchThrowableOfType(Http2Exception.class, () -> parser.parse(input));
            assertThat(error.error()).isEqualTo(Http2Error.PROTOCOL_ERROR);
        }
    }
}
