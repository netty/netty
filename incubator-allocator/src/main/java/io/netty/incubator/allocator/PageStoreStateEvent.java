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

import jdk.jfr.Category;
import jdk.jfr.DataAmount;
import jdk.jfr.Description;
import jdk.jfr.Enabled;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.MemoryAddress;
import jdk.jfr.Name;
import jdk.jfr.Period;
import jdk.jfr.Registered;

/**
 * Periodic, one event per region: its bytes by slice state, and the address ranges of the slices claimed, free with
 * memory behind them, and purged. Read racily: a slice that changes meanwhile may be reported in either state.
 */
@Enabled(false)
@Registered(false)
@Category({"Netty", "Page Store"})
@Period("1 s")
@Name(PageStoreStateEvent.NAME)
@Label("Page Store State")
@Description("Periodic map of a page store's memory: region slices by state")
@SuppressWarnings("Since15")
final class PageStoreStateEvent extends Event {
    static final String NAME = "io.netty.pagestore.PageStoreState";
    @Description("Identity of the page store (its allocator's)")
    private int store;
    @Description("Index of the region")
    private int region;
    @Description("Start of the region")
    @MemoryAddress
    private long base;
    @DataAmount
    @Description("Length of the region")
    private long length;
    @DataAmount
    @Description("Bytes of slices claimed by chunks or buffers")
    private long outBytes;
    @DataAmount
    @Description("Bytes of free slices with memory behind them")
    private long freeCommittedBytes;
    @DataAmount
    @Description("Bytes of free slices purged since they were last used")
    private long purgedBytes;
    @DataAmount
    @Description("Bytes of slices never used")
    private long untouchedBytes;
    @Description("Address ranges of the slices claimed, as start-end in hex, comma separated")
    private String out;
    @Description("Address ranges of the free slices with memory behind them")
    private String freeCommitted;
    @Description("Address ranges of the purged free slices")
    private String purged;

    private static final PageStoreStateEvent INSTANCE = new PageStoreStateEvent();

    static boolean isEventEnabled() {
        return INSTANCE.isEnabled();
    }

    static void emit(PageStore store) {
        int id = System.identityHashCode(store.allocator);
        long sliceSize = store.config.sliceSize;
        int perSegment = store.config.slicesPerSegment();
        for (Region region : store.regions) {
            if (region.released) {
                continue;
            }
            int units = region.segmentCount * perSegment;
            PageStoreStateEvent event = new PageStoreStateEvent();
            event.store = id;
            event.region = region.index;
            event.base = Roots.address(region.buffer);
            event.length = region.segmentCount * (long) store.config.segmentSize;
            // a heap region has no address: byte counts only, the range strings stay empty
            boolean addressed = event.base != 0;
            StringBuilder out = new StringBuilder();
            StringBuilder committed = new StringBuilder();
            StringBuilder purged = new StringBuilder();
            int runStart = 0;
            int runState = -1;
            for (int slice = 0; slice <= units; slice++) {
                int state = slice == units ? -1 : sliceState(region, slice, perSegment);
                if (state != runState) {
                    if (runState >= 0) {
                        long bytes = (slice - runStart) * sliceSize;
                        long start = event.base + runStart * sliceSize;
                        switch (runState) {
                            case Segment.SLICE_OUT:
                                event.outBytes += bytes;
                                if (addressed) {
                                    range(out, start, bytes);
                                }
                                break;
                            case Segment.SLICE_COMMITTED:
                                event.freeCommittedBytes += bytes;
                                if (addressed) {
                                    range(committed, start, bytes);
                                }
                                break;
                            case Segment.SLICE_PURGED:
                                event.purgedBytes += bytes;
                                if (addressed) {
                                    range(purged, start, bytes);
                                }
                                break;
                            default:
                                event.untouchedBytes += bytes;
                        }
                    }
                    runStart = slice;
                    runState = state;
                }
            }
            event.out = out.toString();
            event.freeCommitted = committed.toString();
            event.purged = purged.toString();
            event.commit();
        }
    }

    private static int sliceState(Region region, int slice, int perSegment) {
        return region.segments[slice / perSegment].sliceState(slice % perSegment);
    }

    private static void range(StringBuilder ranges, long start, long bytes) {
        if (ranges.length() != 0) {
            ranges.append(',');
        }
        ranges.append(Long.toHexString(start)).append('-').append(Long.toHexString(start + bytes));
    }
}
