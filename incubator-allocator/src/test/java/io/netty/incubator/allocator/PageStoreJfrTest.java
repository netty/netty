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
import io.netty.incubator.allocator.PageStoreAllocators.Memory;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.PlatformDependent;
import jdk.jfr.consumer.RecordedEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.netty.incubator.allocator.BufferChecks.overlaps;
import static io.netty.incubator.allocator.BufferChecks.releaseAll;
import static io.netty.incubator.allocator.BufferChecks.slotLength;
import static io.netty.incubator.allocator.PageStoreAllocators.POOLED_BUFFER_SIZE;
import static io.netty.incubator.allocator.PageStoreAllocators.assumePooled;
import static io.netty.incubator.allocator.PageStoreAllocators.assumeThreadLocalHeaps;
import static io.netty.incubator.allocator.PageStoreAllocators.directRegionsAreMapped;
import static io.netty.incubator.allocator.PageStoreAllocators.mmapWhereLinked;
import static io.netty.incubator.allocator.PageStoreAllocators.pooledBuffers;
import static io.netty.incubator.allocator.PageStoreAllocators.useUntilQuiet;
import static io.netty.incubator.allocator.PageStoreAllocators.wholeSegments;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** What the page store reports in JFR events of the test's own threads, read back from a stopped recording. */
@EnabledForJreRange(min = JRE.JAVA_11)
@Isolated("A recording takes the page store events of every thread, and on JDK 11 Flight Recorder loses a recording's "
        + "data when other tests allocate meanwhile")
class PageStoreJfrTest {
    private static final int SEGMENT = PageStoreConfig.directDefaults().segmentSize;

    @RegisterExtension
    final AllocatorCloser closer = new AllocatorCloser();
    private final MockTicker ticker = Ticker.newMockTicker();
    private final AtomicReference<HookedRegionSource> source = new AtomicReference<HookedRegionSource>();

    @TempDir
    Path dir;

    @BeforeEach
    void jfrIsAvailable() {
        assumeTrue(PlatformDependent.isJfrEnabled(), "JFR is not available");
    }

    /** With nothing live, the close unmaps what was mapped: one Unmap per Map, of the same range. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theCloseUnmapsEveryRegionThatWasMapped(boolean mapped) throws Exception {
        assumeTrue(!mapped || directRegionsAreMapped(), "mmap regions are not linked in this execution");
        assumePooled(SEGMENT);
        try (JfrEvents jfr = new JfrEvents(dir, false)) {
            final AdaptiveByteBufAllocator alloc = jfr.allocator(closer, ticker, Geometry.DEFAULTS,
                    mapped ? mmapWhereLinked() : null);
            final Memory memory = mapped ? Memory.DIRECT_MAPPED : Memory.DIRECT_MALLOC;
            jfr.runOnThread(false, () -> releaseAll(wholeSegments(alloc, memory, 3)));
            alloc.close();
            alloc.close();
            assertEquals(0, alloc.usedDirectMemory());
            assertEquals(0, alloc.usedHeapMemory());
            jfr.stop();

            List<RecordedEvent> maps = jfr.events(PageStoreMapEvent.NAME);
            List<RecordedEvent> unmaps = jfr.events(PageStoreUnmapEvent.NAME);
            assertFalse(maps.isEmpty(), "nothing was mapped");
            assertEquals(0, failed(maps));
            assertEquals(0, failed(unmaps));
            assertEquals(ranges(maps), ranges(unmaps));
        }
    }

    /** A close with a buffer live unmaps nothing, and nothing later does. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theCloseUnmapsNothingWhileABufferIsLive(boolean mapped) throws Exception {
        // the allocator's cleanup must not unmap memory a live buffer still uses
        assumeTrue(!mapped || directRegionsAreMapped(), "mmap regions are not linked in this execution");
        try (JfrEvents jfr = new JfrEvents(dir, false)) {
            final AdaptiveByteBufAllocator alloc = jfr.allocator(closer, ticker, Geometry.DEFAULTS,
                    mapped ? mmapWhereLinked() : null);
            ByteBuf live = alloc.directBuffer(1024);
            alloc.close();
            live.release();
            alloc.close();
            jfr.stop();

            assertFalse(jfr.events(PageStoreMapEvent.NAME).isEmpty(), "nothing was mapped");
            assertEquals(0, jfr.events(PageStoreUnmapEvent.NAME).size());
        }
    }

    /** Each range of the events with how many events report it, so that a duplicate or a missing event shows. */
    private static Map<List<Long>, Integer> ranges(List<RecordedEvent> events) {
        Map<List<Long>, Integer> ranges = new HashMap<List<Long>, Integer>();
        for (RecordedEvent event : events) {
            List<Long> range = Arrays.asList(event.getLong("address"), event.getLong("length"),
                    (long) event.getInt("region"));
            ranges.merge(range, 1, Integer::sum);
        }
        return ranges;
    }

    private static int failed(List<RecordedEvent> events) {
        int failed = 0;
        for (RecordedEvent event : events) {
            failed += event.getBoolean("failed") ? 1 : 0;
        }
        return failed;
    }

