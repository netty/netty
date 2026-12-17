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
package io.netty.testsuite.transport;

import io.netty.channel.IoHandle;
import io.netty.channel.IoHandler;
import io.netty.channel.IoHandlerContext;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.IoRegistration;
import io.netty.channel.SingleThreadIoEventLoop;
import io.netty.util.concurrent.ThreadAwareExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that a scheduled task that is submitted from another {@link Thread} and that is not due before the
 * {@link IoHandler} will return anyway does not {@linkplain IoHandler#wakeup() wake up} the {@link IoHandler},
 * while an earlier one still does.
 * <p>
 * The {@link IoHandler} is wrapped, so wakeups are counted synchronously and independently of the transport.
 * Subclasses provide the {@link IoHandlerFactory} for each transport.
 */
public abstract class AbstractIoHandlerScheduledTaskWakeupTest {

    protected abstract IoHandlerFactory newIoHandlerFactory();

    @Test
    @Timeout(30)
    public void testOnlyEarlierTimerFromOtherThreadWakesUpIoHandler() throws Exception {
        CountingIoHandlerFactory factory = new CountingIoHandlerFactory(newIoHandlerFactory());
        SingleThreadIoEventLoop loop = new SingleThreadIoEventLoop(
                null, Executors.defaultThreadFactory(), factory);
        try {
            armAndScheduleFromEventLoop(loop, factory, 1, TimeUnit.MINUTES);
            factory.blocking.get(10, TimeUnit.SECONDS);

            int wakeups = factory.wakeups.get();
            // Due after the IoHandler returns anyway, so it must not wake it up.
            loop.schedule(() -> { }, 2, TimeUnit.MINUTES);
            assertEquals(wakeups, factory.wakeups.get());

            // Due earlier, so it must wake it up and run.
            CompletableFuture<Void> executed = new CompletableFuture<>();
            loop.schedule(() -> executed.complete(null), 0, TimeUnit.NANOSECONDS);
            assertEquals(wakeups + 1, factory.wakeups.get());
            executed.get(10, TimeUnit.SECONDS);
        } finally {
            loop.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    @Timeout(30)
    public void testTimerWithoutOtherTimerFromOtherThreadWakesUpIoHandler() throws Exception {
        CountingIoHandlerFactory factory = new CountingIoHandlerFactory(newIoHandlerFactory());
        SingleThreadIoEventLoop loop = new SingleThreadIoEventLoop(
                null, Executors.defaultThreadFactory(), factory);
        try {
            armAndScheduleFromEventLoop(loop, factory, -1, TimeUnit.MINUTES);
            factory.blocking.get(10, TimeUnit.SECONDS);

            int wakeups = factory.wakeups.get();
            CompletableFuture<Void> executed = new CompletableFuture<>();
            loop.schedule(() -> executed.complete(null), 0, TimeUnit.NANOSECONDS);
            assertEquals(wakeups + 1, factory.wakeups.get());
            executed.get(10, TimeUnit.SECONDS);
        } finally {
            loop.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    @Timeout(30)
    public void testTimerSubmittedWithoutWakeupStillRuns() throws Exception {
        CountingIoHandlerFactory factory = new CountingIoHandlerFactory(newIoHandlerFactory());
        SingleThreadIoEventLoop loop = new SingleThreadIoEventLoop(
                null, Executors.defaultThreadFactory(), factory);
        try {
            armAndScheduleFromEventLoop(loop, factory, 200, TimeUnit.MILLISECONDS);
            factory.blocking.get(10, TimeUnit.SECONDS);

            // Most likely not due before the IoHandler returns for the first timer. Either way it must run.
            CompletableFuture<Void> executed = new CompletableFuture<>();
            loop.schedule(() -> executed.complete(null), 400, TimeUnit.MILLISECONDS);
            executed.get(20, TimeUnit.SECONDS);
        } finally {
            loop.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }

    /**
     * Schedules a timer from the event loop (if {@code delay >= 0}) and starts watching for the IoHandler announcing
     * that it will block.
     */
    private static void armAndScheduleFromEventLoop(SingleThreadIoEventLoop loop,
                                                    CountingIoHandlerFactory factory,
                                                    long delay, TimeUnit unit) throws Exception {
        CompletableFuture<Void> scheduled = new CompletableFuture<>();
        loop.execute(() -> {
            try {
                if (delay >= 0) {
                    loop.schedule(() -> { }, delay, unit);
                }
                // From now on the next announcement to block is the one we are interested in.
                factory.armed = true;
                scheduled.complete(null);
            } catch (Throwable cause) {
                scheduled.completeExceptionally(cause);
            }
        });
        scheduled.get(10, TimeUnit.SECONDS);
    }

    private static final class CountingIoHandlerFactory implements IoHandlerFactory {
        private final IoHandlerFactory delegate;
        final AtomicInteger wakeups = new AtomicInteger();
        final CompletableFuture<Void> blocking = new CompletableFuture<>();
        volatile boolean armed;

        CountingIoHandlerFactory(IoHandlerFactory delegate) {
            this.delegate = delegate;
        }

        @Override
        public IoHandler newHandler(ThreadAwareExecutor ioExecutor) {
            return new CountingIoHandler(delegate.newHandler(ioExecutor), this);
        }

        @Override
        public boolean isChangingThreadSupported() {
            return delegate.isChangingThreadSupported();
        }
    }

    private static final class CountingIoHandler implements IoHandler {
        private final IoHandler delegate;
        private final CountingIoHandlerFactory factory;

        CountingIoHandler(IoHandler delegate, CountingIoHandlerFactory factory) {
            this.delegate = delegate;
            this.factory = factory;
        }

        @Override
        public void initialize() {
            delegate.initialize();
        }

        @Override
        public int run(IoHandlerContext context) {
            return delegate.run(new IoHandlerContext() {
                @Override
                public boolean canBlock() {
                    return context.canBlock();
                }

                @Override
                public boolean canBlockUntilNextDeadline() {
                    boolean canBlock = context.canBlockUntilNextDeadline();
                    if (canBlock && factory.armed) {
                        factory.blocking.complete(null);
                    }
                    return canBlock;
                }

                @Override
                public long delayNanos(long currentTimeNanos) {
                    return context.delayNanos(currentTimeNanos);
                }

                @Override
                public long deadlineNanos() {
                    return context.deadlineNanos();
                }

                @Override
                public void reportActiveIoTime(long activeNanos) {
                    context.reportActiveIoTime(activeNanos);
                }

                @Override
                public boolean shouldReportActiveIoTime() {
                    return context.shouldReportActiveIoTime();
                }
            });
        }

        @Override
        public void prepareToDestroy() {
            delegate.prepareToDestroy();
        }

        @Override
        public void destroy() {
            delegate.destroy();
        }

        @Override
        public IoRegistration register(IoHandle handle) throws Exception {
            return delegate.register(handle);
        }

        @Override
        public void wakeup() {
            factory.wakeups.incrementAndGet();
            delegate.wakeup();
        }

        @Override
        public boolean isCompatible(Class<? extends IoHandle> handleType) {
            return delegate.isCompatible(handleType);
        }
    }
}
