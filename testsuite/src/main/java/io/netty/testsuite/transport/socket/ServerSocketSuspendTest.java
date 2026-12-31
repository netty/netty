/*
 * Copyright 2012 The Netty Project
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
package io.netty.testsuite.transport.socket;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.util.internal.SocketUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.junit.jupiter.api.Timeout;

import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class ServerSocketSuspendTest extends AbstractServerSocketTest {

    private static final int NUM_CHANNELS = 10;
    private static final Runnable NOOP = new Runnable() {
        @Override
        public void run() {
            // NOOP
        }
    };

    @Test
    @Timeout(60)
    public void testSuspendAndResumeAccept(TestInfo testInfo) throws Throwable {
        run(testInfo, new Runner<ServerBootstrap>() {
            @Override
            public void run(ServerBootstrap serverBootstrap) throws Throwable {
                testSuspendAndResumeAccept(serverBootstrap);
            }
        });
    }

    public void testSuspendAndResumeAccept(ServerBootstrap sb) throws Throwable {
        AcceptedChannelCounter counter = new AcceptedChannelCounter();

        sb.option(ChannelOption.AUTO_READ, false);
        // Added to the pipeline of the server channel, so it sees every accepted channel on the event loop.
        sb.handler(counter);
        sb.childHandler(new ChannelInboundHandlerAdapter());

        Channel sc = sb.bind().sync().channel();
        List<Socket> sockets = new ArrayList<Socket>();
        try {
            for (int round = 0; round < 2; round++) {
                // Accepting is suspended, the kernel still completes the connections.
                for (int i = 0; i < NUM_CHANNELS; i++) {
                    Socket s = new Socket();
                    SocketUtils.connect(s, sc.localAddress(), 10000);
                    sockets.add(s);
                }
                // If the server channel would accept, it would do so before running a task that is submitted after
                // the connections were established. Do two round trips in case the event loop was already running
                // tasks when the first one was submitted.
                sc.eventLoop().submit(NOOP).sync();
                sc.eventLoop().submit(NOOP).sync();
                assertThat(counter.accepted.availablePermits()).isZero();

                sc.config().setAutoRead(true);
                assertThat(counter.accepted.tryAcquire(NUM_CHANNELS, 30, TimeUnit.SECONDS)).isTrue();

                sc.config().setAutoRead(false);
                // Make sure the suspension took effect before connecting again.
                sc.eventLoop().submit(NOOP).sync();
            }
        } finally {
            for (Socket s: sockets) {
                s.close();
            }
            sc.close().sync();
        }
    }

    @ChannelHandler.Sharable
    private static final class AcceptedChannelCounter extends ChannelInboundHandlerAdapter {

        final Semaphore accepted = new Semaphore(0);

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            accepted.release();
            ctx.fireChannelRead(msg);
        }
    }
}
