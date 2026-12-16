/*
 * Copyright 2013 The Netty Project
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
package io.netty.channel.group;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.local.LocalServerChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.Iterator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class DefaultChannelGroupTest {

    @Test
    public void testBulkRemovalDetachesCloseListener() {
        class CountingGroup extends DefaultChannelGroup {
            int removals;

            CountingGroup() {
                super(GlobalEventExecutor.INSTANCE);
            }

            @Override
            public boolean remove(Object channel) {
                ++removals;
                return super.remove(channel);
            }
        }
        CountingGroup group = new CountingGroup();
        EmbeddedChannel channel = new EmbeddedChannel();
        try {
            group.add(channel);
            group.clear();
            assertTrue(group.add(channel));
            // Iterator.remove() is also what removeIf(...) uses internally.
            for (Iterator<Channel> it = group.iterator(); it.hasNext();) {
                it.next();
                it.remove();
            }
            assertTrue(group.isEmpty());
            assertTrue(group.add(channel));
            group.removals = 0;
            channel.close().syncUninterruptibly();
            // Only the last add should still have a listener on the close future.
            assertEquals(1, group.removals);
            assertTrue(group.isEmpty());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void testRemoveAfterHasNextAtServerChannelBoundary() {
        ChannelGroup group = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);
        LocalServerChannel server = new LocalServerChannel();
        EmbeddedChannel child = new EmbeddedChannel();
        try {
            group.add(server);
            group.add(child);
            final Iterator<Channel> iterator = group.iterator();
            Executable remove = new Executable() {
                @Override
                public void execute() {
                    iterator.remove();
                }
            };
            assertThrows(IllegalStateException.class, remove);
            assertSame(server, iterator.next());
            assertTrue(iterator.hasNext());
            iterator.remove();
            assertFalse(group.contains(server));
            assertThrows(IllegalStateException.class, remove);
            assertSame(child, iterator.next());
            assertFalse(iterator.hasNext());
            iterator.remove();
            assertTrue(group.isEmpty());
        } finally {
            server.unsafe().closeForcibly();
            child.finishAndReleaseAll();
        }
    }

    // Test for #1183
    @Test
    public void testNotThrowBlockingOperationException() throws Exception {
        EventLoopGroup group = new NioEventLoopGroup();
        final ChannelGroup allChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);

        ServerBootstrap b = new ServerBootstrap();
        b.group(group);
        b.childHandler(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelActive(ChannelHandlerContext ctx) {
                allChannels.add(ctx.channel());
            }
        });
        b.channel(NioServerSocketChannel.class);

        ChannelFuture f = b.bind(0).syncUninterruptibly();

        if (f.isSuccess()) {
            allChannels.add(f.channel());
            allChannels.close().awaitUninterruptibly();
        }

        group.shutdownGracefully();
        group.terminationFuture().sync();
    }
}