    /** Purges are of free memory only, and the state event taken at the stop adds up to the used memory. */
    @Test
    void purgesAreOfFreeMemoryOnlyAndTheStateEventAddsUpToTheUsedMemory() throws Exception {
        assumeTrue(directRegionsAreMapped(), "mmap regions are not linked in this execution");
        try (JfrEvents jfr = new JfrEvents(dir, true)) {
            final AdaptiveByteBufAllocator alloc = jfr.allocator(closer, ticker, Geometry.DEFAULTS, mmapWhereLinked());
            final List<ByteBuf> segments = new ArrayList<ByteBuf>();
            final List<ByteBuf> live = new ArrayList<ByteBuf>();
            jfr.runOnThread(false, () -> {
                segments.addAll(wholeSegments(alloc, Memory.DIRECT_MAPPED, 6));
                live.add(segments.remove(0));
                live.add(alloc.directBuffer(1024));
                live.add(alloc.directBuffer(POOLED_BUFFER_SIZE));
            });
            releaseAll(segments);
            long before = alloc.usedDirectMemory();
            jfr.runOnThread(false, () -> useUntilQuiet(alloc, ticker, pooledBuffers(alloc, true)));
            long used = alloc.usedDirectMemory();
            try {
                jfr.stop();
                List<RecordedEvent> maps = jfr.events(PageStoreMapEvent.NAME);
                long purged = 0;
                for (RecordedEvent purge : jfr.events(PageStorePurgeEvent.NAME)) {
                    assertFalse(purge.getBoolean("failed"));
                    purged += purge.getLong("length");
                    boolean mapped = false;
                    for (RecordedEvent map : maps) {
                        mapped |= overlaps(purge.getLong("address"), purge.getLong("length"), map.getLong("address"),
                                map.getLong("length"));
                    }
                    assertTrue(mapped, "a purge is inside a mapped region");
                    for (ByteBuf buf : live) {
                        assertFalse(overlaps(purge.getLong("address"), purge.getLong("length"), buf.memoryAddress(),
                                slotLength(buf)), "a purge never covers a live buffer");
                    }
                }
                assertTrue(purged > 0, "nothing was purged");
                assertEquals(before - used, purged);

                long usedByEvents = 0;
                for (RecordedEvent map : maps) {
                    RecordedEvent state = null;
                    for (RecordedEvent candidate : jfr.events(PageStoreStateEvent.NAME)) {
                        if (candidate.getLong("base") == map.getLong("address")) {
                            state = candidate;
                        }
                    }
                    assertNotNull(state, "a state event of the region");
                    assertEquals(state.getLong("length"), state.getLong("outBytes")
                            + state.getLong("freeCommittedBytes") + state.getLong("purgedBytes")
                            + state.getLong("untouchedBytes"));
                    usedByEvents += state.getLong("outBytes") + state.getLong("freeCommittedBytes");
                    for (ByteBuf buf : live) {
                        if (overlaps(buf.memoryAddress(), 1, map.getLong("address"), map.getLong("length"))) {
                            assertTrue(inRanges(buf.memoryAddress(), state.getString("out")), "a buffer is claimed");
                        }
                    }
                }
                assertEquals(used, usedByEvents);
            } finally {
                releaseAll(live);
            }
        }
    }

    private static boolean inRanges(long address, String ranges) {
        for (String range : ranges.split(",")) {
            String[] bounds = range.split("-");
            if (address >= Long.parseUnsignedLong(bounds[0], 16) && address < Long.parseUnsignedLong(bounds[1], 16)) {
                return true;
            }
        }
        return false;
    }

    /** A region that cannot be mapped is reported failed, and the store goes on with regions of one segment. */
    @Test
    void aRegionThatCannotBeMappedIsReportedAndTheStoreFallsBack() throws Exception {
        assumeTrue(directRegionsAreMapped(), "mmap regions are not linked in this execution");
        assumePooled(SEGMENT);
        try (JfrEvents jfr = new JfrEvents(dir, false)) {
            final AdaptiveByteBufAllocator alloc = jfr.allocator(closer, ticker, Geometry.DEFAULTS, a -> {
                source.set(new HookedRegionSource(a));
                return source.get();
            });
            final List<ByteBuf> live = new ArrayList<ByteBuf>();
            jfr.runOnThread(false, () -> {
                source.get().failNextMap();
                live.addAll(wholeSegments(alloc, Memory.DIRECT_MAPPED, 3));
                for (int i = 0; i < live.size(); i++) {
                    live.get(i).setLong(0, i + 1).setLong(SEGMENT - 8, -i - 1);
                }
            });
            for (int i = 0; i < live.size(); i++) {
                assertEquals(i + 1, live.get(i).getLong(0));
                assertEquals(-i - 1, live.get(i).getLong(SEGMENT - 8));
            }
            releaseAll(live);
            jfr.stop();

            List<RecordedEvent> maps = jfr.events(PageStoreMapEvent.NAME);
            assertEquals(1, failed(maps));
            assertTrue(maps.size() > 1, "no region was mapped after the failure");
        }
    }

