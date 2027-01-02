/*
 * Copyright 2016 The Netty Project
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
package io.netty.resolver.dns;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.handler.codec.dns.DatagramDnsQuery;
import io.netty.handler.codec.dns.DatagramDnsQueryDecoder;
import io.netty.handler.codec.dns.DatagramDnsResponse;
import io.netty.handler.codec.dns.DatagramDnsResponseEncoder;
import io.netty.handler.codec.dns.DefaultDnsOptEcsRecord;
import io.netty.handler.codec.dns.DefaultDnsRawRecord;
import io.netty.handler.codec.dns.DnsQuestion;
import io.netty.handler.codec.dns.DnsRawRecord;
import io.netty.handler.codec.dns.DnsRecord;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsSection;
import io.netty.resolver.ResolvedAddressTypes;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An EDNS Client Subnet (ECS) record passed to {@link DnsNameResolver#resolveAll(String, Iterable)} must be sent
 * with the query, as described in <a href="https://www.rfc-editor.org/rfc/rfc7871">RFC 7871</a>.
 */
public class DnsNameResolverClientSubnetTest {

    private static final String HOSTNAME = "www.netty.io";
    private static final byte[] ANSWER = { 10, 0, 0, 1 };

    private final BlockingQueue<String> receivedOptRecords = new LinkedBlockingQueue<String>();
    private EventLoopGroup serverGroup;
    private EventLoopGroup group;
    private Channel server;

    @BeforeEach
    public void setUp() throws Exception {
        serverGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        server = new Bootstrap().group(serverGroup)
                .channel(NioDatagramChannel.class)
                .handler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast(new DatagramDnsQueryDecoder(), new DatagramDnsResponseEncoder(),
                                new SimpleChannelInboundHandler<DatagramDnsQuery>() {
                                    @Override
                                    protected void channelRead0(ChannelHandlerContext ctx, DatagramDnsQuery query) {
                                        recordOptRecords(query);
                                        ctx.writeAndFlush(answer(query));
                                    }
                                });
                    }
                }).bind(NetUtil.LOCALHOST4, 0).sync().channel();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (server != null) {
            server.close().sync();
        }
        if (group != null) {
            group.shutdownGracefully(0, 0, TimeUnit.SECONDS).sync();
        }
        if (serverGroup != null) {
            serverGroup.shutdownGracefully(0, 0, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    @Timeout(30)
    public void testSubnetQuery() throws Exception {
        // Same as:
        // dig www.netty.io +subnet=157.88.0.0/24
        // with a suggested max payload size of 1024.
        assertSubnetQuery(24, new byte[] { (byte) 157, 88, 0, 0 },
                // OPTION-CODE 8 (ECS), OPTION-LENGTH 7, FAMILY 1 (IPv4), SOURCE PREFIX-LENGTH 24,
                // SCOPE PREFIX-LENGTH 0 and the first 24 bits of the address.
                "0008" + "0007" + "0001" + "18" + "00" + "9d5800");
    }

    @Test
    @Timeout(30)
    public void testSubnetQueryPrefixNotByteAligned() throws Exception {
        // The bits of the last address byte that are not covered by the source prefix must be zero.
        assertSubnetQuery(20, new byte[] { (byte) 157, 88, (byte) 0xff, 0 },
                "0008" + "0007" + "0001" + "14" + "00" + "9d58f0");
    }

    private void assertSubnetQuery(int sourcePrefixLength, byte[] address, String expectedOptData)
            throws Exception {
        DnsNameResolver resolver = newResolver().build();
        try {
            Future<List<InetAddress>> future = resolver.resolveAll(HOSTNAME,
                    Collections.<DnsRecord>singleton(
                            new DefaultDnsOptEcsRecord(1024, sourcePrefixLength, address)));
            List<InetAddress> addresses = future.sync().getNow();
            assertThat(addresses).containsExactly(InetAddress.getByAddress(HOSTNAME, ANSWER));

            // The OPT record carries the max payload size as its class and the ECS option as its data.
            assertThat(receivedOptRecords.poll(10, TimeUnit.SECONDS)).isEqualTo("1024:" + expectedOptData);
            assertThat(receivedOptRecords).isEmpty();
        } finally {
            resolver.close();
        }
    }

    private void recordOptRecords(DatagramDnsQuery query) {
        int count = query.count(DnsSection.ADDITIONAL);
        for (int i = 0; i < count; i++) {
            DnsRecord record = query.recordAt(DnsSection.ADDITIONAL, i);
            if (record.type() == DnsRecordType.OPT) {
                receivedOptRecords.add(record.dnsClass() + ":" +
                        ByteBufUtil.hexDump(((DnsRawRecord) record).content()));
            }
        }
    }

    private static DatagramDnsResponse answer(DatagramDnsQuery query) {
        DnsQuestion question = query.recordAt(DnsSection.QUESTION);
        DatagramDnsResponse response = new DatagramDnsResponse(query.recipient(), query.sender(), query.id());
        response.addRecord(DnsSection.QUESTION, question);
        if (question.type() == DnsRecordType.A) {
            response.addRecord(DnsSection.ANSWER, new DefaultDnsRawRecord(
                    question.name(), DnsRecordType.A, 60, Unpooled.wrappedBuffer(ANSWER)));
        }
        return response;
    }

    private DnsNameResolverBuilder newResolver() {
        return new DnsNameResolverBuilder(group.next())
                .datagramChannelType(NioDatagramChannel.class)
                .nameServerProvider(new SingletonDnsServerAddressStreamProvider(
                        (InetSocketAddress) server.localAddress()))
                .resolvedAddressTypes(ResolvedAddressTypes.IPV4_ONLY)
                .maxQueriesPerResolve(1)
                .optResourceEnabled(false)
                .ndots(1);
    }
}
