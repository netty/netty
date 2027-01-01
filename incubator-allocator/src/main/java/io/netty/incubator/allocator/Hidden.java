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

import io.netty.util.internal.UnstableApi;
import reactor.blockhound.BlockHound;
import reactor.blockhound.integration.BlockHoundIntegration;

/** Classes that must be public but are not API. */
class Hidden {

    /** BlockHound integration; public only for the ServiceLoader, not API. */
    @UnstableApi
    public static final class PageStoreBlockHoundIntegration implements BlockHoundIntegration {

        @Override
        public void applyTo(BlockHound.Builder builder) {
            // the store lock is taken only to add, release or close a region, and any thread can contend it
            builder.allowBlockingCallsInside(
                    "io.netty.incubator.allocator.PageStore",
                    "addRegion"
            );

            builder.allowBlockingCallsInside(
                    "io.netty.incubator.allocator.PageStore",
                    "close"
            );

            builder.allowBlockingCallsInside(
                    "io.netty.incubator.allocator.PageStore",
                    "releaseIdleRegion"
            );

            // a reclaim waits for another thread that is at the chunks of closed heaps
            builder.allowBlockingCallsInside(
                    "io.netty.incubator.allocator.AdaptivePoolingAllocator",
                    "drainAbandonedChunks"
            );

            // thread-local heap: made on the thread's first allocation, dropped when it ends
            builder.allowBlockingCallsInside(
                    "io.netty.incubator.allocator.AdaptivePoolingAllocator$1",
                    "initialValue"
            );

            builder.allowBlockingCallsInside(
                    "io.netty.incubator.allocator.AdaptivePoolingAllocator$1",
                    "onRemoval"
            );

            // closing a striped heap takes its write lock
            builder.allowBlockingCallsInside(
                    "io.netty.incubator.allocator.Heap",
                    "close"
            );
        }

        @Override
        public int compareTo(BlockHoundIntegration o) {
            return 0;
        }
    }
}
