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
package io.netty.channel;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.ThreadExecutorMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;

public class ManualIoEventLoopTest {

    @Test
    public void testRunNow() throws Exception {
        Thread currentThread = Thread.currentThread();
        Semaphore semaphore = new Semaphore(0);
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(currentThread, executor ->
                new TestIoHandler(semaphore));
        assertEquals(0, eventLoop.runNow());

        TestRunnable runnable = new TestRunnable();
        eventLoop.execute(runnable);
        assertFalse(runnable.isDone());

        assertEquals(1, eventLoop.runNow());
        assertTrue(runnable.isDone());
        eventLoop.shutdown();
        while (!eventLoop.isTerminated()) {
            eventLoop.runNow();
        }

        eventLoop.terminationFuture().sync();
    }

    @Test
    public void testRun() throws Exception {
        Thread currentThread = Thread.currentThread();
        Semaphore semaphore = new Semaphore(0);
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(currentThread, executor ->
                new TestIoHandler(semaphore));

        long waitTime = TimeUnit.MILLISECONDS.toNanos(200);
        long current = System.nanoTime();
        assertEquals(0, eventLoop.run(waitTime));
        long actualNanos = System.nanoTime() - current;
        assertThat(actualNanos).isGreaterThanOrEqualTo(waitTime);

        TestRunnable runnable = new TestRunnable();
        eventLoop.execute(runnable);
        assertFalse(runnable.isDone());

        waitTime = TimeUnit.SECONDS.toNanos(1);
        current = System.nanoTime();
        assertEquals(1, eventLoop.run(waitTime));
        assertThat(waitTime).isGreaterThan(System.nanoTime() - current);

        assertTrue(runnable.isDone());
        eventLoop.shutdown();

        while (!eventLoop.isTerminated()) {
            eventLoop.runNow();
        }
        eventLoop.terminationFuture().sync();
    }

    @Test
    public void testShutdownOutSideOfOwningThread() throws Exception {
        Semaphore semaphore = new Semaphore(0);
        Thread ownerThread = new Thread();
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(ownerThread, executor ->
                new TestIoHandler(semaphore));
        eventLoop.shutdown();
        assertTrue(eventLoop.isShuttingDown());
        // we expect wakeup to be called!
        assertEquals(1, semaphore.availablePermits());
    }

    @ParameterizedTest
    @EnumSource(RealHandler.class)
    public void testRegisterIsRejectedOnceShuttingDown(RealHandler realHandler) throws Exception {
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(Thread.currentThread(), realHandler.factory);
        NoopIoHandle duringShutdown = new NoopIoHandle();
        NoopIoHandle afterTermination = new NoopIoHandle();
        try {
            eventLoop.shutdown();

            Future<IoRegistration> future = eventLoop.register(duringShutdown);
            assertTrue(future.isDone());
            assertThat(future.cause()).isInstanceOf(RejectedExecutionException.class);
            assertFalse(duringShutdown.registered);

            while (!eventLoop.isTerminated()) {
                eventLoop.runNow();
            }

            future = eventLoop.register(afterTermination);
            assertTrue(future.isDone());
            assertThat(future.cause()).isInstanceOf(RejectedExecutionException.class);
            assertFalse(afterTermination.registered);
        } finally {
            eventLoop.shutdown();
            while (!eventLoop.isTerminated()) {
                eventLoop.runNow();
            }
        }
    }

    private enum RealHandler {
        NIO(NioIoHandler.newFactory()),
        LOCAL(LocalIoHandler.newFactory());

        final IoHandlerFactory factory;

        RealHandler(IoHandlerFactory factory) {
            this.factory = factory;
        }
    }

    private static final class NoopIoHandle implements IoHandle {
        boolean registered;

        @Override
        public void handle(IoRegistration registration, IoEvent ioEvent) {
            // NOOP
        }

        @Override
        public void registered() {
            registered = true;
        }

        @Override
        public void close() {
            // NOOP
        }
    }

