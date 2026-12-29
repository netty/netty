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
package io.netty.channel.epoll;

import io.netty.channel.IoEvent;
import io.netty.channel.IoHandler;
import io.netty.channel.IoHandlerContext;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.IoRegistration;
import io.netty.channel.unix.FileDescriptor;
import io.netty.util.concurrent.ThreadAwareExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class EpollIoHandlerTest {
    @Test
    public void testRegisterWillNotTriggerEvent() throws Exception {
        IoHandlerFactory ioHandlerFactory = EpollIoHandler.newFactory();
        IoHandler handler = ioHandlerFactory.newHandler(new ThreadAwareExecutor() {

            @Override
            public boolean isExecutorThread(Thread thread) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        });
        handler.initialize();

        LinuxSocket socket = LinuxSocket.newSocketStream();
        AtomicReference<IoEvent> eventRef = new AtomicReference<>();
        IoRegistration registration = handler.register(new EpollIoHandle() {
            @Override
            public FileDescriptor fd() {
                return socket;
            }

            @Override
            public void handle(IoRegistration registration, IoEvent ioEvent) {
                eventRef.set(ioEvent);
            }

            @Override
            public void close() {
            }
        });
        handler.run(new IoHandlerContext() {
            @Override
            public boolean canBlock() {
                return false;
            }

            @Override
            public long delayNanos(long currentTimeNanos) {
                return 0;
            }

            @Override
            public long deadlineNanos() {
                return 0;
            }
        });
        assertTrue(registration.cancel());
        handler.prepareToDestroy();
        handler.destroy();
        socket.close();
        assertNull(eventRef.get());
    }

    /**
     * A thread that calls {@link IoHandler#wakeup()} may only get to the write after the event loop closed the eventfd.
     * The file descriptor may be reused by then, so the write must not happen.
     */
    @Test
    @Timeout(30)
    public void testWakeupAfterFileDescriptorsClosedIsDropped() {
        EpollIoHandler handler = newHandlerOwnedByCurrentThread();
        AtomicReference<Throwable> wakeupFailure = new AtomicReference<>();
        // While the handler prepares to block, wakeup() decides that a write to the eventfd is needed.
        handler.run(new BlockingContext() {
            @Override
            public boolean canBlockUntilNextDeadline() {
                handler.closeFileDescriptors();
                wakeupFailure.set(CompletableFuture.runAsync(handler::wakeup)
                        .handle((ignored, cause) -> cause).join());
                return false;
            }
        });
        assertThat(wakeupFailure.get()).isNull();
        handler.destroy();
    }

    @Test
    @Timeout(30)
    public void testWakeupWorksAfterFileDescriptorsReopened() {
        EpollIoHandler handler = newHandlerOwnedByCurrentThread();
        handler.closeFileDescriptors();
        handler.openFileDescriptors();

        AtomicReference<CompletableFuture<Void>> wakeup = new AtomicReference<>();
        // Blocks until the wakeup arrives.
        handler.run(new BlockingContext() {
            @Override
            public boolean canBlockUntilNextDeadline() {
                wakeup.set(CompletableFuture.runAsync(handler::wakeup));
                return true;
            }
        });
        assertThat(wakeup.get()).succeedsWithin(10, TimeUnit.SECONDS);
        handler.destroy();
    }

    private static EpollIoHandler newHandlerOwnedByCurrentThread() {
        Thread owner = Thread.currentThread();
        EpollIoHandler handler = (EpollIoHandler) EpollIoHandler.newFactory().newHandler(new ThreadAwareExecutor() {
            @Override
            public boolean isExecutorThread(Thread thread) {
                return thread == owner;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        });
        handler.initialize();
        return handler;
    }

    private abstract static class BlockingContext implements IoHandlerContext {
        @Override
        public boolean canBlock() {
            return true;
        }

        @Override
        public long delayNanos(long currentTimeNanos) {
            return Long.MAX_VALUE;
        }

        @Override
        public long deadlineNanos() {
            return -1;
        }
    }
}
