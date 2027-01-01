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
package io.netty.incubator.allocator;

import java.security.AccessController;
import java.security.PrivilegedAction;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

/**
 * Runs the purge tasks of every store on one daemon thread, one after another: a task runs once, up to a check interval
 * after it came, or later if others take long. The thread ends once no task is left, and the next task starts another.
 */
final class PurgeThread implements Executor, Runnable {
    static final PurgeThread INSTANCE = new PurgeThread(PageStoreConfig.directDefaults().purgeCheckNanos);

    private final long intervalNanos;
    /** Added to under the lock of this, taken from by the thread. */
    private final Queue<Runnable> tasks = new ConcurrentLinkedQueue<Runnable>();
    /** Guarded by this. */
    private boolean running;

    PurgeThread(long intervalNanos) {
        this.intervalNanos = intervalNanos;
    }

    /** Any thread, also with a heap's lock held. Throws if no thread can be started, and then did not take the task. */
    @Override
    public synchronized void execute(Runnable task) {
        if (!running) {
            // It must not keep the class loader of whichever application allocates first: up to Java 23 a new thread
            // holds the classes that called it, unless privileged, and always the context class loader.
            Thread thread = AccessController.doPrivileged(
                    (PrivilegedAction<Thread>) () -> new Thread(this, "netty-page-store-purge"));
            thread.setContextClassLoader(null);
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY);
            thread.start();
            running = true;
        }
        tasks.add(task);
    }

    @Override
    public void run() {
        do {
            try {
                TimeUnit.NANOSECONDS.sleep(intervalNanos);
            } catch (InterruptedException ignored) {
                // nobody asks it to stop: the tasks run early
            }
            // a task that adds itself again waits for the next round
            for (int left = tasks.size(); left > 0; left--) {
                try {
                    tasks.poll().run();
                } catch (Throwable ignored) {
                    // the task logs what it throws: only its logger can fail here, and the other tasks go on
                }
            }
        } while (!stopIfIdle());
    }

    /** Under the lock: a task is seen here, or its {@link #execute} finds no thread and starts one. */
    private synchronized boolean stopIfIdle() {
        running = !tasks.isEmpty();
        return !running;
    }
}
