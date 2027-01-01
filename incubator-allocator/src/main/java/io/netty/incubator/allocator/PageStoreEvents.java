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

import io.netty.util.internal.PlatformDependent;

/** Begins and ends the page store's events; a {@code begin} returns {@code null} when its event is disabled. */
final class PageStoreEvents {
    private PageStoreEvents() {
    }

    static AbstractPageStoreEvent beginMap() {
        return PlatformDependent.isJfrEnabled() && PageStoreMapEvent.isEventEnabled() ? PageStoreMapEvent.start()
                : null;
    }

    static AbstractPageStoreEvent beginPurge() {
        return PlatformDependent.isJfrEnabled() && PageStorePurgeEvent.isEventEnabled() ? PageStorePurgeEvent.start()
                : null;
    }

    static AbstractPageStoreEvent beginUnmap() {
        return PlatformDependent.isJfrEnabled() && PageStoreUnmapEvent.isEventEnabled() ? PageStoreUnmapEvent.start()
                : null;
    }

    static PageStoreReclaimEvent beginReclaim() {
        return PlatformDependent.isJfrEnabled() && PageStoreReclaimEvent.isEventEnabled()
                ? PageStoreReclaimEvent.start() : null;
    }

    static void endReclaim(PageStoreReclaimEvent event, long bytes, boolean alongside) {
        if (event == null) {
            return;
        }
        event.end();
        if (event.shouldCommit()) {
            event.length = bytes;
            event.alongside = alongside;
            event.commit();
        }
    }

    static void end(AbstractPageStoreEvent event, long address, long length, int region, Throwable failure) {
        if (event == null) {
            return;
        }
        event.end();
        if (event.shouldCommit()) {
            event.address = address;
            event.length = length;
            event.region = region;
            event.failed = failure != null;
            event.commit();
        }
    }
}
