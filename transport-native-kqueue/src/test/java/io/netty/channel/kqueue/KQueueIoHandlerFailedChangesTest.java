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

import io.netty.channel.DefaultSelectStrategyFactory;
import io.netty.channel.IoEvent;
import io.netty.channel.IoEventLoop;
import io.netty.channel.IoRegistration;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.unix.FileDescriptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class KQueueIoHandlerFailedChangesTest {

    @BeforeEach
    public void setUp() {
        KQueue.ensureAvailability();
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    public void testMoreFailedChangesThanEventListCapacity() throws Exception {
        // Use a small eventlist that is not allowed to grow on its own.
        final int maxEvents = 2;
        final int failingChanges = maxEvents * 8;
        MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1,
                KQueueIoHandler.newFactory(maxEvents, DefaultSelectStrategyFactory.INSTANCE));
        FileDescriptor[] unused = FileDescriptor.pipe();
        FileDescriptor[] pipe = FileDescriptor.pipe();
        try {
            IoEventLoop loop = (IoEventLoop) group.next();
            List<IoRegistration> failingRegistrations = new ArrayList<>();
            for (int i = 0; i < failingChanges; i++) {
                failingRegistrations.add(loop.register(new TestHandle(unused[0].intValue(), null)).sync().getNow());
            }
            CountDownLatch readLatch = new CountDownLatch(1);
            IoRegistration readRegistration =
                    loop.register(new TestHandle(pipe[0].intValue(), readLatch)).sync().getNow();

            // Submit all changes from within the EventLoop so they end up in the same kevent(...) call.
            loop.submit(() -> {
                for (IoRegistration registration : failingRegistrations) {
                    // There was never a filter added for this fd, so deleting it fails with ENOENT.
                    registration.submit(Native.READ_DISABLED_OPS);
                }
                readRegistration.submit(Native.READ_ENABLED_OPS);
            }).sync();

            ByteBuffer data = ByteBuffer.allocateDirect(1).put(0, (byte) 1);
            assertThat(pipe[1].write(data, 0, 1)).isEqualTo(1);
            assertThat(readLatch.await(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            group.shutdownGracefully().syncUninterruptibly();
            unused[0].close();
            unused[1].close();
            pipe[0].close();
            pipe[1].close();
        }
    }

    private static final class TestHandle implements KQueueIoHandle {
        private final int ident;
        private final CountDownLatch readLatch;

        TestHandle(int ident, CountDownLatch readLatch) {
            this.ident = ident;
            this.readLatch = readLatch;
        }

        @Override
        public int ident() {
            return ident;
        }

        @Override
        public void handle(IoRegistration registration, IoEvent ioEvent) {
            KQueueIoEvent event = (KQueueIoEvent) ioEvent;
            if (readLatch != null && event.filter() == Native.EVFILT_READ) {
                readLatch.countDown();
            }
        }

        @Override
        public void close() {
            // NOOP
        }
    }
}
