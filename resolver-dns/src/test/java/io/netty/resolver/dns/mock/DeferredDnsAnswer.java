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

import io.netty.handler.codec.dns.DnsRecord;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.SvcParam;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import io.netty.util.internal.UnstableApi;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Records of a {@link MockRecordStore}, or a record type for every name, whose answers are deferred: the answers to the
 * queries of their names and types, and the answers holding one of their records, wait for the
 * {@link DeferredDnsQuery} given once {@linkplain #queried() queried} to be released.
 * <p>
 * It is created by the store: {@link MockRecordStore#deferred()} for the records added to it, released together, and
 * {@link MockRecordStore#deferred(DnsRecordType)} for a record type, for every name:
 * <pre>{@code
 * DeferredDnsAnswer deferred = records.deferred()
 *         .add(MockDnsServer.a("example.com.", 300, "192.0.2.1"))
 *         .add(MockDnsServer.aaaa("example.com.", 300, "2001:db8::1"));
 * ... // the client queries example.com. A or AAAA
 * DeferredDnsQuery query = deferred.queried().sync().getNow();
 * query.release();
 * }</pre>
 */
@UnstableApi
public final class DeferredDnsAnswer {

    /**
     * The record type deferred for every name, or {@code null}.
     */
    final DnsRecordType anyNameType;
    final List<DnsRecord> records = new CopyOnWriteArrayList<DnsRecord>();
    private final Promise<DeferredDnsQuery> queried = ImmediateEventExecutor.INSTANCE.newPromise();

    DeferredDnsAnswer(DnsRecordType anyNameType) {
        this.anyNameType = anyNameType;
    }

    /**
     * Adds a record, whose answers are deferred with this. The store owns it and releases it when cleared.
     */
    public DeferredDnsAnswer add(DnsRecord record) {
        records.add(record);
        return this;
    }

    /**
     * Adds {@link MockDnsServer#a an A record}.
     */
    public DeferredDnsAnswer addA(String name, long ttl, String address) {
        return add(MockDnsServer.a(name, ttl, address));
    }

    /**
     * Adds {@link MockDnsServer#aaaa an AAAA record}.
     */
    public DeferredDnsAnswer addAAAA(String name, long ttl, String address) {
        return add(MockDnsServer.aaaa(name, ttl, address));
    }

    /**
     * Adds {@link MockDnsServer#mx an MX record}.
     */
    public DeferredDnsAnswer addMX(String name, long ttl, String exchange, int preference) {
        return add(MockDnsServer.mx(name, ttl, exchange, preference));
    }

    /**
     * Adds {@link MockDnsServer#txt a TXT record}.
     */
    public DeferredDnsAnswer addTXT(String name, long ttl, String txt) {
        return add(MockDnsServer.txt(name, ttl, txt));
    }

    /**
     * Adds {@link MockDnsServer#ns an NS record}.
     */
    public DeferredDnsAnswer addNS(String name, long ttl, String nameServer) {
        return add(MockDnsServer.ns(name, ttl, nameServer));
    }

    /**
     * Adds {@link MockDnsServer#ptr a PTR record}.
     */
    public DeferredDnsAnswer addPTR(String name, long ttl, String target) {
        return add(MockDnsServer.ptr(name, ttl, target));
    }

    /**
     * Adds {@link MockDnsServer#srv an SRV record}.
     */
    public DeferredDnsAnswer addSRV(String name, long ttl, int priority, int weight, int port, String target) {
        return add(MockDnsServer.srv(name, ttl, priority, weight, port, target));
    }

    /**
     * Adds {@link MockDnsServer#cname a CNAME record}.
     */
    public DeferredDnsAnswer addCNAME(String name, long ttl, String target) {
        return add(MockDnsServer.cname(name, ttl, target));
    }

    /**
     * Adds {@link MockDnsServer#dname a DNAME record}.
     */
    public DeferredDnsAnswer addDNAME(String name, long ttl, String target) {
        return add(MockDnsServer.dname(name, ttl, target));
    }

    /**
     * Adds {@link MockDnsServer#soa(String, long, long) an SOA record}.
     */
    public DeferredDnsAnswer addSOA(String name, long ttl, long minimum) {
        return add(MockDnsServer.soa(name, ttl, minimum));
    }

    /**
     * Adds {@link MockDnsServer#soa(String, long, String, String, long, int, int, int, long) an SOA record}.
     */
    public DeferredDnsAnswer addSOA(String name, long ttl, String primaryNameServer, String responsibleMailbox,
                                  long serial, int refresh, int retry, int expire, long minimum) {
        return add(MockDnsServer.soa(name, ttl, primaryNameServer, responsibleMailbox, serial, refresh, retry, expire,
                minimum));
    }

    /**
     * Adds {@link MockDnsServer#https an HTTPS record}.
     */
    public DeferredDnsAnswer addHTTPS(String name, long ttl, int priority, String target, SvcParam... params) {
        return add(MockDnsServer.https(name, ttl, priority, target, params));
    }

    /**
     * Adds {@link MockDnsServer#svcb an SVCB record}.
     */
    public DeferredDnsAnswer addSVCB(String name, long ttl, int priority, String target, SvcParam... params) {
        return add(MockDnsServer.svcb(name, ttl, priority, target, params));
    }

    /**
     * Returns a future completed once a query is deferred by this, with the {@link DeferredDnsQuery} releasing it.
     */
    public Future<DeferredDnsQuery> queried() {
        return queried;
    }

    /**
     * Defers a query, and returns the {@link DeferredDnsQuery} it waits for, created by the first one.
     */
    synchronized DeferredDnsQuery defer() {
        if (!queried.isDone()) {
            queried.setSuccess(new DeferredDnsQuery());
        }
        return queried.getNow();
    }

    void releaseRecords() {
        for (DnsRecord record : records) {
            ReferenceCountUtil.release(record);
        }
        records.clear();
    }
}
