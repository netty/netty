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
package io.netty.util.concurrent;

import io.netty.util.concurrent.AutoScalingEventExecutorChooserFactory.AutoScalingUtilizationMetric;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public class AutoScalingEventExecutorChooserFactoryTest {

    private static void busyTask(long duration, TimeUnit unit) {
        long endTime = System.nanoTime() + unit.toNanos(duration);
        while (System.nanoTime() < endTime) {
            // Spin-wait to simulate CPU usage
        }
    }

    private static final class TestEventExecutor extends SingleThreadEventExecutor {
        private final AtomicBoolean highLoad = new AtomicBoolean(false);
        private final AtomicInteger registeredChannels = new AtomicInteger(0);

        TestEventExecutor(EventExecutorGroup parent, Executor executor) {
            this(parent, executor, true);
        }

        TestEventExecutor(EventExecutorGroup parent, Executor executor, boolean supportSuspension) {
            super(parent, executor, true, supportSuspension, DEFAULT_MAX_PENDING_EXECUTOR_TASKS,
                  RejectedExecutionHandlers.reject());
        }

        void setHighLoad(boolean highLoad) {
            this.highLoad.set(highLoad);
        }

        @Override
        protected int getNumOfRegisteredChannels() {
            return registeredChannels.get();
        }

        int getAndIncrementRegisteredChannels() {
            return registeredChannels.incrementAndGet();
        }

        int getAndDecrementRegisteredChannels() {
            return registeredChannels.decrementAndGet();
        }

        @Override
        protected void run() {
            do {
                if (highLoad.get()) {
                    runAllTasks(TimeUnit.MILLISECONDS.toNanos(20));
                    long busyWorkStart = ticker().nanoTime();
                    // Be busy for most of the utilization window (50 ms in these tests), so the measured utilization
                    // stays well above the scale up threshold of 0.7 even if the monitor runs a bit early or late.
                    busyTask(45, TimeUnit.MILLISECONDS);
                    long busyWorkEnd = ticker().nanoTime();
                    reportActiveIoTime(busyWorkEnd - busyWorkStart);
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                } else {
                    boolean ranTask = runAllTasks();
                    if (ranTask) {
                        updateLastExecutionTime();
                        // If we ran tasks, immediately loop back to check highLoad state
                        continue;
                    }

                    // No immediate tasks available, sleep to avoid busy waiting
                    // This allows the thread to be responsive to state changes while staying idle
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            } while (!confirmShutdown() && !canSuspend());
        }
    }

    private static final class TestEventExecutorGroup extends MultithreadEventExecutorGroup {
        private static final Object[] ARGS = new Object[0];

        TestEventExecutorGroup(int minThreads, int maxThreads, long checkPeriod, TimeUnit unit) {
            this(minThreads, maxThreads, checkPeriod, unit, true);
        }

        TestEventExecutorGroup(int minThreads, int maxThreads, long checkPeriod, TimeUnit unit,
                               boolean supportSuspension) {
            super(maxThreads,
                  new ThreadPerTaskExecutor(Executors.defaultThreadFactory()),
                  new AutoScalingEventExecutorChooserFactory(
                          minThreads, maxThreads, checkPeriod, unit, 0.4, 0.7,
                          maxThreads, maxThreads, 2),
                  // newChild(...) is called from the super constructor, so pass the flag as an argument.
                  supportSuspension ? ARGS : new Object[] { Boolean.FALSE });
        }

        @Override
        protected EventExecutor newChild(Executor executor, Object... args) {
            return new TestEventExecutor(this, executor, args.length == 0);
        }
    }

    @Test
    @Timeout(30)
    void testScaleDown() throws InterruptedException {
        TestEventExecutorGroup group = new TestEventExecutorGroup(1, 3, 50, TimeUnit.MILLISECONDS);
        try {
            startAllExecutors(group);
            assertEquals(3, group.activeExecutorCount());

            // The monitor should have suspended 2 executors, leaving 1 active.
            awaitActiveCount(group, 1);
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    @Timeout(30)
    void testScaleUp() throws InterruptedException {
        TestEventExecutorGroup group = new TestEventExecutorGroup(1, 3, 50, TimeUnit.MILLISECONDS);
        try {
            startAllExecutors(group);
            awaitActiveCount(group, 1);

            TestEventExecutor activeExecutor = null;
            for (EventExecutor exec : group) {
                if (!exec.isSuspended()) {
                    activeExecutor = (TestEventExecutor) exec;
                    break;
                }
            }
            if (activeExecutor == null) {
                fail("Could not find an active executor to stress.");
            }

            activeExecutor.setHighLoad(true);

            // The monitor will see high utilization on the active thread. After 2 cycles (100 ms),
            // it will decide to scale up.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (group.activeExecutorCount() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertEquals(2, group.activeExecutorCount(),
                         "Should scale up to 2 after stressing one executor.");

            for (EventExecutor exec : group) {
                if (!exec.isSuspended()) {
                    ((TestEventExecutor) exec).setHighLoad(true);
                }
            }

            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (group.activeExecutorCount() < 3 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertEquals(3, group.activeExecutorCount(),
                         "Should scale up to 3 after stressing two executors.");
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    @Timeout(30)
    void testScaleDownWhenExecutorIsNotStarted() throws InterruptedException {
        TestEventExecutorGroup group = new TestEventExecutorGroup(2, 4, 50, TimeUnit.MILLISECONDS);
        try {
            // Do not start executors
            Thread.sleep(200);
            assertEquals(2, group.activeExecutorCount(), "Should not scale below minThreads");
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    @Timeout(30)
    void testScaleDownDoesNotGoBelowMinThreads() throws InterruptedException {
        TestEventExecutorGroup group = new TestEventExecutorGroup(2, 4, 50, TimeUnit.MILLISECONDS);
        try {
            startAllExecutors(group);
            Thread.sleep(200);
            assertEquals(2, group.activeExecutorCount(), "Should not scale below minThreads");
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    @Timeout(30)
    void testScaleUpDoesNotExceedMaxThreads() throws Exception {
        TestEventExecutorGroup group = new TestEventExecutorGroup(1, 2, 50, TimeUnit.MILLISECONDS);
        try {
            startAllExecutors(group);
            // Wait for the initial scale-down to minThreads
            awaitActiveCount(group, 1);

            TestEventExecutor activeExecutor = null;
            for (EventExecutor exec : group) {
                if (!exec.isSuspended()) {
                    activeExecutor = (TestEventExecutor) exec;
                    break;
                }
            }
            if (activeExecutor == null) {
                fail("Could not find an active executor to stress.");
            }
            activeExecutor.setHighLoad(true);

            // Wait for the UtilizationMonitor to react and scale up.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (group.activeExecutorCount() < 2 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertEquals(2, group.activeExecutorCount(), "Should scale up to maxThreads");

            // Now that we have scaled up, put all active executors under a high load
            // to prevent the new one from being scaled back down immediately.
            for (EventExecutor exec : group) {
                if (!exec.isSuspended()) {
                    ((TestEventExecutor) exec).setHighLoad(true);
                }
            }

            // Further calls to next() should not increase the count, and the group should
            // remain at its max size because both threads are now busy.
            group.next();
            Thread.sleep(200); // Give the monitor time to check again.

            assertEquals(2, group.activeExecutorCount(),
                         "Should not scale back down while load is high");
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    @Timeout(30)
    void testSmarterPickingConsolidatesWorkOnActiveExecutor() throws InterruptedException {
        TestEventExecutorGroup group = new TestEventExecutorGroup(1, 3, 50, TimeUnit.MILLISECONDS);
        try {
            startAllExecutors(group);

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (group.activeExecutorCount() > 1 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertEquals(1, group.activeExecutorCount(),
                         "Group should scale down to 1 active executor");

            // Simulate a slow trickle of new work (e.g., new connections) by calling next() a few times.
            // Each task does a small but measurable amount of work: an empty task can be measured as taking 0ns on
            // platforms with a coarse System.nanoTime() (e.g. Windows). The monitor would then fall back to
            // treating the recent activity as full utilization and wrongly scale up.
            for (int i = 0; i < 5; i++) {
                group.next().execute(() -> busyTask(1, TimeUnit.MILLISECONDS));
                Thread.sleep(20);
            }

            assertEquals(1, group.activeExecutorCount(),
                         "Should consolidate the trickle of work onto the single active executor, without" +
                         " waking up the suspended ones");
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    @Timeout(30)
    void testMetricsProvideCorrectUtilizationAndActiveExecutorCount() throws InterruptedException {
        TestEventExecutorGroup group = new TestEventExecutorGroup(1, 3, 50, TimeUnit.MILLISECONDS);
        try {
            startAllExecutors(group);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (group.activeExecutorCount() > 1 && System.nanoTime() < deadline) {
                Thread.sleep(50);
            }
            assertEquals(1, group.activeExecutorCount(), "Should have scaled down to 1 active executor.");

            TestEventExecutor activeExecutor = null;
            for (EventExecutor exec : group) {
                if (!exec.isSuspended()) {
                    activeExecutor = (TestEventExecutor) exec;
                    break;
                }
            }
            if (activeExecutor == null) {
                fail("Could not find an active executor.");
            }

            activeExecutor.setHighLoad(true);

            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                List<AutoScalingUtilizationMetric> utilizationMetrics = group.executorUtilizations();
                TestEventExecutor finalActiveExecutor = activeExecutor;
                double utilization = utilizationMetrics.stream()
                                                       .filter(metric -> metric.executor().equals(finalActiveExecutor))
                                                       .findFirst()
                        .map(AutoScalingUtilizationMetric::utilization)
                        .orElse(0.0);
                if (utilization > 0.4) {
                    break;
                }
                Thread.sleep(50);
            }

            assertEquals(1, group.activeExecutorCount(), "Active count should still be 1 before scaling up.");

            List<AutoScalingUtilizationMetric> utilizationMetrics = group.executorUtilizations();
            assertEquals(3, utilizationMetrics.size(), "Utilization list should report on all executors.");

            TestEventExecutor finalActiveExecutor2 = activeExecutor;
            double activeUtilization = utilizationMetrics.stream()
                                                         .filter(metric -> metric.executor()
                                                                                 .equals(finalActiveExecutor2))
                                                         .findFirst()
                                                         .map(AutoScalingUtilizationMetric::utilization)
                                                         .orElse(0.0);
            assertTrue(activeUtilization > 0.4,
                       "Active executor should have utilization above the scale-down threshold. " +
                       "Was: " + activeUtilization);

            TestEventExecutor finalActiveExecutor1 = activeExecutor;
            utilizationMetrics.stream()
                              .filter(metric -> metric.executor() != finalActiveExecutor1)
                              .forEach(metric -> {
                                  assertTrue(metric.executor().isSuspended(), "Other executors should be suspended.");
                                  assertEquals(0.0, metric.utilization(),
                                               "Suspended executor should have 0.0 utilization.");
                              });
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    @Timeout(30)
    void testIdleExecutorsWithZeroMinChildren() throws InterruptedException {
        int maxThreads = 2;
        int minThreads = 0;
        int timeWindowMs = 50;
        TestEventExecutorGroup group = new TestEventExecutorGroup(minThreads, maxThreads,
                timeWindowMs, TimeUnit.MILLISECONDS);
        try {
            startAllExecutors(group);
            // With the idle cycles, the active executor count should be the minimum threads
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (group.activeExecutorCount() > minThreads && System.nanoTime() < deadline) {
                Thread.sleep(timeWindowMs);
            }
            assertEquals(minThreads, group.activeExecutorCount(),
                         "Group should scale down to 0 active executors");

            // Ensure that all of the active executors are suspended
            boolean executorActive = false;
            for (EventExecutor executor: group) {
                SingleThreadEventExecutor stee = (SingleThreadEventExecutor) executor;
                executorActive |= !stee.isSuspended();
            }
            assertFalse(executorActive,
                    "At least one executor was found to be active when all should be suspended.");

            // Calling group.next() while no executor is active must wake one up.
            group.next();
            assertTrue(group.activeExecutorCount() > 0,
                    "There should be at least one active executor after calling group.next().");

            // After scaling up, the active executor count should go back down again to minChildren
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (group.activeExecutorCount() > minThreads && System.nanoTime() < deadline) {
                Thread.sleep(timeWindowMs);
            }
            assertEquals(minThreads, group.activeExecutorCount(),
                         "Group should scale down to 0 active executors");
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    @Timeout(30)
    void testIdleExecutorsWithActiveConnectionsAreNotSuspended() throws InterruptedException {
        int maxThreads = 2;
        int minThreads = 1;
        int timeWindowMs = 50;
        TestEventExecutorGroup group = new TestEventExecutorGroup(minThreads, maxThreads,
                timeWindowMs, TimeUnit.MILLISECONDS);
        try {
            startAllExecutors(group);
            // Simulate active connections happening in the executor
            for (EventExecutor executor: group) {
                TestEventExecutor tee = (TestEventExecutor) executor;
                tee.getAndIncrementRegisteredChannels();
            }

            // With the idle cycles, the active executor count should be the minimum threads
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (group.activeExecutorCount() > minThreads && System.nanoTime() < deadline) {
                Thread.sleep(timeWindowMs);
            }
            assertEquals(minThreads, group.activeExecutorCount(),
                         "Group should scale down to 1 active executor");

            // Ensure that even if there is only one active executor, that all of them are NOT suspended
            boolean executorSuspended = false;
            for (EventExecutor executor: group) {
                SingleThreadEventExecutor stee = (SingleThreadEventExecutor) executor;
                executorSuspended |= stee.isSuspended();
            }
            assertFalse(executorSuspended,
                    "At least one executor was found to be suspended when all should be active.");

            // Ensure the calling group.next() gives always the same executor
            EventExecutor activeExecutor = group.next();
            boolean foundDifferentExecutor = false;
            for (int i = 0; i < 5 && !foundDifferentExecutor; i++) {
                foundDifferentExecutor = !group.next().equals(activeExecutor);
            }
            assertFalse(foundDifferentExecutor,
                    "There should only be one active executor but group.next() returned a different one.");

            // Decrement active channels on the executor which is not active
            TestEventExecutor pausedExecutor = null;
            for (EventExecutor executor: group) {
                if (!executor.equals(activeExecutor)) {
                    TestEventExecutor tee = (TestEventExecutor) executor;
                    tee.getAndDecrementRegisteredChannels();
                    pausedExecutor = tee;
                    break;
                }
            }
            assertNotNull(pausedExecutor, "Did not find an executor which should have been paused.");

            // Wait a few cycles and ensure that the executor is now suspended
            final long suspendDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!pausedExecutor.isSuspended() && System.nanoTime() < suspendDeadline) {
                Thread.sleep(timeWindowMs);
            }
            assertTrue(pausedExecutor.isSuspended(), "Executor that was paused after idle cycles was not suspended.");
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    @Timeout(30)
    void testIdleExecutorsThatCanNotBeSuspendedStayActive() throws InterruptedException {
        final int maxThreads = 3;
        final int timeWindowMs = 20;
        TestEventExecutorGroup group = new TestEventExecutorGroup(1, maxThreads,
                timeWindowMs, TimeUnit.MILLISECONDS, false);
        try {
            startAllExecutors(group);
            // Without registered channels there is nothing to drain, so executors that fail to suspend must not be
            // taken out of rotation. Give the monitor plenty of cycles (the patience is 2 cycles) to prove it.
            Thread.sleep(timeWindowMs * 20);

            assertEquals(maxThreads, group.activeExecutorCount());
            Set<EventExecutor> chosen = new HashSet<>();
            for (int i = 0; i < 4 * maxThreads; i++) {
                chosen.add(group.next());
            }
            assertEquals(maxThreads, chosen.size());
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    @Test
    @Timeout(60)
    void testConcurrentNextWithAllExecutorsPausedKeepsStateConsistent() throws Exception {
        final int maxThreads = 8;
        final int threads = 16;
        final int timeWindowMs = 1000;
        TestEventExecutorGroup group = new TestEventExecutorGroup(0, maxThreads, timeWindowMs, TimeUnit.MILLISECONDS);
        ExecutorService callers = Executors.newFixedThreadPool(threads);
        try {
            startAllExecutors(group);
            // Registered channels prevent the idle executors from being suspended, so they end up paused instead.
            for (EventExecutor executor : group) {
                ((TestEventExecutor) executor).getAndIncrementRegisteredChannels();
            }

            for (int round = 0; round < 2; round++) {
                // Wait until all executors are paused, which leaves the group without any active executor.
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (group.activeExecutorCount() > 0 && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertEquals(0, group.activeExecutorCount(), "All executors should have been paused");

                // Many threads racing to recover the group while there is no active executor.
                final Set<EventExecutor> returned = ConcurrentHashMap.newKeySet();
                final CyclicBarrier barrier = new CyclicBarrier(threads);
                List<Future<?>> futures = new ArrayList<>(threads);
                for (int i = 0; i < threads; i++) {
                    futures.add(callers.submit(() -> {
                        barrier.await();
                        returned.add(group.next());
                        return null;
                    }));
                }
                for (Future<?> future : futures) {
                    future.get(10, TimeUnit.SECONDS);
                }

                // Every executor handed out must be part of the active executors, otherwise it was woken without
                // being tracked and will not receive any further work.
                Set<EventExecutor> active = new HashSet<>();
                for (int i = 0; i < 4 * maxThreads; i++) {
                    active.add(group.next());
                }
                assertTrue(active.containsAll(returned),
                        "Returned executors " + returned + " are not all active: " + active);
                assertEquals(active.size(), group.activeExecutorCount());
            }
        } finally {
            callers.shutdownNow();
            group.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).syncUninterruptibly();
        }
    }

    private static void awaitActiveCount(MultithreadEventExecutorGroup group, int expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (group.activeExecutorCount() != expected && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, group.activeExecutorCount());
    }

    private static void startAllExecutors(MultithreadEventExecutorGroup group) throws InterruptedException {
        CountDownLatch startLatch = new CountDownLatch(group.executorCount());
        for (EventExecutor executor : group) {
            executor.execute(startLatch::countDown);
        }
        assertTrue(startLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for startLatch");
    }
}
