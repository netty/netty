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
import jdk.jfr.Name;
import jdk.jfr.Registered;

@Enabled(false)
@Registered(false)
@Category({"Netty", "Page Store"})
@Name(PageStoreReclaimEvent.NAME)
@Label("Page Store Reclaim")
@Description("A charge the direct memory limit refused: what the page store gave back, whatever the purge delay, "
        + "before the charge was tried again")
@SuppressWarnings("Since15")
final class PageStoreReclaimEvent extends Event {
    static final String NAME = "io.netty.pagestore.PageStoreReclaim";
    @DataAmount
    @Description("Bytes the reclaim tried to give back")
    public long length;
    @Description("Whether another thread was the purger: the pass ran next to it")
    public boolean alongside;

    private static final PageStoreReclaimEvent INSTANCE = new PageStoreReclaimEvent();

    static boolean isEventEnabled() {
        return INSTANCE.isEnabled();
    }

    static PageStoreReclaimEvent start() {
        PageStoreReclaimEvent event = new PageStoreReclaimEvent();
        event.begin();
        return event;
    }
}
