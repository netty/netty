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

package io.netty.util.concurrent;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

public class GlobalEventExecutorTest {

    private static final GlobalEventExecutor e = GlobalEventExecutor.INSTANCE;

    @BeforeEach
    public void setUp() throws Exception {
        // Wait until the global executor is stopped (just in case there is a task running due to previous test cases)
        // Do not wait forever: @Timeout does not cover lifecycle methods, so a thread that never stops would hang.
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        for (;;) {
            Thread thread = e.thread;
            if (thread == null || !thread.isAlive()) {
                break;
            }
            if (System.nanoTime() - deadline >= 0) {
                fail("The GlobalEventExecutor thread did not stop in time");
            }

            Thread.sleep(50);
        }
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testAutomaticStartStop() throws Exception {
        final TestRunnable task = new TestRunnable(500);
        e.execute(task);

        // Ensure the new thread has started.
        Thread thread = e.thread;
        assertNotNull(thread);
        assertTrue(thread.isAlive());

        thread.join();
        assertTrue(task.ran.get());

        // Ensure another new thread starts again.
        task.ran.set(false);
        e.execute(task);
        assertNotSame(e.thread, thread);
        thread = e.thread;

        thread.join();

        assertTrue(task.ran.get());
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testScheduledTasks() throws Exception {
        TestRunnable task = new TestRunnable(0);
        ScheduledFuture<?> f = e.schedule(task, 1500, TimeUnit.MILLISECONDS);
        f.sync();
        assertTrue(task.ran.get());

        // Ensure the thread is still running.
        Thread thread = e.thread;
        assertNotNull(thread);
        assertTrue(thread.isAlive());

        thread.join();
    }

    // ensure that when a task submission causes a new thread to be created, the thread inherits the thread group of the
    // submitting thread
    @Test
    @Timeout(value = 2000, unit = TimeUnit.MILLISECONDS)
    public void testThreadGroup() throws InterruptedException {
        final ThreadGroup group = new ThreadGroup("group");
        final AtomicReference<ThreadGroup> capturedGroup = new AtomicReference<ThreadGroup>();
        final Thread thread = new Thread(group, new Runnable() {
            @Override
            public void run() {
                final Thread t = e.threadFactory.newThread(new Runnable() {
                    @Override
                    public void run() {
                    }
                });
                capturedGroup.set(t.getThreadGroup());
            }
        });
        thread.start();
        thread.join();

        assertEquals(group, capturedGroup.get());
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testTakeTask() throws Exception {
        //add task
        TestRunnable beforeTask = new TestRunnable(0);
        e.execute(beforeTask);

        //add scheduled task
        TestRunnable scheduledTask = new TestRunnable(0);
        ScheduledFuture<?> f = e.schedule(scheduledTask , 1500, TimeUnit.MILLISECONDS);

        //add task
        TestRunnable afterTask = new TestRunnable(0);
        e.execute(afterTask);

        f.sync();

        assertTrue(beforeTask.ran.get());
        assertTrue(scheduledTask.ran.get());
        assertTrue(afterTask.ran.get());
    }

    @Test
    @Timeout(value = 5000, unit = TimeUnit.MILLISECONDS)
    public void testTakeTaskAlwaysHasTask() throws Exception {
        //for https://github.com/netty/netty/issues/1614
        //add scheduled task
        TestRunnable t = new TestRunnable(0);
        final ScheduledFuture<?> f = e.schedule(t, 1500, TimeUnit.MILLISECONDS);

        //ensure always has at least one task in taskQueue
        //check if scheduled tasks are triggered
        e.execute(new Runnable() {
            @Override
            public void run() {
                if (!f.isDone()) {
                    e.execute(this);
                }
            }
        });

        f.sync();

        assertTrue(t.ran.get());
    }

    @Test
    public void testTerminationFutureFailureDoesNotFillInStackTrace() {
        // The GlobalEventExecutor.INSTANCE is a singleton that lives for the lifetime of the Classloader that
        // loaded it. It holds on to the failure of its terminationFuture forever, so that failure must not
        // populate a (native) backtrace: doing so would pin the Classloader of whatever thread happened to
        // trigger the lazy initialization of INSTANCE (see https://github.com/netty/netty/issues/17128).
        Throwable cause = e.terminationFuture().cause();
        assertNotNull(cause);
        assertInstanceOf(UnsupportedOperationException.class, cause);

        StackTraceElement[] before = cause.getStackTrace();
        assertEquals(1, before.length);
        assertEquals(GlobalEventExecutor.class.getName(), before[0].getClassName());
        assertEquals("terminationFuture", before[0].getMethodName());

        // fillInStackTrace() must be a no-op; otherwise it would repopulate the backtrace with native frames.
        cause.fillInStackTrace();
        assertArrayEquals(before, cause.getStackTrace());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    @Timeout(value = 10000, unit = TimeUnit.MILLISECONDS)
    public void testThreadStartFailure(boolean failOnStart) throws Exception {
        FailingThreadFactory threadFactory = new FailingThreadFactory(failOnStart);
        GlobalEventExecutor executor = new GlobalEventExecutor(threadFactory);
        TestRunnable task1 = new TestRunnable(0);
        TestRunnable task2 = new TestRunnable(0);
        TestRunnable task3 = new TestRunnable(0);

        threadFactory.fail = true;
        assertExecuteFails(executor, task1);
        assertExecuteFails(executor, task2);
        assertThat(executor.thread).isNull();

        // The first two tasks are still queued and must run as well.
        threadFactory.fail = false;
        executor.execute(task3);
        assertThat(executor.awaitInactivity(5, TimeUnit.SECONDS)).isTrue();
        assertThat(task1.ran).isTrue();
        assertThat(task2.ran).isTrue();
        assertThat(task3.ran).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    @Timeout(value = 10000, unit = TimeUnit.MILLISECONDS)
    public void testThreadRestartFailure(boolean failOnStart) throws Exception {
        FailingThreadFactory threadFactory = new FailingThreadFactory(failOnStart);
        GlobalEventExecutor executor = new GlobalEventExecutor(threadFactory);
        TestRunnable task1 = new TestRunnable(0);
        TestRunnable task2 = new TestRunnable(0);

        executor.execute(new TestRunnable(0));
        Thread oldThread = executor.thread;
        assertThat(executor.awaitInactivity(5, TimeUnit.SECONDS)).isTrue();

        threadFactory.fail = true;
        assertExecuteFails(executor, task1);
        assertThat(executor.thread).isSameAs(oldThread);

        threadFactory.fail = false;
        executor.execute(task2);
        assertThat(executor.awaitInactivity(5, TimeUnit.SECONDS)).isTrue();
        assertThat(task1.ran).isTrue();
        assertThat(task2.ran).isTrue();
    }

    private static void assertExecuteFails(final GlobalEventExecutor executor, final Runnable task) {
        assertThrows(OutOfMemoryError.class, new Executable() {
            @Override
            public void execute() {
                executor.execute(task);
            }
        });
    }

    private static final class FailingThreadFactory implements ThreadFactory {
        private final boolean failOnStart;
        volatile boolean fail;

        FailingThreadFactory(boolean failOnStart) {
            this.failOnStart = failOnStart;
        }

        @Override
        public Thread newThread(Runnable r) {
            if (fail && !failOnStart) {
                throw new OutOfMemoryError("newThread");
            }
            return new Thread(r) {
                @Override
                public void start() {
                    if (fail) {
                        throw new OutOfMemoryError("start");
                    }
                    super.start();
                }
            };
        }
    }

    private static final class TestRunnable implements Runnable {
        final AtomicBoolean ran = new AtomicBoolean();
        final long delay;

        TestRunnable(long delay) {
            this.delay = delay;
        }

        @Override
        public void run() {
            try {
                Thread.sleep(delay);
                ran.set(true);
            } catch (InterruptedException ignored) {
                // Ignore
            }
        }
    }
}