    /** A mapping that fails other than by mmap(2) refusing is reported failed and rethrown: no fallback. */
    @Test
    void anErrorWhileMappingIsReportedAndRethrownWithoutFallingBack() throws Exception {
        assumeTrue(directRegionsAreMapped(), "mmap regions are not linked in this execution");
        assumePooled(SEGMENT);
        try (JfrEvents jfr = new JfrEvents(dir, false)) {
            final AdaptiveByteBufAllocator alloc = jfr.allocator(closer, ticker, Geometry.DEFAULTS, a -> {
                source.set(new HookedRegionSource(a));
                return source.get();
            });
            final StackOverflowError error = new StackOverflowError("on purpose");
            final AtomicReference<Throwable> thrown = new AtomicReference<Throwable>();
            final List<ByteBuf> live = new ArrayList<ByteBuf>();
            jfr.runOnThread(false, () -> {
                source.get().failNextMap(error);
                try {
                    live.addAll(wholeSegments(alloc, Memory.DIRECT_MAPPED, 1));
                } catch (Throwable t) {
                    thrown.set(t);
                }
                live.addAll(wholeSegments(alloc, Memory.DIRECT_MAPPED, 1));
            });
            releaseAll(live);
            jfr.stop();

            assertSame(error, thrown.get());
            List<RecordedEvent> maps = jfr.events(PageStoreMapEvent.NAME);
            assertEquals(1, failed(maps));
            assertFalse(maps.get(maps.size() - 1).getBoolean("failed"), "no region was mapped after the failure");
        }
    }

    /**
     * A region whose unmap fails at the close does not keep the others mapped, and the failure is reported and
     * rethrown.
     */
    @Test
    void closingUnmapsEveryRegionWhenOneUnmapFails() throws Exception {
        assumeTrue(directRegionsAreMapped(), "mmap regions are not linked in this execution");
        assumePooled(Geometry.SMALL_REGIONS.direct.segmentSize);
        try (JfrEvents jfr = new JfrEvents(dir, false)) {
            final AdaptiveByteBufAllocator alloc = jfr.allocator(closer, ticker, Geometry.SMALL_REGIONS, a -> {
                source.set(new HookedRegionSource(a));
                return source.get();
            });
            final AtomicReference<Throwable> thrown = new AtomicReference<Throwable>();
            jfr.runOnThread(false, () -> releaseAll(wholeSegments(alloc, Memory.DIRECT_MAPPED, 4)));
            jfr.runOnThread(false, () -> {
                source.get().failNextUnmap();
                try {
                    alloc.close();
                } catch (Throwable t) {
                    thrown.set(t);
                }
            });
            jfr.stop();

            List<RecordedEvent> maps = jfr.events(PageStoreMapEvent.NAME);
            assertTrue(maps.size() > 1, "the failure needs a second region to skip");
            assertTrue(thrown.get() instanceof NativeCallException, String.valueOf(thrown.get()));
            List<RecordedEvent> unmaps = jfr.events(PageStoreUnmapEvent.NAME);
            assertEquals(0, failed(maps));
            assertEquals(1, failed(unmaps));
            assertEquals(ranges(maps), ranges(unmaps));
            assertEquals(0, alloc.usedDirectMemory());
        }
    }

    /** The chunk events add up to the used memory, after a heap died with a buffer out and was given back. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void chunkEventsAddUpToTheUsedMemory(boolean direct) throws Exception {
        assumeThreadLocalHeaps();
        final int segment = (direct ? Geometry.DEFAULTS.direct : Geometry.DEFAULTS.heap).segmentSize;
        try (JfrEvents jfr = new JfrEvents(dir, false)) {
            final AdaptiveByteBufAllocator alloc = jfr.allocator(closer, ticker, Geometry.DEFAULTS, null);
            final AtomicReference<ByteBuf> held = new AtomicReference<ByteBuf>();
            jfr.runOnThread(true, () -> held.set(direct ? alloc.directBuffer(1024) : alloc.heapBuffer(1024)));
            held.get().release();
            long released = direct ? alloc.usedDirectMemory() : alloc.usedHeapMemory();
            jfr.runOnThread(false, () -> useUntilQuiet(alloc, ticker,
                    () -> (direct ? alloc.directBuffer(segment + 1) : alloc.heapBuffer(segment + 1)).release()));
            jfr.stop();
            long used = direct ? alloc.usedDirectMemory() : alloc.usedHeapMemory();
            assertTrue(used < released, "the dead heap's memory was not given back");
            long balance = 0;
            for (RecordedEvent event : jfr.events(AllocateChunkEvent.NAME)) {
                balance += event.getInt("capacity");
            }
            for (RecordedEvent event : jfr.events(FreeChunkEvent.NAME)) {
                balance -= event.getInt("capacity");
            }
            assertEquals(used, balance);
        }
    }
}
