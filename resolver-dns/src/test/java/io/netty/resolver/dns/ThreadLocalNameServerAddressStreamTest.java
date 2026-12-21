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
package io.netty.resolver.dns;

import io.netty.util.concurrent.FastThreadLocal;
import io.netty.util.concurrent.FastThreadLocalThread;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.ref.WeakReference;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ThreadLocalNameServerAddressStreamTest {

    private static final InetSocketAddress SERVER = new InetSocketAddress("127.0.0.1", 53);
    private static final InetSocketAddress SERVER2 = new InetSocketAddress("127.0.0.2", 53);
    private static final DnsServerAddresses ADDRESSES = DnsServerAddresses.sequential(SERVER, SERVER2);

    private static final DnsServerAddressStreamProvider PROVIDER = new DnsServerAddressStreamProvider() {
        @Override
        public DnsServerAddressStream nameServerAddressStream(String hostname) {
            return ADDRESSES.stream();
        }
    };

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void duplicateMustNotLeakThreadLocalEntries() throws Exception {
        runOnFastThreadLocalThread(new ThrowingRunnable() {
            @Override
            public void run() {
                ThreadLocalNameServerAddressStream stream =
                        new ThreadLocalNameServerAddressStream(PROVIDER, "example.com");
                stream.next();
                int entriesBefore = FastThreadLocal.size();
                for (int i = 0; i < 64; i++) {
                    DnsServerAddressStream duplicate = stream.duplicate();
                    duplicate.next();
                    duplicate.size();
                }
                assertEquals(entriesBefore, FastThreadLocal.size());
            }
        });
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void droppedDuplicatesAreCollected() throws Exception {
        runOnFastThreadLocalThread(new ThrowingRunnable() {
            @Override
            public void run() throws Exception {
                final List<WeakReference<DnsServerAddressStream>> refs =
                        new ArrayList<WeakReference<DnsServerAddressStream>>();
                ThreadLocalNameServerAddressStream stream = new ThreadLocalNameServerAddressStream(
                        new DnsServerAddressStreamProvider() {
                            @Override
                            public DnsServerAddressStream nameServerAddressStream(String hostname) {
                                DnsServerAddressStream s = ADDRESSES.stream();
                                refs.add(new WeakReference<DnsServerAddressStream>(s));
                                return s;
                            }
                        }, "example.com");
                for (int i = 0; i < 16; i++) {
                    stream.duplicate().next();
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                boolean cleared = false;
                while (!cleared && System.nanoTime() < deadline) {
                    System.gc();
                    stream.next();
                    cleared = true;
                    for (int i = 0; i < refs.size() - 1; i++) {
                        cleared &= refs.get(i).get() == null;
                    }
                    Thread.sleep(10);
                }
                assertTrue(cleared, "dropped duplicates were never collected");
            }
        });
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void duplicateIteratesIndependently() throws Exception {
        runOnFastThreadLocalThread(new ThrowingRunnable() {
            @Override
            public void run() {
                ThreadLocalNameServerAddressStream stream =
                        new ThreadLocalNameServerAddressStream(PROVIDER, "example.com");
                DnsServerAddressStream first = stream.duplicate();
                DnsServerAddressStream second = stream.duplicate();
                assertEquals(SERVER, first.next());
                assertEquals(SERVER, second.next());
                assertEquals(SERVER2, first.next());
                assertEquals(SERVER2, second.next());
            }
        });
    }

    private static void runOnFastThreadLocalThread(final ThrowingRunnable task) throws Exception {
        final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
        Thread thread = new FastThreadLocalThread(new Runnable() {
            @Override
            public void run() {
                try {
                    task.run();
                } catch (Throwable cause) {
                    failure.set(cause);
                }
            }
        }, "dns-name-server-stream-test");
        thread.start();
        thread.join(TimeUnit.SECONDS.toMillis(20));
        assertFalse(thread.isAlive(), "thread did not finish");
        if (failure.get() != null) {
            throw new AssertionError(failure.get());
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
