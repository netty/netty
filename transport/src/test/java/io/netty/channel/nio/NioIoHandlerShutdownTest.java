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
package io.netty.channel.nio;

import io.netty.channel.IoEvent;
import io.netty.channel.IoHandler;
import io.netty.channel.IoRegistration;
import io.netty.util.concurrent.ThreadAwareExecutor;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SocketChannel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class NioIoHandlerShutdownTest {

    @Test
    public void testRegisterIsRejectedOnceShuttingDown() throws Exception {
        IoHandler handler = NioIoHandler.newFactory().newHandler(new CurrentThreadExecutor());
        boolean destroyed = false;
        try (TestHandle early = new TestHandle(); TestHandle late = new TestHandle()) {
            IoRegistration registration = handler.register(early);
            assertThat(registration.isValid()).isTrue();
            assertThat(early.registered).isTrue();

            handler.prepareToDestroy();
            assertThat(early.closed).isTrue();
            assertThat(registration.isValid()).isFalse();

            assertThatThrownBy(() -> handler.register(late)).isInstanceOf(IllegalStateException.class);
            assertThat(late.registered).isFalse();

            handler.destroy();
            destroyed = true;
            assertThatThrownBy(() -> handler.register(late)).isInstanceOf(IllegalStateException.class);
            assertThat(late.registered).isFalse();
        } finally {
            if (!destroyed) {
                handler.destroy();
            }
        }
    }

    private static final class CurrentThreadExecutor implements ThreadAwareExecutor {
        private final Thread thread = Thread.currentThread();

        @Override
        public boolean isExecutorThread(Thread thread) {
            return this.thread == thread;
        }

        @Override
        public void execute(Runnable command) {
            command.run();
        }
    }

    private static final class TestHandle implements NioIoHandle, AutoCloseable {
        private final SocketChannel channel;
        boolean registered;
        boolean closed;

        TestHandle() throws IOException {
            channel = SocketChannel.open();
            channel.configureBlocking(false);
        }

        @Override
        public SelectableChannel selectableChannel() {
            return channel;
        }

        @Override
        public void registered() {
            registered = true;
        }

        @Override
        public void handle(IoRegistration registration, IoEvent ioEvent) {
            // NOOP
        }

        @Override
        public void close() throws IOException {
            closed = true;
            channel.close();
        }
    }
}