    @Test
    public void testCallFromWrongThread() throws Exception {
        Thread thread = new Thread();
        Semaphore semaphore = new Semaphore(0);
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(thread, executor ->
                new TestIoHandler(semaphore));

        assertThrows(IllegalStateException.class, eventLoop::runNow);
        assertThrows(IllegalStateException.class, () -> eventLoop.run(10));
    }

    @Test
    public void testThreadEventExecutorMap() throws Exception {
        final BlockingQueue<EventExecutor> queue = new LinkedBlockingQueue<>();
        Semaphore semaphore = new Semaphore(0);
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(Thread.currentThread(), executor ->
                new TestIoHandler(semaphore));
        assertNull(ThreadExecutorMap.currentExecutor());
        eventLoop.execute(() -> queue.offer(ThreadExecutorMap.currentExecutor()));
        assertEquals(1, eventLoop.runNow());
        assertSame(eventLoop, queue.take());
        eventLoop.shutdown();

        while (!eventLoop.isTerminated()) {
            eventLoop.runNow();
        }
        eventLoop.terminationFuture().sync();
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
        Semaphore semaphore = new Semaphore(0);
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(Thread.currentThread(), executor ->
                new TestIoHandler(semaphore));
        try {
            assertThrows(RejectedExecutionException.class, new Executable() {
                @Override
                public void execute() throws Throwable {
                    final Promise<Void> promise = eventLoop.newPromise();
                    eventLoop.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                Set<Callable<Boolean>> set = Collections.<Callable<Boolean>>singleton(
                                        new Callable<Boolean>() {
                                            @Override
                                            public Boolean call() {
                                                promise.setFailure(
                                                        new AssertionError("Should never execute the Callable"));
                                                return Boolean.TRUE;
                                            }
                                        });
                                if (any) {
                                    if (timeout) {
                                        eventLoop.invokeAny(set, 10, TimeUnit.SECONDS);
                                    } else {
                                        eventLoop.invokeAny(set);
                                    }
                                } else {
                                    if (timeout) {
                                        eventLoop.invokeAll(set, 10, TimeUnit.SECONDS);
                                    } else {
                                        eventLoop.invokeAll(set);
                                    }
                                }
                                promise.setFailure(new AssertionError("Should never reach here"));
                            } catch (Throwable cause) {
                                promise.setFailure(cause);
                            }
                        }
                    });
                    while (!promise.isDone()) {
                        eventLoop.runNow();
                    }
                    promise.syncUninterruptibly();
                }
            });
        } finally {
            eventLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
            while (!eventLoop.isTerminated()) {
                eventLoop.runNow();
            }
            assertTrue(eventLoop.terminationFuture().isSuccess());
        }
    }

    @Test
    public void testDelayOwningThread() throws ExecutionException, InterruptedException {
        Semaphore semaphore = new Semaphore(0);
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(null, executor ->
                new TestIoHandler(semaphore));
        Thread thread = new Thread(() -> {
            eventLoop.setOwningThread(Thread.currentThread());
            assertTrue(eventLoop.inEventLoop());
            while (!eventLoop.isTerminated()) {
                eventLoop.runNow();
            }
        });

        assertFalse(eventLoop.inEventLoop());

        CompletableFuture<Void> cf = new CompletableFuture<>();
        eventLoop.execute(() -> {
            assertTrue(eventLoop.inEventLoop());
            cf.complete(null);
        });

        thread.start();
        cf.get();

        eventLoop.shutdownGracefully();
        thread.join();
    }

    @Test
    public void testRunWithoutOwner() throws ExecutionException, InterruptedException {
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(null, executor ->
                new TestIoHandler(new Semaphore(0)));

        // prior to setOwningThread, runNow is forbidden
        assertThrows(IllegalStateException.class, eventLoop::runNow);

        eventLoop.setOwningThread(Thread.currentThread());

        eventLoop.runNow(); // runs fine

        eventLoop.shutdownGracefully();
    }

    @Test
    public void testRunNonIoTasksSetupEventExecutor() {
        MockTicker ticker = Ticker.newMockTicker();
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(
                null, Thread.currentThread(), LocalIoHandler.newFactory(), ticker);
        assertNull(ThreadExecutorMap.currentExecutor());
        AtomicBoolean executed = new AtomicBoolean(false);
        eventLoop.execute(() -> {
            assertTrue(executed.compareAndSet(false, true));
            assertSame(eventLoop, ThreadExecutorMap.currentExecutor());
        });
        assertEquals(1, eventLoop.runNonBlockingTasks(0));
        assertTrue(executed.get());
        eventLoop.shutdownGracefully();
    }

    private enum RunMode {
        Now,
        Wait,
        NonIoNow;

        public int runWith(ManualIoEventLoop el, long timeoutNs) {
            switch (this) {
                case Now:
                    return el.runNow(timeoutNs);
                case Wait:
                    return el.run(TimeUnit.HOURS.toNanos(1), timeoutNs);
                case NonIoNow:
                    return el.runNonBlockingTasks(timeoutNs);
                default:
                    throw new IllegalStateException("Unknown run mode: " + this);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(RunMode.class)
    public void testTasksWhileExpiringTimeout(RunMode mode) {
        MockTicker ticker = Ticker.newMockTicker();
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(
                null, Thread.currentThread(), LocalIoHandler.newFactory(), ticker);
        AtomicBoolean executedFirst = new AtomicBoolean(false);
        eventLoop.execute(() -> {
            assertTrue(executedFirst.compareAndSet(false, true));
            ticker.advance(1, TimeUnit.NANOSECONDS);
        });
        AtomicBoolean canExecute = new AtomicBoolean(false);
        AtomicBoolean executedSecond = new AtomicBoolean(false);
        eventLoop.execute(() -> {
            if (!canExecute.get()) {
                fail("Should not be executed");
            } else {
                assertTrue(executedSecond.compareAndSet(false, true));
            }
        });
        assertEquals(1, mode.runWith(eventLoop, 1));
        assertTrue(executedFirst.get());
        assertFalse(executedSecond.get());
        canExecute.set(true);
        assertEquals(1, mode.runWith(eventLoop, 1));
        eventLoop.shutdownGracefully();
    }

    @Test
    public void testSetOwnerMultipleTimes() {
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(null, executor ->
                new TestIoHandler(new Semaphore(0)));
        eventLoop.setOwningThread(Thread.currentThread());
        assertThrows(IllegalStateException.class, () -> eventLoop.setOwningThread(Thread.currentThread()));

        eventLoop.shutdownGracefully();
    }

    @Test
    public void testTicker() {
        MockTicker ticker = Ticker.newMockTicker();
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(
                null, Thread.currentThread(), NioIoHandler.newFactory(), ticker);

        AtomicInteger counter = new AtomicInteger();
        eventLoop.schedule(counter::incrementAndGet, 60, TimeUnit.SECONDS);

        eventLoop.runNow();
        assertEquals(0, counter.get());

        ticker.advance(50, TimeUnit.SECONDS);
        eventLoop.runNow();
        assertEquals(0, counter.get());

        ticker.advance(20, TimeUnit.SECONDS);
        eventLoop.runNow();
        assertEquals(1, counter.get());

        eventLoop.shutdownGracefully();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void testExecuteAfterTerminationIsRejected(boolean fromOwningThread) throws Exception {
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(Thread.currentThread(), executor ->
                new TestIoHandler(new Semaphore(0)));
        eventLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
        while (!eventLoop.isTerminated()) {
            eventLoop.runNow();
        }

        TestRunnable runnable = new TestRunnable();
        if (fromOwningThread) {
            assertThatThrownBy(() -> eventLoop.execute(runnable)).isInstanceOf(RejectedExecutionException.class);
        } else {
            CompletableFuture<Throwable> thrown = CompletableFuture.supplyAsync(() -> {
                try {
                    eventLoop.execute(runnable);
                    return null;
                } catch (Throwable cause) {
                    return cause;
                }
            });
            assertThat(thrown.get(5, TimeUnit.SECONDS)).isInstanceOf(RejectedExecutionException.class);
        }
        assertThat(eventLoop.runNow()).isZero();
        assertThat(runnable.isDone()).isFalse();
    }

    @Test
    public void testRegisterFromOtherThreadAfterTerminationFails() throws Exception {
        ManualIoEventLoop eventLoop = new ManualIoEventLoop(Thread.currentThread(), LocalIoHandler.newFactory());
        eventLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
        while (!eventLoop.isTerminated()) {
            eventLoop.runNow();
        }

        Bootstrap bootstrap = new Bootstrap().group(eventLoop).channel(LocalChannel.class)
                .handler(new ChannelInboundHandlerAdapter());
        ChannelFuture registerFuture = CompletableFuture.supplyAsync(bootstrap::register).get(5, TimeUnit.SECONDS);
        assertThat(registerFuture.isDone()).isTrue();
        assertThat(registerFuture.cause()).isInstanceOf(RejectedExecutionException.class);
        assertThat(registerFuture.channel().isOpen()).isFalse();
    }

    /**
     * Every task for which {@link ManualIoEventLoop#execute(Runnable)} returned normally must be run, even when the
     * event loop terminates while other threads are still submitting. Before the fix tasks that were added right
     * before the event loop terminated were silently dropped.
     */
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    public void testNoAcceptedTaskIsLostWhenTerminatingConcurrently(boolean graceful) throws Exception {
        final int submitters = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
        final ExecutorService executor = Executors.newFixedThreadPool(submitters);
        try {
            for (int i = 0; i < 300; i++) {
                final ManualIoEventLoop eventLoop = new ManualIoEventLoop(Thread.currentThread(), factory ->
                        new TestIoHandler(new Semaphore(0)));
                final AtomicInteger accepted = new AtomicInteger();
                final AtomicInteger executed = new AtomicInteger();
                final CountDownLatch start = new CountDownLatch(1);
                final List<Future<?>> futures = new ArrayList<>();
                for (int j = 0; j < submitters; j++) {
                    futures.add(executor.submit(() -> {
                        start.await();
                        try {
                            for (;;) {
                                eventLoop.execute(executed::incrementAndGet);
                                accepted.incrementAndGet();
                            }
                        } catch (RejectedExecutionException expected) {
                            // The event loop was shut down.
                        }
                        return null;
                    }));
                }
                start.countDown();
                // Let some tasks flow before we start the shutdown.
                eventLoop.runNow();
                if (graceful) {
                    eventLoop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
                } else {
                    eventLoop.shutdown();
                }
                while (!eventLoop.isTerminated()) {
                    eventLoop.runNow();
                }
                for (Future<?> future : futures) {
                    future.get();
                }
                assertEquals(accepted.get(), executed.get(), "iteration " + i);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private static final class TestRunnable implements Runnable {
        private boolean done;
        @Override
        public void run() {
            done = true;
        }

        boolean isDone() {
            return done;
        }
    }

    private static class TestIoHandler implements IoHandler {
        private final Semaphore semaphore;

        TestIoHandler(Semaphore semaphore) {
            this.semaphore = semaphore;
        }

        @Override
        public void prepareToDestroy() {
            // NOOP
        }

        @Override
        public void destroy() {
            // NOOP
        }

        @Override
        public IoRegistration register(final IoHandle handle) {
            return new IoRegistration() {
                private final AtomicBoolean canceled = new AtomicBoolean();

                @Override
                public <T> T attachment() {
                    return null;
                }

                @Override
                public long submit(IoOps ops) {
                    return 0;
                }

                @Override
                public boolean cancel() {
                    return canceled.compareAndSet(false, true);
                }

                @Override
                public boolean isValid() {
                    return !canceled.get();
                }
            };
        }

        @Override
        public void wakeup() {
            semaphore.release();
        }

        @Override
        public int run(IoHandlerContext context) {
            try {
                if (context.canBlock()) {
                    if (context.deadlineNanos() != -1) {
                        long delay = context.delayNanos(System.nanoTime());
                        semaphore.tryAcquire(delay, TimeUnit.NANOSECONDS);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return 0;
        }

        @Override
        public boolean isCompatible(Class<? extends IoHandle> handleType) {
            return false;
        }
    }
}
