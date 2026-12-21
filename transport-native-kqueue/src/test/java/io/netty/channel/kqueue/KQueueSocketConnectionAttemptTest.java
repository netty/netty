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
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.testsuite.transport.TestsuitePermutation;
import io.netty.testsuite.transport.socket.SocketConnectionAttemptTest;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.netty.testsuite.transport.socket.SocketTestPermutation.UNASSIGNED_PORT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class KQueueSocketConnectionAttemptTest extends SocketConnectionAttemptTest {
    @Override
    protected List<TestsuitePermutation.BootstrapFactory<Bootstrap>> newFactories() {
        return KQueueSocketTestPermutation.INSTANCE.clientSocket();
    }

    @ParameterizedTest(name = "TCP_FASTOPEN_CONNECT = {0}")
    @ValueSource(booleans = {false, true})
    @Timeout(10)
    void readReadyDuringConnectPreservesPendingRead(boolean fastOpen) throws Exception {
        assumeTrue(!fastOpen || KQueue.isTcpFastOpenClientSideAvailable());
        try (ServerSocketChannel server = ServerSocketChannel.open()) {
            server.bind(new InetSocketAddress(NetUtil.LOCALHOST, 0));
            final KQueueSocketChannel client = new KQueueSocketChannel(KQueueSocketTestPermutation.KQUEUE_GROUP.next());
            try {
                final Promise<Byte> received = client.executor().newPromise();
                client.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                    @Override
                    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                        received.setSuccess(msg.readByte());
                    }
                });
                final AtomicBoolean readInjected = new AtomicBoolean();
                connectWithPendingRead(client, server.getLocalAddress(), fastOpen, readInjected).sync();
                assumeTrue(readInjected.get(), "Connect completed synchronously");
                try (SocketChannel peer = server.accept()) {
                    if (fastOpen) {
                        assertThat(peer.socket().getInputStream().read()).isEqualTo(1);
                    }
                    peer.socket().getOutputStream().write(42);
                    assertThat(received.get()).isEqualTo((byte) 42);
                }
            } finally {
                client.close().syncUninterruptibly();
            }
        }
    }

    @ParameterizedTest(name = "TCP_FASTOPEN_CONNECT = {0}, inject READ = {1}")
    @CsvSource({ "false, false", "true, false", "false, true", "true, true" })
    @Timeout(10)
    void connectRefusedWithPendingRead(boolean fastOpen, boolean injectRead) throws Exception {
        assumeTrue(!fastOpen || KQueue.isTcpFastOpenClientSideAvailable());
        final AtomicBoolean active = new AtomicBoolean();
        final AtomicBoolean readInjected = new AtomicBoolean();
        final KQueueSocketChannel client = new KQueueSocketChannel(KQueueSocketTestPermutation.KQUEUE_GROUP.next());
        try {
            client.pipeline().addLast(new ChannelInboundHandler() {
                @Override
                public void channelActive(ChannelHandlerContext ctx) {
                    active.set(true);
                    ctx.fireChannelActive();
                }
            });
            InetSocketAddress address = new InetSocketAddress(NetUtil.LOCALHOST, UNASSIGNED_PORT);
            Future<Void> connect = connectWithPendingRead(client, address, fastOpen, injectRead ? readInjected : null);
            assertThat(connect.await().cause()).isInstanceOf(ConnectException.class)
                    .isNotInstanceOf(ConnectTimeoutException.class);
        } finally {
            client.close().syncUninterruptibly();
        }
        assertThat(active.get()).isFalse();
        if (injectRead) {
            assumeTrue(readInjected.get(), "Connect was refused synchronously");
        }
    }

    private static Future<Void> connectWithPendingRead(final KQueueSocketChannel client, final SocketAddress address,
                                                       final boolean fastOpen, final AtomicBoolean readInjected)
            throws InterruptedException {
        client.config().setAutoRead(false);
        client.config().setOption(ChannelOption.TCP_FASTOPEN_CONNECT, fastOpen);
        client.register().sync();
        return client.executor().submit(() -> {
            client.read();
            if (fastOpen) {
                // Fast Open requires initial data before connect().
                client.write(Unpooled.wrappedBuffer(new byte[] { 1 }));
            }
            Future<Void> connect = client.connect(address);
            if (readInjected != null && !connect.isDone() && !client.isActive()) {
                // Inject READ before the event loop can process WRITE and call finishConnect().
                client.readReady();
                assertThat(client.readPending).isTrue();
                readInjected.set(true);
            }
            return connect;
        }).sync().getNow();
    }
}
