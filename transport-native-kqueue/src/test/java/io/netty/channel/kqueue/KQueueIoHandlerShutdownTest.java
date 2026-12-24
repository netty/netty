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
package io.netty.channel.kqueue;

import io.netty.channel.IoEvent;
import io.netty.channel.IoHandler;
import io.netty.channel.IoRegistration;
import io.netty.util.concurrent.ThreadAwareExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class KQueueIoHandlerShutdownTest {

    @BeforeEach
    public void setUp() {
        KQueue.ensureAvailability();
    }

    @Test
    public void testRegisterIsRejectedOnceShuttingDown() throws Exception {
        IoHandler handler = KQueueIoHandler.newFactory().newHandler(new CurrentThreadExecutor());
        boolean destroyed = false;
        try {
            handler.initialize();
            TestHandle early = new TestHandle();
            IoRegistration registration = handler.register(early);
            assertTrue(registration.isValid());

            handler.prepareToDestroy();
            assertTrue(early.closed);
            assertFalse(registration.isValid());
            TestHandle late = new TestHandle();
            assertThrows(IllegalStateException.class, () -> handler.register(late));
            assertFalse(late.registered);

            handler.destroy();
            destroyed = true;
            assertThrows(IllegalStateException.class, () -> handler.register(late));
            assertFalse(late.registered);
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

    private static final class TestHandle implements KQueueIoHandle {
        boolean registered;
        boolean closed;

        @Override
        public int ident() {
            // Never used for a real change.
            return Integer.MAX_VALUE;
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
        public void close() {
            closed = true;
        }
    }
}
