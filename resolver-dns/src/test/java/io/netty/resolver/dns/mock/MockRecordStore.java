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

import io.netty.handler.codec.dns.DefaultDnsRecordDecoder;
import io.netty.handler.codec.dns.DnsQuestion;
import io.netty.handler.codec.dns.DnsRawRecord;
import io.netty.handler.codec.dns.DnsRecord;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.handler.codec.dns.SvcParam;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.FutureListener;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import io.netty.util.internal.UnstableApi;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * A {@link MockDnsServer.RecordStore} answering with the records added to it: the records of the name and type of
 * the question, after the CNAMEs leading to that name, or else the SOA record of its zone in the authority section.
 * <p>
 * Records belong to {@link DeferredDnsAnswer}s. An answer waits for the {@link DeferredDnsAnswer}s of its question and
 * of its records: it is sent once the {@link DeferredDnsQuery} each one gives when queried is released, with the
 * records at that time, or with a response code. The records {@linkplain #add(DnsRecord) added} directly are released
 * as soon as queried.
 *
 * <h3>Answering with records</h3>
 * The CNAMEs leading to a name are followed within the answer, and a name without records gets the SOA record of its
 * zone:
 * <pre>{@code
 * MockRecordStore records = new MockRecordStore()
 *         .addCNAME("www.example.com.", 300, "example.com.")
 *         .addA("example.com.", 300, "192.0.2.1")
 *         .addSOA("example.com.", 300, "ns.example.com.", "admin.example.com.",
 *                 1, 3600, 600, 86400, 60);
 * MockDnsServer server = new MockDnsServer().store(records).start();
 * ...
 * server.stop();
 * records.clear(); // releases the records
 * }</pre>
 *
 * <h3>Deferring an answer</h3>
 * To observe a client before it gets an answer, the answer is sent once the test releases the query it received:
 * <pre>{@code
 * DeferredDnsAnswer aaaa = records.deferred().addAAAA("example.com.", 300, "2001:db8::1");
 * ... // the client queries example.com. AAAA
 * aaaa.queried().sync().getNow().release();
 * }</pre>
 * Deferring a CNAME record defers the answers through it, and deferring an SOA record the negative answers of its
 * zone. The records added to a single {@link DeferredDnsAnswer} are released together.
 *
 * <h3>Checking that queries are sent in parallel</h3>
 * Each query is deferred until all of them have been received:
 * <pre>{@code
 * DeferredDnsAnswer a = records.deferred().addA("example.com.", 300, "192.0.2.1");
 * DeferredDnsAnswer aaaa = records.deferred().addAAAA("example.com.", 300, "2001:db8::1");
 * ... // the client queries example.com. A and AAAA
 * DeferredDnsQuery aQuery = a.queried().sync().getNow();
 * DeferredDnsQuery aaaaQuery = aaaa.queried().sync().getNow();
 * aQuery.release();
 * aaaaQuery.release();
 * }</pre>
 *
 * <h3>Timeouts and failures</h3>
 * The queries of a type, for every name, can be left unanswered so that they time out, or answered with a response
 * code:
 * <pre>{@code
 * records.deferred(DnsRecordType.HTTPS); // never released
 * records.fail(DnsRecordType.A, DnsResponseCode.SERVFAIL);
 * }</pre>
 */
@UnstableApi
public final class MockRecordStore implements MockDnsServer.RecordStore {

    /**
     * The maximum number of CNAMEs followed within an answer, against CNAME loops in the records.
     */
    private static final int MAX_CNAME_CHAIN = 8;

    private final List<DeferredDnsAnswer> listOfDeferred = new ArrayList<DeferredDnsAnswer>();

    /**
     * Adds a record, answering the queries of its name and type. The store owns it and releases it when cleared.
     */
    public MockRecordStore add(DnsRecord record) {
        releaseWhenQueried(deferred().add(record), null);
        return this;
    }

    /**
     * Adds {@link MockDnsServer#a an A record}.
     */
    public MockRecordStore addA(String name, long ttl, String address) {
        return add(MockDnsServer.a(name, ttl, address));
    }

    /**
     * Adds {@link MockDnsServer#aaaa an AAAA record}.
     */
    public MockRecordStore addAAAA(String name, long ttl, String address) {
        return add(MockDnsServer.aaaa(name, ttl, address));
    }

    /**
     * Adds {@link MockDnsServer#mx an MX record}.
     */
    public MockRecordStore addMX(String name, long ttl, String exchange, int preference) {
        return add(MockDnsServer.mx(name, ttl, exchange, preference));
    }

    /**
     * Adds {@link MockDnsServer#txt a TXT record}.
     */
    public MockRecordStore addTXT(String name, long ttl, String txt) {
        return add(MockDnsServer.txt(name, ttl, txt));
    }

    /**
     * Adds {@link MockDnsServer#ns an NS record}.
     */
    public MockRecordStore addNS(String name, long ttl, String nameServer) {
        return add(MockDnsServer.ns(name, ttl, nameServer));
    }

    /**
     * Adds {@link MockDnsServer#ptr a PTR record}.
     */
    public MockRecordStore addPTR(String name, long ttl, String target) {
        return add(MockDnsServer.ptr(name, ttl, target));
    }

    /**
     * Adds {@link MockDnsServer#srv an SRV record}.
     */
    public MockRecordStore addSRV(String name, long ttl, int priority, int weight, int port, String target) {
        return add(MockDnsServer.srv(name, ttl, priority, weight, port, target));
    }

    /**
     * Adds {@link MockDnsServer#cname a CNAME record}.
     */
    public MockRecordStore addCNAME(String name, long ttl, String target) {
        return add(MockDnsServer.cname(name, ttl, target));
    }

    /**
     * Adds {@link MockDnsServer#dname a DNAME record}.
     */
    public MockRecordStore addDNAME(String name, long ttl, String target) {
        return add(MockDnsServer.dname(name, ttl, target));
    }

    /**
     * Adds {@link MockDnsServer#soa(String, long, long) an SOA record}.
     */
    public MockRecordStore addSOA(String name, long ttl, long minimum) {
        return add(MockDnsServer.soa(name, ttl, minimum));
    }

    /**
     * Adds {@link MockDnsServer#soa(String, long, String, String, long, int, int, int, long) an SOA record}.
     */
    public MockRecordStore addSOA(String name, long ttl, String primaryNameServer, String responsibleMailbox,
                                  long serial, int refresh, int retry, int expire, long minimum) {
        return add(MockDnsServer.soa(name, ttl, primaryNameServer, responsibleMailbox, serial, refresh, retry, expire,
                minimum));
    }

    /**
     * Adds {@link MockDnsServer#https an HTTPS record}.
     */
    public MockRecordStore addHTTPS(String name, long ttl, int priority, String target, SvcParam... params) {
        return add(MockDnsServer.https(name, ttl, priority, target, params));
    }

    /**
     * Adds {@link MockDnsServer#svcb an SVCB record}.
     */
    public MockRecordStore addSVCB(String name, long ttl, int priority, String target, SvcParam... params) {
        return add(MockDnsServer.svcb(name, ttl, priority, target, params));
    }

    /**
     * Answers the queries of {@code type}, and the answers holding a record of {@code type}, with {@code code} and no
     * records.
     */
    public MockRecordStore fail(DnsRecordType type, DnsResponseCode code) {
        releaseWhenQueried(deferred(type), code);
        return this;
    }

    /**
     * Returns new deferred records: the answers to the queries of their names and types, and the answers holding one
     * of them, are sent once released.
     */
    public synchronized DeferredDnsAnswer deferred() {
        DeferredDnsAnswer answer = new DeferredDnsAnswer(null);
        listOfDeferred.add(answer);
        return answer;
    }

    /**
     * Defers the answers to the queries of {@code type}, and the answers holding a record of {@code type}, for every
     * name.
     */
    public synchronized DeferredDnsAnswer deferred(DnsRecordType type) {
        DeferredDnsAnswer answer = new DeferredDnsAnswer(type);
        listOfDeferred.add(answer);
        return answer;
    }

    /**
     * Removes and releases the records added to the store, and removes the deferrals.
     */
    public synchronized void clear() {
        for (DeferredDnsAnswer answer : listOfDeferred) {
            answer.releaseRecords();
        }
        listOfDeferred.clear();
    }

    @Override
    public Future<MockDnsAnswer> answer(final DnsQuestion question) {
        Promise<MockDnsAnswer> answer = ImmediateEventExecutor.INSTANCE.newPromise();
        List<DeferredDnsQuery> queries = new ArrayList<DeferredDnsQuery>();
        for (DeferredDnsAnswer deferredBy : deferredBy(question, lookup(question))) {
            queries.add(deferredBy.defer());
        }
        sendWhenReleased(question, queries, 0, null, answer);
        return answer;
    }

    /**
     * Sends the answer once the {@code queries} from {@code index} are released, with the first response code given.
     */
    private void sendWhenReleased(final DnsQuestion question, final List<DeferredDnsQuery> queries, final int index,
                                  final DnsResponseCode code, final Promise<MockDnsAnswer> answer) {
        if (index == queries.size()) {
            answer.setSuccess(code != null ? new MockDnsAnswer().code(code) : lookup(question).copy());
            return;
        }
        final Future<DnsResponseCode> released = queries.get(index).released();
        released.addListener(f -> sendWhenReleased(question, queries, index + 1,
                code != null ? code : released.getNow(), answer));
    }

    private static void releaseWhenQueried(DeferredDnsAnswer answer, final DnsResponseCode code) {
        answer.queried().addListener((FutureListener<DeferredDnsQuery>) f -> {
            if (code == null) {
                f.getNow().release();
            } else {
                f.getNow().release(code);
            }
        });
    }

    private synchronized MockDnsAnswer lookup(DnsQuestion question) {
        MockDnsAnswer answer = new MockDnsAnswer();
        String name = absolute(question.name());
        for (int i = 0; i < MAX_CNAME_CHAIN; i++) {
            List<DnsRecord> found = records(name, question.type());
            if (!found.isEmpty()) {
                for (DnsRecord record : found) {
                    answer.addAnswerRecord(record);
                }
                break;
            }
            List<DnsRecord> cnames = records(name, DnsRecordType.CNAME);
            if (cnames.isEmpty()) {
                addSoa(name, answer);
                break;
            }
            DnsRawRecord cname = (DnsRawRecord) cnames.get(0);
            answer.addAnswerRecord(cname);
            name = absolute(DefaultDnsRecordDecoder.decodeName(cname.content().duplicate()));
        }
        return answer;
    }

    private void addSoa(String name, MockDnsAnswer answer) {
        for (String zone = name; !zone.isEmpty(); zone = zone.substring(zone.indexOf('.') + 1)) {
            List<DnsRecord> soa = records(zone, DnsRecordType.SOA);
            if (!soa.isEmpty()) {
                answer.addAuthorityRecord(soa.get(0));
                return;
            }
        }
    }

    private List<DnsRecord> records(String name, DnsRecordType type) {
        List<DnsRecord> records = new ArrayList<DnsRecord>();
        for (DeferredDnsAnswer answer : listOfDeferred) {
            for (DnsRecord record : answer.records) {
                if (record.type() == type && absolute(record.name()).equals(name)) {
                    records.add(record);
                }
            }
        }
        return records;
    }

    private synchronized Set<DeferredDnsAnswer> deferredBy(DnsQuestion question, MockDnsAnswer answer) {
        Set<DeferredDnsAnswer> deferredBy = new LinkedHashSet<DeferredDnsAnswer>();
        addDeferredBy(question.name(), question.type(), deferredBy);
        for (List<DnsRecord> section : Arrays.asList(answer.answerRecords(), answer.authorityRecords())) {
            for (DnsRecord record : section) {
                addDeferredBy(record.name(), record.type(), deferredBy);
            }
        }
        return deferredBy;
    }

    private void addDeferredBy(String name, DnsRecordType type, Set<DeferredDnsAnswer> deferredBy) {
        for (DeferredDnsAnswer answer : listOfDeferred) {
            boolean holds = type == answer.anyNameType;
            for (DnsRecord record : answer.records) {
                holds |= record.type() == type && absolute(record.name()).equals(absolute(name));
            }
            if (holds) {
                deferredBy.add(answer);
            }
        }
    }

    private static String absolute(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".") ? lower : lower + '.';
    }
}
