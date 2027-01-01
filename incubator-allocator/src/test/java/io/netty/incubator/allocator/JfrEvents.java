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

import io.netty.incubator.allocator.PageStoreAllocators.Geometry;
import io.netty.incubator.allocator.TestThreads.Body;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.Ticker;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

/** The page store's events of the test's own threads, read back once stopped; a class that records runs @Isolated. */
@SuppressWarnings("deprecation") // Thread.getId() is the only id there is before Java 19
final class JfrEvents implements AutoCloseable {
    private static final String[] EVENTS = {
            PageStoreMapEvent.NAME, PageStoreUnmapEvent.NAME, PageStorePurgeEvent.NAME, PageStoreReclaimEvent.NAME,
            AllocateChunkEvent.NAME, FreeChunkEvent.NAME,
            AllocateBufferEvent.NAME, ReallocateBufferEvent.NAME, FreeBufferEvent.NAME};

    private final Recording recording = new Recording();
    private final Path file;
    private final Set<Long> threads = ConcurrentHashMap.newKeySet();
    private List<RecordedEvent> events;
    private boolean stopped;

    /**
     * Starts recording; the calling thread is one of the test's. With {@code state}, the periodic state event is
     * taken once, at the stop.
     */
    JfrEvents(Path dir, boolean state) {
        file = dir.resolve("page-store.jfr");
        for (String name : EVENTS) {
            recording.enable(name);
        }
        if (state) {
            recording.enable(PageStoreStateEvent.NAME).with("period", "endChunk");
        }
        threads.add(Thread.currentThread().getId());
        recording.start();
    }

    /** An allocator that registers the events and the state hook for this recording before it returns. */
    AdaptiveByteBufAllocator allocator(AllocatorCloser closer, Ticker ticker, Geometry geometry,
            Function<? super AdaptiveByteBufAllocator, ? extends MmapRegionSource> mmap) throws InterruptedException {
        AdaptiveByteBufAllocator alloc = PageStoreAllocators.newAllocator(closer, ticker, geometry, mmap);
        // the executor runs its tasks in order: the registration is done once a task submitted now has run
        GlobalEventExecutor.INSTANCE.submit(() -> { }).sync();
        return alloc;
    }

    /** Runs {@code body} on a new thread, a FastThreadLocalThread or not, as one of the test's, and joins it. */
    void runOnThread(boolean fastThreadLocal, Body body) throws Exception {
        threads.add(TestThreads.runOnThread(fastThreadLocal, body).getId());
    }

    /** Stops the recording and reads every event of it back. */
    void stop() throws Exception {
        stopped = true;
        GlobalEventExecutor.INSTANCE.submit(() -> { }).sync();
        recording.stop();
        recording.dump(file);
        recording.close();
        List<RecordedEvent> all = new ArrayList<RecordedEvent>();
        RecordingFile reader = new RecordingFile(file);
        try {
            while (reader.hasMoreEvents()) {
                RecordedEvent event = reader.readEvent();
                // Every thread of the JVM committed events: only the test's are kept, and the periodic state event,
                // which the JVM's own thread commits.
                if (event.getEventType().getName().equals(PageStoreStateEvent.NAME) || event.getThread() != null
                        && threads.contains(event.getThread().getJavaThreadId())) {
                    all.add(event);
                }
            }
        } finally {
            reader.close();
        }
        events = all;
    }

    /** Ends a recording that a failed test did not stop. */
    @Override
    public void close() {
        if (!stopped) {
            stopped = true;
            recording.stop();
            recording.close();
        }
    }

    /** The events of this name that {@link #stop()} kept, in the order they were read. */
    List<RecordedEvent> events(String name) {
        List<RecordedEvent> found = new ArrayList<RecordedEvent>();
        for (RecordedEvent event : events) {
            if (event.getEventType().getName().equals(name)) {
                found.add(event);
            }
        }
        return found;
    }
}
