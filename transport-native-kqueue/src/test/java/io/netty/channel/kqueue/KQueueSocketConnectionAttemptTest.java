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
package io.netty.channel.kqueue;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import io.netty.testsuite.transport.TestsuitePermutation;
import io.netty.testsuite.transport.socket.SocketConnectionAttemptTest;
import io.netty.util.NetUtil;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.netty.testsuite.transport.socket.SocketTestPermutation.UNASSIGNED_PORT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class KQueueSocketConnectionAttemptTest extends SocketConnectionAttemptTest {
    @Override
    protected List<TestsuitePermutation.BootstrapFactory<Bootstrap>> newFactories() {
        return KQueueSocketTestPermutation.INSTANCE.clientSocket();
    }

    @ParameterizedTest(name = "TCP_FASTOPEN_CONNECT = {0}, inject READ = {1}")
    @CsvSource({ "false, false", "true, false", "false, true", "true, true" })
    @Timeout(10)
    void channelActiveBeforeChannelReadWithPendingRead(boolean fastOpen, boolean injectRead) throws Exception {
        KQueue.ensureAvailability();
        assumeTrue(!fastOpen || KQueue.isTcpFastOpenClientSideAvailable());
        final BlockingQueue<String> events = new LinkedBlockingQueue<String>();
        final AtomicBoolean readInjected = new AtomicBoolean();
        final CountDownLatch dataSent = new CountDownLatch(1);
        final KQueueSocketChannel client = new KQueueSocketChannel();
        final ServerSocketChannel server = ServerSocketChannel.open();
        SocketChannel peer = null;
        try {
            server.socket().bind(new InetSocketAddress(NetUtil.LOCALHOST, 0));
            // Block the event loop until the peer sent its data, so READ and WRITE are usually reported by the same
            // poll. READ comes first then, as its filter was added first. The variants with an injected READ do not
            // depend on that order.
            Future<ChannelFuture> connect = connectWithPendingRead(client, server.socket().getLocalSocketAddress(),
                    fastOpen, events, dataSent, injectRead ? readInjected : null);
            peer = server.accept();
            if (fastOpen) {
                assertThat(peer.socket().getInputStream().read()).isEqualTo(1);
            }
            peer.socket().getOutputStream().write(42);
            dataSent.countDown();

            connect.get().sync();
            assertThat(events.take()).isEqualTo("channelActive");
            // The read() before the connect must be enough to receive the data.
            assertThat(events.take()).isEqualTo("channelRead");
        } finally {
            dataSent.countDown();
            client.close().syncUninterruptibly();
            if (peer != null) {
                peer.close();
            }
            server.close();
        }
        if (injectRead) {
            assumeTrue(readInjected.get(), "Connect completed synchronously");
        }
    }

    @ParameterizedTest(name = "TCP_FASTOPEN_CONNECT = {0}, inject READ = {1}")
    @CsvSource({ "false, false", "true, false", "false, true", "true, true" })
    @Timeout(10)
    void connectRefusedWithPendingRead(boolean fastOpen, boolean injectRead) throws Exception {
        KQueue.ensureAvailability();
        assumeTrue(!fastOpen || KQueue.isTcpFastOpenClientSideAvailable());
        final BlockingQueue<String> events = new LinkedBlockingQueue<String>();
        final AtomicBoolean readInjected = new AtomicBoolean();
        final KQueueSocketChannel client = new KQueueSocketChannel();
        try {
            ChannelFuture connect = connectWithPendingRead(client,
                    new InetSocketAddress(NetUtil.LOCALHOST, UNASSIGNED_PORT), fastOpen, events,
                    new CountDownLatch(0), injectRead ? readInjected : null).get();
            assertThat(connect.await().cause()).isInstanceOf(ConnectException.class)
                    .isNotInstanceOf(ConnectTimeoutException.class);
        } finally {
            client.close().syncUninterruptibly();
        }
        assertThat(events).isEmpty();
        if (injectRead) {
            assumeTrue(readInjected.get(), "Connect was refused synchronously");
        }
    }

    private static Future<ChannelFuture> connectWithPendingRead(
            final KQueueSocketChannel client, final SocketAddress address, final boolean fastOpen,
            final BlockingQueue<String> events, final CountDownLatch blockEventLoop,
            final AtomicBoolean readInjected) throws InterruptedException {
        client.config().setAutoRead(false);
        client.config().setOption(ChannelOption.TCP_FASTOPEN_CONNECT, fastOpen);
        client.pipeline().addLast(new ChannelInboundHandlerAdapter() {
            @Override
            public void channelActive(ChannelHandlerContext ctx) {
                events.add("channelActive");
            }

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                ReferenceCountUtil.release(msg);
                events.add("channelRead");
            }

            @Override
            public void channelReadComplete(ChannelHandlerContext ctx) {
                // Also fired if there was nothing to read yet, so this detects any read during the connect.
                events.add("channelReadComplete");
            }
        });
        KQueueSocketTestPermutation.KQUEUE_GROUP.register(client).sync();
        return client.eventLoop().submit(new Callable<ChannelFuture>() {
            @Override
            public ChannelFuture call() throws Exception {
                client.read();
                if (fastOpen) {
                    // Fast Open requires initial data before connect().
                    client.write(Unpooled.wrappedBuffer(new byte[] { 1 }));
                }
                ChannelFuture connect = client.connect(address);
                blockEventLoop.await();
                if (readInjected != null && !connect.isDone()) {
                    // Inject READ before the event loop can process WRITE and call finishConnect().
                    AbstractKQueueChannel.AbstractKQueueUnsafe unsafe =
                            (AbstractKQueueChannel.AbstractKQueueUnsafe) client.unsafe();
                    unsafe.readReady();
                    readInjected.set(true);
                }
                return connect;
            }
        });
    }
}
