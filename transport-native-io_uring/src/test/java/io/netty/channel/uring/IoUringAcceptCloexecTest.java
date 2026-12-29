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
package io.netty.channel.uring;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class IoUringAcceptCloexecTest {

    // O_CLOEXEC as shown in the flags of /proc/self/fdinfo/<fd>, which are printed in octal.
    private static final int O_CLOEXEC = 02000000;

    @BeforeAll
    public static void loadJNI() {
        assumeTrue(IoUring.isAvailable());
    }

    @Test
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    public void testAcceptedSocketIsCloseOnExec() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, IoUringIoHandler.newFactory());
        try {
            CompletableFuture<Integer> acceptedFdFlags = new CompletableFuture<>();
            Channel server = new ServerBootstrap()
                    .group(group)
                    .channel(IoUringServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<IoUringSocketChannel>() {
                        @Override
                        protected void initChannel(IoUringSocketChannel ch) {
                            try {
                                acceptedFdFlags.complete(fdFlags(ch.fd().intValue()));
                            } catch (Throwable cause) {
                                acceptedFdFlags.completeExceptionally(cause);
                            }
                        }
                    })
                    .bind(new InetSocketAddress("127.0.0.1", 0)).sync().channel();
            try (Socket client = new Socket()) {
                client.connect(server.localAddress());
                // Accepted sockets must not be inherited by child processes, the same as in the other transports.
                assertThat(acceptedFdFlags.get() & O_CLOEXEC).isEqualTo(O_CLOEXEC);
            } finally {
                server.close().sync();
            }
        } finally {
            group.shutdownGracefully();
        }
    }

    private static int fdFlags(int fd) throws IOException {
        for (String line : Files.readAllLines(Paths.get("/proc/self/fdinfo/" + fd), StandardCharsets.US_ASCII)) {
            if (line.startsWith("flags:")) {
                return Integer.parseInt(line.substring("flags:".length()).trim(), 8);
            }
        }
        throw new IOException("No flags in /proc/self/fdinfo/" + fd);
    }
}
