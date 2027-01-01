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

import io.netty.buffer.AbstractByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.util.internal.PlatformDependent;

import java.util.concurrent.atomic.AtomicReference;

/** A real {@link MmapRegionSource}: a test can make its next map, purge or unmap fail, and run code before a purge. */
final class HookedRegionSource extends MmapRegionSource {
    private final AtomicReference<Throwable> failNextMap = new AtomicReference<Throwable>();
    private final AtomicReference<Throwable> failNextPurge = new AtomicReference<Throwable>();
    private final AtomicReference<Throwable> failNextUnmap = new AtomicReference<Throwable>();
    private volatile Runnable onPurge;

    HookedRegionSource(ByteBufAllocator allocator) {
        super(allocator);
    }

    /** The next mapping fails with a {@link NativeCallException}, once. */
    void failNextMap() {
        failNextMap.set(new NativeCallException("mapping failed on purpose"));
    }

    /** Whether the mapping that {@link #failNextMap()} set up to fail has been made, and so has failed. */
    boolean mapFailed() {
        return failNextMap.get() == null;
    }

    /** The next mapping fails with {@code error}, once. */
    void failNextMap(Error error) {
        failNextMap.set(error);
    }

    /** The next purge call fails with a {@link NativeCallException}, once, before it is made. */
    void failNextPurge() {
        failNextPurge.set(new NativeCallException("purge failed on purpose"));
    }

    /** The next purge call fails with {@code error}, once, before it is made. */
    void failNextPurge(Error error) {
        failNextPurge.set(error);
    }

    /** The next unmap is done, then fails with a {@link NativeCallException}, once. */
    void failNextUnmap() {
        failNextUnmap.set(new NativeCallException("unmapping failed on purpose"));
    }

    /** The next unmap is done, then fails with {@code error}, once. */
    void failNextUnmap(Error error) {
        failNextUnmap.set(error);
    }

    /** {@code hook} runs inside every purge call before it is made. */
    void onPurge(Runnable hook) {
        onPurge = hook;
    }

    @Override
    AbstractByteBuf map(int size, int maxCapacity, boolean charged, boolean hugeRegion) {
        Throwable failure = failNextMap.getAndSet(null);
        if (failure != null) {
            PlatformDependent.throwException(failure);
        }
        return super.map(size, maxCapacity, charged, hugeRegion);
    }

    @Override
    void purge(long address, int length) {
        Runnable hook = onPurge;
        if (hook != null) {
            hook.run();
        }
        Throwable failure = failNextPurge.getAndSet(null);
        if (failure != null) {
            PlatformDependent.throwException(failure);
        }
        super.purge(address, length);
    }

    @Override
    void unmap(long address, int length) {
        super.unmap(address, length);
        Throwable failure = failNextUnmap.getAndSet(null);
        if (failure != null) {
            PlatformDependent.throwException(failure);
        }
    }
}
