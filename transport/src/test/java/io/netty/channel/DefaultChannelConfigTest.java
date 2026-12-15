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
package io.netty.channel;

import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class DefaultChannelConfigTest {

    private EventLoopGroup group;
    private Channel channel;

    @BeforeEach
    public void setUp() {
        group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        // A TCP stream channel, whose default for max messages per read is 16.
        channel = new NioSocketChannel(group.next());
    }

    @AfterEach
    public void tearDown() throws Exception {
        channel.close().sync();
        group.shutdownGracefully().sync();
    }

    @Test
    public void testRecvByteBufAllocatorKeepsDefaultMaxMessagesPerRead() {
        assertEquals(16, maxMessagesPerRead());
        channel.config().setOption(ChannelOption.RECVBUF_ALLOCATOR, new AdaptiveRecvByteBufAllocator(64, 2048, 65536));
        assertEquals(16, maxMessagesPerRead());
        channel.config().setOption(ChannelOption.RECVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(2048));
        assertEquals(16, maxMessagesPerRead());
    }

    @Test
    public void testRecvByteBufAllocatorKeepsItsOwnMaxMessagesPerRead() {
        channel.config().setOption(ChannelOption.RECVBUF_ALLOCATOR,
                new AdaptiveRecvByteBufAllocator().maxMessagesPerRead(4));
        assertEquals(4, maxMessagesPerRead());
    }

    @Test
    public void testMaxMessagesPerReadBeforeRecvByteBufAllocator() {
        channel.config().setOption(ChannelOption.MAX_MESSAGES_PER_READ, 4);
        channel.config().setOption(ChannelOption.RECVBUF_ALLOCATOR, new AdaptiveRecvByteBufAllocator());
        assertEquals(4, maxMessagesPerRead());
    }

    @Test
    public void testMaxMessagesPerReadAfterRecvByteBufAllocator() {
        channel.config().setOption(ChannelOption.RECVBUF_ALLOCATOR, new AdaptiveRecvByteBufAllocator());
        channel.config().setOption(ChannelOption.MAX_MESSAGES_PER_READ, 4);
        assertEquals(4, maxMessagesPerRead());
    }

    @Test
    public void testSharedRecvByteBufAllocatorKeepsFirstChannelsMaxMessagesPerRead() {
        Channel other = new NioSocketChannel(group.next());
        try {
            channel.config().setOption(ChannelOption.MAX_MESSAGES_PER_READ, 4);
            AdaptiveRecvByteBufAllocator shared = new AdaptiveRecvByteBufAllocator();
            channel.config().setOption(ChannelOption.RECVBUF_ALLOCATOR, shared);
            other.config().setOption(ChannelOption.RECVBUF_ALLOCATOR, shared);
            assertEquals(4, maxMessagesPerRead());
            assertEquals(4, shared.maxMessagesPerRead());
        } finally {
            other.close().syncUninterruptibly();
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    public void testDeprecatedDefaultIsNotModified() {
        channel.config().setOption(ChannelOption.RECVBUF_ALLOCATOR, AdaptiveRecvByteBufAllocator.DEFAULT);
        assertEquals(1, AdaptiveRecvByteBufAllocator.DEFAULT.maxMessagesPerRead());
    }

    @Test
    public void testRecvByteBufAllocatorAfterNonMaxMessagesAllocatorUsesDefault() {
        channel.config().setOption(ChannelOption.RECVBUF_ALLOCATOR, new DefaultMaxBytesRecvByteBufAllocator());
        channel.config().setOption(ChannelOption.RECVBUF_ALLOCATOR, new AdaptiveRecvByteBufAllocator());
        assertEquals(16, maxMessagesPerRead());
    }

    private int maxMessagesPerRead() {
        return channel.config().<MaxMessagesRecvByteBufAllocator>getRecvByteBufAllocator().maxMessagesPerRead();
    }
}
