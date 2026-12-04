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

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.dns.DatagramDnsQuery;
import io.netty.handler.codec.dns.DatagramDnsQueryDecoder;
import io.netty.handler.codec.dns.DatagramDnsResponse;
import io.netty.handler.codec.dns.DatagramDnsResponseEncoder;
import io.netty.handler.codec.dns.DefaultDnsRawRecord;
import io.netty.handler.codec.dns.DefaultDnsSvcbRecord;
import io.netty.handler.codec.dns.DnsOpCode;
import io.netty.handler.codec.dns.DnsQuestion;
import io.netty.handler.codec.dns.DnsRecord;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponse;
import io.netty.handler.codec.dns.DnsSection;
import io.netty.handler.codec.dns.ProtocolId;
import io.netty.handler.codec.dns.SvcParam;
import io.netty.util.CharsetUtil;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.internal.ObjectUtil;
import io.netty.util.internal.UnstableApi;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * A DNS server on the loopback interface, built on the Netty DNS codec, answering each query with the records of its
 * {@link RecordStore}, such as a {@link MockRecordStore}. It keeps the questions it receives.
 *
 * <h3>Running a server</h3>
 * The server binds an ephemeral port, to give to the client under test:
 * <pre>{@code
 * MockRecordStore records = new MockRecordStore().addA("example.com.", 300, "192.0.2.1");
 * MockDnsServer server = new MockDnsServer().store(records).start();
 * DnsNameResolver resolver = new DnsNameResolverBuilder(eventLoop)
 *         .nameServerProvider(new SingletonDnsServerAddressStreamProvider(server.localAddress()))
 *         ...
 *         .build();
 * ...
 * List<DnsQuestion> questions = server.receivedQuestions(); // in arrival order
 * List<Throwable> failures = server.stop();                 // the failures of the store
 * records.clear();
 * }</pre>
 * See {@link MockRecordStore} for its records, deferred answers, timeouts and failures.
 *
 * <h3>Answering with a custom store</h3>
 * A {@link RecordStore} returns the answer to each question as a future, {@link #answer(DnsRecord...)} building one
 * already completed:
 * <pre>{@code
 * server.store(question -> question.type() == DnsRecordType.A
 *         ? MockDnsServer.answer(MockDnsServer.a(question.name(), 300, "192.0.2.1"))
 *         : MockDnsServer.answer());
 * }</pre>
 * The server answers when the future completes, and never if it does not; failing it drops the query and reports the
 * failure when the server stops. A {@link MockDnsAnswer} also carries the authority records and the response code.
 * The server owns the records of an answer and releases them once written, so a store returns new records for each
 * query.
 *
 * <h3>Building records</h3>
 * Static methods build the records, with their names absolute or not:
 * <pre>{@code
 * MockDnsServer.a("example.com.", 300, "192.0.2.1");
 * MockDnsServer.aaaa("example.com.", 300, "2001:db8::1");
 * MockDnsServer.cname("www.example.com.", 300, "example.com.");
 * MockDnsServer.dname("example.com.", 300, "example.net.");
 * MockDnsServer.ns("example.com.", 300, "ns.example.com.");
 * MockDnsServer.ptr("1.2.0.192.in-addr.arpa.", 300, "example.com.");
 * MockDnsServer.mx("example.com.", 300, "mail.example.com.", 10);
 * MockDnsServer.txt("example.com.", 300, "v=spf1 -all");
 * MockDnsServer.srv("_sip._tcp.example.com.", 300, 10, 1, 5060, "sip.example.com.");
 * MockDnsServer.soa("example.com.", 300, "ns.example.com.", "admin.example.com.", 1, 3600, 600, 86400, 60);
 * MockDnsServer.https("example.com.", 300, 1, ".", new SvcParam.Port(8443),
 *         new SvcParam.Alpn(Arrays.asList(ProtocolId.H2, ProtocolId.H3)));
 * MockDnsServer.svcb("_dns.example.com.", 300, 1, "dns.example.com.", new SvcParam.Port(853));
 * }</pre>
 * The SVCB and HTTPS records are {@link DefaultDnsSvcbRecord}s, encoded by the Netty DNS codec, and the other ones
 * {@link DefaultDnsRawRecord}s, whose RDATA is written by these methods.
 */
@UnstableApi
public final class MockDnsServer {

    /**
     * Answers the questions of a {@link MockDnsServer}.
     */
    public interface RecordStore {

        /**
         * Returns the answer to {@code question}. The server answers when the future completes, and never if it does
         * not. Throwing, or failing the future, makes the server drop the query and report the failure when stopped.
         */
        Future<MockDnsAnswer> answer(DnsQuestion question) throws Exception;
    }

    private final List<Throwable> failures = new CopyOnWriteArrayList<Throwable>();
    private final List<DnsQuestion> receivedQuestions = new CopyOnWriteArrayList<DnsQuestion>();
    private volatile RecordStore store = question -> answer();
    private EventLoopGroup group;
    private Channel channel;

    /**
     * Sets the store answering the queries; by default, the server answers without records.
     */
    public MockDnsServer store(RecordStore store) {
        this.store = ObjectUtil.checkNotNull(store, "store");
        return this;
    }

    /**
     * Returns the address the server is bound to, on the loopback interface and an ephemeral port.
     */
    public InetSocketAddress localAddress() {
        return (InetSocketAddress) channel.localAddress();
    }

    /**
     * Starts the server on its own event loop, bound to an ephemeral port of the loopback interface. A stopped server
     * can be started again.
     *
     * @throws IllegalStateException if already started
     */
    public MockDnsServer start() throws InterruptedException {
        if (channel != null) {
            throw new IllegalStateException("already started");
        }
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        channel = new Bootstrap()
                .group(group)
                .channel(NioDatagramChannel.class)
                .handler(new ChannelInitializer<DatagramChannel>() {
                    @Override
                    protected void initChannel(DatagramChannel ch) {
                        ch.pipeline().addLast(new DatagramDnsQueryDecoder(), new DatagramDnsResponseEncoder(),
                                new SimpleChannelInboundHandler<DatagramDnsQuery>() {
                                    @Override
                                    protected void channelRead0(ChannelHandlerContext ctx, DatagramDnsQuery query) {
                                        respond(ctx, query);
                                    }
                                });
                    }
                })
                .bind(NetUtil.LOCALHOST4, 0).sync().channel();
        return this;
    }

    /**
     * Stops the server and returns the failures of its store.
     */
    public List<Throwable> stop() throws InterruptedException {
        if (channel != null) {
            try {
                channel.close().sync();
            } finally {
                channel = null;
                group.shutdownGracefully(0, 10, TimeUnit.SECONDS).sync();
            }
        }
        return failures;
    }

    /**
     * Returns the questions received so far, in arrival order.
     */
    public List<DnsQuestion> receivedQuestions() {
        return new ArrayList<DnsQuestion>(receivedQuestions);
    }

    private void respond(final ChannelHandlerContext ctx, DatagramDnsQuery query) {
        final DnsQuestion question = query.recordAt(DnsSection.QUESTION);
        final InetSocketAddress recipient = query.recipient();
        final InetSocketAddress sender = query.sender();
        final int id = query.id();
        receivedQuestions.add(question);
        final Future<MockDnsAnswer> answer;
        try {
            answer = store.answer(question);
        } catch (Throwable failure) {
            failures.add(failure);
            return;
        }
        // The response is only created once the answer is known, so that a query never answered holds nothing.
        answer.addListener(f -> {
            if (!answer.isSuccess()) {
                failures.add(answer.cause());
                return;
            }
            DnsResponse response = new DatagramDnsResponse(recipient, sender, id, DnsOpCode.QUERY);
            response.setCode(answer.getNow().code());
            response.addRecord(DnsSection.QUESTION, question);
            for (DnsRecord record : answer.getNow().answerRecords()) {
                response.addRecord(DnsSection.ANSWER, record);
            }
            for (DnsRecord record : answer.getNow().authorityRecords()) {
                response.addRecord(DnsSection.AUTHORITY, record);
            }
            ctx.writeAndFlush(response);
        });
    }

    /**
     * Returns a {@code NOERROR} answer with {@code answerRecords}, already available, for a store answering at once.
     */
    public static Future<MockDnsAnswer> answer(DnsRecord... answerRecords) {
        MockDnsAnswer answer = new MockDnsAnswer();
        for (DnsRecord record : answerRecords) {
            answer.addAnswerRecord(record);
        }
        return ImmediateEventExecutor.INSTANCE.newSucceededFuture(answer);
    }

    /**
     * Returns an A record of {@code name} with the IPv4 {@code address}.
     */
    public static DnsRecord a(String name, long ttl, String address) {
        return new DefaultDnsRawRecord(name, DnsRecordType.A, ttl, Unpooled.wrappedBuffer(
                NetUtil.createByteArrayFromIpAddressString(address)));
    }

    /**
     * Returns an AAAA record of {@code name} with the IPv6 {@code address}.
     */
    public static DnsRecord aaaa(String name, long ttl, String address) {
        return new DefaultDnsRawRecord(name, DnsRecordType.AAAA, ttl, Unpooled.wrappedBuffer(
                NetUtil.createByteArrayFromIpAddressString(address)));
    }

    /**
     * Returns an MX record of {@code name} with the mail {@code exchange} and its {@code preference}.
     */
    public static DnsRecord mx(String name, long ttl, String exchange, int preference) {
        ByteBuf rdata = Unpooled.buffer().writeShort(preference);
        return new DefaultDnsRawRecord(name, DnsRecordType.MX, ttl, encodeName(exchange, rdata));
    }

    /**
     * Returns a TXT record of {@code name} with a single character string, {@code txt} in UTF-8.
     *
     * @throws IllegalArgumentException if {@code txt} is longer than 255 bytes
     */
    public static DnsRecord txt(String name, long ttl, String txt) {
        byte[] data = txt.getBytes(CharsetUtil.UTF_8);
        if (data.length > 255) {
            throw new IllegalArgumentException("TXT string too long: " + data.length);
        }
        return new DefaultDnsRawRecord(name, DnsRecordType.TXT, ttl,
                Unpooled.buffer().writeByte(data.length).writeBytes(data));
    }

    /**
     * Returns an NS record of {@code name} with the {@code nameServer}.
     */
    public static DnsRecord ns(String name, long ttl, String nameServer) {
        return new DefaultDnsRawRecord(name, DnsRecordType.NS, ttl, encodeName(nameServer, Unpooled.buffer()));
    }

    /**
     * Returns a PTR record of {@code name}, such as {@code 1.2.0.192.in-addr.arpa.}, pointing to {@code target}.
     */
    public static DnsRecord ptr(String name, long ttl, String target) {
        return new DefaultDnsRawRecord(name, DnsRecordType.PTR, ttl, encodeName(target, Unpooled.buffer()));
    }

    /**
     * Returns an SRV record of {@code name} with the {@code priority}, {@code weight}, {@code port} and
     * {@code target} of the service.
     */
    public static DnsRecord srv(String name, long ttl, int priority, int weight, int port, String target) {
        ByteBuf rdata = Unpooled.buffer().writeShort(priority).writeShort(weight).writeShort(port);
        return new DefaultDnsRawRecord(name, DnsRecordType.SRV, ttl, encodeName(target, rdata));
    }

    /**
     * Returns a CNAME record making {@code name} an alias of {@code target}.
     */
    public static DnsRecord cname(String name, long ttl, String target) {
        return new DefaultDnsRawRecord(name, DnsRecordType.CNAME, ttl, encodeName(target, Unpooled.buffer()));
    }

    /**
     * Returns a DNAME record redirecting the names under {@code name} to {@code target}.
     */
    public static DnsRecord dname(String name, long ttl, String target) {
        return new DefaultDnsRawRecord(name, DnsRecordType.DNAME, ttl, encodeName(target, Unpooled.buffer()));
    }

    /**
     * Returns the SOA record of the zone {@code name}, with the primary name server {@code ns.<name>} and the
     * responsible mailbox {@code hostmaster.<name>}. Its {@code minimum} is the TTL of the negative answers of the
     * zone (RFC 2308).
     */
    public static DnsRecord soa(String name, long ttl, long minimum) {
        return soa(name, ttl, "ns." + name, "hostmaster." + name, 1, 3600, 600, 86400, minimum);
    }

    /**
     * Returns the SOA record of the zone {@code name}. Its {@code minimum} is the TTL of the negative answers of the
     * zone (RFC 2308).
     */
    public static DnsRecord soa(String name, long ttl, String primaryNameServer, String responsibleMailbox,
                                long serial, int refresh, int retry, int expire, long minimum) {
        ByteBuf rdata = encodeName(responsibleMailbox, encodeName(primaryNameServer, Unpooled.buffer()));
        rdata.writeInt((int) serial).writeInt(refresh).writeInt(retry).writeInt(expire).writeInt((int) minimum);
        return new DefaultDnsRawRecord(name, DnsRecordType.SOA, ttl, rdata);
    }

    /**
     * Returns an HTTPS record of {@code name} (RFC 9460): AliasMode if {@code priority} is {@code 0}, ServiceMode
     * otherwise, with the {@code params}.
     */
    public static DnsRecord https(String name, long ttl, int priority, String target, SvcParam... params) {
        return new DefaultDnsSvcbRecord(name, DnsRecordType.HTTPS, ttl, priority, target, Arrays.asList(params));
    }

    /**
     * Returns an SVCB record of {@code name} (RFC 9460): AliasMode if {@code priority} is {@code 0}, ServiceMode
     * otherwise, with the {@code params}.
     */
    public static DnsRecord svcb(String name, long ttl, int priority, String target, SvcParam... params) {
        return new DefaultDnsSvcbRecord(name, DnsRecordType.SVCB, ttl, priority, target, Arrays.asList(params));
    }

    /**
     * Returns a record of {@code name} and {@code type} whose RDATA is {@code rdata} as given, even malformed.
     */
    public static DnsRecord raw(String name, long ttl, DnsRecordType type, byte[] rdata) {
        return new DefaultDnsRawRecord(name, type, ttl, Unpooled.wrappedBuffer(rdata));
    }

    /**
     * Returns the {@code alpn} SvcParam with the {@code protocols}, such as {@code "h2"} or {@code "h3"}.
     */
    public static SvcParam alpn(String... protocols) {
        List<ProtocolId> ids = new ArrayList<ProtocolId>(protocols.length);
        for (String protocol : protocols) {
            ids.add(ProtocolId.valueOf(protocol));
        }
        return new SvcParam.Alpn(ids);
    }

    /**
     * Returns the {@code port} SvcParam.
     */
    public static SvcParam port(int port) {
        return new SvcParam.Port(port);
    }

    /**
     * Returns the {@code ech} SvcParam with the ECHConfigList {@code echConfigList}.
     */
    public static SvcParam ech(byte... echConfigList) {
        return new SvcParam.Ech(echConfigList);
    }

    /**
     * Returns the {@code ipv4hint} SvcParam with the IPv4 {@code addresses}.
     */
    public static SvcParam ipv4Hint(String... addresses) {
        List<Inet4Address> hints = new ArrayList<Inet4Address>(addresses.length);
        for (String address : addresses) {
            hints.add((Inet4Address) NetUtil.createInetAddressFromIpAddressString(address));
        }
        return new SvcParam.Ipv4Hint(hints);
    }

    /**
     * Returns the {@code ipv6hint} SvcParam with the IPv6 {@code addresses}.
     */
    public static SvcParam ipv6Hint(String... addresses) {
        List<Inet6Address> hints = new ArrayList<Inet6Address>(addresses.length);
        for (String address : addresses) {
            hints.add((Inet6Address) NetUtil.createInetAddressFromIpAddressString(address));
        }
        return new SvcParam.Ipv6Hint(hints);
    }

    private static ByteBuf encodeName(String name, ByteBuf out) {
        for (String label : name.split("\\.")) {
            if (!label.isEmpty()) {
                byte[] bytes = label.getBytes(CharsetUtil.US_ASCII);
                out.writeByte(bytes.length).writeBytes(bytes);
            }
        }
        return out.writeByte(0);
    }
}
