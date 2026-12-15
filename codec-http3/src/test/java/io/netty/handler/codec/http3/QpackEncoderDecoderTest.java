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
package io.netty.handler.codec.http3;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.ChannelOutboundHandler;
import io.netty.util.AsciiString;
import io.netty.util.concurrent.CompletionHandler;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;

import static io.netty.buffer.UnpooledByteBufAllocator.DEFAULT;
import static io.netty.handler.codec.http3.Http3SettingIdentifier.HTTP3_SETTINGS_QPACK_BLOCKED_STREAMS;
import static io.netty.handler.codec.http3.Http3SettingIdentifier.HTTP3_SETTINGS_QPACK_MAX_TABLE_CAPACITY;
import static io.netty.handler.codec.quic.QuicStreamType.UNIDIRECTIONAL;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class QpackEncoderDecoderTest {

    private QpackEncoder encoder;
    private QpackDecoder decoder;
    private boolean stateSyncStrategyAckNextInsert = true;
    private int headersAdded;
    private int maxEntries;
    private QpackEncoderDynamicTable encDynamicTable;
    private QpackDecoderDynamicTable decDynamicTable;
    private BlockingQueue<Callable<Void>> suspendedEncoderInstructions;
    private QpackSensitivityDetector sensitivityDetector = QpackSensitivityDetector.NEVER_SENSITIVE;

    private final QpackDecoderStateSyncStrategy syncStrategy = mock(QpackDecoderStateSyncStrategy.class);
    private final Http3Headers encHeaders = new DefaultHttp3Headers();
    private final Http3Headers decHeaders = new DefaultHttp3Headers();
    private final ByteBuf out = Unpooled.buffer();
    private final EmbeddedQuicChannel parent = new EmbeddedQuicChannel(true);
    private QpackAttributes attributes;

    @AfterEach
    public void tearDown() {
        out.release();
    }

    @Test
    public void dynamicIndexed() throws Exception {
        setup(128, 0);
        headersAdded++;
        testDynamicTableIndexed("foo", "bar");
    }

    @Test
    public void dynamicIndexedWithBlockedStreams() throws Exception {
        setup(128, 100);
        headersAdded++;
        testDynamicTableIndexedWithBlockedStreams("foo", "bar");
    }

    @Test
    public void dynamicIndexedWithStaticTableNameRef() throws Exception {
        setup(128, 0);
        headersAdded++;
        testDynamicTableIndexed(":authority", "netty.quic");
    }

    @Test
    public void dynamicIndexedWithStaticTableNameRefWithBlockedStreams() throws Exception {
        setup(128, 100);
        headersAdded++;
        testDynamicTableIndexedWithBlockedStreams(":authority", "netty.quic");
    }

    @Test
    public void dynamicIndexedWithNameRef() throws Exception {
        setup(128, 0);

        headersAdded++;
        testDynamicTableIndexed("foo", "bar");

        resetState();

        headersAdded++;
        testDynamicTableIndexed("foo", "bar2");

        resetState();

        testDynamicTableIndexed("foo", "bar");
    }

    @Test
    public void dynamicIndexedWithNameRefWithBlockedStream() throws Exception {
        setup(128, 100);

        headersAdded++;
        testDynamicTableIndexedWithBlockedStreams("foo", "bar");

        resetState();

        headersAdded++;
        testDynamicTableIndexedWithBlockedStreams("foo", "bar2");
    }

    @Test
    public void indexWrapAround() throws Exception {
        setup(128, 0); // maxEntries => 128/32 = 4, full range = 2*4 = 8

        addEncodeHeader("foo", "bar", 3);
        encode(out, encHeaders);
        verifyRequiredInsertCount(3);
        verifyKnownReceivedCount(3);
        decode(out, decHeaders);
        assertThat(decDynamicTable.insertCount(), is(3));
        assertThat(decHeaders.size(), is(3));
        verifyDecodedHeaders("foo", "bar", 3);

        resetState();
        addEncodeHeader("boo", "far", 3);
        encode(out, encHeaders);
        verifyRequiredInsertCount(6);
        verifyKnownReceivedCount(6);
        decode(out, decHeaders);
        assertThat(decDynamicTable.insertCount(), is(6));
        assertThat(decHeaders.size(), is(3));
        verifyDecodedHeaders("boo", "far", 3);

        resetState();
        addEncodeHeader("zoo", "gar", 3);
        encode(out, encHeaders);
        verifyRequiredInsertCount(9);
        verifyKnownReceivedCount(9);

        decode(out, decHeaders);
        assertThat(decDynamicTable.insertCount(), is(9));
        assertThat(decHeaders.size(), is(3));
        verifyDecodedHeaders("zoo", "gar", 3);

        // Now reuse the headers for encode to use dynamic table.
        resetState();
        assertThat("Header not found in encoder dynamic table.",
                encDynamicTable.getEntryIndex("zoo1", "gar"), greaterThanOrEqualTo(0));
        assertThat("Header not found in encoder dynamic table.",
                encDynamicTable.getEntryIndex("zoo2", "gar"), greaterThanOrEqualTo(0));
        encHeaders.add("zoo1", "gar");
        encHeaders.add("zoo2", "gar");
        encode(out, encHeaders);
        verifyRequiredInsertCount(9); // No new inserts
        verifyKnownReceivedCount(9); // No new inserts
        decode(out, decHeaders);
        assertThat(decDynamicTable.insertCount(), is(9));
        assertThat(decHeaders.size(), is(2));
        verifyDecodedHeader("zoo1", "gar");
        verifyDecodedHeader("zoo2", "gar");
    }

    @Test
    public void indexWrapAroundWithBlockedStreams() throws Exception {
        setup(128, 100); // maxEntries => 128/32 = 4, full range = 2*4 = 8

        addEncodeHeader("foo", "bar", 3);
        encode(out, encHeaders);
        verifyRequiredInsertCount(3);
        verifyKnownReceivedCount(0);
        assertThat(decDynamicTable.insertCount(), is(0));

        drainNextSuspendedEncoderInstruction();
        decode(out, decHeaders);
        drainAllSuspendedEncoderInstructions();
        assertThat(decDynamicTable.insertCount(), is(3));
        verifyKnownReceivedCount(3);
        assertThat(decHeaders.size(), is(3));
        verifyDecodedHeaders("foo", "bar", 3);

        resetState();
        addEncodeHeader("boo", "far", 3);
        encode(out, encHeaders);
        verifyRequiredInsertCount(6);
        verifyKnownReceivedCount(0); // All acknowledged entries were removed.

        decode(out, decHeaders);
        drainAllSuspendedEncoderInstructions();
        assertThat(decDynamicTable.insertCount(), is(6));
        verifyKnownReceivedCount(6);
        assertThat(decHeaders.size(), is(3));
        verifyDecodedHeaders("boo", "far", 3);

        resetState();
        addEncodeHeader("zoo", "gar", 3);
        encode(out, encHeaders);
        verifyRequiredInsertCount(9);
        verifyKnownReceivedCount(0); // All acknowledged entries were removed.

        decode(out, decHeaders);
        drainAllSuspendedEncoderInstructions();
        verifyKnownReceivedCount(9);
        assertThat(decDynamicTable.insertCount(), is(9));
        assertThat(decHeaders.size(), is(3));
        verifyDecodedHeaders("zoo", "gar", 3);

        // Now reuse the headers for encode to use dynamic table.
        resetState();
        assertThat("Header not found in encoder dynamic table.",
                encDynamicTable.getEntryIndex("zoo1", "gar"), greaterThanOrEqualTo(0));
        assertThat("Header not found in encoder dynamic table.",
                encDynamicTable.getEntryIndex("zoo2", "gar"), greaterThanOrEqualTo(0));
        encHeaders.add("zoo1", "gar");
        encHeaders.add("zoo2", "gar");
        encode(out, encHeaders);
        verifyRequiredInsertCount(9); // No new inserts
        verifyKnownReceivedCount(9); // No new inserts
        decode(out, decHeaders);
        assertThat(decDynamicTable.insertCount(), is(9));
        assertThat(decHeaders.size(), is(2));
        verifyDecodedHeader("zoo1", "gar");
        verifyDecodedHeader("zoo2", "gar");
    }

    @Test
    public void duplicate() throws Exception {
        testDuplicate("foo0");
    }

    @Test
    public void duplicateNotOldestEntry() throws Exception {
        // The duplicate instruction must refer to the duplicated entry, not to the most recently inserted one.
        testDuplicate("foo1");
    }

    private void testDuplicate(String name) throws Exception {
        setup(256, 0, 50);
        // Do not ack any add so entries are not evicted from the table just marked for eviction hence leveraging
        // duplicate path
        stateSyncStrategyAckNextInsert = false;

        addEncodeHeader("foo", "bar", 5);
        QpackHeaderField oldEntry = new QpackHeaderField(name, "bar");
        assertThat(encHeaders.get(oldEntry.name, oldEntry.value), is(notNullValue()));

        ByteBuf spareEncode = Unpooled.buffer();
        try {
            encode(spareEncode, encHeaders);
        } finally {
            spareEncode.release();
        }
        verifyRequiredInsertCount(5);
        verifyKnownReceivedCount(0);

        final int idx = encDynamicTable.getEntryIndex(oldEntry.name, oldEntry.value);
        assertThat(idx, greaterThanOrEqualTo(0));
        assertThat(encDynamicTable.requiresDuplication(idx, oldEntry.size()), is(true));

        resetState();
        stateSyncStrategyAckNextInsert = true;

        encHeaders.add(oldEntry.name, oldEntry.value);
        encode(out, encHeaders); // duplicate but not add to the header block
        verifyRequiredInsertCount(6);
        decode(out, decHeaders);
        verifyKnownReceivedCount(6);

        assertThat(decDynamicTable.insertCount(), is(6));
        assertThat(decHeaders.size(), is(1));
        verifyDecodedHeader(oldEntry.name, oldEntry.value);

        // Now encode again to refer to the duplicated entry
        resetState();

        encHeaders.add(oldEntry.name, oldEntry.value);
        encode(out, encHeaders);
        verifyRequiredInsertCount(6);
        decode(out, decHeaders);
        verifyKnownReceivedCount(6);

        assertThat(decDynamicTable.insertCount(), is(6));
        assertThat(decHeaders.size(), is(1));
        verifyDecodedHeader(oldEntry.name, oldEntry.value);
    }

    @Test
    public void duplicateWithBlockedStreams() throws Exception {
        setup(256, 100, 50);
        // Do not ack any add so entries are not evicted from the table just marked for eviction hence leveraging
        // duplicate path
        stateSyncStrategyAckNextInsert = false;

        addEncodeHeader("foo", "bar", 5);
        QpackHeaderField oldEntry = new QpackHeaderField("foo0", "bar");
        assertThat(encHeaders.get(oldEntry.name, oldEntry.value), is(notNullValue()));

        ByteBuf spareEncode = Unpooled.buffer();
        try {
            // This header block is never decoded and so never acknowledged. Use another stream, as the decoder
            // acknowledges the header blocks of a stream in order.
            encode(spareEncode, encHeaders, 3);
        } finally {
            spareEncode.release();
        }
        verifyRequiredInsertCount(5);
        verifyKnownReceivedCount(0);

        final int idx = encDynamicTable.getEntryIndex(oldEntry.name, oldEntry.value);
        assertThat(idx, greaterThanOrEqualTo(0));
        assertThat(encDynamicTable.requiresDuplication(idx, oldEntry.size()), is(true));

        resetState();
        stateSyncStrategyAckNextInsert = true;

        encHeaders.add(oldEntry.name, oldEntry.value);
        encode(out, encHeaders);
        verifyRequiredInsertCount(6);

        drainNextSuspendedEncoderInstruction();
        decode(out, decHeaders);
        assertThat(decDynamicTable.insertCount(), is(0));
        verifyKnownReceivedCount(0);

        drainAllSuspendedEncoderInstructions();
        assertThat(decDynamicTable.insertCount(), is(6));
        verifyKnownReceivedCount(6);
        assertThat(decHeaders.size(), is(1));
        verifyDecodedHeader(oldEntry.name, oldEntry.value);
    }

    @Test
    public void unacknowledgedEntryNotReferencedWithoutBlockedStreams() throws Exception {
        setup(128, 0);
        // The decoder does not acknowledge the insert (yet), e.g. the Insert Count Increment is still in flight.
        stateSyncStrategyAckNextInsert = false;

        encHeaders.add("foo", "bar");
        encode(out, encHeaders);
        assertThat(encDynamicTable.insertCount(), is(1));
        decode(out, decHeaders);
        verifyDecodedHeader("foo", "bar");

        // SETTINGS_QPACK_BLOCKED_STREAMS is 0, so the next field section must not reference the entry that is not
        // acknowledged yet, as the stream could become blocked.
        // See https://www.rfc-editor.org/rfc/rfc9204.html#section-2.1.2
        resetState();
        encHeaders.add("foo", "bar");
        encode(out, encHeaders);
        assertThat("Required Insert Count", out.getByte(0), is((byte) 0));
        decode(out, decHeaders);
        verifyDecodedHeader("foo", "bar");

        // Once acknowledged the entry is used.
        encoder.insertCountIncrement(1);
        resetState();
        encHeaders.add("foo", "bar");
        encode(out, encHeaders);
        verifyRequiredInsertCount(1);
        assertThat("Required Insert Count", out.getByte(0), is((byte) (1 % (2 * maxEntries) + 1)));
        decode(out, decHeaders);
        verifyDecodedHeader("foo", "bar");
    }

    @Test
    public void unacknowledgedEntryReferencesRespectMaxBlockedStreams() throws Exception {
        setup(128, 2);

        int sectionsReferencingUnacknowledgedEntries = 0;
        for (int i = 0; i < 3; i++) {
            resetState();
            encHeaders.add("foo", "bar");
            encode(out, encHeaders);
            // Nothing was acknowledged by the decoder, so every field section with a Required Insert Count may
            // block.
            if (out.getByte(0) != 0) {
                sectionsReferencingUnacknowledgedEntries++;
            }
        }
        drainAllSuspendedEncoderInstructions();
        assertThat(sectionsReferencingUnacknowledgedEntries, lessThanOrEqualTo(2));
    }

    private void testDynamicTableIndexed(CharSequence name, CharSequence value) throws Exception {
        encHeaders.add(name, value);
        encode(out, encHeaders);
        verifyRequiredInsertCount(headersAdded);
        verifyKnownReceivedCount(headersAdded);

        decode(out, decHeaders);
        assertThat(decDynamicTable.insertCount(), is(headersAdded));
        assertThat(decHeaders.size(), is(1));
        verifyDecodedHeader(name, value);

        // Encode again to refer to dynamic table
        out.clear();
        decHeaders.clear();

        encode(out, encHeaders);
        verifyRequiredInsertCount(headersAdded);
        verifyKnownReceivedCount(headersAdded);

        decode(out, decHeaders);
        assertThat(decDynamicTable.insertCount(), is(headersAdded));
        assertThat(decHeaders.size(), is(1));
        verifyDecodedHeader(name, value);
    }

    private void testDynamicTableIndexedWithBlockedStreams(CharSequence name, CharSequence value) throws Exception {
        encHeaders.add(name, value);
        encode(out, encHeaders);
        verifyRequiredInsertCount(headersAdded);

        verifyKnownReceivedCount(headersAdded - 1);
        assertThat(decDynamicTable.insertCount(), is(headersAdded - 1));

        drainNextSuspendedEncoderInstruction();

        decode(out, decHeaders);
        drainAllSuspendedEncoderInstructions();
        assertThat(decDynamicTable.insertCount(), is(headersAdded));
        verifyKnownReceivedCount(headersAdded);

        assertThat(decHeaders.size(), is(1));
        verifyDecodedHeader(name, value);
    }

    @Test
    public void staticTableOnly() throws Exception {
        setup(0, 0);

        encHeaders.add(":authority", "netty.quic"); // name only
        encHeaders.add(":path", "/"); // name & value
        encHeaders.add(":method", "GET"); // name & value with few options per name
        encHeaders.add(":status", "417"); // name & multiple values but value is missing
        encHeaders.add("x-qpack-draft", "19");

        encode(out, encHeaders);
        decode(out, decHeaders);

        assertThat(decHeaders.size(), is(5));
        verifyDecodedHeader(":authority", "netty.quic");
        verifyDecodedHeader(":path", "/");
        verifyDecodedHeader(":method", "GET");
        verifyDecodedHeader(":status", "417");
        verifyDecodedHeader("x-qpack-draft", "19");
    }

    @Test
    public void sectionAcknowledgmentWithoutDynamicTableThrowsQpackException() throws Exception {
        setup(0, 0);

        // A peer must not send a Section Acknowledgment when the dynamic table is disabled
        // (https://www.rfc-editor.org/rfc/rfc9204.html#section-4.4.1). This must be reported as a
        // QpackException rather than allowed to throw a NullPointerException.
        assertThrows(QpackException.class, () -> encoder.sectionAcknowledgment(1));
    }

    @Test
    public void decoderThrowsOnInvalidInput() throws Exception {
        setup(0, 0);

        encHeaders.add(":authority", "netty.quic"); // name only
        encode(out, encHeaders);
        // Add empty byte to the end of the buffer. This should trigger an exception in the decoder.
        out.writeByte(0);

        assertThrows(QpackException.class, () -> decode(out, decHeaders));
    }

    @Test
    public void sensitiveHeaderIsNotInsertedIntoDynamicTable() throws Exception {
        sensitivityDetector = (name, value) -> "authorization".contentEquals(name);
        setup(128, 0);

        encHeaders.add("authorization", "Bearer secret");
        encHeaders.add("foo", "bar");
        encode(out, encHeaders);

        // Only the non-sensitive sibling should consume a dynamic-table slot.
        verifyRequiredInsertCount(1);
        assertThat("Sensitive header must not be inserted into the encoder dynamic table.",
                encDynamicTable.getEntryIndex("authorization", "Bearer secret"),
                is(QpackEncoderDynamicTable.NOT_FOUND));
        assertThat("Non-sensitive header must still be inserted into the encoder dynamic table.",
                encDynamicTable.getEntryIndex("foo", "bar"), greaterThanOrEqualTo(0));

        decode(out, decHeaders);
        assertThat(decDynamicTable.insertCount(), is(1));
        assertThat(decHeaders.size(), is(2));
        verifyDecodedHeader("authorization", "Bearer secret");
        verifyDecodedHeader("foo", "bar");
    }

    @Test
    public void sensitiveHeaderWithStaticExactMatchUsesIndexedStatic() throws Exception {
        sensitivityDetector = QpackSensitivityDetector.ALWAYS_SENSITIVE;
        setup(128, 0);

        encHeaders.add(":method", "GET");
        encode(out, encHeaders);

        verifyRequiredInsertCount(0);
        assertThat("No dynamic-table insert expected for sensitive static exact match.",
                encDynamicTable.insertCount(), is(0));

        // First literal byte (byte 2) is an indexed-field-line with T=1.
        assertThat("Section prefix required_insert_count byte must be 0.", (int) out.getByte(0), is(0));
        assertThat("Section prefix delta_base byte must be 0.",            (int) out.getByte(1), is(0));
        int firstLiteralByte = out.getByte(2) & 0xFF;
        assertThat("Indexed-static-reference literal must start with 0b11 prefix.",
                firstLiteralByte & 0b1100_0000, is(0b1100_0000));

        decode(out, decHeaders);
        assertThat(decDynamicTable.insertCount(), is(0));
        assertThat(decHeaders.size(), is(1));
        verifyDecodedHeader(":method", "GET");
    }

    @Test
    public void sensitiveHeaderWithStaticNameRefSetsNeverIndexBit() throws Exception {
        sensitivityDetector = QpackSensitivityDetector.ALWAYS_SENSITIVE;
        setup(128, 0);

        encHeaders.add(":authority", "netty.quic");
        encode(out, encHeaders);

        verifyRequiredInsertCount(0);
        assertThat("No dynamic-table insert expected for sensitive header.",
                encDynamicTable.insertCount(), is(0));

        // Layout 0 1 N T NameIndex(4+); N is bit 5, T is bit 4 (=1 for static).
        int firstLiteralByte = out.getByte(2) & 0xFF;
        assertThat("High two bits must be 01 for literal-with-name-ref.",
                firstLiteralByte & 0b1100_0000, is(0b0100_0000));
        assertThat("Never-Indexed (N) bit must be set for sensitive header.",
                firstLiteralByte & 0b0010_0000, is(0b0010_0000));
        assertThat("T bit must be 1 (static table).",
                firstLiteralByte & 0b0001_0000, is(0b0001_0000));

        decode(out, decHeaders);
        assertThat(decDynamicTable.insertCount(), is(0));
        assertThat(decHeaders.size(), is(1));
        verifyDecodedHeader(":authority", "netty.quic");
    }

    @Test
    public void sensitiveHeaderWithLiteralNameSetsNeverIndexBit() throws Exception {
        sensitivityDetector = QpackSensitivityDetector.ALWAYS_SENSITIVE;
        setup(128, 0);

        encHeaders.add("x-secret", "shhh");
        encode(out, encHeaders);

        verifyRequiredInsertCount(0);
        assertThat("No dynamic-table insert expected for sensitive header.",
                encDynamicTable.insertCount(), is(0));

        // Layout 0 0 1 N H NameLen(3+); N is bit 4, H is bit 3 (=1, Huffman).
        int firstLiteralByte = out.getByte(2) & 0xFF;
        assertThat("High three bits must be 001 for literal-with-literal-name.",
                firstLiteralByte & 0b1110_0000, is(0b0010_0000));
        assertThat("Never-Indexed (N) bit must be set for sensitive header.",
                firstLiteralByte & 0b0001_0000, is(0b0001_0000));

        decode(out, decHeaders);
        assertThat(decDynamicTable.insertCount(), is(0));
        assertThat(decHeaders.size(), is(1));
        verifyDecodedHeader("x-secret", "shhh");
    }

    @Test
    public void encoderTableCapacityIsCappedLocally() throws Exception {
        // The peer advertises the largest possible capacity, the encoder must still only use its local maximum.
        setup(QpackUtil.MAX_HEADER_TABLE_SIZE, 0, 10, 4096L);
        assertThat(encDynamicTable.capacity(), is(4096L));
        // The capped capacity is also what the peer is told to use.
        assertThat(decDynamicTable.capacity(), is(4096L));

        String value = new String(new char[100]).replace('\0', 'v');
        for (int i = 0; i < 1000; i++) {
            // Encode every field line twice, so the second one refers to the dynamic table.
            for (int j = 0; j < 2; j++) {
                resetState();
                encHeaders.add("x-request-" + i, value);
                encode(out, encHeaders);
                decode(out, decHeaders);
                assertThat(decHeaders.size(), is(1));
                verifyDecodedHeader("x-request-" + i, value);
                assertThat("Encoder dynamic table exceeds local capacity.",
                        encDynamicTable.size(), lessThanOrEqualTo(4096L));
            }
        }
        // The dynamic table was still used, entries were evicted rather than retained.
        assertThat(encDynamicTable.insertCount(), is(1000));
        assertThat(decDynamicTable.insertCount(), is(1000));
    }

    @Test
    public void encoderTableCapacityIsCappedByDefault() throws Exception {
        // Uses the same constructor as Http3ConnectionHandler.
        setup(QpackUtil.MAX_HEADER_TABLE_SIZE, 0, 10, null);
        assertThat(encDynamicTable.capacity(), is(QpackEncoder.DEFAULT_MAX_ENCODER_TABLE_CAPACITY));
        assertThat(decDynamicTable.capacity(), is(QpackEncoder.DEFAULT_MAX_ENCODER_TABLE_CAPACITY));
    }

    @Test
    public void encoderTableCapacityKeepsLowerPeerMaximumByDefault() throws Exception {
        setup(1024, 0, 10, null);
        assertThat(encDynamicTable.capacity(), is(1024L));
        assertThat(decDynamicTable.capacity(), is(1024L));
    }

    @Test
    public void entriesBelowDrainThresholdAreStillInserted() throws Exception {
        setup(QpackUtil.MAX_HEADER_TABLE_SIZE, 0, 10, 2048L);
        // Three of these (521 bytes each) stay below the 90% drain threshold, but leave too little room for a fourth.
        String value = new String(new char[479]).replace('\0', 'v');
        for (int i = 0; i < 10; i++) {
            resetState();
            encHeaders.add("x-header-" + i, value);
            encode(out, encHeaders);
            decode(out, decHeaders);
            assertThat(decHeaders.size(), is(1));
            verifyDecodedHeader("x-header-" + i, value);
        }
        assertThat(encDynamicTable.insertCount(), is(10));
        assertThat(decDynamicTable.insertCount(), is(10));
    }

    @Test
    public void entryLargerThanDrainThresholdDoesNotDesyncInsertCount() throws Exception {
        setup(65536, 0, 10, 512L);

        // Larger than 90% of the capacity, so the whole table is evicted once this is acknowledged.
        resetState();
        String bigValue = new String(new char[440]).replace('\0', 'b');
        encHeaders.add("x-big", bigValue);
        encode(out, encHeaders);
        decode(out, decHeaders);
        verifyDecodedHeader("x-big", bigValue);
        assertThat(encDynamicTable.size(), is(0L));

        for (int i = 0; i < 3; i++) {
            resetState();
            encHeaders.add("foo", "bar");
            encode(out, encHeaders);
            decode(out, decHeaders);
            assertThat(decHeaders.size(), is(1));
            verifyDecodedHeader("foo", "bar");
        }
        assertThat(encDynamicTable.insertCount(), is(decDynamicTable.insertCount()));
    }

    @Test
    public void noInsertWhenEncoderStreamIsNotWritable() throws Exception {
        setup(256, 0);
        ((EmbeddedQuicStreamChannel) attributes.encoderStream()).forceUnwritable(true);
        assertThat(attributes.encoderStream().isWritable(), is(false));

        encHeaders.add("foo", "bar");
        encode(out, encHeaders);
        assertThat(encDynamicTable.insertCount(), is(0));
        decode(out, decHeaders);
        verifyDecodedHeader("foo", "bar");
    }

    @Test
    public void insertWithDynamicNameReference() throws Exception {
        setup(256, 0);
        String[][] headers = { { "x-a", "1" }, { "x-b", "1" }, { "x-b", "2" }, { "x-a", "2" } };
        for (int i = 0; i < 2; i++) {
            for (String[] header : headers) {
                resetState();
                encHeaders.add(header[0], header[1]);
                encode(out, encHeaders);
                decode(out, decHeaders);
                assertThat(decHeaders.size(), is(1));
                verifyDecodedHeader(header[0], header[1]);
            }
        }
        assertThat(decDynamicTable.insertCount(), is(4));
    }

    private void resetState() {
        out.clear();
        encHeaders.clear();
        decHeaders.clear();
    }

    private void encode(ByteBuf buf, Http3Headers headers) {
        encode(buf, headers, 1);
    }

    private void encode(ByteBuf buf, Http3Headers headers, long streamId) {
        encoder.encodeHeaders(attributes, buf, DEFAULT, streamId, headers);
        assertThat("Parent channel closed.", parent.isActive(), is(true));
    }

    private void decode(ByteBuf buf, Http3Headers headers) throws QpackException {
        decoder.decode(attributes, 1, buf, buf.readableBytes(),
                new Http3HeadersSink(headers, 1024, false, false), () -> {
                    try {
                        decoder.decode(attributes, 1, buf, buf.readableBytes(),
                                new Http3HeadersSink(headers, 1024, false, false),
                                () -> {
                                    throw new IllegalStateException("Decode resumption suspended.");
                                });
                    } catch (QpackException e) {
                        throw new AssertionError("Decode failed.", e);
                    }
                });
        assertThat("Parent channel closed.", parent.isActive(), is(true));
    }

    private void verifyDecodedHeader(CharSequence name, CharSequence value) {
        assertThat(decHeaders.get(name), is(new AsciiString(value)));
    }

    private void drainAllSuspendedEncoderInstructions() throws Exception {
        Callable<Void> next;
        for (next = suspendedEncoderInstructions.poll(); next != null; next = suspendedEncoderInstructions.poll()) {
            next.call();
        }
    }

    private void drainNextSuspendedEncoderInstruction() throws Exception {
        Callable<Void> next = suspendedEncoderInstructions.poll();
        assertThat(next, is(notNullValue())); // dynamic table size instruction
        next.call();
    }

    private void setup(long dynamicTableSize, int maxBlockedStreams) throws Exception {
        setup(dynamicTableSize, maxBlockedStreams, 10);
    }

    private void setup(long maxTableCapacity, int maxBlockedStreams, int expectedTableFreePercentage) throws Exception {
        // Do not cap the encoder table locally, so these tests do not depend on the default limit.
        setup(maxTableCapacity, maxBlockedStreams, expectedTableFreePercentage, (Long) QpackUtil.MAX_HEADER_TABLE_SIZE);
    }

    private void setup(long maxTableCapacity, int maxBlockedStreams, int expectedTableFreePercentage,
                       @Nullable Long maxEncoderTableCapacity) throws Exception {
        attributes = new QpackAttributes(parent, false);
        Http3.setQpackAttributes(parent, attributes);
        maxEntries = Math.toIntExact(QpackUtil.maxEntries(maxTableCapacity));
        DefaultHttp3SettingsFrame localSettingsFrame = new DefaultHttp3SettingsFrame();
        localSettingsFrame.settings().put(HTTP3_SETTINGS_QPACK_MAX_TABLE_CAPACITY.id(), maxTableCapacity);
        localSettingsFrame.settings().put(HTTP3_SETTINGS_QPACK_BLOCKED_STREAMS.id(), (long) maxBlockedStreams);
        if (maxBlockedStreams > 0) {
            // section acknowledgment will implicitly ack insert count.
            stateSyncStrategyAckNextInsert = false;
        }
        when(syncStrategy.entryAdded(anyInt())).thenAnswer(__ -> stateSyncStrategyAckNextInsert);
        encDynamicTable = new QpackEncoderDynamicTable(16, expectedTableFreePercentage);
        decDynamicTable = new QpackDecoderDynamicTable();
        decoder = new QpackDecoder(maxTableCapacity, maxBlockedStreams, decDynamicTable, syncStrategy);
        encoder = maxEncoderTableCapacity == null ? new QpackEncoder(encDynamicTable, sensitivityDetector) :
                new QpackEncoder(encDynamicTable, sensitivityDetector, maxEncoderTableCapacity);
        if (maxBlockedStreams > 0) {
            suspendedEncoderInstructions = new LinkedBlockingQueue<>();
        }
        EmbeddedQuicStreamChannel encoderStream = (EmbeddedQuicStreamChannel) parent.createStream(UNIDIRECTIONAL,
                new ForwardWriteToReadOnOtherHandler(new QpackEncoderHandler(maxTableCapacity, decoder),
                        suspendedEncoderInstructions)).get();
        EmbeddedQuicStreamChannel decoderStream = (EmbeddedQuicStreamChannel) parent.createStream(UNIDIRECTIONAL,
                new ForwardWriteToReadOnOtherHandler(new QpackDecoderHandler(encoder))).get();
        attributes.encoderStream(encoderStream);
        attributes.decoderStream(decoderStream);
        encoder.configureDynamicTable(attributes, maxTableCapacity, maxBlockedStreams);
    }

    private void addEncodeHeader(String namePrefix, String value, int times) {
        for (int i = 0; i < times; i++) {
            encHeaders.add(namePrefix + i, value);
        }
    }

    private void verifyDecodedHeaders(String namePrefix, String value, int times) {
        for (int i = 0; i < times; i++) {
            verifyDecodedHeader(namePrefix + i, value);
        }
    }

    private void verifyRequiredInsertCount(int insertCount) {
        assertThat("Unexpected dynamic table insert count.",
                encDynamicTable.encodedRequiredInsertCount(encDynamicTable.insertCount()),
                is(insertCount == 0 ? 0 : insertCount % (2 * maxEntries) + 1));
    }

    private void verifyKnownReceivedCount(int receivedCount) {
        assertThat("Unexpected dynamic table known received count.", encDynamicTable.encodedKnownReceivedCount(),
                is(receivedCount == 0 ? 0 : receivedCount % (2 * maxEntries) + 1));
    }

    private static final class ForwardWriteToReadOnOtherHandler implements ChannelOutboundHandler {

        private final ChannelInboundHandler other;
        private final BlockingQueue<Callable<Void>> suspendQueue;

        ForwardWriteToReadOnOtherHandler(ChannelInboundHandler other) {
            this(other, null);
        }

        ForwardWriteToReadOnOtherHandler(ChannelInboundHandler other,
                                         @Nullable BlockingQueue<Callable<Void>> suspendQueue) {
            this.other = other;
            this.suspendQueue = suspendQueue;
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, CompletionHandler<Void> handler) {
            if (msg instanceof ByteBuf) {
                if (suspendQueue != null) {
                    suspendQueue.offer(() -> {
                        try {
                            other.channelRead(ctx, msg);
                        } catch (Exception e) {
                            handler.failure(e);
                            return null;
                        }
                        handler.success(null);
                        return null;
                    });
                } else {
                    try {
                        other.channelRead(ctx, msg);
                    } catch (Exception e) {
                        handler.failure(e);
                        return;
                    }
                    handler.success(null);
                }
            } else {
                ctx.write(msg, handler);
            }
        }
    }
}
