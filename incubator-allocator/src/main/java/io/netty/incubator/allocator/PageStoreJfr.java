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

import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;
import jdk.jfr.Event;
import jdk.jfr.FlightRecorder;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Registers the page store's JFR events once a Flight Recorder exists, and keeps the stores the periodic
 * {@link PageStoreStateEvent} reports on. Touched only where {@code PlatformDependent.isJfrEnabled()}.
 * <p>
 * No {@link jdk.jfr.FlightRecorderListener}, which would keep this module's class loader reachable. The thread that
 * makes an allocator registers the events if a recorder exists, so that the first chunks are recorded. For a recorder
 * that comes later, {@link #poll()} looks whenever a region is added, a store closed, and at every purge check. It
 * never waits: the {@link GlobalEventExecutor} registers the events, and installs the state event's periodic hook only
 * while a recording enables it and a store is open. Until it has, that recording misses events.
 * <p>
 * The executor registers again what a creating thread did, which JFR accepts, so that it alone keeps the state.
 * <p>
 * No event class has a field whose type is another event class: {@link FlightRecorder#register} can deadlock on
 * the metadata lock otherwise.
 */
final class PageStoreJfr {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(PageStoreJfr.class);
    private static final List<WeakReference<PageStore>> STORES = new CopyOnWriteArrayList<WeakReference<PageStore>>();
    private static final int NEW = 0;
    private static final int REGISTERED = 1;
    private static final int FAILED = 2;
    /** Whether a {@link #sync()} is queued and has not started: one at a time. */
    private static final AtomicBoolean PENDING = new AtomicBoolean();
    private static final AtomicBoolean WARNED = new AtomicBoolean();
    /** One instance: the JDK removes a hook by identity, and refuses the same one added twice. */
    private static final Runnable HOOK = new Runnable() {
        @Override
        public void run() {
            emitAll();
        }
    };
    private static final Runnable SYNC = new Runnable() {
        @Override
        public void run() {
            sync();
        }
    };
    /** Written by the executor's thread only. FAILED is final: it is not tried again. */
    private static volatile int state = NEW;
    /** Final once set: no further {@link #sync()}. Events registered before are still recorded. */
    private static volatile boolean handOffFailed;
    /** Written by the executor's thread only. */
    private static volatile boolean hooked;

    private PageStoreJfr() {
    }

    static void add(PageStore store) {
        for (WeakReference<PageStore> ref : STORES) {
            if (ref.get() == null) {
                STORES.remove(ref);
            }
        }
        STORES.add(new WeakReference<PageStore>(store));
    }

    static void remove(PageStore store) {
        for (WeakReference<PageStore> ref : STORES) {
            PageStore stored = ref.get();
            if (stored == null || stored == store) {
                STORES.remove(ref);
            }
        }
        poll();
    }

    private static boolean wanted() {
        if (!PageStoreStateEvent.isEventEnabled()) {
            return false;
        }
        for (WeakReference<PageStore> ref : STORES) {
            if (ref.get() != null) {
                return true;
            }
        }
        return false;
    }

    /** Any thread: if registration or the hook is out of date, queues a {@link #sync()}. Never waits. */
    static void poll() {
        int current = state;
        if (current == FAILED || handOffFailed) {
            return;
        }
        if (current == NEW) {
            if (!FlightRecorder.isInitialized()) {
                return;
            }
        } else if (wanted() == hooked) {
            return;
        }
        if (PENDING.compareAndSet(false, true)) {
            try {
                GlobalEventExecutor.INSTANCE.execute(SYNC);
            } catch (Throwable t) {
                handOffFailed = true;
                PENDING.set(false);
                failed("the registration could not be handed to the GlobalEventExecutor", t);
            }
        }
    }

    /** Before the first allocation, with no lock of the allocator held: may block in JFR. */
    static void allocatorCreated() {
        if (state == NEW && FlightRecorder.isInitialized()) {
            try {
                register();
            } catch (Throwable t) {
                failed("the thread that made an allocator could not register them", t);
            }
        }
        poll();
    }

    /** Any thread: JFR registers one class at a time, and accepts one that is registered already. */
    private static void register() {
        // All loaded before JFR takes its metadata lock, which loading an event class can need too. JFR runs their
        // static initializers under it: keep them trivial.
        Class<?>[] classes = {
                PageStoreMapEvent.class, PageStoreUnmapEvent.class, PageStorePurgeEvent.class,
                PageStoreReclaimEvent.class, AllocateChunkEvent.class, FreeChunkEvent.class,
                AllocateBufferEvent.class, ReallocateBufferEvent.class, FreeBufferEvent.class,
                // the JDK refuses a hook for an unregistered class
                PageStoreStateEvent.class};
        for (Class<?> type : classes) {
            FlightRecorder.register(type.asSubclass(Event.class));
        }
    }

    private static void sync() {
        // before anything is read: a later change queues another sync
        PENDING.set(false);
        if (state == FAILED) {
            return;
        }
        try {
            if (state == NEW) {
                register();
                state = REGISTERED;
            }
            for (;;) {
                boolean want = wanted();
                if (want == hooked) {
                    return;
                }
                if (want) {
                    FlightRecorder.addPeriodicEvent(PageStoreStateEvent.class, HOOK);
                } else {
                    FlightRecorder.removePeriodicEvent(HOOK);
                }
                hooked = want;
            }
        } catch (Throwable t) {
            state = FAILED;
            failed("they could not be registered", t);
        }
    }

    private static void failed(String reason, Throwable t) {
        if (WARNED.compareAndSet(false, true)) {
            logger.warn("The page store's JFR events may not be recorded: {}: {}", reason, t.toString());
        }
        logger.debug("Page store JFR events: {}.", reason, t);
    }

    private static void emitAll() {
        boolean pruned = false;
        for (WeakReference<PageStore> ref : STORES) {
            PageStore store = ref.get();
            if (store == null) {
                STORES.remove(ref);
                pruned = true;
            } else {
                PageStoreStateEvent.emit(store);
            }
        }
        if (pruned) {
            // the last open store may have been the one dropped
            poll();
        }
    }
}
