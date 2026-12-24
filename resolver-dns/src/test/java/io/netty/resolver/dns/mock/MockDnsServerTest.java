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

import io.netty.handler.codec.dns.DnsQuestion;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.handler.codec.dns.ProtocolId;
import io.netty.handler.codec.dns.SvcParam;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.xbill.DNS.AAAARecord;
import org.xbill.DNS.ARecord;
import org.xbill.DNS.CNAMERecord;
import org.xbill.DNS.DClass;
import org.xbill.DNS.DNAMERecord;
import org.xbill.DNS.Flags;
import org.xbill.DNS.HTTPSRecord;
import org.xbill.DNS.MXRecord;
import org.xbill.DNS.Message;
import org.xbill.DNS.NSRecord;
import org.xbill.DNS.Name;
import org.xbill.DNS.PTRRecord;
import org.xbill.DNS.Rcode;
import org.xbill.DNS.Record;
import org.xbill.DNS.SOARecord;
import org.xbill.DNS.SRVRecord;
import org.xbill.DNS.SVCBBase;
import org.xbill.DNS.SVCBRecord;
import org.xbill.DNS.Section;
import org.xbill.DNS.SimpleResolver;
import org.xbill.DNS.TXTRecord;
import org.xbill.DNS.Type;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests {@link MockDnsServer} with the dnsjava client, so that its answers are checked without Netty.
 */
public class MockDnsServerTest {

    private MockDnsServer server;

    @AfterEach
    public void tearDown() throws Exception {
        if (server != null) {
            server.stop();
        }
    }

    @Test
    public void testARecord() throws Exception {
        start(question -> MockDnsServer.answer(MockDnsServer.a("netty.io", 100, "10.0.0.1")));

        ARecord record = (ARecord) answer("netty.io.", Type.A);

        assertThat(record.getName().toString()).isEqualTo("netty.io.");
        assertThat(record.getTTL()).isEqualTo(100);
        assertThat(record.getAddress()).isEqualTo(InetAddress.getByName("10.0.0.1"));
    }

    @Test
    public void testAaaaRecord() throws Exception {
        start(question -> MockDnsServer.answer(MockDnsServer.aaaa("netty.io", 100, "::1")));

        AAAARecord record = (AAAARecord) answer("netty.io.", Type.AAAA);

        assertThat(record.getAddress()).isEqualTo(InetAddress.getByName("::1"));
    }

    @Test
    public void testMxRecord() throws Exception {
        start(question -> MockDnsServer.answer(MockDnsServer.mx("netty.io", 100, "mail.netty.io", 10)));

        MXRecord record = (MXRecord) answer("netty.io.", Type.MX);

        assertThat(record.getPriority()).isEqualTo(10);
        assertThat(record.getTarget().toString()).isEqualTo("mail.netty.io.");
    }

    @Test
    public void testTxtRecord() throws Exception {
        start(question -> MockDnsServer.answer(MockDnsServer.txt("netty.io", 100, "netty is awesome")));

        TXTRecord record = (TXTRecord) answer("netty.io.", Type.TXT);

        assertThat(record.getStrings()).containsExactly("netty is awesome");
    }

