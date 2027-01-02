/*
 * Copyright 2012 The Netty Project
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
package io.netty.channel;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.Appender;
import io.netty.channel.local.LocalChannel;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class SingleThreadEventLoopTest {

    private static final Runnable NOOP = new Runnable() {
        @Override
        public void run() { }
    };

    private SingleThreadEventLoopA loopA;
    private SingleThreadEventLoopB loopB;
    private SingleThreadEventLoopC loopC;

    @BeforeEach
    public void newEventLoop() {
        loopA = new SingleThreadEventLoopA();
        loopB = new SingleThreadEventLoopB();
        loopC = new SingleThreadEventLoopC();
    }

    @AfterEach
    public void stopEventLoop() {
        if (!loopA.isShuttingDown()) {
            loopA.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
        }
        if (!loopB.isShuttingDown()) {
            loopB.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
        }
        if (!loopC.isShuttingDown()) {
            loopC.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
        }

        while (!loopA.isTerminated()) {
            try {
                loopA.awaitTermination(1, TimeUnit.DAYS);
            } catch (InterruptedException e) {
                // Ignore
            }
        }
        assertEquals(1, loopA.cleanedUp.get());

        while (!loopB.isTerminated()) {
            try {
                loopB.awaitTermination(1, TimeUnit.DAYS);
            } catch (InterruptedException e) {
                // Ignore
            }
        }

        while (!loopC.isTerminated()) {
            try {
                loopC.awaitTermination(1, TimeUnit.DAYS);
            } catch (InterruptedException e) {
                // Ignore
            }
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    public void shutdownBeforeStart() throws Exception {
        loopA.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
        assertRejection(loopA);
    }

    @Test
    @SuppressWarnings("deprecation")
    public void shutdownAfterStart() throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        loopA.execute(new Runnable() {
            @Override
            public void run() {
                latch.countDown();
            }
        });

        // Wait for the event loop thread to start.
        assertTrue(latch.await(60, TimeUnit.SECONDS), "Timed out waiting for latch");

        // Request the event loop thread to stop.
        loopA.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS).sync();
        assertRejection(loopA);

        assertTrue(loopA.isShutdown());

        // Wait until the event loop is terminated.
        while (!loopA.isTerminated()) {
            loopA.awaitTermination(1, TimeUnit.DAYS);
        }
    }

    private static void assertRejection(EventExecutor loop) {
        assertThrows(RejectedExecutionException.class, () -> loop.execute(NOOP));
    }

    @Test
    public void scheduleTaskA() throws Exception {
        testScheduleTask(loopA);
    }

    @Test
    public void scheduleTaskB() throws Exception {
        testScheduleTask(loopB);
    }

    @Test
    public void scheduleTaskC() throws Exception {
        testScheduleTask(loopC);
    }

    private static void testScheduleTask(EventLoop loopA) throws InterruptedException, ExecutionException {
        long startTime = System.nanoTime();
        final AtomicLong endTime = new AtomicLong();
        loopA.schedule(new Runnable() {
            @Override
            public void run() {
                endTime.set(System.nanoTime());
            }
        }, 500, TimeUnit.MILLISECONDS).get();
        assertThat(endTime.get() - startTime).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(500));
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void scheduleTaskAtFixedRateA() throws Exception {
        testScheduleTaskAtFixedRate(loopA);
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void scheduleTaskAtFixedRateB() throws Exception {
        testScheduleTaskAtFixedRate(loopB);
    }

    private static void testScheduleTaskAtFixedRate(final EventLoop loopA) throws InterruptedException {
        final Queue<Long> timestamps = new LinkedBlockingQueue<Long>();
        final AtomicInteger markersRun = new AtomicInteger();
        final Queue<Integer> markersRunAtRunStart = new LinkedBlockingQueue<Integer>();
        final int expectedTimeStamps = 5;
        final CountDownLatch allTimeStampsLatch = new CountDownLatch(expectedTimeStamps);
        final CountDownLatch cancelledLatch = new CountDownLatch(1);
        long startTime = System.nanoTime();
        ScheduledFuture<?> f = loopA.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                timestamps.add(System.nanoTime());
                markersRunAtRunStart.add(markersRun.get());
                try {
                    Thread.sleep(50);
                } catch (InterruptedException e) {
                    // Ignore
                }
                scheduleMarker(loopA, markersRun);
                allTimeStampsLatch.countDown();
                awaitCancelAfterLastRun(allTimeStampsLatch, cancelledLatch);
            }
        }, 100, 100, TimeUnit.MILLISECONDS);
        try {
            assertTrue(allTimeStampsLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for allTimeStampsLatch");
            assertTrue(f.cancel(true));
        } finally {
            cancelledLatch.countDown();
        }
        Thread.sleep(300);
        assertEquals(expectedTimeStamps, timestamps.size());

        // Check that no run started before its deadline.
        int cnt = 0;
        for (Long t: timestamps) {
            assertThat(t - startTime).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(100 * (cnt + 1)));
            cnt ++;
        }
        // Check if the task was run at a fixed rate.
        assertRunsStartedBeforePreviousMarker(markersRunAtRunStart);
    }

    // After the last expected run, keep the event loop busy until the test has cancelled the task,
    // so that no further run can start before the cancel. The tests count down cancelledLatch in a finally block,
    // because a failing test would otherwise hang stopEventLoop().
    private static void awaitCancelAfterLastRun(CountDownLatch allTimeStampsLatch, CountDownLatch cancelledLatch) {
        while (allTimeStampsLatch.getCount() == 0 && cancelledLatch.getCount() > 0) {
            try {
                assertTrue(cancelledLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for cancelledLatch");
            } catch (InterruptedException e) {
                // Ignore
            }
        }
    }

    // Schedules a marker 75ms after the end of a run. At a fixed rate of 100ms, the next run in these tests is due
    // before it, because the run took 50ms or the next run is already overdue. With a fixed delay of 100ms, the next
    // run is due after it. The event loop runs due tasks in deadline order, so the order does not depend on how late
    // the event loop thread wakes up.
    private static void scheduleMarker(EventLoop loop, final AtomicInteger markersRun) {
        loop.schedule(new Runnable() {
            @Override
            public void run() {
                markersRun.incrementAndGet();
            }
        }, 75, TimeUnit.MILLISECONDS);
    }

    private static void assertRunsStartedBeforePreviousMarker(Queue<Integer> markersRunAtRunStart) {
        int run = 0;
        for (Integer markersRun : markersRunAtRunStart) {
            if (run > 0) {
                assertThat(markersRun).as("markers run before run %d", run).isLessThan(run);
            }
            run ++;
        }
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void scheduleLaggyTaskAtFixedRateA() throws Exception {
        testScheduleLaggyTaskAtFixedRate(loopA);
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void scheduleLaggyTaskAtFixedRateB() throws Exception {
        testScheduleLaggyTaskAtFixedRate(loopB);
    }

    private static void testScheduleLaggyTaskAtFixedRate(final EventLoop loopA) throws InterruptedException {
        final Queue<Long> timestamps = new LinkedBlockingQueue<Long>();
        final AtomicInteger markersRun = new AtomicInteger();
        final Queue<Integer> markersRunAtRunStart = new LinkedBlockingQueue<Integer>();
        final int expectedTimeStamps = 5;
        final CountDownLatch allTimeStampsLatch = new CountDownLatch(expectedTimeStamps);
        final CountDownLatch cancelledLatch = new CountDownLatch(1);
        ScheduledFuture<?> f = loopA.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                boolean empty = timestamps.isEmpty();
                timestamps.add(System.nanoTime());
                markersRunAtRunStart.add(markersRun.get());
                if (empty) {
                    try {
                        Thread.sleep(401);
                    } catch (InterruptedException e) {
                        // Ignore
                    }
                }
                scheduleMarker(loopA, markersRun);
                allTimeStampsLatch.countDown();
                awaitCancelAfterLastRun(allTimeStampsLatch, cancelledLatch);
            }
        }, 100, 100, TimeUnit.MILLISECONDS);
        try {
            assertTrue(allTimeStampsLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for allTimeStampsLatch");
            assertTrue(f.cancel(true));
        } finally {
            cancelledLatch.countDown();
        }
        Thread.sleep(300);
        assertEquals(expectedTimeStamps, timestamps.size());

        // Check if the task was run with lag.
        Iterator<Long> it = timestamps.iterator();
        long firstTimestamp = it.next();
        assertThat(it.next() - firstTimestamp).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(400));
        // Check if the missed runs caught up at a fixed rate.
        assertRunsStartedBeforePreviousMarker(markersRunAtRunStart);
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void scheduleTaskWithFixedDelayA() throws Exception {
        testScheduleTaskWithFixedDelay(loopA);
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void scheduleTaskWithFixedDelayB() throws Exception {
        testScheduleTaskWithFixedDelay(loopB);
    }

    private static void testScheduleTaskWithFixedDelay(EventLoop loopA) throws InterruptedException {
        final Queue<Long> timestamps = new LinkedBlockingQueue<Long>();
        final int expectedTimeStamps = 3;
        final CountDownLatch allTimeStampsLatch = new CountDownLatch(expectedTimeStamps);
        final CountDownLatch cancelledLatch = new CountDownLatch(1);
        ScheduledFuture<?> f = loopA.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                timestamps.add(System.nanoTime());
                try {
                    Thread.sleep(51);
                } catch (InterruptedException e) {
                    // Ignore
                }
                allTimeStampsLatch.countDown();
                awaitCancelAfterLastRun(allTimeStampsLatch, cancelledLatch);
            }
        }, 100, 100, TimeUnit.MILLISECONDS);
        try {
            assertTrue(allTimeStampsLatch.await(60, TimeUnit.SECONDS), "Timed out waiting for allTimeStampsLatch");
            assertTrue(f.cancel(true));
        } finally {
            cancelledLatch.countDown();
        }
        Thread.sleep(300);
        assertEquals(expectedTimeStamps, timestamps.size());

        // Check if the task was run without a lag.
        Long previousTimestamp = null;
        for (Long t: timestamps) {
            if (previousTimestamp == null) {
                previousTimestamp = t;
                continue;
            }

            assertThat(t.longValue() - previousTimestamp.longValue()).
                       isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(150));
            previousTimestamp = t;
        }
    }

    @Test
    @SuppressWarnings("deprecation")
    public void shutdownWithPendingTasks() throws Exception {
        final int NUM_TASKS = 3;
        final AtomicInteger ranTasks = new AtomicInteger();
        final CountDownLatch latch = new CountDownLatch(1);
        final Runnable task = new Runnable() {
            @Override
            public void run() {
                ranTasks.incrementAndGet();
                while (latch.getCount() > 0) {
                    try {
                        assertTrue(latch.await(60, TimeUnit.SECONDS), "Timed out waiting for latch");
                    } catch (InterruptedException e) {
                        // Ignored
                    }
                }
            }
        };

        for (int i = 0; i < NUM_TASKS; i ++) {
            loopA.execute(task);
        }

        // At this point, the first task should be running and stuck at latch.await().
        while (ranTasks.get() == 0) {
            Thread.yield();
        }
        assertEquals(1, ranTasks.get());

        // Shut down the event loop to test if the other tasks are run before termination.
        loopA.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);

        // Let the other tasks run.
        latch.countDown();

        // Wait until the event loop is terminated.
        while (!loopA.isTerminated()) {
            loopA.awaitTermination(1, TimeUnit.DAYS);
        }

        // Make sure loop.shutdown() above triggered wakeup().
        assertEquals(NUM_TASKS, ranTasks.get());
    }

    @Disabled
    @Test
    @Timeout(value = 10000, unit = TimeUnit.MILLISECONDS)
    @SuppressWarnings("deprecation")
    public void testRegistrationAfterShutdown() throws Exception {
        loopA.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);

        // Disable logging temporarily.
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        List<Appender<ILoggingEvent>> appenders = new ArrayList<Appender<ILoggingEvent>>();
        for (Iterator<Appender<ILoggingEvent>> i = root.iteratorForAppenders(); i.hasNext();) {
            Appender<ILoggingEvent> a = i.next();
            appenders.add(a);
            root.detachAppender(a);
        }

        try {
            Channel channel = new LocalChannel(loopA);
            Future<Void> f = channel.register();
            f.awaitUninterruptibly();
            assertFalse(f.isSuccess());
            assertInstanceOf(RejectedExecutionException.class, f.cause());
            assertFalse(channel.isOpen());
        } finally {
            for (Appender<ILoggingEvent> a: appenders) {
                root.addAppender(a);
            }
        }
    }

    @Disabled
    @Test
    @Timeout(value = 10000, unit = TimeUnit.MILLISECONDS)
    @SuppressWarnings("deprecation")
    public void testRegistrationAfterShutdown2() throws Exception {
        loopA.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
        final CountDownLatch latch = new CountDownLatch(1);
        Channel ch = new LocalChannel(loopA);
        Promise<Void> promise = ch.newPromise();
        promise.addListener(future -> latch.countDown());

        // Disable logging temporarily.
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        List<Appender<ILoggingEvent>> appenders = new ArrayList<Appender<ILoggingEvent>>();
        for (Iterator<Appender<ILoggingEvent>> i = root.iteratorForAppenders(); i.hasNext();) {
            Appender<ILoggingEvent> a = i.next();
            appenders.add(a);
            root.detachAppender(a);
        }

        try {
            Future<Void> f = ch.register();
            f.awaitUninterruptibly();
            assertFalse(f.isSuccess());
            assertInstanceOf(RejectedExecutionException.class, f.cause());

            // Ensure the listener was notified.
            assertFalse(latch.await(1, TimeUnit.SECONDS));
            assertFalse(ch.isOpen());
        } finally {
            for (Appender<ILoggingEvent> a: appenders) {
                root.addAppender(a);
            }
        }
    }

    @Test
    @Timeout(60)
    public void testGracefulShutdownQuietPeriod() throws Exception {
        // Use a mock ticker so the test does not depend on how fast the machine is. The ticker is only advanced after
        // the previous task was executed, so the time between two tasks is always well below the quiet period.
        MockTicker ticker = Ticker.newMockTicker();
        // Do not start at 0 as this is used as "not set" marker for the shutdown start time.
        ticker.advanceMillis(1000);
        SingleThreadEventLoopWithTicker loop = new SingleThreadEventLoopWithTicker(ticker);
        try {
            loop.submit(NOOP).sync();
            loop.shutdownGracefully(1, Integer.MAX_VALUE, TimeUnit.SECONDS);
            // Keep scheduling tasks for another 2 seconds (of mock time). Every task restarts the quiet period, so
            // none of them may be rejected.
            for (int i = 0; i < 20; i ++) {
                ticker.advanceMillis(100);
                loop.submit(NOOP).sync();
            }

            assertTrue(loop.isShuttingDown());
            assertFalse(loop.isShutdown());
            // The quiet period has not elapsed since the last task.
            assertFalse(loop.isTerminated());

            // Once no task was submitted for longer than the quiet period the event loop terminates. The event loop
            // thread may still be about to record the time of the last task, in which case it records the advanced
            // time. Advance again until it terminated, the @Timeout prevents this from looping forever.
            while (!loop.awaitTermination(100, TimeUnit.MILLISECONDS)) {
                ticker.advanceMillis(1100);
            }
        } finally {
            loop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
            ticker.advance(1, TimeUnit.DAYS);
            assertTrue(loop.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    @Test
    @Timeout(60)
    public void testGracefulShutdownTimeout() throws Exception {
        // Use a mock ticker so the test does not depend on how fast the machine is.
        MockTicker ticker = Ticker.newMockTicker();
        // Do not start at 0 as this is used as "not set" marker for the shutdown start time.
        ticker.advanceMillis(1000);
        SingleThreadEventLoopWithTicker loop = new SingleThreadEventLoopWithTicker(ticker);
        try {
            loop.submit(NOOP).sync();
            loop.shutdownGracefully(2, 2, TimeUnit.SECONDS);
            // Keep scheduling tasks for another second (of mock time). The quiet period is restarted by every task
            // and the timeout is not reached yet, so none of them may be rejected.
            for (int i = 0; i < 10; i ++) {
                ticker.advanceMillis(100);
                loop.submit(NOOP).sync();
            }
            assertTrue(loop.isShuttingDown());
            assertFalse(loop.isShutdown());

            // Once the timeout elapsed the event loop terminates although tasks were submitted all the time, and
            // further tasks must be rejected.
            ticker.advanceMillis(2100);
            assertTrue(loop.awaitTermination(30, TimeUnit.SECONDS));
            assertTrue(loop.isShuttingDown());
            assertTrue(loop.isShutdown());
            assertThrows(RejectedExecutionException.class, () -> loop.execute(NOOP));
        } finally {
            loop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
            ticker.advance(1, TimeUnit.DAYS);
            assertTrue(loop.awaitTermination(30, TimeUnit.SECONDS));
        }
    }

    @Test
    @Timeout(value = 10000, unit = TimeUnit.MILLISECONDS)
    public void testOnEventLoopIteration() throws Exception {
        CountingRunnable onIteration = new CountingRunnable();
        loopC.executeAfterEventLoopIteration(onIteration);
        CountingRunnable noopTask = new CountingRunnable();
        loopC.submit(noopTask).sync();
        loopC.iterationEndSignal.take();
        assertEquals(1, noopTask.getInvocationCount(), "Unexpected invocation count for regular task.");
        assertEquals(1, onIteration.getInvocationCount(),
                "Unexpected invocation count for on every eventloop iteration task.");
    }

    @Test
    @Timeout(value = 10000, unit = TimeUnit.MILLISECONDS)
    public void testRemoveOnEventLoopIteration() throws Exception {
        CountingRunnable onIteration1 = new CountingRunnable();
        loopC.executeAfterEventLoopIteration(onIteration1);
        CountingRunnable onIteration2 = new CountingRunnable();
        loopC.executeAfterEventLoopIteration(onIteration2);
        loopC.removeAfterEventLoopIterationTask(onIteration1);
        CountingRunnable noopTask = new CountingRunnable();
        loopC.submit(noopTask).sync();

        loopC.iterationEndSignal.take();
        assertEquals(1, noopTask.getInvocationCount(), "Unexpected invocation count for regular task.");
        assertEquals(1, onIteration2.getInvocationCount(),
                "Unexpected invocation count for on every eventloop iteration task.");
        assertEquals(0, onIteration1.getInvocationCount(),
                "Unexpected invocation count for on every eventloop iteration task.");
    }

    private static final class SingleThreadEventLoopA extends TestSingleThreadEventLoop {

        final AtomicInteger cleanedUp = new AtomicInteger();

        SingleThreadEventLoopA() {
            super(true);
        }

        @Override
        protected void run() {
            for (;;) {
                Runnable task = takeTask();
                if (task != null) {
                    task.run();
                    updateLastExecutionTime();
                }

                if (confirmShutdown()) {
                    break;
                }
            }
        }

        @Override
        protected void cleanup() {
            cleanedUp.incrementAndGet();
        }
    }

    private static final class SingleThreadEventLoopWithTicker extends TestSingleThreadEventLoop {

        private final Ticker ticker;

        SingleThreadEventLoopWithTicker(Ticker ticker) {
            super(true);
            this.ticker = ticker;
        }

        @Override
        public Ticker ticker() {
            // ticker() is also called by the super constructor, before the field is set.
            return ticker == null ? super.ticker() : ticker;
        }

        @Override
        protected void run() {
            for (;;) {
                Runnable task = takeTask();
                if (task != null) {
                    task.run();
                    updateLastExecutionTime();
                }

                if (confirmShutdown()) {
                    break;
                }
            }
        }
    }

    private static class SingleThreadEventLoopB extends TestSingleThreadEventLoop {

        SingleThreadEventLoopB() {
            super(false);
        }

        @Override
        protected void run() {
            for (;;) {
                try {
                    Thread.sleep(TimeUnit.NANOSECONDS.toMillis(delayNanos(System.nanoTime())));
                } catch (InterruptedException e) {
                    // Waken up by interruptThread()
                }

                runTasks0();

                if (confirmShutdown()) {
                    break;
                }
            }
        }

        protected void runTasks0() {
            runAllTasks();
        }

        @Override
        protected void wakeup(boolean inEventLoop) {
            interruptThread();
        }
    }

    private static final class SingleThreadEventLoopC extends SingleThreadEventLoopB {

        final LinkedBlockingQueue<Boolean> iterationEndSignal = new LinkedBlockingQueue<Boolean>(1);

        @Override
        protected void afterRunningAllTasks() {
            super.afterRunningAllTasks();
            iterationEndSignal.offer(true);
        }

        @Override
        protected void runTasks0() {
            runAllTasks(TimeUnit.MINUTES.toNanos(1));
        }
    }

    private abstract static class TestSingleThreadEventLoop extends SingleThreadEventLoop {
        TestSingleThreadEventLoop(boolean addTaskWakesUp) {
            super(null, Executors.defaultThreadFactory(), addTaskWakesUp);
        }

        private static final class IoRegistrationImpl implements IoRegistration {
            @Override
            public <T> T attachment() {
                return null;
            }

            @Override
            public long submit(IoOps ops) {
                return 0;
            }

            @Override
            public boolean isValid() {
                return false;
            }

            @Override
            public boolean cancel() {
                return false;
            }
        }
        @Override
        public Future<IoRegistration> register(IoHandle handle) {
            return newSucceededFuture(new IoRegistrationImpl());
        }

        @Override
        public boolean isCompatible(Class<? extends IoHandle> handleType) {
            return true;
        }

        @Override
        public boolean isIoType(Class<? extends IoHandler> handlerType) {
            return true;
        }
    }
    private static class CountingRunnable implements Runnable {

        private final AtomicInteger invocationCount = new AtomicInteger();

        @Override
        public void run() {
            invocationCount.incrementAndGet();
        }

        public int getInvocationCount() {
            return invocationCount.get();
        }

        public void resetInvocationCount() {
            invocationCount.set(0);
        }
    }
}
