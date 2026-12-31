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
package io.netty.handler.codec.stomp;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.util.internal.StringUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static io.netty.handler.codec.stomp.StompTestConstants.*;
import static io.netty.util.CharsetUtil.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class StompSubframeDecoderTest {

    private EmbeddedChannel channel;

    @BeforeEach
    public void setup() throws Exception {
        channel = new EmbeddedChannel(new StompSubframeDecoder());
    }

    @AfterEach
    public void teardown() throws Exception {
        assertFalse(channel.finish());
    }

    @Test
    public void testSingleFrameDecoding() {
        ByteBuf incoming = Unpooled.buffer();
        incoming.writeBytes(StompTestConstants.CONNECT_FRAME.getBytes());
        channel.writeInbound(incoming);

        StompHeadersSubframe frame = channel.readInbound();
        assertNotNull(frame);
        assertEquals(StompCommand.CONNECT, frame.command());

        StompContentSubframe content = channel.readInbound();
        assertSame(LastStompContentSubframe.EMPTY_LAST_CONTENT, content);
        content.release();

        Object o = channel.readInbound();
        assertNull(o);
    }

    @Test
    public void testSingleFrameWithBodyAndContentLength() {
        ByteBuf incoming = Unpooled.buffer();
        incoming.writeBytes(StompTestConstants.SEND_FRAME_2.getBytes());
        channel.writeInbound(incoming);

        StompHeadersSubframe frame = channel.readInbound();
        assertNotNull(frame);
        assertEquals(StompCommand.SEND, frame.command());

        StompContentSubframe content = channel.readInbound();
        assertInstanceOf(LastStompContentSubframe.class, content);
        String s = content.content().toString(UTF_8);
        assertEquals("hello, queue a!!!", s);
        content.release();

        assertNull(channel.readInbound());
    }

    @Test
    public void testSingleFrameWithBodyWithoutContentLength() {
        ByteBuf incoming = Unpooled.buffer();
        incoming.writeBytes(StompTestConstants.SEND_FRAME_1.getBytes());
        channel.writeInbound(incoming);

        StompHeadersSubframe frame = channel.readInbound();
        assertNotNull(frame);
        assertEquals(StompCommand.SEND, frame.command());

        StompContentSubframe content = channel.readInbound();
        assertInstanceOf(LastStompContentSubframe.class, content);
        String s = content.content().toString(UTF_8);
        assertEquals("hello, queue a!", s);
        content.release();

        assertNull(channel.readInbound());
    }

    @Test
    public void testSingleFrameChunked() {
        EmbeddedChannel channel = new EmbeddedChannel(new StompSubframeDecoder(10000, 5));

        ByteBuf incoming = Unpooled.buffer();
        incoming.writeBytes(StompTestConstants.SEND_FRAME_2.getBytes());
        channel.writeInbound(incoming);

        StompHeadersSubframe frame = channel.readInbound();
        assertNotNull(frame);
        assertEquals(StompCommand.SEND, frame.command());

        StompContentSubframe content = channel.readInbound();
        String s = content.content().toString(UTF_8);
        assertEquals("hello", s);
        content.release();

        content = channel.readInbound();
        s = content.content().toString(UTF_8);
        assertEquals(", que", s);
        content.release();

        content = channel.readInbound();
        s = content.content().toString(UTF_8);
        assertEquals("ue a!", s);
        content.release();

        content = channel.readInbound();
        s = content.content().toString(UTF_8);
        assertEquals("!!", s);
        content.release();

        assertNull(channel.readInbound());
    }

    @Test
    public void testFrameChunkedIncomplete() {
        EmbeddedChannel channel = new EmbeddedChannel(new StompSubframeDecoder(10000, 100));

        ByteBuf incoming = Unpooled.buffer();
        incoming.writeBytes(StompTestConstants.SEND_FRAME_2.getBytes());
        // Let's truncate the buffer so we don't have anything complete after the header.
        incoming.writerIndex(incoming.writerIndex() - 2);
        assertTrue(channel.writeInbound(incoming));

        StompHeadersSubframe frame = channel.readInbound();
        assertNotNull(frame);
        assertEquals(StompCommand.SEND, frame.command());

        // There is nothing complete to read.
        assertNull(channel.readInbound());
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    public void testMultipleFramesDecoding() {
        ByteBuf incoming = Unpooled.buffer();
        incoming.writeBytes(StompTestConstants.CONNECT_FRAME.getBytes());
        incoming.writeBytes(StompTestConstants.CONNECTED_FRAME.getBytes());
        channel.writeInbound(incoming);

        StompHeadersSubframe frame = channel.readInbound();
        assertNotNull(frame);
        assertEquals(StompCommand.CONNECT, frame.command());

        StompContentSubframe content = channel.readInbound();
        assertSame(LastStompContentSubframe.EMPTY_LAST_CONTENT, content);
        content.release();

        StompHeadersSubframe frame2 = channel.readInbound();
        assertNotNull(frame2);
        assertEquals(StompCommand.CONNECTED, frame2.command());

        StompContentSubframe content2 = channel.readInbound();
        assertSame(LastStompContentSubframe.EMPTY_LAST_CONTENT, content2);
        content2.release();

        assertNull(channel.readInbound());
    }

    @Test
    public void testValidateHeadersDecodingDisabled() {
        ByteBuf invalidIncoming = Unpooled.copiedBuffer(FRAME_WITH_INVALID_HEADER.getBytes(UTF_8));
        assertTrue(channel.writeInbound(invalidIncoming));

        StompHeadersSubframe frame = channel.readInbound();
        assertNotNull(frame);
        assertEquals(StompCommand.SEND, frame.command());
        assertTrue(frame.headers().contains("destination"));
        assertTrue(frame.headers().contains("content-type"));
        assertFalse(frame.headers().contains("current-time"));

        StompContentSubframe content = channel.readInbound();
        String s = content.content().toString(UTF_8);
        assertEquals("some body", s);
        content.release();
    }

    @Test
    public void testValidateHeadersDecodingEnabled() {
        channel = new EmbeddedChannel(new StompSubframeDecoder(true));

        ByteBuf invalidIncoming = Unpooled.wrappedBuffer(FRAME_WITH_INVALID_HEADER.getBytes(UTF_8));
        assertTrue(channel.writeInbound(invalidIncoming));

        StompHeadersSubframe frame = channel.readInbound();
        assertNotNull(frame);
        assertTrue(frame.decoderResult().isFailure());
        assertEquals("a header value or name contains a prohibited character ':', current-time:2000-01-01T00:00:00",
                frame.decoderResult().cause().getMessage());
    }

    @Test
    public void testNotValidFrameWithEmptyHeaderName() {
        channel = new EmbeddedChannel(new StompSubframeDecoder(true));

        ByteBuf invalidIncoming = Unpooled.wrappedBuffer(FRAME_WITH_EMPTY_HEADER_NAME.getBytes(UTF_8));
        assertTrue(channel.writeInbound(invalidIncoming));

        StompHeadersSubframe frame = channel.readInbound();
        assertNotNull(frame);
        assertTrue(frame.decoderResult().isFailure());
        assertEquals("received an invalid header line ':header-value'",
                     frame.decoderResult().cause().getMessage());
    }

    @Test
    public void testUtf8FrameDecoding() {
        channel = new EmbeddedChannel(new StompSubframeDecoder(true));

        ByteBuf incoming = Unpooled.wrappedBuffer(SEND_FRAME_UTF8.getBytes(UTF_8));
        assertTrue(channel.writeInbound(incoming));

        StompHeadersSubframe headersSubFrame = channel.readInbound();
        assertNotNull(headersSubFrame);
        assertFalse(headersSubFrame.decoderResult().isFailure());
        assertEquals("/queue/№11±♛нетти♕", headersSubFrame.headers().getAsString("destination"));
        assertTrue(headersSubFrame.headers().contains("content-type"));

        StompContentSubframe contentSubFrame = channel.readInbound();
        assertNotNull(contentSubFrame);
        assertEquals("body", contentSubFrame.content().toString(UTF_8));
        assertTrue(contentSubFrame.release());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\uD83D\uDE00", // U+1F600
            "/queue/\uD83D\uDE00/next",
            "\uD800\uDC00\uDBFF\uDFFF", // U+10000 and U+10FFFF
            "a\u00E9\u2116\uD83D\uDE00\u2116\u00E9z" // 1 to 4 bytes per character
    })
    void testFourByteUtf8InHeader(String text) {
        EmbeddedChannel channel = new EmbeddedChannel(new StompSubframeDecoder(true));
        try {
            String frame = "SEND\n" + text + ':' + text + "\nnext:value\n\n\0";
            channel.writeInbound(Unpooled.copiedBuffer(frame, UTF_8));

            StompHeadersSubframe headers = channel.readInbound();
            assertThat(headers.decoderResult().isSuccess()).isTrue();
            assertThat(headers.headers().getAsString(text)).isEqualTo(text);
            assertThat(headers.headers().getAsString("next")).isEqualTo("value");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void testInvalidFourByteUtf8InHeader() {
        EmbeddedChannel channel = new EmbeddedChannel(new StompSubframeDecoder(true));
        try {
            ByteBuf incoming = Unpooled.buffer();
            incoming.writeCharSequence("SEND\noverlong:", UTF_8);
            incoming.writeInt(0xF08080AF); // '/' in 4 bytes
            incoming.writeCharSequence("a\ntoo-large:", UTF_8);
            incoming.writeInt(0xF4908080); // U+110000
            incoming.writeCharSequence("b\n\n\0", UTF_8);
            channel.writeInbound(incoming);

            StompHeadersSubframe headers = channel.readInbound();
            assertThat(headers.decoderResult().isSuccess()).isTrue();
            assertThat(headers.headers().getAsString("overlong")).isEqualTo("\uFFFDa");
            assertThat(headers.headers().getAsString("too-large")).isEqualTo("\uFFFDb");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "C3", "E2", "E284", "F0", "F09F", "F09F98" })
    void testTruncatedUtf8InHeader(String hex) {
        byte[] truncated = StringUtil.decodeHexDump(hex);
        EmbeddedChannel channel = new EmbeddedChannel(new StompSubframeDecoder(true));
        try {
            ByteBuf incoming = Unpooled.buffer();
            incoming.writeCharSequence("SEND\na", UTF_8);
            incoming.writeBytes(truncated);
            incoming.writeCharSequence(":value\nmiddle:a", UTF_8);
            incoming.writeBytes(truncated);
            incoming.writeCharSequence("bcd\nrepeated:", UTF_8);
            incoming.writeBytes(truncated);
            incoming.writeCharSequence("\uD83D\uDE00\nlf:a", UTF_8);
            incoming.writeBytes(truncated);
            incoming.writeCharSequence("\ncrlf:a", UTF_8);
            incoming.writeBytes(truncated);
            incoming.writeCharSequence("\r\nnext:value\n\n\0", UTF_8);
            channel.writeInbound(incoming);

            StompHeadersSubframe headers = channel.readInbound();
            assertThat(headers.decoderResult().isSuccess()).isTrue();
            assertThat(headers.headers().getAsString("a\uFFFD")).isEqualTo("value");
            assertThat(headers.headers().getAsString("middle")).isEqualTo("a\uFFFDbcd");
            assertThat(headers.headers().getAsString("repeated")).isEqualTo("\uFFFD\uD83D\uDE00");
            assertThat(headers.headers().getAsString("lf")).isEqualTo("a");
            assertThat(headers.headers().getAsString("crlf")).isEqualTo("a");
            assertThat(headers.headers().getAsString("next")).isEqualTo("value");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void testFrameWithContentLengthAndWithoutNullEnding() {
        channel = new EmbeddedChannel(new StompSubframeDecoder(true));

        ByteBuf incoming = Unpooled.wrappedBuffer(FRAME_WITHOUT_NULL_ENDING.getBytes(UTF_8));
        assertTrue(channel.writeInbound(incoming));

        StompHeadersSubframe headersFrame = channel.readInbound();
        assertNotNull(headersFrame);
        assertFalse(headersFrame.decoderResult().isFailure());

        StompContentSubframe lastContentFrame = channel.readInbound();
        assertNotNull(lastContentFrame);
        assertTrue(lastContentFrame.decoderResult().isFailure());
        assertEquals("unexpected byte in buffer 1 while expecting NULL byte",
                     lastContentFrame.decoderResult().cause().getMessage());
    }

    @Test
    void testUnescapeHeaders() {
        channel = new EmbeddedChannel(new StompSubframeDecoder(true));

        ByteBuf incoming = Unpooled.wrappedBuffer(StompTestConstants.ESCAPED_MESSAGE_FRAME.getBytes(UTF_8));
        assertTrue(channel.writeInbound(incoming));

        StompHeadersSubframe headersSubFrame = channel.readInbound();
        assertNotNull(headersSubFrame);
        assertFalse(headersSubFrame.decoderResult().isFailure());
        assertEquals(6, headersSubFrame.headers().size());
        assertEquals("/queue/a:", headersSubFrame.headers().get(StompHeaders.DESTINATION));
        assertEquals("header\\\r\n:Value", headersSubFrame.headers().get("header\\\r\n:Name"));
        assertEquals("header_\\_\r_\n_:_Value", headersSubFrame.headers().get("header_\\_\r_\n_:_Name"));
        assertEquals(":headerValue", headersSubFrame.headers().get("headerName:"));

        StompContentSubframe content = channel.readInbound();
        assertSame(LastStompContentSubframe.EMPTY_LAST_CONTENT, content);
        content.release();

        Object obj = channel.readInbound();
        assertNull(obj);
    }

    @ParameterizedTest
    @CsvSource({ "CONNECT, false", "CONNECT, true", "CONNECTED, false", "CONNECTED, true" })
    void testColonInConnectionHeaderValue(StompCommand command, boolean validateHeaders) {
        EmbeddedChannel channel = new EmbeddedChannel(new StompSubframeDecoder(validateHeaders));
        try {
            String frame = command + "\n"
                    + "url:http://example.com:8080/path\n"
                    + "literal:left\\c:right\n"
                    + "next:value\n\n\0";
            channel.writeInbound(Unpooled.copiedBuffer(frame, UTF_8));

            StompHeadersSubframe headers = channel.readInbound();
            assertThat(headers).isNotNull();
            assertThat(headers.decoderResult().isSuccess()).isTrue();
            assertThat(headers.command()).isEqualTo(command);
            assertThat(headers.headers().getAsString("url")).isEqualTo("http://example.com:8080/path");
            assertThat(headers.headers().getAsString("literal")).isEqualTo("left\\c:right");
            assertThat(headers.headers().getAsString("next")).isEqualTo("value");

            StompContentSubframe content = channel.readInbound();
            assertThat(content).isSameAs(LastStompContentSubframe.EMPTY_LAST_CONTENT);
            content.release();
            assertThat((Object) channel.readInbound()).isNull();
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void testNotUnescapeHeadersForConnectCommand() {
        String expectedStompFrame = "CONNECT\n"
                + "headerName-\\\\:headerValue-\\\\\n"
                + "\n" + '\0';
        channel = new EmbeddedChannel(new StompSubframeDecoder(true));

        ByteBuf incoming = Unpooled.wrappedBuffer(expectedStompFrame.getBytes(UTF_8));
        assertTrue(channel.writeInbound(incoming));

        StompHeadersSubframe headersSubFrame = channel.readInbound();
        assertNotNull(headersSubFrame);
        assertFalse(headersSubFrame.decoderResult().isFailure());
        assertEquals(1, headersSubFrame.headers().size());
        assertEquals("headerValue-\\\\", headersSubFrame.headers().get("headerName-\\\\"));

        StompContentSubframe content = channel.readInbound();
        assertSame(LastStompContentSubframe.EMPTY_LAST_CONTENT, content);
        content.release();

        Object obj = channel.readInbound();
        assertNull(obj);
    }

    @Test
    void testNotUnescapeHeadersForConnectedCommand() {
        String expectedStompFrame = "CONNECTED\n"
                + "headerName-\\\\:headerValue-\\\\\n"
                + "\n" + '\0';
        channel = new EmbeddedChannel(new StompSubframeDecoder(true));

        ByteBuf incoming = Unpooled.wrappedBuffer(expectedStompFrame.getBytes(UTF_8));
        assertTrue(channel.writeInbound(incoming));

        StompHeadersSubframe headersSubFrame = channel.readInbound();
        assertNotNull(headersSubFrame);
        assertFalse(headersSubFrame.decoderResult().isFailure());
        assertEquals(1, headersSubFrame.headers().size());
        assertEquals("headerValue-\\\\", headersSubFrame.headers().get("headerName-\\\\"));

        StompContentSubframe content = channel.readInbound();
        assertSame(LastStompContentSubframe.EMPTY_LAST_CONTENT, content);
        content.release();

        Object obj = channel.readInbound();
        assertNull(obj);
    }

    @Test
    public void testHeartbeatOnlyDoesNotThrowException() {
        // STOMP heartbeat is just a LF byte - should not cause IndexOutOfBoundsException
        ByteBuf heartbeat = Unpooled.buffer();
        heartbeat.writeByte('\n');
        channel.writeInbound(heartbeat);

        // Heartbeat should be consumed silently, no output produced
        Object result = channel.readInbound();
        assertNull(result);
    }

    @Test
    public void testMultipleHeartbeatsDoNotThrowException() {
        // Multiple consecutive heartbeats
        ByteBuf heartbeats = Unpooled.buffer();
        heartbeats.writeByte('\n');
        heartbeats.writeByte('\n');
        heartbeats.writeByte('\n');
        channel.writeInbound(heartbeats);

        Object result = channel.readInbound();
        assertNull(result);
    }

    @Test
    public void testCarriageReturnLineFeedHeartbeat() {
        // CR+LF heartbeat
        ByteBuf heartbeat = Unpooled.buffer();
        heartbeat.writeByte('\r');
        heartbeat.writeByte('\n');
        channel.writeInbound(heartbeat);

        Object result = channel.readInbound();
        assertNull(result);
    }

    @Test
    public void testHeartbeatFollowedByFrame() {
        // Heartbeat bytes followed by a real STOMP frame should decode correctly
        ByteBuf incoming = Unpooled.buffer();
        incoming.writeByte('\n');
        incoming.writeByte('\n');
        incoming.writeBytes(StompTestConstants.CONNECT_FRAME.getBytes());
        channel.writeInbound(incoming);

        StompHeadersSubframe frame = channel.readInbound();
        assertNotNull(frame);
        assertEquals(StompCommand.CONNECT, frame.command());

        StompContentSubframe content = channel.readInbound();
        assertSame(LastStompContentSubframe.EMPTY_LAST_CONTENT, content);
        content.release();

        assertNull(channel.readInbound());
    }

    @Test
    public void testHeartbeatBetweenFrames() {
        // Heartbeat bytes between two STOMP frames
        ByteBuf incoming = Unpooled.buffer();
        incoming.writeBytes(StompTestConstants.CONNECT_FRAME.getBytes());
        incoming.writeByte('\n');
        incoming.writeByte('\n');
        incoming.writeBytes(StompTestConstants.CONNECTED_FRAME.getBytes());
        channel.writeInbound(incoming);

        StompHeadersSubframe frame1 = channel.readInbound();
        assertNotNull(frame1);
        assertEquals(StompCommand.CONNECT, frame1.command());

        StompContentSubframe content1 = channel.readInbound();
        assertSame(LastStompContentSubframe.EMPTY_LAST_CONTENT, content1);
        content1.release();

        StompHeadersSubframe frame2 = channel.readInbound();
        assertNotNull(frame2);
        assertEquals(StompCommand.CONNECTED, frame2.command());

        StompContentSubframe content2 = channel.readInbound();
        assertSame(LastStompContentSubframe.EMPTY_LAST_CONTENT, content2);
        content2.release();

        assertNull(channel.readInbound());
    }

    @Test
    public void testHeartbeatSentSeparatelyThenFrame() {
        // Simulate heartbeat arriving in a separate TCP segment, then a frame later
        ByteBuf heartbeat = Unpooled.buffer();
        heartbeat.writeByte('\n');
        channel.writeInbound(heartbeat);

        // No output from heartbeat
        assertNull(channel.readInbound());

        // Now send a real frame
        ByteBuf frame = Unpooled.buffer();
        frame.writeBytes(StompTestConstants.CONNECT_FRAME.getBytes());
        channel.writeInbound(frame);

        StompHeadersSubframe headersSubframe = channel.readInbound();
        assertNotNull(headersSubframe);
        assertEquals(StompCommand.CONNECT, headersSubframe.command());

        StompContentSubframe content = channel.readInbound();
        assertSame(LastStompContentSubframe.EMPTY_LAST_CONTENT, content);
        content.release();

        assertNull(channel.readInbound());
    }

    @Test
    void testInvalidEscapeHeadersSequence() {
        channel = new EmbeddedChannel(new StompSubframeDecoder(true));

        ByteBuf incoming = Unpooled.wrappedBuffer(INVALID_ESCAPED_MESSAGE_FRAME.getBytes(UTF_8));
        assertTrue(channel.writeInbound(incoming));

        StompHeadersSubframe headersSubFrame = channel.readInbound();
        assertNotNull(headersSubFrame);
        assertTrue(headersSubFrame.decoderResult().isFailure());

        assertEquals("received an invalid escape header sequence 'custom_invalid\\t'",
                     headersSubFrame.decoderResult().cause().getMessage());
    }

    @Test
    public void testCRResetsUtf8DecodeState() {
        // When a CR byte appears during a multi-byte UTF-8 sequence, the parser's interim state
        // should be cleared so that subsequent bytes are decoded correctly.
        // Bug: CR is skipped without resetting interim/nextRead, so the next byte gets
        // incorrectly combined with dirty UTF-8 state, producing garbage characters.
        //
        // Craft a header value where:
        // - 0xC3 starts a 2-byte UTF-8 sequence (sets interim)
        // - 0x0D (CR) is skipped but should clear interim state
        // - 0x41 ('A') should be decoded as plain ASCII 'A', not combined with dirty interim
        channel = new EmbeddedChannel(new StompSubframeDecoder());

        ByteBuf incoming = Unpooled.buffer();
        // CONNECT command line
        incoming.writeBytes("CONNECT\r\n".getBytes(UTF_8));
        // header with multi-byte UTF-8 start byte (0xC3), then CR, then ASCII 'A'
        incoming.writeByte((byte) 'h');
        incoming.writeByte((byte) 'e');
        incoming.writeByte((byte) 'a');
        incoming.writeByte((byte) 'd');
        incoming.writeByte((byte) 'e');
        incoming.writeByte((byte) 'r');
        incoming.writeByte((byte) ':');
        // 0xC3 starts a 2-byte UTF-8 sequence - sets interim state
        incoming.writeByte((byte) 0xC3);
        // CR (0x0D) - should be skipped AND clear the interim UTF-8 state
        incoming.writeByte((byte) 0x0D);
        // 'A' - should be decoded as plain 'A' since CR should have reset state
        incoming.writeByte((byte) 'A');
        // end of header line
        incoming.writeByte((byte) '\n');
        // empty line to end headers
        incoming.writeByte((byte) '\n');
        // null byte to end frame
        incoming.writeByte((byte) '\0');

        assertTrue(channel.writeInbound(incoming));

        StompHeadersSubframe frame = channel.readInbound();
        assertNotNull(frame);
        assertEquals(StompCommand.CONNECT, frame.command());
        // The header value should be just "A" (CR is skipped, UTF-8 state reset)
        // With the bug, it would contain corrupted UTF-8 combining 0xC3 with 'A'
        assertEquals("A", frame.headers().get("header"));

        StompContentSubframe content = channel.readInbound();
        assertSame(LastStompContentSubframe.EMPTY_LAST_CONTENT, content);
        content.release();

        assertNull(channel.readInbound());
    }

    @Test
    void testMaxNumHeadersEnforced() {
        // limit to 1 header as CONNECT_FRAME has 2.
        channel = new EmbeddedChannel(new StompSubframeDecoder(1024, 1024, 1, true));

        ByteBuf incoming = Unpooled.wrappedBuffer(CONNECT_FRAME.getBytes(UTF_8));
        assertTrue(channel.writeInbound(incoming));

        StompHeadersSubframe headersSubFrame = channel.readInbound();
        assertNotNull(headersSubFrame);
        assertTrue(headersSubFrame.decoderResult().isFailure());

        assertInstanceOf(TooLongFrameException.class,
                headersSubFrame.decoderResult().cause());
    }

    @Test
    void testMaxNumHeadersEnforcedForInvalidHeaders() {
        // limit to 1 header as CONNECT_FRAME has 2.
        channel = new EmbeddedChannel(new StompSubframeDecoder(1024, 1024, 2, false));

        ByteBuf incoming = Unpooled.wrappedBuffer(FRAME_WITH_INVALID_HEADER.getBytes(UTF_8));
        assertTrue(channel.writeInbound(incoming));

        StompHeadersSubframe headersSubFrame = channel.readInbound();
        assertNotNull(headersSubFrame);
        assertTrue(headersSubFrame.decoderResult().isFailure());

        assertInstanceOf(TooLongFrameException.class,
                headersSubFrame.decoderResult().cause());
    }

    @Test
    void testContentLengthExceedingIntegerMaxValueIsRejected() {
        // content-length larger than Integer.MAX_VALUE must be rejected, otherwise the truncating
        // cast to int when computing the remaining chunk length can wrap around and cause the
        // decoder to loop indefinitely instead of terminating the frame.
        String frame = "SEND\n"
                + "destination:/queue/a\n"
                + "content-length:2147483648\n"
                + "\n" + '\0';
        ByteBuf incoming = Unpooled.wrappedBuffer(frame.getBytes(UTF_8));
        assertTrue(channel.writeInbound(incoming));

        StompHeadersSubframe headersSubFrame = channel.readInbound();
        assertNotNull(headersSubFrame);
        assertTrue(headersSubFrame.decoderResult().isFailure());
        assertInstanceOf(TooLongFrameException.class, headersSubFrame.decoderResult().cause());

        assertNull(channel.readInbound());
    }

    @Test
    void testContentLengthEqualToIntegerMaxValueIsAccepted() {
        channel = new EmbeddedChannel(new StompSubframeDecoder());
        String frame = "SEND\n"
                + "destination:/queue/a\n"
                + "content-length:2147483647\n"
                + "\n" + '\0';
        ByteBuf incoming = Unpooled.wrappedBuffer(frame.getBytes(UTF_8));
        assertTrue(channel.writeInbound(incoming));

        StompHeadersSubframe headersSubFrame = channel.readInbound();
        assertNotNull(headersSubFrame);
        assertFalse(headersSubFrame.decoderResult().isFailure());

        // No content was actually sent, so the decoder should simply wait for more bytes
        // rather than producing any (partial) content subframes.
        assertNull(channel.readInbound());
        assertTrue(channel.finishAndReleaseAll());
    }

    // Read sizes: byte by byte, a few bytes, about half of the frame, and the whole frame in one read.
    @ParameterizedTest(name = "read size {0}")
    @ValueSource(ints = { 1, 7, 90, Integer.MAX_VALUE })
    void testMaxNumHeadersNotExceededWhenHeadersSplitAcrossReads(int readSize) {
        // 10 headers and a limit of 10: the frame must be accepted however it is split into reads.
        StompHeadersSubframe headersSubFrame = decodeHeaders(frameWithHeaders(10), readSize, 10);
        assertTrue(headersSubFrame.decoderResult().isSuccess(), String.valueOf(headersSubFrame.decoderResult()));
        assertEquals(10, headersSubFrame.headers().size());
    }

    @ParameterizedTest(name = "read size {0}")
    @ValueSource(ints = { 1, 7, 90, Integer.MAX_VALUE })
    void testMaxNumHeadersEnforcedWhenHeadersSplitAcrossReads(int readSize) {
        StompHeadersSubframe headersSubFrame = decodeHeaders(frameWithHeaders(11), readSize, 10);
        assertTrue(headersSubFrame.decoderResult().isFailure());
        assertInstanceOf(TooLongFrameException.class, headersSubFrame.decoderResult().cause());
    }

    @Test
    void testIncompleteHeaderBlockIsNotParsedAgain() {
        final int maxLineLength = 1024;
        final int numHeaders = 126;
        StringBuilder frame = new StringBuilder("SEND\ndestination:/queue/a\n");
        char[] value = new char[maxLineLength - 1 - "h000:".length()];
        Arrays.fill(value, 'E');
        for (int i = 0; i < numHeaders; i++) {
            frame.append(String.format("h%03d:", i)).append(value).append('\n');
        }
        byte[] bytes = frame.append("\nbody\0").toString().getBytes(UTF_8);

        final int[] maxUnconsumed = new int[1];
        EmbeddedChannel channel = new EmbeddedChannel(new StompSubframeDecoder(maxLineLength, 1024, 128, true) {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                // Everything that is readable here is parsed again if more bytes are needed. It must not grow with
                // the number of completed headers, otherwise parsing a header block that arrives in small reads
                // takes quadratic time.
                maxUnconsumed[0] = Math.max(maxUnconsumed[0], actualReadableBytes());
                super.decode(ctx, in, out);
            }
        });
        for (byte b : bytes) {
            channel.writeInbound(Unpooled.wrappedBuffer(new byte[] { b }));
        }

        StompHeadersSubframe headers = channel.readInbound();
        assertNotNull(headers);
        assertTrue(headers.decoderResult().isSuccess(), String.valueOf(headers.decoderResult()));
        assertEquals(numHeaders + 1, headers.headers().size());
        assertThat(bytes.length).isGreaterThan(numHeaders * maxLineLength);
        assertThat(maxUnconsumed[0]).isLessThanOrEqualTo(maxLineLength + 1);
        assertTrue(channel.finishAndReleaseAll());
    }

    @Test
    void testSkippedControlCharactersAreNotParsedAgain() {
        final int[] maxUnconsumed = new int[1];
        EmbeddedChannel channel = new EmbeddedChannel(new StompSubframeDecoder() {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                // Everything that is readable here is parsed again if more bytes are needed.
                maxUnconsumed[0] = Math.max(maxUnconsumed[0], actualReadableBytes());
                super.decode(ctx, in, out);
            }
        });
        byte[] heartbeats = new byte[4096];
        Arrays.fill(heartbeats, (byte) '\n');
        for (byte b : heartbeats) {
            channel.writeInbound(Unpooled.wrappedBuffer(new byte[] { b }));
        }
        assertThat(maxUnconsumed[0]).isLessThanOrEqualTo(1);
        assertNull(channel.readInbound());

        channel.writeInbound(Unpooled.copiedBuffer("SEND\ndestination:/queue/a\n\n\0", UTF_8));
        StompHeadersSubframe headers = channel.readInbound();
        assertNotNull(headers);
        assertTrue(headers.decoderResult().isSuccess(), String.valueOf(headers.decoderResult()));
        assertEquals(StompCommand.SEND, headers.command());
        assertTrue(channel.finishAndReleaseAll());
    }

    @Test
    void testHeaderLineOfOnlyCarriageReturnsIsLimited() {
        final int maxLineLength = 16;
        EmbeddedChannel channel = new EmbeddedChannel(new StompSubframeDecoder(maxLineLength, 1024, 128, false));
        byte[] line = new byte[maxLineLength * 4];
        Arrays.fill(line, (byte) '\r');
        channel.writeInbound(Unpooled.copiedBuffer("SEND\n", UTF_8));
        channel.writeInbound(Unpooled.wrappedBuffer(line));

        StompHeadersSubframe headers = channel.readInbound();
        assertNotNull(headers);
        assertTrue(headers.decoderResult().isFailure());
        assertInstanceOf(TooLongFrameException.class, headers.decoderResult().cause());
        assertFalse(channel.finish());
    }

    @ParameterizedTest(name = "read size {0}")
    @ValueSource(ints = { 1, 2, 5, 13, 64 })
    void testHeadersAndContentIdenticalWhenSplitAcrossReads(int readSize) {
        byte[] frame = ("MESSAGE\ndestination:/queue/a\nescaped:a\\cb\\nc\nmessage-id:7\ndestination:/queue/b\n"
                + "content-length:5\n\nhello\0\n").getBytes(UTF_8);
        EmbeddedChannel whole = new EmbeddedChannel(new StompSubframeDecoder());
        whole.writeInbound(Unpooled.wrappedBuffer(frame));
        EmbeddedChannel split = new EmbeddedChannel(new StompSubframeDecoder());
        for (int i = 0; i < frame.length; i += readSize) {
            split.writeInbound(Unpooled.wrappedBuffer(frame, i, Math.min(readSize, frame.length - i)));
        }

        StompHeadersSubframe expected = whole.readInbound();
        StompHeadersSubframe actual = split.readInbound();
        assertTrue(actual.decoderResult().isSuccess(), String.valueOf(actual.decoderResult()));
        assertEquals(expected.command(), actual.command());
        assertEquals(expected.headers(), actual.headers());
        assertEquals(Arrays.asList("/queue/a", "/queue/b"), actual.headers().getAll(StompHeaders.DESTINATION));
        assertEquals("a:b\nc", actual.headers().getAsString("escaped"));

        LastStompContentSubframe expectedContent = whole.readInbound();
        LastStompContentSubframe actualContent = split.readInbound();
        assertEquals(expectedContent.content().toString(UTF_8), actualContent.content().toString(UTF_8));
        assertEquals("hello", actualContent.content().toString(UTF_8));
        expectedContent.release();
        actualContent.release();
        assertNull(split.readInbound());
        assertFalse(whole.finish());
        assertFalse(split.finish());
    }

    @Test
    void testInvalidHeaderSplitAcrossReadsFailsOnce() {
        byte[] frame = "SEND\ndestination:/queue/a\nbad:a\\xb\nother:1\n\nbody\0".getBytes(UTF_8);
        EmbeddedChannel channel = new EmbeddedChannel(new StompSubframeDecoder());
        for (byte b : frame) {
            channel.writeInbound(Unpooled.wrappedBuffer(new byte[] { b }));
        }
        StompHeadersSubframe headers = channel.readInbound();
        assertNotNull(headers);
        assertTrue(headers.decoderResult().isFailure());
        assertEquals("/queue/a", headers.headers().getAsString(StompHeaders.DESTINATION));
        assertNull(channel.readInbound());
        assertFalse(channel.finish());
    }

    @Test
    void testContentWithoutContentLengthIsSplitByMaxChunkSize() {
        assertEquals(Arrays.asList("hello", ", que", "ue a!"),
                decodeContent("SEND\ndestination:/queue/a\n\nhello, queue a!\0"));
    }

    @Test
    void testContentWithoutContentLengthIsSplitByMaxChunkSizeAcrossReads() {
        assertEquals(Arrays.asList("hello", ", que", "ue", " a!"),
                decodeContent("SEND\ndestination:/queue/a\n\nhello, queue", " a!\0"));
    }

    private static List<String> decodeContent(String... reads) {
        EmbeddedChannel channel = new EmbeddedChannel(new StompSubframeDecoder(1024, 5));
        for (String read : reads) {
            channel.writeInbound(Unpooled.copiedBuffer(read, UTF_8));
        }
        StompHeadersSubframe headers = channel.readInbound();
        assertNotNull(headers);
        List<String> chunks = new ArrayList<String>();
        StompContentSubframe content;
        do {
            content = channel.readInbound();
            assertNotNull(content);
            assertTrue(content.decoderResult().isSuccess());
            chunks.add(content.content().toString(UTF_8));
            content.release();
        } while (!(content instanceof LastStompContentSubframe));
        assertNull(channel.readInbound());
        assertFalse(channel.finish());
        return chunks;
    }

    private static byte[] frameWithHeaders(int numHeaders) {
        StringBuilder frame = new StringBuilder("SEND\ndestination:/queue/a\n");
        for (int i = 1; i < numHeaders; i++) {
            frame.append("header").append(i).append(":value").append(i).append('\n');
        }
        return frame.append("\nbody\0").toString().getBytes(UTF_8);
    }

    private static StompHeadersSubframe decodeHeaders(byte[] frame, int readSize, int maxNumHeaders) {
        EmbeddedChannel channel = new EmbeddedChannel(new StompSubframeDecoder(1024, 1024, maxNumHeaders, true));
        for (int i = 0; i < frame.length; i += Math.min(readSize, frame.length - i)) {
            channel.writeInbound(Unpooled.wrappedBuffer(frame, i, Math.min(readSize, frame.length - i)));
        }
        StompHeadersSubframe headersSubFrame = channel.readInbound();
        assertNotNull(headersSubFrame);
        channel.finishAndReleaseAll();
        return headersSubFrame;
    }
}
