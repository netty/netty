/*
 * Copyright 2013 The Netty Project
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
package io.netty.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public class HashedWheelTimerTest {

    @Test
    public void testScheduleTimeoutShouldNotRunBeforeDelay() throws InterruptedException {
        final Timer timer = new HashedWheelTimer();
        final CountDownLatch barrier = new CountDownLatch(1);
        final Timeout timeout = timer.newTimeout(new TimerTask() {
            @Override
            public void run(Timeout timeout) throws Exception {
                fail("This should not have run");
                barrier.countDown();
            }
        }, 10, TimeUnit.SECONDS);
        assertFalse(barrier.await(3, TimeUnit.SECONDS));
        assertFalse(timeout.isExpired(), "timer should not expire");
        timer.stop();
    }

    @Test
    public void testScheduleTimeoutShouldRunAfterDelay() throws InterruptedException {
        final Timer timer = new HashedWheelTimer();
        final CountDownLatch barrier = new CountDownLatch(1);
        final Timeout timeout = timer.newTimeout(new TimerTask() {
            @Override
            public void run(Timeout timeout) throws Exception {
                barrier.countDown();
            }
        }, 2, TimeUnit.SECONDS);
        assertTrue(barrier.await(10, TimeUnit.SECONDS));
        assertTrue(timeout.isExpired(), "timer should expire");
        timer.stop();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    public void testNewTimeoutPreservesInterruptStatusDuringStart(final boolean interrupted) throws Exception {
        final Semaphore startWorker = new Semaphore(0);
        final HashedWheelTimer timer = new HashedWheelTimer(new ThreadFactory() {
            @Override
            public Thread newThread(final Runnable worker) {
                return new Thread(new Runnable() {
                    @Override
                    public void run() {
                        startWorker.acquireUninterruptibly();
                        worker.run();
                    }
                });
            }
        });
        final CountDownLatch expired = new CountDownLatch(1);
        final FutureTask<Boolean> schedule = new FutureTask<Boolean>(new Callable<Boolean>() {
            @Override
            public Boolean call() throws Exception {
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                timer.newTimeout(createCountDownLatchTimerTask(expired), 1, TimeUnit.MILLISECONDS);
                boolean interruptedAfterStart = Thread.currentThread().isInterrupted();
                timer.newTimeout(createNoOpTimerTask(), 1, TimeUnit.MILLISECONDS);
                assertEquals(interruptedAfterStart, Thread.currentThread().isInterrupted());
                return interruptedAfterStart;
            }
        });
        Thread caller = new Thread(schedule);
        caller.setDaemon(true);
        caller.start();
        try {
            // Keep the worker from initializing until the caller has entered the startup wait.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            Thread.State callerState;
            while ((callerState = caller.getState()) != Thread.State.WAITING && !schedule.isDone() &&
                    System.nanoTime() - deadline < 0) {
                Thread.yield();
            }
            assertEquals(Thread.State.WAITING, callerState, "caller did not wait for timer startup");
            startWorker.release();
            assertEquals(interrupted, schedule.get(5, TimeUnit.SECONDS));
            assertTrue(expired.await(5, TimeUnit.SECONDS));
        } finally {
            startWorker.release();
            timer.stop();
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 3000, unit = TimeUnit.MILLISECONDS)
    public void testStopTimer() throws InterruptedException {
        final CountDownLatch latch = new CountDownLatch(3);
        final Timer timerProcessed = new HashedWheelTimer();
        for (int i = 0; i < 3; i ++) {
            timerProcessed.newTimeout(new TimerTask() {
                @Override
                public void run(final Timeout timeout) throws Exception {
                    latch.countDown();
                }
            }, 1, TimeUnit.MILLISECONDS);
        }

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Timed out waiting for latch");
        assertEquals(0, timerProcessed.stop().size(), "Number of unprocessed timeouts should be 0");

        final Timer timerUnprocessed = new HashedWheelTimer();
        for (int i = 0; i < 5; i ++) {
            timerUnprocessed.newTimeout(new TimerTask() {
                @Override
                public void run(Timeout timeout) throws Exception {
                }
            }, 5, TimeUnit.SECONDS);
        }
        assertFalse(timerUnprocessed.stop().isEmpty(), "Number of unprocessed timeouts should be greater than 0");
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 3000, unit = TimeUnit.MILLISECONDS)
    public void testTimerShouldThrowExceptionAfterShutdownForNewTimeouts() throws InterruptedException {
        final CountDownLatch latch = new CountDownLatch(3);
        final HashedWheelTimer timer = new HashedWheelTimer();
        for (int i = 0; i < 3; i ++) {
            timer.newTimeout(new TimerTask() {
                @Override
                public void run(Timeout timeout) throws Exception {
                    latch.countDown();
                }
            }, 1, TimeUnit.MILLISECONDS);
        }

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Timed out waiting for latch");
        timer.stop();

        assertThrows(IllegalStateException.class, new Executable() {
            @Override
            public void execute() {
                timer.newTimeout(createNoOpTimerTask(), 1, TimeUnit.MILLISECONDS);
            }
        });
        // All three timeouts expired and the rejected one must not be counted either.
        assertEquals(0, timer.pendingTimeouts());
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testNewTimeoutRacingWithStop() {
        final AtomicReference<Set<Timeout>> unprocessed = new AtomicReference<Set<Timeout>>();
        final HashedWheelTimer timer = new HashedWheelTimer() {
            @Override
            public void start() {
                super.start();
                // Stop the timer after newTimeout() started it but before it added the timeout to the queue. This
                // lets the worker terminate before the timeout is added.
                if (unprocessed.get() == null) {
                    unprocessed.set(stop());
                }
            }
        };

        assertThrows(IllegalStateException.class, new Executable() {
            @Override
            public void execute() {
                timer.newTimeout(createNoOpTimerTask(), 1, TimeUnit.MILLISECONDS);
            }
        });
        assertTrue(unprocessed.get().isEmpty());
        assertEquals(0, timer.pendingTimeouts());
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testTimerOverflowWheelLength() throws InterruptedException {
        final HashedWheelTimer timer = new HashedWheelTimer(
            Executors.defaultThreadFactory(), 100, TimeUnit.MILLISECONDS, 32);
        final CountDownLatch latch = new CountDownLatch(3);

        timer.newTimeout(new TimerTask() {
            @Override
            public void run(final Timeout timeout) throws Exception {
                timer.newTimeout(this, 100, TimeUnit.MILLISECONDS);
                latch.countDown();
            }
        }, 100, TimeUnit.MILLISECONDS);

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Timed out waiting for latch");
        assertFalse(timer.stop().isEmpty());
    }

    @Test
    public void testExecutionOnTime() throws InterruptedException {
        int tickDuration = 200;
        int timeout = 125;
        // Deliberately generous so CI jitter and GC pauses do not make the test flaky, while a timer
        // that fires way too late still fails.
        int maxTimeout = timeout + 10 * tickDuration;
        final HashedWheelTimer timer = new HashedWheelTimer(tickDuration, TimeUnit.MILLISECONDS);
        final BlockingQueue<Long> queue = new LinkedBlockingQueue<Long>();

        int scheduledTasks = 100000;
        for (int i = 0; i < scheduledTasks; i++) {
            final long start = System.nanoTime();
            timer.newTimeout(new TimerTask() {
                @Override
                public void run(final Timeout timeout) throws Exception {
                    queue.add(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
                }
            }, timeout, TimeUnit.MILLISECONDS);
        }

        for (int i = 0; i < scheduledTasks; i++) {
            long delay = queue.take();
            assertTrue(delay >= timeout && delay < maxTimeout,
                "Timeout + " + scheduledTasks + " delay " + delay + " must be " + timeout + " <= delay < "
                        + maxTimeout);
        }

        timer.stop();
    }

    @Test
    public void testExecutionOnTaskExecutor() throws InterruptedException {
        int timeout = 10;

        final CountDownLatch latch = new CountDownLatch(1);
        final CountDownLatch timeoutLatch = new CountDownLatch(1);
        Executor executor = new Executor() {
            @Override
            public void execute(Runnable command) {
                try {
                    command.run();
                } finally {
                    latch.countDown();
                }
            }
        };
        final HashedWheelTimer timer = new HashedWheelTimer(Executors.defaultThreadFactory(), 100,
                TimeUnit.MILLISECONDS, 32, true, 2, executor);
        timer.newTimeout(new TimerTask() {
            @Override
            public void run(final Timeout timeout) throws Exception {
                timeoutLatch.countDown();
            }
        }, timeout, TimeUnit.MILLISECONDS);

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Timed out waiting for latch");
        assertTrue(timeoutLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for timeoutLatch");
        timer.stop();
    }

    @Test
    public void testRejectedExecutionExceptionWhenTooManyTimeoutsAreAddedBackToBack() {
        final HashedWheelTimer timer = new HashedWheelTimer(Executors.defaultThreadFactory(), 100,
            TimeUnit.MILLISECONDS, 32, true, 2);
        timer.newTimeout(createNoOpTimerTask(), 5, TimeUnit.SECONDS);
        timer.newTimeout(createNoOpTimerTask(), 5, TimeUnit.SECONDS);
        try {
            assertThrows(RejectedExecutionException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    timer.newTimeout(createNoOpTimerTask(), 1, TimeUnit.MILLISECONDS);
                }
            });
        } finally {
            timer.stop();
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 10, unit = TimeUnit.SECONDS)
    public void testNewTimeoutShouldStopThrowingRejectedExecutionExceptionWhenExistingTimeoutIsCancelled()
        throws InterruptedException {
        final int tickDurationMs = 100;
        final HashedWheelTimer timer = new HashedWheelTimer(Executors.defaultThreadFactory(), tickDurationMs,
            TimeUnit.MILLISECONDS, 32, true, 2);
        timer.newTimeout(createNoOpTimerTask(), 5, TimeUnit.SECONDS);
        Timeout timeoutToCancel = timer.newTimeout(createNoOpTimerTask(), 5, TimeUnit.SECONDS);
        assertTrue(timeoutToCancel.cancel());

        // The cancellation is only processed by the worker thread on its next tick.
        while (timer.pendingTimeouts() != 1) {
            Thread.sleep(10);
        }

        final CountDownLatch secondLatch = new CountDownLatch(1);
        timer.newTimeout(createCountDownLatchTimerTask(secondLatch), 90, TimeUnit.MILLISECONDS);

        assertTrue(secondLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for secondLatch");
        timer.stop();
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 3000, unit = TimeUnit.MILLISECONDS)
    public void testNewTimeoutShouldStopThrowingRejectedExecutionExceptionWhenExistingTimeoutIsExecuted()
        throws InterruptedException {
        final CountDownLatch latch = new CountDownLatch(1);
        final HashedWheelTimer timer = new HashedWheelTimer(Executors.defaultThreadFactory(), 25,
            TimeUnit.MILLISECONDS, 4, true, 2);
        timer.newTimeout(createNoOpTimerTask(), 5, TimeUnit.SECONDS);
        timer.newTimeout(createCountDownLatchTimerTask(latch), 90, TimeUnit.MILLISECONDS);

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Timed out waiting for latch");

        final CountDownLatch secondLatch = new CountDownLatch(1);
        timer.newTimeout(createCountDownLatchTimerTask(secondLatch), 90, TimeUnit.MILLISECONDS);

        assertTrue(secondLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for secondLatch");
        timer.stop();
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 30, unit = TimeUnit.SECONDS)
    public void reportPendingTimeouts() throws InterruptedException {
        final CountDownLatch latch = new CountDownLatch(1);
        final HashedWheelTimer timer = new HashedWheelTimer();
        try {
            final Timeout t1 = timer.newTimeout(createNoOpTimerTask(), 100, TimeUnit.MINUTES);
            final Timeout t2 = timer.newTimeout(createNoOpTimerTask(), 100, TimeUnit.MINUTES);

            assertEquals(2, timer.pendingTimeouts());
            t1.cancel();
            t2.cancel();

            // Schedule a task that expires, so we know the worker thread processed at least one more tick.
            timer.newTimeout(createCountDownLatchTimerTask(latch), 90, TimeUnit.MILLISECONDS);
            assertTrue(latch.await(60, TimeUnit.SECONDS), "Timed out waiting for latch");

            // Cancelled timeouts are only removed by the worker thread, so do not assume exactly when that happens.
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (timer.pendingTimeouts() != 0 && System.nanoTime() - deadline < 0) {
                Thread.sleep(10);
            }
            assertEquals(0, timer.pendingTimeouts());
        } finally {
            timer.stop();
        }
    }

    @Test
    public void testOverflow() throws InterruptedException  {
        final HashedWheelTimer timer = new HashedWheelTimer();
        final CountDownLatch latch = new CountDownLatch(1);
        Timeout timeout = timer.newTimeout(new TimerTask() {
            @Override
            public void run(Timeout timeout) {
                latch.countDown();
            }
        }, Long.MAX_VALUE, TimeUnit.MILLISECONDS);
        assertFalse(latch.await(1, TimeUnit.SECONDS));
        timeout.cancel();
        timer.stop();
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 3000, unit = TimeUnit.MILLISECONDS)
    public void testStopTimerCancelsPendingTasks() throws InterruptedException {
        final Timer timerUnprocessed = new HashedWheelTimer();
        for (int i = 0; i < 5; i ++) {
            timerUnprocessed.newTimeout(new TimerTask() {
                @Override
                public void run(Timeout timeout) throws Exception {
                }
            }, 5, TimeUnit.SECONDS);
        }
        Thread.sleep(1000L); // sleep for a second

        for (Timeout timeout : timerUnprocessed.stop()) {
            assertTrue(timeout.isCancelled(), "All unprocessed tasks should be canceled");
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 10, unit = TimeUnit.SECONDS)
    public void testPendingTimeoutsShouldBeCountedCorrectlyWhenTimeoutCancelledWithinGoalTick()
        throws InterruptedException {
        final HashedWheelTimer timer = new HashedWheelTimer();
        final CountDownLatch barrier = new CountDownLatch(1);
        // A total of 11 timeouts with the same delay are submitted, and they will be processed in the same tick.
        timer.newTimeout(new TimerTask() {
            @Override
            public void run(Timeout timeout) throws Exception {
                barrier.countDown();
                Thread.sleep(1000);
            }
        }, 200, TimeUnit.MILLISECONDS);
        List<Timeout> timeouts = new ArrayList<Timeout>();
        for (int i = 0; i < 10; i++) {
            timeouts.add(timer.newTimeout(createNoOpTimerTask(), 200, TimeUnit.MILLISECONDS));
        }
        barrier.await();
        // The simulation here is that the timeout has been transferred to a bucket and is canceled before it is
        // actually expired in the goal tick.
        for (Timeout timeout : timeouts) {
            timeout.cancel();
        }
        while (timer.pendingTimeouts() != 0) {
            Thread.sleep(10);
        }
        assertEquals(0, timer.pendingTimeouts());
        timer.stop();
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testNewTimeoutRacingStopOnUnstartedTimerDoesNotHang() throws Exception {
        // start() reads WORKER_STATE_INIT, stop() then moves the state to WORKER_STATE_SHUTDOWN, the CAS in start()
        // fails, and start() used to wait forever for a worker thread that is never started.
        final AtomicReference<HashedWheelTimer> timerRef = new AtomicReference<HashedWheelTimer>();
        final AtomicInteger round = new AtomicInteger();
        final AtomicInteger newTimeoutDone = new AtomicInteger();
        final AtomicBoolean done = new AtomicBoolean();
        Thread newTimeoutThread = new Thread(new Runnable() {
            @Override
            public void run() {
                for (int i = 1; ; i++) {
                    while (round.get() < i) {
                        if (done.get()) {
                            return;
                        }
                        Thread.yield();
                    }
                    try {
                        timerRef.get().newTimeout(createNoOpTimerTask(), 1, TimeUnit.HOURS);
                    } catch (IllegalStateException expected) {
                        // stop() won the race.
                    }
                    newTimeoutDone.set(i);
                }
            }
        });
        newTimeoutThread.setDaemon(true);
        newTimeoutThread.start();
        try {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            for (int i = 1; i <= 2000 && System.nanoTime() < end; i++) {
                HashedWheelTimer timer = new HashedWheelTimer(
                        Executors.defaultThreadFactory(), 100, TimeUnit.MILLISECONDS, 8);
                timerRef.set(timer);
                round.set(i);
                timer.stop();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (newTimeoutDone.get() < i) {
                    assertThat(System.nanoTime() - deadline)
                            .as("newTimeout() racing stop() did not return in round %d", i)
                            .isNegative();
                    Thread.yield();
                }
            }
        } finally {
            done.set(true);
        }
        newTimeoutThread.join();
    }

    private static TimerTask createNoOpTimerTask() {
        return new TimerTask() {
            @Override
            public void run(final Timeout timeout) throws Exception {
            }
        };
    }

    private static TimerTask createCountDownLatchTimerTask(final CountDownLatch latch) {
        return new TimerTask() {
            @Override
            public void run(final Timeout timeout) throws Exception {
                latch.countDown();
            }
        };
    }
}
