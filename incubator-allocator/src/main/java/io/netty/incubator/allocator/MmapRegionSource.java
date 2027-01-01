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
import io.netty.util.internal.CleanableDirectBuffer;
import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.SystemPropertyUtil;
import io.netty.util.internal.logging.InternalLogLevel;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Mapped memory of a direct {@link PageStore}, one anonymous {@code mmap(2)} for each region and for each buffer too
 * large for one; a region is purged in parts with {@code madvise(MADV_DONTNEED)} (a purged range reads zero). Its
 * instances have no mutable state: any threads map, unmap and purge at once, each the memory it holds. A region is not
 * charged to the direct memory counter, the store charges the slices it commits; a buffer's own mapping is charged.
 */
class MmapRegionSource {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(MmapRegionSource.class);
    private static final AtomicBoolean KERNEL_CHECKED = new AtomicBoolean();

    private final ByteBufAllocator allocator;

    MmapRegionSource(ByteBufAllocator allocator) {
        this.allocator = allocator;
    }

    /**
     * Once per JVM, a warning only if the user set the property: before Linux 6.17 {@code MADV_DONTNEED} read-locks
     * the whole {@code mmap_lock}.
     */
    static void warnIfKernelPredates617() {
        if (!KERNEL_CHECKED.compareAndSet(false, true)) {
            return;
        }
        String release = SystemPropertyUtil.get("os.version");
        if (release == null) {
            logger.debug("Kernel version unknown");
            return;
        }
        String[] parts = release.split("[^0-9]+", 3);
        if (parts.length < 2) {
            logger.debug("Cannot parse kernel version '{}'", release);
            return;
        }
        try {
            int major = Integer.parseInt(parts[0]);
            int minor = Integer.parseInt(parts[1]);
            if (major < 6 || major == 6 && minor < 17) {
                InternalLogLevel level = SystemPropertyUtil.contains("io.netty.allocator.pagestore.mmap")
                        ? InternalLogLevel.WARN : InternalLogLevel.DEBUG;
                logger.log(level, "Linux kernel {} predates 6.17: madvise(MADV_DONTNEED) on page-store mmap regions "
                        + "(io.netty.allocator.pagestore.mmap) holds the process-wide mmap_lock, so other "
                        + "threads' mmap/munmap wait while it runs. Use Linux 6.17 or later, or a distribution "
                        + "kernel with that change backported, else set the property to false.", release);
            }
        } catch (NumberFormatException e) {
            logger.debug("Cannot parse kernel version '{}'", release);
        }
    }

    AbstractByteBuf allocateRegion(int size, boolean huge) {
        return map(size, size, false, huge);
    }

    /** For one buffer: charged whole to the direct memory counter until it is unmapped, and never purged in parts. */
    AbstractByteBuf allocateOwn(int size, int maxCapacity) {
        PlatformDependent.incrementMemoryCounter(size);
        try {
            return map(size, maxCapacity, true, false);
        } catch (Throwable t) {
            PlatformDependent.decrementMemoryCounter(size);
            throw t;
        }
    }

    /**
     * Maps {@code size} bytes without touching them. Releasing the returned {@link Roots} direct root unmaps them and,
     * if {@code charged}, takes them off the direct memory counter; else they are a region.
     */
    AbstractByteBuf map(int size, int maxCapacity, boolean charged, boolean hugeRegion) {
        long address = hugeRegion ? LinuxMmapLinker.mmapAligned(size) : LinuxMmapLinker.mmap(size);
        try {
            if (charged || hugeRegion) {
                // With 4 KiB pages none refills a purged range: an own mapping is only unmapped, a huge region purges
                // whole 2 MiB blocks. Filling gets cheaper.
                LinuxMmapLinker.madviseHugePage(address, size);
            } else {
                // With huge pages the kernel can fill purged slices again; the store counts them as empty and purges
                // them only after it has used them again.
                LinuxMmapLinker.madviseNoHugePage(address, size);
            }
            Mapping mapping = new Mapping(LinuxMmapLinker.wrap(address, size), address, charged);
            return Roots.direct(allocator, mapping, maxCapacity);
        } catch (Throwable t) {
            try {
                LinuxMmapLinker.munmap(address, size);
            } catch (NativeCallException e) {
                t.addSuppressed(new IllegalStateException(size + " bytes at 0x" + Long.toHexString(address)
                        + " stay mapped, leaked", e));
            }
            throw t;
        }
    }

    /**
     * Whole pages only: the kernel rejects an unaligned start, and rounds a partial last page up, which would discard
     * the next page's data.
     */
    void purge(long address, int length) {
        LinuxMmapLinker.madviseDontNeed(address, length);
    }

    void unmap(long address, int length) {
        LinuxMmapLinker.munmap(address, length);
    }

    private final class Mapping implements CleanableDirectBuffer {
        private final ByteBuffer buffer;
        private final long address;
        private final boolean charged;

        Mapping(ByteBuffer buffer, long address, boolean charged) {
            this.buffer = buffer;
            this.address = address;
            this.charged = charged;
        }

        @Override
        public ByteBuffer buffer() {
            return buffer;
        }

        @Override
        public void clean() {
            try {
                unmap(address, buffer.capacity());
            } finally {
                if (charged) {
                    PlatformDependent.decrementMemoryCounter(buffer.capacity());
                }
            }
        }

        @Override
        public boolean hasMemoryAddress() {
            return true;
        }

        @Override
        public long memoryAddress() {
            return address;
        }
    }
}
