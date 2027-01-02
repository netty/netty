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
package io.netty.resolver.dns.mock;

import io.netty.handler.codec.dns.DnsRawRecord;
import io.netty.handler.codec.dns.DnsRecord;
import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.util.internal.UnstableApi;

import java.util.ArrayList;
import java.util.List;

import static io.netty.util.internal.ObjectUtil.checkNotNull;

/**
 * The answer of a {@link MockDnsServer} to a query: its response code, {@code NOERROR} unless set, and the records of
 * its answer and authority sections, none unless added. The server owns the records and releases them once the
 * response is written.
 */
@UnstableApi
public final class MockDnsAnswer {

    private DnsResponseCode code = DnsResponseCode.NOERROR;
    private final List<DnsRecord> answerRecords = new ArrayList<DnsRecord>();
    private final List<DnsRecord> authorityRecords = new ArrayList<DnsRecord>();

    /**
     * Sets the response code, {@code NOERROR} by default.
     *
     * @return {@code this}
     */
    public MockDnsAnswer code(DnsResponseCode code) {
        this.code = checkNotNull(code, "code");
        return this;
    }

    /**
     * Adds a record to the answer section.
     *
     * @return {@code this}
     */
    public MockDnsAnswer addAnswerRecord(DnsRecord record) {
        answerRecords.add(checkNotNull(record, "record"));
        return this;
    }

    /**
     * Adds a record to the authority section, such as the SOA record of a negative answer.
     *
     * @return {@code this}
     */
    public MockDnsAnswer addAuthorityRecord(DnsRecord record) {
        authorityRecords.add(checkNotNull(record, "record"));
        return this;
    }

    /**
     * Returns the response code.
     */
    public DnsResponseCode code() {
        return code;
    }

    /**
     * Returns the records of the answer section, in order.
     */
    public List<DnsRecord> answerRecords() {
        return answerRecords;
    }

    /**
     * Returns the records of the authority section, in order.
     */
    public List<DnsRecord> authorityRecords() {
        return authorityRecords;
    }

    /**
     * Returns a copy of this answer, with its own references to the records, to send since the server releases the
     * records once written.
     */
    MockDnsAnswer copy() {
        MockDnsAnswer copy = new MockDnsAnswer().code(code);
        for (DnsRecord record : answerRecords) {
            copy.addAnswerRecord(copy(record));
        }
        for (DnsRecord record : authorityRecords) {
            copy.addAuthorityRecord(copy(record));
        }
        return copy;
    }

    private static DnsRecord copy(DnsRecord record) {
        return record instanceof DnsRawRecord ? ((DnsRawRecord) record).retainedDuplicate() : record;
    }
}
