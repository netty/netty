/*
 * Copyright 2015 The Netty Project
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
package io.netty.util.concurrent;

import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;

import java.util.Collections;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public class SingleThreadEventExecutorTest {

    private static final class TestThread extends Thread {
        private final CountDownLatch startedLatch = new CountDownLatch(1);
        private final CountDownLatch runLatch = new CountDownLatch(1);

        TestThread(Runnable task) {
            super(task);
        }

        @Override
        public void start() {
            super.start();
            startedLatch.countDown();
        }

        @Override
        public void run() {
            runLatch.countDown();
            super.run();
        }

        void awaitStarted() throws InterruptedException {
            assertTrue(startedLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for startedLatch");
        }

        void awaitRunnableExecution() throws InterruptedException {
            assertTrue(runLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for runLatch");
        }
    }

    private static final class TestThreadFactory implements ThreadFactory {
        final LinkedBlockingQueue<TestThread> threads = new LinkedBlockingQueue<>();
        @Override
        public Thread newThread(@NotNull Runnable r) {
            TestThread thread = new TestThread(r);
            threads.add(thread);
            return thread;
        }
    }

    private static final class SuspendingSingleThreadEventExecutor extends SingleThreadEventExecutor {

        SuspendingSingleThreadEventExecutor(ThreadFactory threadFactory) {
            super(null, threadFactory, false, true,
                    Integer.MAX_VALUE, RejectedExecutionHandlers.reject());
        }

        @Override
        protected void run() {
            while (!confirmShutdown() && !canSuspend()) {
                Runnable task = takeTask();
                if (task != null) {
                    task.run();
                }
            }
        }

        @Override
        protected void wakeup(boolean inEventLoop) {
            interruptThread();
        }
    }

    @Test
    void testSuspension() throws Exception {
        TestThreadFactory threadFactory = new TestThreadFactory();
        final SingleThreadEventExecutor executor = new SuspendingSingleThreadEventExecutor(threadFactory);
        LatchTask task1 = new LatchTask();
        executor.execute(task1);
        Thread currentThread = threadFactory.threads.take();
        assertTrue(executor.trySuspend());
        task1.await();

        // Let's wait till the current Thread did die....
        currentThread.join();

        // Should be suspended now, we should be able to also call trySuspend() again.
        assertTrue(executor.isSuspended());
        // There was no thread created as we did not try to execute something yet.
        assertTrue(threadFactory.threads.isEmpty());

        LatchTask task2 = new LatchTask();
        executor.execute(task2);
        // Suspendion was reset as a task was executed.
        assertFalse(executor.isSuspended());
        currentThread = threadFactory.threads.take();
        task2.await();

        executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        currentThread.join();
        assertFalse(executor.isSuspended());
        assertTrue(executor.isShutdown());

        // Guarantee that al tasks were able to die...
        while ((currentThread = threadFactory.threads.poll()) != null) {
            currentThread.join();
        }
    }

    @Test
    void testSuspensionWhenExecutorIsNotStarted() throws Exception {
        TestThreadFactory threadFactory = new TestThreadFactory();
        final SingleThreadEventExecutor executor = new SuspendingSingleThreadEventExecutor(threadFactory);
        // suspend when executor is not started yet
        assertTrue(executor.trySuspend());
        assertTrue(executor.isSuspended());

        // recover from suspension by executing a task
        LatchTask task1 = new LatchTask();
        executor.execute(task1);
        Thread currentThread = threadFactory.threads.take();
        assertFalse(executor.isSuspended());
        task1.await();

        executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        currentThread.join();
        assertFalse(executor.isSuspended());
        assertTrue(executor.isShutdown());

        // Guarantee that all threads were able to die...
        while ((currentThread = threadFactory.threads.poll()) != null) {
            currentThread.join();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testExecuteRacingTrySuspendWhenExecutorIsNotStarted() throws Exception {
        // execute() on a never started executor races with trySuspend(), which moves the executor from
        // ST_NOT_STARTED to ST_SUSPENDED. Whatever the interleaving, execute() must request a thread, otherwise the
        // task it just added is stranded. The race is timing dependent, so repeat it many times.
        final AtomicReference<SingleThreadEventExecutor> executorRef = new AtomicReference<>();
        final AtomicInteger suspended = new AtomicInteger();
        final AtomicBoolean done = new AtomicBoolean();
        Thread suspender = new Thread(() -> {
            while (!done.get()) {
                SingleThreadEventExecutor executor = executorRef.getAndSet(null);
                if (executor == null) {
                    Thread.yield();
                } else {
                    executor.trySuspend();
                    suspended.incrementAndGet();
                }
            }
        });
        suspender.start();
        try {
            for (int i = 1; i <= 10000; i++) {
                final AtomicInteger threadStarts = new AtomicInteger();
                // Only count the requests to start a thread, no thread is ever started.
                final SingleThreadEventExecutor executor = new SingleThreadEventExecutor(
                        null, (Executor) command -> threadStarts.incrementAndGet(), false, true,
                        Integer.MAX_VALUE, RejectedExecutionHandlers.reject()) {
                    @Override
                    protected void run() {
                        throw new AssertionError();
                    }
                };
                executorRef.set(executor);
                executor.execute(() -> { });
                while (suspended.get() != i) {
                    Thread.yield();
                }
                final int iteration = i;
                assertEquals(1, threadStarts.get(), () -> "iteration " + iteration + " (isSuspended="
                        + executor.isSuspended() + ')');
            }
        } finally {
            done.set(true);
            suspender.join();
        }
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    void testNotSuspendedUntilScheduledTaskIsCancelled() throws Exception {
        TestThreadFactory threadFactory = new TestThreadFactory();
        final SingleThreadEventExecutor executor = new SuspendingSingleThreadEventExecutor(threadFactory);

        // Schedule a task which is so far in the future that we are sure it will not run at all.
        Future<?> future = executor.schedule(() -> { }, 1, TimeUnit.DAYS);
        TestThread currentThread = threadFactory.threads.take();
        // Let's wait until the thread is started
        currentThread.awaitStarted();
        currentThread.awaitRunnableExecution();
        assertTrue(executor.trySuspend());

        // Now cancel the task which should allow the suspension to let the thread die once we call trySuspend() again
        assertTrue(future.cancel(false));
        future.await();

        // Call in a loop as removal of scheduled tasks from task queue might be lazy
        while (!executor.trySuspend()) {
            Thread.sleep(50);
        }

        currentThread.join();

        // Should be suspended now, we should be able to also call trySuspend() again.
        assertTrue(executor.trySuspend());
        assertTrue(executor.isSuspended());

        executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        assertFalse(executor.isSuspended());
        assertTrue(executor.isShutdown());

        // Guarantee that al tasks were able to die...
        while ((currentThread = threadFactory.threads.poll()) != null) {
            currentThread.join();
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testSuspendDoesNotRaceWithCancelledScheduledTask() throws Exception {
        // Regression test: cancelling a scheduled task right as the executor is about to suspend used to
        // be able to race with the suspend confirmation in doStartThread(). The cancelled task schedules
        // its own removal via scheduleRemoveScheduled(), which can land in the task queue in the tiny
        // window between run() deciding it can suspend and doStartThread() re-checking canSuspend().
        // That caused the executor to treat the situation as if run() returned without confirming
        // shutdown, spuriously shutting itself down instead of suspending (or continuing to run).
        // The race is timing dependent, so we repeat the scenario many times to make a regression likely
        // to be caught.
        for (int i = 0; i < 2000; i++) {
            TestThreadFactory threadFactory = new TestThreadFactory();
            final SingleThreadEventExecutor executor = new SuspendingSingleThreadEventExecutor(threadFactory);

            Future<?> future = executor.schedule(() -> { }, 1, TimeUnit.DAYS);
            TestThread currentThread = threadFactory.threads.take();
            currentThread.awaitStarted();
            currentThread.awaitRunnableExecution();
            assertTrue(executor.trySuspend(), "iteration " + i);

            assertTrue(future.cancel(false), "iteration " + i);
            future.await();

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!executor.trySuspend()) {
                if (System.nanoTime() > deadline) {
                    fail("executor got stuck instead of suspending at iteration " + i
                            + " (isShutdown=" + executor.isShutdown() + ')');
                }
                Thread.sleep(1);
            }

            currentThread.join(TimeUnit.SECONDS.toMillis(2));
            assertFalse(currentThread.isAlive(), "worker thread did not terminate at iteration " + i);

            assertTrue(executor.trySuspend(), "iteration " + i + " (isShutdown=" + executor.isShutdown() + ')');
            assertTrue(executor.isSuspended(), "iteration " + i);

            executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();

            TestThread t;
            while ((t = threadFactory.threads.poll()) != null) {
                t.join();
            }
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void testExecuteWhileSuspendingCancelsSuspension() throws Exception {
        TestThreadFactory threadFactory = new TestThreadFactory();
        final SingleThreadEventExecutor executor = new SuspendingSingleThreadEventExecutor(threadFactory);
        final CountDownLatch blockingTaskStarted = new CountDownLatch(1);
        final CountDownLatch releaseBlockingTask = new CountDownLatch(1);
        executor.execute(() -> {
            blockingTaskStarted.countDown();
            boolean interrupted = false;
            for (;;) {
                try {
                    releaseBlockingTask.await();
                    break;
                } catch (InterruptedException e) {
                    // trySuspend() wakes up the executor by interrupting it.
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        TestThread currentThread = threadFactory.threads.take();
        blockingTaskStarted.await();

        // The event loop thread is busy, so the suspension can not be completed yet.
        assertTrue(executor.trySuspend());
        assertTrue(executor.isSuspended());
        for (int i = 0; i < 3; i++) {
            executor.getAndIncrementIdleCycles();
            executor.getAndIncrementBusyCycles();
        }

        // Submitting work before the suspension completed must cancel the suspension and, like for an executor that
        // is started again after it was suspended, reset the cycles used by the auto-scaling.
        LatchTask task = new LatchTask();
        executor.execute(task);
        assertFalse(executor.isSuspended());
        assertEquals(0, executor.getAndIncrementIdleCycles());
        assertEquals(0, executor.getAndIncrementBusyCycles());
        executor.resetIdleCycles();
        executor.resetBusyCycles();

        releaseBlockingTask.countDown();
        task.await();
        // The executor must keep running on the same thread and not suspend itself after it ran the task.
        assertFalse(executor.isSuspended());
        assertTrue(threadFactory.threads.isEmpty());
        assertTrue(currentThread.isAlive());

        // It should still be possible to suspend the executor later on.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!executor.trySuspend()) {
            if (System.nanoTime() > deadline) {
                fail("executor did not suspend");
            }
            Thread.sleep(1);
        }
        currentThread.join();
        assertTrue(executor.isSuspended());
        assertFalse(executor.isShuttingDown());

        executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        TestThread t;
        while ((t = threadFactory.threads.poll()) != null) {
            t.join();
        }
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void testConcurrentExecuteWhileSuspendingDoesNotShutdownExecutor() throws Exception {
        // Regression test: when execute() moves the executor from ST_SUSPENDING back to ST_STARTED, the event loop
        // thread may already have returned from run() because it was allowed to suspend. It then observes
        // ST_STARTED and must keep running instead of treating this as a run() implementation that returned without
        // confirming shutdown, which would shut down the executor. This must also hold if multiple threads race to
        // cancel the suspension, as only one of them can win.
        //
        // To make the race reproducible we use canSuspend(int) to:
        // 1. release all submitters at once right after run() decided that it can suspend, so they all race in
        //    startThread() and park the event loop thread, which simulates it being descheduled.
        // 2. park the event loop thread again once it observed that the suspension was cancelled, so all the
        //    submitters that lost the race are done before it decides if it should keep running.
        final int submitters = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() - 1));
        final int iterations = 1000;
        final AtomicInteger requested = new AtomicInteger();
        final AtomicInteger released = new AtomicInteger();
        final AtomicInteger suspendingState = new AtomicInteger(-1);
        final AtomicBoolean checkRestart = new AtomicBoolean();
        final AtomicBoolean stop = new AtomicBoolean();
        final AtomicInteger executed = new AtomicInteger();
        final Semaphore submitted = new Semaphore(0);
        final SingleThreadEventExecutor executor = new SingleThreadEventExecutor(null,
                Executors.defaultThreadFactory(), true, true, Integer.MAX_VALUE, RejectedExecutionHandlers.reject()) {
            @Override
            protected void run() {
                while (!confirmShutdown() && !canSuspend()) {
                    Runnable task = takeTask();
                    if (task != null) {
                        safeExecute(task);
                    }
                }
            }

            @Override
            protected boolean canSuspend(int state) {
                boolean canSuspend = super.canSuspend(state);
                int iteration = requested.get();
                if (canSuspend && released.get() < iteration) {
                    suspendingState.set(state);
                    checkRestart.set(true);
                    released.set(iteration);
                    LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(200));
                } else if (state != suspendingState.get() && checkRestart.compareAndSet(true, false)) {
                    LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(200));
                }
                return canSuspend;
            }
        };
        final Runnable task = executed::incrementAndGet;
        Thread[] submitterThreads = new Thread[submitters];
        for (int i = 0; i < submitters; i++) {
            submitterThreads[i] = new Thread(() -> {
                for (int iteration = 1; iteration <= iterations; iteration++) {
                    while (released.get() < iteration) {
                        if (stop.get()) {
                            return;
                        }
                        // Busy spin so all submitters are released at the same time.
                    }
                    executor.execute(task);
                    // A task may run before execute() returns, so track completed execute() calls separately. A
                    // late startThread() from this iteration would otherwise cancel the suspension requested in
                    // the next iteration before the event loop observes it, and the submitters are never released.
                    submitted.release();
                }
            });
            submitterThreads[i].start();
        }
        try {
            int expected = 0;
            for (int i = 1; i <= iterations; i++) {
                // Ensure the executor is running and idle before we try to suspend it.
                executor.execute(task);
                expected++;
                awaitExecuted(executor, executed, expected, i);

                requested.set(i);
                assertTrue(executor.trySuspend(), "iteration " + i);
                expected += submitters;
                awaitExecuted(executor, executed, expected, i);
                assertTrue(submitted.tryAcquire(submitters, 10, TimeUnit.SECONDS),
                        "submitters did not return from execute() at iteration " + i);
            }
        } finally {
            stop.set(true);
            for (Thread t : submitterThreads) {
                t.join();
            }
            executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    private static void awaitExecuted(SingleThreadEventExecutor executor, AtomicInteger executed, int expected,
                                      int iteration) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (executed.get() != expected) {
            assertFalse(executor.isShuttingDown(), "executor shut down at iteration " + iteration);
            if (System.nanoTime() > deadline) {
                fail("tasks did not run at iteration " + iteration + " (" + executed.get() + '/' + expected + ')');
            }
            LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(10));
        }
        assertFalse(executor.isShuttingDown(), "executor shut down at iteration " + iteration);
    }

    @Test
    void testNotSuspendedUntilScheduledTaskDidRun() throws Exception {
        TestThreadFactory threadFactory = new TestThreadFactory();
        final SingleThreadEventExecutor executor = new SuspendingSingleThreadEventExecutor(threadFactory);

        final CountDownLatch latch = new CountDownLatch(1);
        // Schedule a task which is so far in the future that we are sure it will not run at all.
        Future<?> future = executor.schedule(() -> {
            try {
                assertTrue(latch.await(60, TimeUnit.SECONDS), "Timed out waiting for latch");
            } catch (InterruptedException ignore) {
                // ignore
            }
        }, 100, TimeUnit.MILLISECONDS);
        TestThread currentThread = threadFactory.threads.take();
        // Let's wait until the thread is started
        currentThread.awaitStarted();
        currentThread.awaitRunnableExecution();
        latch.countDown();
        assertTrue(executor.trySuspend());

        // Now wait till the scheduled task was run
        future.sync();

        currentThread.join();

        // Should be suspended now, we should be able to also call trySuspend() again.
        assertTrue(executor.trySuspend());
        assertTrue(executor.isSuspended());

        executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        assertFalse(executor.isSuspended());
        assertTrue(executor.isShutdown());

        // Guarantee that al tasks were able to die...
        while ((currentThread = threadFactory.threads.poll()) != null) {
            currentThread.join();
        }
    }

    @Test
    public void testWrappedExecutorIsShutdown() {
        ExecutorService executorService = Executors.newSingleThreadExecutor();

       final SingleThreadEventExecutor executor =
               new SingleThreadEventExecutor(null, executorService, false) {
            @Override
            protected void run() {
                while (!confirmShutdown()) {
                    Runnable task = takeTask();
                    if (task != null) {
                        task.run();
                    }
                }
            }
        };

        executorService.shutdownNow();
        executeShouldFail(executor);
        executeShouldFail(executor);
        assertThrows(RejectedExecutionException.class, new Executable() {
            @Override
            public void execute() {
                executor.shutdownGracefully().syncUninterruptibly();
            }
        });
        assertTrue(executor.isShutdown());
    }

    private static void executeShouldFail(final Executor executor) {
        assertThrows(RejectedExecutionException.class, new Executable() {
            @Override
            public void execute() {
                executor.execute(new Runnable() {
                    @Override
                    public void run() {
                        // Noop.
                    }
                });
            }
        });
    }

    @Test
    public void testThreadProperties() {
        final AtomicReference<Thread> threadRef = new AtomicReference<Thread>();
        SingleThreadEventExecutor executor = new SingleThreadEventExecutor(
                null, new DefaultThreadFactory("test"), false) {
            @Override
            protected void run() {
                threadRef.set(Thread.currentThread());
                while (!confirmShutdown()) {
                    Runnable task = takeTask();
                    if (task != null) {
                        task.run();
                    }
                }
            }
        };
        ThreadProperties threadProperties = executor.threadProperties();

        Thread thread = threadRef.get();
        assertEquals(thread.getId(), threadProperties.id());
        assertEquals(thread.getName(), threadProperties.name());
        assertEquals(thread.getPriority(), threadProperties.priority());
        assertEquals(thread.isAlive(), threadProperties.isAlive());
        assertEquals(thread.isDaemon(), threadProperties.isDaemon());
        assertTrue(threadProperties.stackTrace().length > 0);
        executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
    }

    @Test
    @Timeout(value = 3000, unit = TimeUnit.MILLISECONDS)
    public void testInvokeAnyInEventLoop() {
        testInvokeInEventLoop(true, false);
    }

    @Test
    @Timeout(value = 3000, unit = TimeUnit.MILLISECONDS)
    public void testInvokeAnyInEventLoopWithTimeout() {
        testInvokeInEventLoop(true, true);
    }

    @Test
    @Timeout(value = 3000, unit = TimeUnit.MILLISECONDS)
    public void testInvokeAllInEventLoop() {
        testInvokeInEventLoop(false, false);
    }

    @Test
    @Timeout(value = 3000, unit = TimeUnit.MILLISECONDS)
    public void testInvokeAllInEventLoopWithTimeout() {
        testInvokeInEventLoop(false, true);
    }

    private static void testInvokeInEventLoop(final boolean any, final boolean timeout) {
        final SingleThreadEventExecutor executor = new SingleThreadEventExecutor(null,
                Executors.defaultThreadFactory(), true) {
            @Override
            protected void run() {
                while (!confirmShutdown()) {
                    Runnable task = takeTask();
                    if (task != null) {
                        task.run();
                    }
                }
            }
        };
        try {
            assertThrows(RejectedExecutionException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    final Promise<Void> promise = executor.newPromise();
                    executor.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                Set<Callable<Boolean>> set = Collections.<Callable<Boolean>>singleton(
                                        new Callable<Boolean>() {
                                    @Override
                                    public Boolean call() throws Exception {
                                        promise.setFailure(new AssertionError("Should never execute the Callable"));
                                        return Boolean.TRUE;
                                    }
                                });
                                if (any) {
                                    if (timeout) {
                                        executor.invokeAny(set, 10, TimeUnit.SECONDS);
                                    } else {
                                        executor.invokeAny(set);
                                    }
                                } else {
                                    if (timeout) {
                                        executor.invokeAll(set, 10, TimeUnit.SECONDS);
                                    } else {
                                        executor.invokeAll(set);
                                    }
                                }
                                promise.setFailure(new AssertionError("Should never reach here"));
                            } catch (Throwable cause) {
                                promise.setFailure(cause);
                            }
                        }
                    });
                    promise.syncUninterruptibly();
                }
            });
        } finally {
            executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    static class LatchTask extends CountDownLatch implements Runnable {
        LatchTask() {
            super(1);
        }

        @Override
        public void run() {
            countDown();
        }
    }

    static class LazyLatchTask extends LatchTask { }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    public void testLazyExecution() throws Exception {
        final SingleThreadEventExecutor executor = new SingleThreadEventExecutor(null,
                Executors.defaultThreadFactory(), false) {

            @Override
            protected boolean wakesUpForTask(final Runnable task) {
                return !(task instanceof LazyLatchTask);
            }

            @Override
            protected void run() {
                while (!confirmShutdown()) {
                    try {
                        synchronized (this) {
                            if (!hasTasks()) {
                                wait();
                            }
                        }
                        runAllTasks();
                    } catch (Exception e) {
                        e.printStackTrace();
                        fail(e.toString());
                    }
                }
            }

            @Override
            protected void wakeup(boolean inEventLoop) {
                if (!inEventLoop) {
                    synchronized (this) {
                        notifyAll();
                    }
                }
            }
        };

        // Ensure event loop is started
        final AtomicReference<Thread> loopThread = new AtomicReference<Thread>();
        LatchTask latch0 = new LatchTask() {
            @Override
            public void run() {
                loopThread.set(Thread.currentThread());
                super.run();
            }
        };
        executor.execute(latch0);
        assertTrue(latch0.await(5, TimeUnit.SECONDS));
        // Wait until the event loop is parked in wait()
        Thread t = loopThread.get();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (t.getState() != Thread.State.WAITING && t.getState() != Thread.State.TIMED_WAITING) {
            assertTrue(System.nanoTime() - deadline < 0,
                    "Event loop thread did not enter waiting state, state: " + t.getState());
            Thread.sleep(1);
        }

        // Submit task via lazyExecute
        LatchTask latch1 = new LatchTask();
        executor.lazyExecute(latch1);
        // Submit lazy task via regular execute
        LatchTask latch2 = new LazyLatchTask();
        executor.execute(latch2);

        // Neither should run yet
        assertFalse(latch1.await(100, TimeUnit.MILLISECONDS));
        assertFalse(latch2.await(100, TimeUnit.MILLISECONDS));

        // Submit regular task via regular execute
        LatchTask latch3 = new LatchTask();
        executor.execute(latch3);

        // Should flush latch1 and latch2 and then run latch3 immediately
        assertTrue(latch3.await(5, TimeUnit.SECONDS));
        assertEquals(0, latch1.getCount());
        assertEquals(0, latch2.getCount());

        executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
    }

    @Test
    public void testTaskAddedAfterShutdownNotAbandoned() throws Exception {

        // A queue that doesn't support remove, so tasks once added cannot be rejected anymore
        LinkedBlockingQueue<Runnable> taskQueue = new LinkedBlockingQueue<Runnable>() {
            @Override
            public boolean remove(Object o) {
                throw new UnsupportedOperationException();
            }
        };

        final Runnable dummyTask = new Runnable() {
            @Override
            public void run() {
            }
        };

        final LinkedBlockingQueue<Future<?>> submittedTasks = new LinkedBlockingQueue<Future<?>>();
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger rejects = new AtomicInteger();

        ExecutorService executorService = Executors.newSingleThreadExecutor();
        final SingleThreadEventExecutor executor = new SingleThreadEventExecutor(null, executorService, false,
                taskQueue, RejectedExecutionHandlers.reject()) {
            @Override
            protected void run() {
                while (!confirmShutdown()) {
                    Runnable task = takeTask();
                    if (task != null) {
                        task.run();
                    }
                }
            }

            @Override
            protected boolean confirmShutdown() {
                boolean result = super.confirmShutdown();
                // After shutdown is confirmed, scheduled one more task and record it
                if (result) {
                    attempts.incrementAndGet();
                    try {
                        submittedTasks.add(submit(dummyTask));
                    } catch (RejectedExecutionException e) {
                        // ignore, tasks are either accepted or rejected
                        rejects.incrementAndGet();
                    }
                }
                return result;
            }
        };

        // Start the loop
        executor.submit(dummyTask).sync();

        // Shutdown without any quiet period
        executor.shutdownGracefully(0, 100, TimeUnit.MILLISECONDS).sync();

        // Ensure there are no user-tasks left.
        assertEquals(0, executor.drainTasks());

        // Verify that queue is empty and all attempts either succeeded or were rejected
        assertTrue(taskQueue.isEmpty());
        assertTrue(attempts.get() > 0);
        assertEquals(attempts.get(), submittedTasks.size() + rejects.get());
        for (Future<?> f : submittedTasks) {
            assertTrue(f.isSuccess());
        }
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testTakeTask() throws Exception {
        final SingleThreadEventExecutor executor =
                new SingleThreadEventExecutor(null, Executors.defaultThreadFactory(), true) {
            @Override
            protected void run() {
                while (!confirmShutdown()) {
                    Runnable task = takeTask();
                    if (task != null) {
                        task.run();
                    }
                }
            }
        };

        //add task
        TestRunnable beforeTask = new TestRunnable();
        executor.execute(beforeTask);

        //add scheduled task
        TestRunnable scheduledTask = new TestRunnable();
        ScheduledFuture<?> f = executor.schedule(scheduledTask , 1500, TimeUnit.MILLISECONDS);

        //add task
        TestRunnable afterTask = new TestRunnable();
        executor.execute(afterTask);

        f.sync();

        assertTrue(beforeTask.ran.get());
        assertTrue(scheduledTask.ran.get());
        assertTrue(afterTask.ran.get());
        executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testTakeTaskAlwaysHasTask() throws Exception {
        //for https://github.com/netty/netty/issues/1614

        final SingleThreadEventExecutor executor =
                new SingleThreadEventExecutor(null, Executors.defaultThreadFactory(), true) {
            @Override
            protected void run() {
                while (!confirmShutdown()) {
                    Runnable task = takeTask();
                    if (task != null) {
                        task.run();
                    }
                }
            }
        };

        //add scheduled task
        TestRunnable t = new TestRunnable();
        final ScheduledFuture<?> f = executor.schedule(t, 1500, TimeUnit.MILLISECONDS);

        //ensure always has at least one task in taskQueue
        //check if scheduled tasks are triggered
        executor.execute(new Runnable() {
            @Override
            public void run() {
                if (!f.isDone()) {
                    executor.execute(this);
                }
            }
        });

        f.sync();

        assertTrue(t.ran.get());
        executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
    }

    private static final class TestRunnable implements Runnable {
        final AtomicBoolean ran = new AtomicBoolean();

        TestRunnable() {
        }

        @Override
        public void run() {
            ran.set(true);
        }
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testExceptionIsPropagatedToTerminationFuture() throws Exception {
        final IllegalStateException exception = new IllegalStateException();
        final SingleThreadEventExecutor executor =
                new SingleThreadEventExecutor(null, Executors.defaultThreadFactory(), true) {
                    @Override
                    protected void run() {
                        throw exception;
                    }
                };

        // Schedule something so we are sure the run() method will be called.
        executor.execute(new Runnable() {
            @Override
            public void run() {
                // Noop.
            }
        });

        executor.terminationFuture().await();

        assertSame(exception, executor.terminationFuture().cause());
    }
}
