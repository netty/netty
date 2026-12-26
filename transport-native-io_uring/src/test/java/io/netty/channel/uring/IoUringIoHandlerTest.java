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
    @ParameterizedTest
    // A regression blocks in io_uring_enter(...), which can't be interrupted. Run in a separate thread, so the test
    // still fails instead of hanging the build.
    @Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ValueSource(booleans = { true, false })
    public void testDestroyWithEventFdPoll(boolean multishot) throws Exception {
        assumeTrue(!multishot || IoUring.isPollAddMultishotSupported());
        // Use a tiny ring and only a few iterations: the kernel releases the memory of a closed ring asynchronously, so
        // creating many rings in a row can hit the memlock / memory limits of CI runners (ENOMEM in io_uring_setup).
        IoHandlerFactory factory = IoUringIoHandler.newFactory(new IoUringIoHandlerConfig().setRingSize(4)
                .setMsgRingWakeup(false).setEventFdPollMultishot(multishot));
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
            // The eventfd poll is only submitted from run(), so run once to make sure it's actually in flight.
            runOnceWithoutBlocking(handler);
            assertTrue(handler.isEventFdPollArmed());
            // ManualIoEventLoop calls prepareToDestroy() several times in a row before destroy(). With the eventfd
            // read we used before, the kernel could still write to its buffer after destroy() returned. The eventfd
            // poll must not hold back the drains, or the second call would block forever.
            // The poll must not be submitted while a drain is pending: since Linux 6.16 it would then hold back every
            // request that is submitted later, including its own cancel.
            handler.prepareToDestroy();
            assertFalse(handler.isEventFdPollArmed() && handler.pendingDrains() > 0);
            handler.prepareToDestroy();
            assertFalse(handler.isEventFdPollArmed() && handler.pendingDrains() > 0);
            handler.destroy();
            assertThat(handler.pendingDrains()).isZero();
        }
    }

    // See https://github.com/netty/netty/issues/18483
    @ParameterizedTest
    // A regression blocks in io_uring_enter(...), which can't be interrupted. Run in a separate thread, so the test
    // still fails instead of hanging the build.
    @Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ValueSource(booleans = { true, false })
    public void testDestroyWithEventFdPollAndPendingWakeup(boolean multishot) throws Exception {
        assumeTrue(!multishot || IoUring.isPollAddMultishotSupported());
        // Use a tiny ring and only a few iterations, see testDestroyWithEventFdPoll.
        IoHandlerFactory factory = IoUringIoHandler.newFactory(new IoUringIoHandlerConfig().setRingSize(4)
                .setMsgRingWakeup(false).setEventFdPollMultishot(multishot));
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
            assertTrue(handler.isEventFdPollArmed());
            // Close the wakeup gate with an event written but its completion not yet processed.
            handler.wakeup();
            handler.destroy();
            // The eventfd poll must not hold back the drain of destroy().
            assertThat(handler.pendingDrains()).isZero();
        }
    }

    // After prepareToDestroy() the event loop keeps running until the quiet period is over, so it must still be woken
    // up. prepareToDestroy() cancels the eventfd poll, so it must be armed again.
    @ParameterizedTest
    // A regression blocks in io_uring_enter(...), which can't be interrupted. Run in a separate thread, so the test
    // still fails instead of hanging the build.
    @Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ValueSource(booleans = { true, false })
    public void testEventFdWakeupAfterPrepareToDestroy(boolean multishot) {
        assumeTrue(!multishot || IoUring.isPollAddMultishotSupported());
        IoUringIoHandler handler = (IoUringIoHandler) IoUringIoHandler.newFactory(new IoUringIoHandlerConfig()
                .setRingSize(4).setMsgRingWakeup(false).setEventFdPollMultishot(multishot)).newHandler(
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
        try {
            runOnceWithoutBlocking(handler);
            assertTrue(handler.isEventFdPollArmed());
            handler.prepareToDestroy();
            for (int i = 0; i < 3; i++) {
                handler.wakeup();
                // Blocks until the wakeup arrives, there is no deadline.
                assertEquals(0, runBlocking(handler));
            }
        } finally {
            handler.destroy();
        }
        assertThat(handler.pendingDrains()).isZero();
    }

    // Each wakeup must wake up the event loop, which also means that the eventfd poll must be armed again after each
    // completion (single shot) or stay armed (multishot), and that the wakeup flag is reset. Otherwise one of the
    // run() calls below blocks forever, as there is no deadline.
    @ParameterizedTest
    // A regression blocks in io_uring_enter(...), which can't be interrupted. Run in a separate thread, so the test
    // still fails instead of hanging the build.
    @Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ValueSource(booleans = { true, false })
    public void testEventFdWakeup(boolean multishot) {
        assumeTrue(!multishot || IoUring.isPollAddMultishotSupported());
        IoUringIoHandler handler = (IoUringIoHandler) IoUringIoHandler.newFactory(new IoUringIoHandlerConfig()
                .setRingSize(4).setMsgRingWakeup(false).setEventFdPollMultishot(multishot)).newHandler(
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
        try {
            for (int i = 0; i < 5; i++) {
                handler.wakeup();
                // Blocks until the wakeup arrives, there is no deadline.
                assertEquals(0, runBlocking(handler));
                assertTrue(handler.isEventFdPollArmed());
            }
        } finally {
            handler.prepareToDestroy();
            handler.destroy();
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
            // Let the loop submit its eventfd poll first, so the task below can wake it up.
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
            // Run once, like the event loop does before it's destroyed, so the eventfd poll is in flight.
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
            // Run once, like the event loop does before it's destroyed, so the eventfd poll is in flight.
            runOnceWithoutBlocking(handler);
            handler.prepareToDestroy();
            // Nobody ever writes to the eventfd, so this poll and so the drain submitted by destroy() will never
            // complete. See testDestroyDoesNotWaitForeverForDrainBeforePrepareToDestroy for the same with a poll that
            // was submitted before prepareToDestroy().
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
            assertEquals(0, runBlocking(handler));
        } finally {
            handler.prepareToDestroy();
            handler.destroy();
        }
    }

    // A request that never completes and was submitted before prepareToDestroy() holds back both drains, and so also
    // all requests that were submitted after the drain of prepareToDestroy(). We used to keep an eventfd read in flight
    // that destroy() had to wait for, which then never completed. Neither the eventfd poll nor the wakeups that are
    // posted to the ring need this, so destroy() must not wait forever here.
    @ParameterizedTest
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    @ValueSource(booleans = { true, false })
    public void testDestroyDoesNotWaitForeverForDrainBeforePrepareToDestroy(boolean msgRingWakeup) throws Exception {
        assumeTrue(!msgRingWakeup || IoUring.isRegisterSendMsgRingSupported());
        IoUringIoHandler handler = (IoUringIoHandler) IoUringIoHandler.newFactory(
                new IoUringIoHandlerConfig().setRingSize(4).setMsgRingWakeup(msgRingWakeup)).newHandler(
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

    // Runs the handler once and blocks until something completes, as there is no deadline.
    private static int runBlocking(IoUringIoHandler handler) {
        return handler.run(new IoHandlerContext() {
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
        });
    }

    // Runs the handler once so that it submits its eventfd poll. The context pretends to be allowed to block but has
    // an already expired deadline, so run() returns immediately and the eventfd poll stays pending.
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