    @Test
    public void testTxtRecordTooLong() {
        char[] chars = new char[256];
        Arrays.fill(chars, 'a');

        assertThatThrownBy(() -> MockDnsServer.txt("netty.io", 100, new String(chars)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void testSrvRecord() throws Exception {
        start(question -> MockDnsServer.answer(
                MockDnsServer.srv("_svc._tcp.netty.io", 100, 10, 1, 80, "svc.netty.io")));

        SRVRecord record = (SRVRecord) answer("_svc._tcp.netty.io.", Type.SRV);

        assertThat(record.getName().toString()).isEqualTo("_svc._tcp.netty.io.");
        assertThat(record.getPriority()).isEqualTo(10);
        assertThat(record.getWeight()).isEqualTo(1);
        assertThat(record.getPort()).isEqualTo(80);
        assertThat(record.getTarget().toString()).isEqualTo("svc.netty.io.");
    }

    @Test
    public void testPtrRecord() throws Exception {
        start(question -> MockDnsServer.answer(MockDnsServer.ptr("1.0.0.10.in-addr.arpa", 100, "netty.io")));

        PTRRecord record = (PTRRecord) answer("1.0.0.10.in-addr.arpa.", Type.PTR);

        assertThat(record.getTarget().toString()).isEqualTo("netty.io.");
    }

    @Test
    public void testCnameRecord() throws Exception {
        start(question -> MockDnsServer.answer(MockDnsServer.cname("netty.io", 100, "cname.netty.io")));

        CNAMERecord record = (CNAMERecord) answer("netty.io.", Type.CNAME);

        assertThat(record.getName().toString()).isEqualTo("netty.io.");
        assertThat(record.getTarget().toString()).isEqualTo("cname.netty.io.");
    }

    @Test
    public void testNsRecord() throws Exception {
        start(question -> MockDnsServer.answer(MockDnsServer.ns("netty.io", 100, "ns.netty.io")));

        NSRecord record = (NSRecord) answer("netty.io.", Type.NS);

        assertThat(record.getName().toString()).isEqualTo("netty.io.");
        assertThat(record.getTarget().toString()).isEqualTo("ns.netty.io.");
    }

    @Test
    public void testDnameRecord() throws Exception {
        start(question -> MockDnsServer.answer(MockDnsServer.dname("netty.io", 100, "dname.netty.io")));

        DNAMERecord record = (DNAMERecord) answer("netty.io.", Type.DNAME);

        assertThat(record.getName().toString()).isEqualTo("netty.io.");
        assertThat(record.getTarget().toString()).isEqualTo("dname.netty.io.");
    }

    @Test
    public void testHttpsRecord() throws Exception {
        start(question -> MockDnsServer.answer(MockDnsServer.https("netty.io", 100, 1, "svc.netty.io.",
                new SvcParam.Mandatory(Collections.singletonList(SvcParam.ALPN)),
                new SvcParam.Alpn(Arrays.asList(ProtocolId.H2, ProtocolId.H3)),
                SvcParam.NoDefaultAlpn.INSTANCE,
                new SvcParam.Port(8443),
                new SvcParam.Ipv4Hint(Collections.singletonList((Inet4Address) InetAddress.getByName("192.0.2.1"))),
                new SvcParam.Ech(new byte[] { 1, 2, 3 }),
                new SvcParam.Ipv6Hint(Collections.singletonList(
                        (Inet6Address) InetAddress.getByName("2001:db8::1"))))));

        HTTPSRecord record = (HTTPSRecord) answer("netty.io.", Type.HTTPS);

        assertThat(record.getTTL()).isEqualTo(100);
        assertThat(record.getSvcPriority()).isEqualTo(1);
        assertThat(record.getTargetName().toString()).isEqualTo("svc.netty.io.");
        assertThat(((SVCBBase.ParameterMandatory) record.getSvcParamValue(SVCBBase.MANDATORY)).getValues())
                .containsExactly(SVCBBase.ALPN);
        assertThat(((SVCBBase.ParameterAlpn) record.getSvcParamValue(SVCBBase.ALPN)).getValues())
                .containsExactly("h2", "h3");
        assertThat(record.getSvcParamValue(SVCBBase.NO_DEFAULT_ALPN)).isNotNull();
        assertThat(((SVCBBase.ParameterPort) record.getSvcParamValue(SVCBBase.PORT)).getPort()).isEqualTo(8443);
        assertThat(((SVCBBase.ParameterIpv4Hint) record.getSvcParamValue(SVCBBase.IPV4HINT)).getAddresses())
                .containsExactly((Inet4Address) InetAddress.getByName("192.0.2.1"));
        assertThat(((SVCBBase.ParameterEch) record.getSvcParamValue(SVCBBase.ECH)).getData())
                .containsExactly(1, 2, 3);
        assertThat(((SVCBBase.ParameterIpv6Hint) record.getSvcParamValue(SVCBBase.IPV6HINT)).getAddresses())
                .containsExactly((Inet6Address) InetAddress.getByName("2001:db8::1"));
    }

    @Test
    public void testHttpsAliasModeRecord() throws Exception {
        start(question -> MockDnsServer.answer(MockDnsServer.https("netty.io", 100, 0, "alias.netty.io.")));

        HTTPSRecord record = (HTTPSRecord) answer("netty.io.", Type.HTTPS);

        assertThat(record.getSvcPriority()).isZero();
        assertThat(record.getTargetName().toString()).isEqualTo("alias.netty.io.");
        assertThat(record.getSvcParamKeys()).isEmpty();
    }

    @Test
    public void testSvcbRecord() throws Exception {
        start(question -> MockDnsServer.answer(MockDnsServer.svcb("_dns.netty.io", 100, 1, ".",
                new SvcParam.Port(853))));

        SVCBRecord record = (SVCBRecord) answer("_dns.netty.io.", Type.SVCB);

        assertThat(record.getSvcPriority()).isEqualTo(1);
        assertThat(record.getTargetName().toString()).isEqualTo(".");
        assertThat(((SVCBBase.ParameterPort) record.getSvcParamValue(SVCBBase.PORT)).getPort()).isEqualTo(853);
    }

    @Test
    public void testAuthoritySoaRecord() throws Exception {
        start(question -> ImmediateEventExecutor.INSTANCE.newSucceededFuture(new MockDnsAnswer().addAuthorityRecord(
                MockDnsServer.soa("netty.io", 300, "ns.netty.io", "admin.netty.io", 2026113001L, 7200, 3600, 1209600,
                        60))));

        Message response = query("missing.netty.io.", Type.A);

        assertThat(response.getSection(Section.ANSWER)).isEmpty();
        List<Record> authority = response.getSection(Section.AUTHORITY);
        assertThat(authority).hasSize(1);
        SOARecord soa = (SOARecord) authority.get(0);
        assertThat(soa.getName().toString()).isEqualTo("netty.io.");
        assertThat(soa.getTTL()).isEqualTo(300);
        assertThat(soa.getHost().toString()).isEqualTo("ns.netty.io.");
        assertThat(soa.getAdmin().toString()).isEqualTo("admin.netty.io.");
        assertThat(soa.getSerial()).isEqualTo(2026113001L);
        assertThat(soa.getRefresh()).isEqualTo(7200);
        assertThat(soa.getRetry()).isEqualTo(3600);
        assertThat(soa.getExpire()).isEqualTo(1209600);
        assertThat(soa.getMinimum()).isEqualTo(60);
    }

    @Test
    public void testEchoesTheQuestion() throws Exception {
        start(question -> MockDnsServer.answer());

        Message response = query("netty.io.", Type.A);

        assertThat(response.getQuestion().getName().toString()).isEqualTo("netty.io.");
        assertThat(response.getQuestion().getType()).isEqualTo(Type.A);
        assertThat(response.getSection(Section.ANSWER)).isEmpty();
    }

    @Test
    public void testAnswersWhenTheAnswerIsAvailable() throws Exception {
        Promise<MockDnsAnswer> answer = ImmediateEventExecutor.INSTANCE.newPromise();
        CountDownLatch received = new CountDownLatch(1);
        start(question -> {
            received.countDown();
            return answer;
        });

        CompletableFuture<Message> response = resolver().sendAsync(newQuery("netty.io.", Type.A))
                .toCompletableFuture();
        assertThat(received.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(response).isNotDone();
        answer.setSuccess(new MockDnsAnswer().addAnswerRecord(MockDnsServer.a("netty.io", 100, "10.0.0.1")));

        List<Record> answers = response.get(10, TimeUnit.SECONDS).getSection(Section.ANSWER);
        assertThat(answers).hasSize(1);
        assertThat(((ARecord) answers.get(0)).getAddress()).isEqualTo(InetAddress.getByName("10.0.0.1"));
    }

    @Test
    public void testResponseCode() throws Exception {
        start(question -> ImmediateEventExecutor.INSTANCE.newSucceededFuture(
                new MockDnsAnswer().code(DnsResponseCode.SERVFAIL)));

        Message response = resolver().send(newQuery("netty.io.", Type.A));

        assertThat(response.getHeader().getRcode()).isEqualTo(Rcode.SERVFAIL);
    }

    @Test
    public void testFailedAnswerDropsTheQueryAndIsReportedOnStop() throws Exception {
        RuntimeException failure = new RuntimeException("boom");
        start(question -> ImmediateEventExecutor.INSTANCE.newFailedFuture(failure));

        assertThatThrownBy(() -> query("netty.io.", Type.A)).isInstanceOf(IOException.class);
        List<Throwable> failures = server.stop();
        server = null;

        assertThat(failures).containsExactly(failure);
    }

    @Test
    public void testNoStore() throws Exception {
        start(null);

        assertThat(query("netty.io.", Type.A).getSection(Section.ANSWER)).isEmpty();
    }

    @Test
    public void testStoreFailureDropsTheQueryAndIsReportedOnStop() throws Exception {
        RuntimeException failure = new RuntimeException("boom");
        start(question -> {
            throw failure;
        });

        assertThatThrownBy(() -> query("netty.io.", Type.A)).isInstanceOf(IOException.class);
        List<Throwable> failures = server.stop();
        server = null;

        assertThat(failures).containsExactly(failure);
    }

    @Test
    public void testKeepsTheQuestions() throws Exception {
        start(null);

        query("netty.io.", Type.A);
        query("netty.io.", Type.AAAA);

        List<DnsQuestion> questions = server.receivedQuestions();
        assertThat(questions).hasSize(2);
        assertThat(questions.get(0).name()).isEqualTo("netty.io.");
        assertThat(questions.get(0).type()).isEqualTo(DnsRecordType.A);
        assertThat(questions.get(1).type()).isEqualTo(DnsRecordType.AAAA);
    }

    @Test
    public void testRecordStoreAnswersWithItsRecords() throws Exception {
        MockRecordStore records = new MockRecordStore()
                .addA("netty.io.", 100, "10.0.0.1")
                .addA("netty.io.", 100, "10.0.0.2");
        start(records);

        List<Record> answers = query("NETTY.io.", Type.A).getSection(Section.ANSWER);

        assertThat(answers).hasSize(2);
        assertThat(((ARecord) answers.get(0)).getAddress()).isEqualTo(InetAddress.getByName("10.0.0.1"));
        assertThat(((ARecord) answers.get(1)).getAddress()).isEqualTo(InetAddress.getByName("10.0.0.2"));
        assertThat(query("netty.io.", Type.AAAA).getSection(Section.ANSWER)).isEmpty();
        records.clear();
    }

    @Test
    public void testRecordStoreFollowsCnamesWithinTheAnswer() throws Exception {
        MockRecordStore records = new MockRecordStore()
                .addCNAME("www.netty.io.", 100, "alias.netty.io.")
                .addCNAME("alias.netty.io.", 100, "netty.io.")
                .addA("netty.io.", 100, "10.0.0.1");
        start(records);

        List<Record> answers = query("www.netty.io.", Type.A).getSection(Section.ANSWER);

        assertThat(answers).hasSize(3);
        assertThat(((CNAMERecord) answers.get(0)).getTarget().toString()).isEqualTo("alias.netty.io.");
        assertThat(((CNAMERecord) answers.get(1)).getTarget().toString()).isEqualTo("netty.io.");
        assertThat(((ARecord) answers.get(2)).getAddress()).isEqualTo(InetAddress.getByName("10.0.0.1"));
        records.clear();
    }

    @Test
    public void testRecordStoreSendsTheSoaOfTheZoneOfANameWithoutRecords() throws Exception {
        MockRecordStore records = new MockRecordStore().addSOA("netty.io.", 300, "ns.netty.io.",
                "admin.netty.io.", 1, 7200, 3600, 1209600, 60);
        start(records);

        Message response = query("www.missing.netty.io.", Type.A);

        assertThat(response.getSection(Section.ANSWER)).isEmpty();
        assertThat(response.getSection(Section.AUTHORITY)).hasSize(1);
        assertThat(response.getSection(Section.AUTHORITY).get(0).getName().toString()).isEqualTo("netty.io.");
        assertThat(query("other.io.", Type.A).getSection(Section.AUTHORITY)).isEmpty();
        records.clear();
    }

    @Test
    public void testRecordStoreClear() throws Exception {
        MockRecordStore records = new MockRecordStore().addA("netty.io.", 100, "10.0.0.1");
        start(records);

        records.clear();

        assertThat(query("netty.io.", Type.A).getSection(Section.ANSWER)).isEmpty();
    }

    @Test
    public void testDeferredAnswerSentOnRelease() throws Exception {
        MockRecordStore records = new MockRecordStore();
        DeferredDnsAnswer deferred = records.deferred().addA("netty.io.", 100, "10.0.0.1");
        start(records);

        CompletableFuture<Message> response = sendAsync("netty.io.", Type.A);
        assertThat(deferred.queried().await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(response).isNotDone();
        deferred.queried().getNow().release();

        assertThat(response.get(10, TimeUnit.SECONDS).getSection(Section.ANSWER)).hasSize(1);
        assertThat(query("netty.io.", Type.A).getSection(Section.ANSWER)).hasSize(1);
        records.clear();
    }

    @Test
    public void testDeferredAnswerReflectsTheRecordsWhenReleased() throws Exception {
        MockRecordStore records = new MockRecordStore();
        DeferredDnsAnswer deferred = records.deferred().addA("netty.io.", 100, "10.0.0.1");
        start(records);

        CompletableFuture<Message> response = sendAsync("netty.io.", Type.A);
        assertThat(deferred.queried().await(10, TimeUnit.SECONDS)).isTrue();
        records.addA("netty.io.", 100, "10.0.0.2");
        deferred.queried().getNow().release();

        assertThat(response.get(10, TimeUnit.SECONDS).getSection(Section.ANSWER)).hasSize(2);
        records.clear();
    }

    @Test
    public void testDeferredGroupReleasesItsRecordsTogether() throws Exception {
        MockRecordStore records = new MockRecordStore();
        DeferredDnsAnswer deferred = records.deferred()
                .addA("netty.io.", 100, "10.0.0.1")
                .addAAAA("netty.io.", 100, "::1");
        start(records);

        CompletableFuture<Message> a = sendAsync("netty.io.", Type.A);
        assertThat(deferred.queried().await(10, TimeUnit.SECONDS)).isTrue();
        CompletableFuture<Message> aaaa = sendAsync("netty.io.", Type.AAAA);
        assertThat(a).isNotDone();
        assertThat(aaaa).isNotDone();
        deferred.queried().getNow().release();

        assertThat(a.get(10, TimeUnit.SECONDS).getSection(Section.ANSWER)).hasSize(1);
        assertThat(aaaa.get(10, TimeUnit.SECONDS).getSection(Section.ANSWER)).hasSize(1);
        records.clear();
    }

    @Test
    public void testDeferredCnameDefersTheAnswersThroughIt() throws Exception {
        MockRecordStore records = new MockRecordStore();
        DeferredDnsAnswer deferred = records.deferred().addCNAME("www.netty.io.", 100, "netty.io.");
        records.addA("netty.io.", 100, "10.0.0.1");
        start(records);

        CompletableFuture<Message> response = sendAsync("www.netty.io.", Type.A);
        assertThat(deferred.queried().await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(query("netty.io.", Type.A).getSection(Section.ANSWER)).hasSize(1);
        assertThat(response).isNotDone();
        deferred.queried().getNow().release();

        assertThat(response.get(10, TimeUnit.SECONDS).getSection(Section.ANSWER)).hasSize(2);
        records.clear();
    }

    @Test
    public void testDeferredSoaDefersTheNegativeAnswersOfItsZone() throws Exception {
        MockRecordStore records = new MockRecordStore();
        DeferredDnsAnswer deferred = records.deferred().addSOA("netty.io.", 300, "ns.netty.io.",
                "admin.netty.io.", 1, 7200, 3600, 1209600, 60);
        records.addA("netty.io.", 100, "10.0.0.1");
        start(records);

        CompletableFuture<Message> response = sendAsync("missing.netty.io.", Type.A);
        assertThat(deferred.queried().await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(query("netty.io.", Type.A).getSection(Section.ANSWER)).hasSize(1);
        assertThat(response).isNotDone();
        deferred.queried().getNow().release();

        assertThat(response.get(10, TimeUnit.SECONDS).getSection(Section.AUTHORITY)).hasSize(1);
        records.clear();
    }

    @Test
    public void testDeferredTypeForEveryName() throws Exception {
        MockRecordStore records = new MockRecordStore().addA("netty.io.", 100, "10.0.0.1");
        records.fail(DnsRecordType.A, DnsResponseCode.SERVFAIL);
        start(records);

        // Names with and without records, but only the deferred type.
        assertThat(resolver().send(newQuery("netty.io.", Type.A)).getHeader().getRcode()).isEqualTo(Rcode.SERVFAIL);
        Message missing = resolver().send(newQuery("missing.netty.io.", Type.A));
        assertThat(missing.getHeader().getRcode()).isEqualTo(Rcode.SERVFAIL);
        assertThat(missing.getSection(Section.ANSWER)).isEmpty();
        assertThat(query("netty.io.", Type.AAAA).getSection(Section.ANSWER)).isEmpty();
        records.clear();
    }

    @Test
    public void testClearRemovesTheDeferrals() throws Exception {
        MockRecordStore records = new MockRecordStore();
        records.deferred(DnsRecordType.A);
        start(records);

        records.clear();

        assertThat(query("netty.io.", Type.A).getSection(Section.ANSWER)).isEmpty();
    }

    @Test
    public void testStartWhileStarted() throws Exception {
        start(null);

        assertThatThrownBy(() -> server.start()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    public void testRestart() throws Exception {
        start(question -> MockDnsServer.answer(MockDnsServer.a("netty.io", 100, "10.0.0.1")));
        assertThat(query("netty.io.", Type.A).getSection(Section.ANSWER)).hasSize(1);

        server.stop();
        server.start();

        assertThat(query("netty.io.", Type.A).getSection(Section.ANSWER)).hasSize(1);
    }

    private void start(MockDnsServer.RecordStore store) throws InterruptedException {
        server = new MockDnsServer();
        if (store != null) {
            server.store(store);
        }
        server.start();
    }

    private Record answer(String name, int type) throws IOException {
        List<Record> answers = query(name, type).getSection(Section.ANSWER);
        assertThat(answers).hasSize(1);
        return answers.get(0);
    }

    private Message query(String name, int type) throws IOException {
        Message response = resolver().send(newQuery(name, type));
        assertThat(response.getHeader().getFlag(Flags.QR)).isTrue();
        assertThat(response.getHeader().getRcode()).isEqualTo(Rcode.NOERROR);
        return response;
    }

    private CompletableFuture<Message> sendAsync(String name, int type) {
        return resolver().sendAsync(newQuery(name, type)).toCompletableFuture();
    }

    private SimpleResolver resolver() {
        SimpleResolver resolver = new SimpleResolver(server.localAddress());
        resolver.setTimeout(Duration.ofSeconds(2));
        return resolver;
    }

    private static Message newQuery(String name, int type) {
        return Message.newQuery(Record.newRecord(Name.fromConstantString(name), type, DClass.IN));
    }
}
