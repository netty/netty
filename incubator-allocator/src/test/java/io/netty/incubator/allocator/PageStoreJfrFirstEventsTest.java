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

import io.netty.buffer.ByteBuf;
import io.netty.incubator.allocator.PageStoreAllocators.Geometry;
import io.netty.util.concurrent.GlobalEventExecutor;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.PlatformDependent;
import jdk.jfr.consumer.RecordedEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

import static io.netty.incubator.allocator.PageStoreAllocators.newAllocator;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * That a recording started before the allocator is made receives its first chunks. It runs in a JVM of its own (the
 * {@code test-jfr-first-events} execution): any other test of the module that records would have registered the events
 * before.
 */
@EnabledForJreRange(min = JRE.JAVA_11)
class PageStoreJfrFirstEventsTest {
    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();

    @TempDir
    Path dir;

    @Test
    @Timeout(60) // creating the allocator must not wait for the busy executor
    void theFirstChunksOfANewAllocatorAreRecorded() throws Exception {
        assumeTrue(Boolean.getBoolean("pagestore.test.jfrFirstEventsExecution"),
                "runs in the test-jfr-first-events execution only");
        assumeTrue(PlatformDependent.isJfrEnabled(), "JFR is not available");
        CountDownLatch release = new CountDownLatch(1);
        ByteBuf buffer = null;
        try (JfrEvents jfr = new JfrEvents(dir, false)) {
            // The executor is busy until the buffer is allocated: what it would register comes too late.
            GlobalEventExecutor.INSTANCE.submit(() -> {
                release.await();
                return null;
            });
            AdaptiveByteBufAllocator alloc;
            try {
                alloc = newAllocator(closer, Ticker.newMockTicker(), Geometry.DEFAULTS, null);
                buffer = alloc.directBuffer(1024);
            } finally {
                release.countDown();
            }
            jfr.stop();
            long recorded = 0;
            for (RecordedEvent event : jfr.events(AllocateChunkEvent.NAME)) {
                recorded += event.getInt("capacity");
            }
            assertTrue(recorded > 0, "no chunk was recorded");
            assertEquals(alloc.usedDirectMemory(), recorded, "bytes of the recorded chunks");
        } finally {
            if (buffer != null) {
                buffer.release();
            }
        }
    }
}
