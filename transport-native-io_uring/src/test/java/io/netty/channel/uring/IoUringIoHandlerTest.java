/*
 * Copyright 2025 The Netty Project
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

import io.netty.channel.IoEvent;
import io.netty.channel.IoHandler;
import io.netty.channel.IoHandlerContext;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.IoRegistration;
import io.netty.channel.ManualIoEventLoop;
import io.netty.channel.unix.FileDescriptor;
import io.netty.util.concurrent.ThreadAwareExecutor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;


import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class IoUringIoHandlerTest {

    @BeforeAll
    public static void loadJNI() {
        assumeTrue(IoUring.isAvailable());
    }

    @Test
    public void testOptions() {
        IoUringIoHandlerConfig config = new IoUringIoHandlerConfig();
        config.setMaxBoundedWorker(2)
                .setMaxUnboundedWorker(2)
                .setRingSize(4);
        IoHandlerFactory ioHandlerFactory = IoUringIoHandler.newFactory(config);
        IoHandler handler = ioHandlerFactory.newHandler(new ThreadAwareExecutor() {

            @Override
            public boolean isExecutorThread(Thread thread) {
                return false;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        });
        handler.initialize();
        handler.prepareToDestroy();
        handler.destroy();
    }

    @Test
    public void testSkipNotSupported() throws Exception {
        IoHandlerFactory ioHandlerFactory = IoUringIoHandler.newFactory();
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
        IoRegistration registration = handler.register(new IoUringIoHandle() {
            @Override
            public void handle(IoRegistration registration, IoEvent ioEvent) {
                fail();
            }

            @Override
            public void close() {
                // Noop
            }
        });
        assertThrows(IllegalArgumentException.class, () ->
                registration.submit(new IoUringIoOps(Native.IORING_OP_NOP, (byte) Native.IOSQE_CQE_SKIP_SUCCESS,
                            (short) 0, -1, 0, 0, 0, 0, (short) 0, (short) 0, (short) 0, 0, 0)));
        assertTrue(registration.cancel());
        assertFalse(registration.isValid());
        handler.prepareToDestroy();
        handler.destroy();
    }

    @Test
    @DisabledIf("setUpCQSizeUnavailable")
    public void testSetCqSizeOptions() {
        IoUringIoHandlerConfig config = new IoUringIoHandlerConfig();
        config.setMaxBoundedWorker(2)
                .setMaxUnboundedWorker(2)
                .setRingSize(4)
                .setCqSize(32);
        IoHandlerFactory ioHandlerFactory = IoUringIoHandler.newFactory(config);
        IoHandler handler = ioHandlerFactory.newHandler(new ThreadAwareExecutor() {

            @Override
            public boolean isExecutorThread(Thread thread) {
                return false;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        });
        handler.initialize();
        handler.prepareToDestroy();
        handler.destroy();
    }

    @Test
    public void testSubmitAfterDestroy() throws  Exception {
        IoHandlerFactory ioHandlerFactory = IoUringIoHandler.newFactory();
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
        IoRegistration registration = handler.register(new IoUringIoHandle() {
            @Override
            public void handle(IoRegistration registration, IoEvent ioEvent) {
                fail();
            }

            @Override
            public void close() {
                // Noop
            }
        });
        handler.prepareToDestroy();
        handler.destroy();
        assertThrows(IllegalStateException.class,  () ->
                registration.submit(new IoUringIoOps(Native.IORING_OP_NOP, (byte) 0,
                        (short) 0, -1, 0, 0, 0, 0, (short) 0, (short) 0, (short) 0, 0, 0)));
    }

    // See https://github.com/netty/netty/issues/18483
    @Test
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    public void testDestroyWaitsForEventFdRead() throws Exception {
        // Use a tiny ring and only a few iterations: the kernel releases the memory of a closed ring asynchronously, so
        // creating many rings in a row can hit the memlock / memory limits of CI runners (ENOMEM in io_uring_setup).
        // This tests the eventfd based wakeup, so make sure we use it.
        IoHandlerFactory factory = IoUringIoHandler.newFactory(
                new IoUringIoHandlerConfig().setRingSize(4).setMsgRingWakeup(false));
        for (int i = 0; i < 10; i++) {
            IoUringIoHandler handler = (IoUringIoHandler) factory.newHandler(
                    new ThreadAwareExecutor() {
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
            handler.register(new IoUringIoHandle() {
                @Override
                public void handle(IoRegistration registration, IoEvent ioEvent) {
                    // Noop
                }

                @Override
                public void close() {
                    // Noop
                }
            });
            // The eventfd read is only submitted from run(), so run once to make sure a read is actually in flight.
            // Without this the test would not exercise the eventfd handling in prepareToDestroy() / destroy() at all.
            runOnceWithoutBlocking(handler);
            assertTrue(handler.isEventFdReadPending());
            // SingleThreadIoEventLoop may call prepareToDestroy() several times in a row before destroy(). Each call
            // writes to the eventfd and re-arms the eventfd read behind an IOSQE_IO_DRAIN request, so the read can
            // end up executing in an io-wq worker that still copies into eventfdReadBuf after destroy() returned.
            handler.prepareToDestroy();
            handler.prepareToDestroy();
            handler.destroy();
            assertFalse(handler.isEventFdReadPending());
        }
    }

    // See https://github.com/netty/netty/issues/18483
    @Test
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    public void testDestroyWaitsForEventFdReadWithPendingWakeup() throws Exception {
        // Use a tiny ring and only a few iterations, see testDestroyWaitsForEventFdRead.
        IoHandlerFactory factory = IoUringIoHandler.newFactory(
                new IoUringIoHandlerConfig().setRingSize(4).setMsgRingWakeup(false));
        for (int i = 0; i < 10; i++) {
            IoUringIoHandler handler = (IoUringIoHandler) factory.newHandler(
                    new ThreadAwareExecutor() {
                        @Override
                        public boolean isExecutorThread(Thread thread) {
                            // Not the executor thread, so wakeup() writes to the eventfd.
                            return false;
                        }

                        @Override
                        public void execute(Runnable command) {
                            command.run();
                        }
                    });
            handler.initialize();
            runOnceWithoutBlocking(handler);
            assertTrue(handler.isEventFdReadPending());
            // Close the wakeup gate with an event written but its completion not yet processed. destroy() must wait
            // for the read to complete, as the kernel may still be copying into the read buffer.
            handler.wakeup();
            handler.destroy();
            assertFalse(handler.isEventFdReadPending());
        }
    }

    // A timeout of more than Integer.MAX_VALUE seconds (about 68 years) could produce a negative tv_nsec. The kernel
    // rejected the timeout with EINVAL, so run() returned at once and the event loop busy-spun.
    @ParameterizedTest
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    @ValueSource(longs = {
            // About 68 years. Without a scheduled task this is the exact timeout the handler gets. The seconds are
            // capped at Integer.MAX_VALUE, which leaves a remainder of 2^31 ns that used to be truncated to a
            // negative int.
            Integer.MAX_VALUE * 1000000000L + (1L << 31),
            // The kernel saturates this to KTIME_MAX and then adds the current time, which overflows if we don't cap
            // the timeout ourselves.
            Long.MAX_VALUE
    })
    public void testVeryLongTimeoutBlocks(long timeoutNanos) throws Exception {
        ManualIoEventLoop loop = new ManualIoEventLoop(Thread.currentThread(), IoUringIoHandler.newFactory());
        try {
            // Let the loop submit its eventfd read first, so the task below can wake it up.
            loop.runNow();
            AtomicBoolean taskRan = new AtomicBoolean();
            CountDownLatch aboutToBlock = new CountDownLatch(1);
            Thread waker = new Thread(() -> {
                try {
                    aboutToBlock.await();
                    // The fixed loop blocks until the task arrives whatever this delay is. It only gives the buggy
                    // loop time to return early, so that the test can detect it.
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                loop.execute(() -> taskRan.set(true));
            });
            waker.start();

            aboutToBlock.countDown();
            loop.run(timeoutNanos);
            assertTrue(taskRan.get(), "run() returned before it was woken up");
            waker.join();
        } finally {
            loop.shutdown();
            while (!loop.isTerminated()) {
                loop.runNow();
            }
        }
    }

    // destroy() used an IORING_OP_LINK_TIMEOUT with a non-zero sqe->off, which the kernel rejects with EINVAL. This
    // also failed the linked drain NOP, so destroy() never waited for in-flight IO to complete.
    @Test
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    public void testDestroyWaitsForDrain() throws Exception {
        IoUringIoHandler handler = newHandlerForDestroyTest();
        FileDescriptor fd = Native.newBlockingEventFd();
        try {
            AtomicInteger pollInResult = new AtomicInteger();
            AtomicBoolean unregistered = new AtomicBoolean();
            IoRegistration registration = handler.register(new IoUringIoHandle() {
                @Override
                public void handle(IoRegistration registration, IoEvent ioEvent) {
                    IoUringIoEvent event = (IoUringIoEvent) ioEvent;
                    if (event.data() == 1) {
                        pollInResult.set(event.res());
                    }
                }

                @Override
                public void close() {
                    // Noop, so we can still submit after prepareToDestroy().
                }

                @Override
                public void unregistered() {
                    unregistered.set(true);
                }
            });
            // Make sure the eventfd read is in flight, prepareToDestroy() waits for its completion.
            runOnceWithoutBlocking(handler);
            handler.prepareToDestroy();

            registration.submit(IoUringIoOps.newPollAdd(fd.intValue(), (byte) 0, Native.POLLIN, 0, (short) 1));
            registration.cancel();
            // Make the poll complete. It is processed while destroy() waits for the drain.
            Native.eventFdWrite(fd.intValue(), 1L);
            handler.destroy();

            assertThat(handler.pendingDrains()).isZero();
            assertThat(pollInResult.get() & Native.POLLIN).isEqualTo(Native.POLLIN);
            assertTrue(unregistered.get());
        } finally {
            fd.close();
        }
    }

    @Test
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    public void testDestroyDoesNotWaitForeverForDrain() throws Exception {
        IoUringIoHandler handler = newHandlerForDestroyTest();
        FileDescriptor fd = Native.newBlockingEventFd();
        try {
            AtomicBoolean completed = new AtomicBoolean();
            IoRegistration registration = handler.register(new IoUringIoHandle() {
                @Override
                public void handle(IoRegistration registration, IoEvent ioEvent) {
                    completed.set(true);
                }

                @Override
                public void close() {
                    // Noop, so the poll stays in flight.
                }
            });
            // Make sure the eventfd read is in flight, prepareToDestroy() waits for its completion.
            runOnceWithoutBlocking(handler);
            handler.prepareToDestroy();
            // Nobody ever writes to the eventfd, so this poll and so the drain submitted by destroy() will never
            // complete. We must only submit it after prepareToDestroy(): otherwise it would also block the drain
            // submitted by prepareToDestroy(), and so the eventfd read that was resubmitted behind it. destroy() then
            // waits for this read in drainEventFd() without a timeout, before it reaches the timed wait for the drain.
            registration.submit(IoUringIoOps.newPollAdd(fd.intValue(), (byte) 0, Native.POLLIN, 0, (short) 1));
            handler.destroy();

            // destroy() gave up waiting for the drain.
            assertThat(handler.pendingDrains()).isPositive();
            assertFalse(completed.get());
        } finally {
            fd.close();
        }
    }

    @Test
    // A regression blocks in io_uring_enter(...), which can't be interrupted. Run in a separate thread, so the test
    // still fails instead of hanging the build.
    @Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @DisabledIf("msgRingWakeupUnsupported")
    public void testMsgRingWakeupBeforeInitialize() {
        IoUringIoHandler handler = (IoUringIoHandler) IoUringIoHandler.newFactory(
                new IoUringIoHandlerConfig().setRingSize(4).setMsgRingWakeup(true)).newHandler(
                new ThreadAwareExecutor() {
                    @Override
                    public boolean isExecutorThread(Thread thread) {
                        // Not the executor thread, so wakeup() sends a wakeup.
                        return false;
                    }

                    @Override
                    public void execute(Runnable command) {
                        command.run();
                    }
                });
        // The ring is not enabled yet, so we can't send the wakeup. This must not stop later wakeups.
        handler.wakeup();
        handler.initialize();
        try {
            handler.wakeup();
            // Blocks until the wakeup arrives, there is no deadline.
            assertEquals(0, handler.run(new IoHandlerContext() {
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
            }));
        } finally {
            handler.prepareToDestroy();
            handler.destroy();
        }
    }

    // With the eventfd based wakeup, a request that never completes and was submitted before prepareToDestroy() also
    // holds back the eventfd read, which destroy() has to wait for (see testDestroyDoesNotWaitForeverForDrain). The
    // wakeups that are posted to the ring don't need such a read, so destroy() must not wait forever here.
    @Test
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    @DisabledIf("msgRingWakeupUnsupported")
    public void testDestroyWithMsgRingWakeupDoesNotWaitForeverForDrain() throws Exception {
        IoUringIoHandler handler = (IoUringIoHandler) IoUringIoHandler.newFactory(
                new IoUringIoHandlerConfig().setRingSize(4).setMsgRingWakeup(true)).newHandler(
                new ThreadAwareExecutor() {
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
        FileDescriptor fd = Native.newBlockingEventFd();
        try {
            AtomicBoolean completed = new AtomicBoolean();
            IoRegistration registration = handler.register(new IoUringIoHandle() {
                @Override
                public void handle(IoRegistration registration, IoEvent ioEvent) {
                    completed.set(true);
                }

                @Override
                public void close() {
                    // Noop, so the poll stays in flight.
                }
            });
            // Nobody ever writes to the eventfd, so this poll and so both drains will never complete.
            registration.submit(IoUringIoOps.newPollAdd(fd.intValue(), (byte) 0, Native.POLLIN, 0, (short) 1));
            runOnceWithoutBlocking(handler);
            handler.prepareToDestroy();
            handler.destroy();

            assertThat(handler.pendingDrains()).isPositive();
            assertFalse(completed.get());
        } finally {
            fd.close();
        }
    }

    private static boolean msgRingWakeupUnsupported() {
        return !IoUring.isRegisterSendMsgRingSupported();
    }

    private static IoUringIoHandler newHandlerForDestroyTest() {
        IoUringIoHandler handler = (IoUringIoHandler) IoUringIoHandler.newFactory(4).newHandler(
                new ThreadAwareExecutor() {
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
        return handler;
    }

    // Runs the handler once so that it submits its eventfd read. The context pretends to be allowed to block but has
    // an already expired deadline, so run() returns immediately and the eventfd read stays pending.
    private static void runOnceWithoutBlocking(IoUringIoHandler handler) {
        handler.run(new IoHandlerContext() {
            @Override
            public boolean canBlock() {
                return true;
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
    }

    private static boolean setUpCQSizeUnavailable() {
        return !IoUring.isSetupCqeSizeSupported();
    }
}
