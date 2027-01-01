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
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.nio.ByteBuffer;

import static java.lang.invoke.MethodType.methodType;

/**
 * {@code mmap}, {@code munmap} and {@code madvise} through the FFM API: Java 23+, Linux x86_64 or aarch64 (the
 * constants are those of both), native access enabled, never in a native image. The FFM and {@link MethodHandle}
 * code lives in {@link Linked}, loaded only where the FFM API exists, so this class loads everywhere.
 */
final class LinuxMmapLinker {
    private static final InternalLogger logger;
    private static final Throwable UNAVAILABILITY_CAUSE;
    /**
     * Of x86_64, and of aarch64 with 4 KiB pages. With larger pages huge pages are larger: runs can share one, and
     * purged memory could come back uncounted (not tested).
     */
    private static final long HUGE_PAGE_BYTES = 2 << 20;

    static {
        Throwable error;
        if (System.getProperty("org.graalvm.nativeimage.imagecode") != null) {
            logger = null;
            error = new UnsupportedOperationException("mmap(2) is not linked in a native image");
        } else {
            logger = InternalLoggerFactory.getInstance(LinuxMmapLinker.class);
            String os = PlatformDependent.normalizedOs();
            String arch = PlatformDependent.normalizedArch();
            if (PlatformDependent.javaVersion() < 23) {
                error = new UnsupportedOperationException("java.lang.foreign.SymbolLookup.findOrThrow needs Java 23+,"
                        + " this is Java " + PlatformDependent.javaVersion());
            } else if (!"linux".equals(os) || !("x86_64".equals(arch) || "aarch_64".equals(arch))) {
                error = new UnsupportedOperationException("Linux x86_64 or aarch64 only, not " + os + ' ' + arch);
            } else {
                try {
                    error = Linked.UNAVAILABILITY_CAUSE;
                    if (error == null) {
                        tryCalls();
                    }
                } catch (Throwable t) {
                    error = t;
                }
            }
        }
        UNAVAILABILITY_CAUSE = error;
        if (logger != null) {
            if (error == null) {
                logger.debug("mmap(2) regions: available");
            } else {
                logger.debug("mmap(2) regions: unavailable, regions are one segment each from malloc: {}",
                        error.toString(), error);
            }
        }
    }

    private LinuxMmapLinker() {
    }

    /** Throws if a call fails: a container can forbid them, and the kernel refuses MADV_DONTNEED on locked memory. */
    private static void tryCalls() {
        int size = PageStoreConfig.SLICE_SIZE_BYTES;
        long address = mmap(size);
        try {
            ByteBuffer memory = wrap(address, size);
            memory.put(0, (byte) 1);
            madviseDontNeed(address, size);
            if (memory.get(0) != 0) {
                throw new UnsupportedOperationException("madvise(MADV_DONTNEED) did not give memory back");
            }
        } finally {
            munmap(address, size);
        }
    }

    static boolean isAvailable() {
        return UNAVAILABILITY_CAUSE == null;
    }

    /** {@code null} when {@link #isAvailable()}. */
    static Throwable unavailabilityCause() {
        return UNAVAILABILITY_CAUSE;
    }

    static long mmap(long length) {
        long address = Linked.mmap(length);
        if (address == Linked.MAP_FAILED) {
            throw new NativeCallException("mmap(2) failed to map " + length + " bytes");
        }
        return address;
    }

    /**
     * {@link #mmap} from a multiple of {@link #HUGE_PAGE_BYTES}: maps that much more and unmaps both ends. Results
     * ignored: a refused end stays mapped, never touched; logging would run foreign code under the store's lock.
     */
    static long mmapAligned(long length) {
        long mapped = mmap(length + HUGE_PAGE_BYTES);
        long address = mapped + HUGE_PAGE_BYTES - 1 & -HUGE_PAGE_BYTES;
        if (address != mapped) {
            Linked.munmap(mapped, address - mapped);
        }
        Linked.munmap(address + length, mapped + HUGE_PAGE_BYTES - address);
        return address;
    }

    static void munmap(long address, long length) {
        if (Linked.munmap(address, length) != 0) {
            throw new NativeCallException("munmap(2) failed for " + length + " bytes at 0x"
                    + Long.toHexString(address));
        }
    }

    static void madviseDontNeed(long address, long length) {
        if (Linked.madvise(address, length, Linked.MADV_DONTNEED) != 0) {
            throw new NativeCallException("madvise(MADV_DONTNEED) failed for " + length + " bytes at 0x"
                    + Long.toHexString(address));
        }
    }

    static void madviseNoHugePage(long address, long length) {
        // Result ignored: a kernel without huge pages rejects the call, and throwing would make the store give up mmap.
        Linked.madvise(address, length, Linked.MADV_NOHUGEPAGE);
    }

    static void madviseHugePage(long address, long length) {
        // Result ignored: a kernel without huge pages rejects the call, and the memory works all the same.
        Linked.madvise(address, length, Linked.MADV_HUGEPAGE);
    }

    static ByteBuffer wrap(long address, int size) {
        return Linked.wrap(address, size);
    }

    private static final class Linked {
        private static final int PROT_READ = 0x1;
        private static final int PROT_WRITE = 0x2;
        private static final int MAP_PRIVATE = 0x02;
        private static final int MAP_ANONYMOUS = 0x20;
        private static final int MAP_NORESERVE = 0x4000;
        static final int MADV_DONTNEED = 4;
        static final int MADV_HUGEPAGE = 14;
        static final int MADV_NOHUGEPAGE = 15;
        static final long MAP_FAILED = -1L;

        private static final MethodHandle MMAP;
        private static final MethodHandle MUNMAP;
        private static final MethodHandle MADVISE;
        static final Throwable UNAVAILABILITY_CAUSE;

        static {
            MethodHandle mmap = null;
            MethodHandle munmap = null;
            MethodHandle madvise = null;
            Throwable error = null;
            try {
                // Class.getModule() is not part of the Java 8 API we compile against, so we look it up.
                MethodHandle getModule = MethodHandles.lookup().findVirtual(
                        Class.class, "getModule", methodType(Module.class));
                Module module = (Module) getModule.invokeExact(LinuxMmapLinker.class);
                if (!module.isNativeAccessEnabled()) {
                    throw new UnsupportedOperationException("Native access (restricted methods) is not enabled for "
                            + "the io.netty.incubator.allocator module: pass --enable-native-access=ALL-UNNAMED on the "
                            + "class path, --enable-native-access=io.netty.incubator.allocator on the module path.");
                }
                if (ValueLayout.ADDRESS.byteSize() != Long.BYTES) {
                    throw new UnsupportedOperationException("64-bit platforms only");
                }
                Linker linker = Linker.nativeLinker();
                SymbolLookup symbols = linker.defaultLookup();
                mmap = linker.downcallHandle(symbols.findOrThrow("mmap"), FunctionDescriptor.of(
                        ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
                munmap = linker.downcallHandle(symbols.findOrThrow("munmap"), FunctionDescriptor.of(
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
                madvise = linker.downcallHandle(symbols.findOrThrow("madvise"), FunctionDescriptor.of(
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));
            } catch (Throwable t) {
                error = t;
            }
            MMAP = mmap;
            MUNMAP = munmap;
            MADVISE = madvise;
            UNAVAILABILITY_CAUSE = error;
        }

        static ByteBuffer wrap(long address, int size) {
            return MemorySegment.ofAddress(address).reinterpret(size).asByteBuffer();
        }

        static long mmap(long length) {
            try {
                return (long) MMAP.invokeExact(0L, length, PROT_READ | PROT_WRITE,
                        MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0L);
            } catch (Throwable t) {
                throw new Error(t); // Should not happen.
            }
        }

        static int munmap(long address, long length) {
            try {
                return (int) MUNMAP.invokeExact(address, length);
            } catch (Throwable t) {
                throw new Error(t); // Should not happen.
            }
        }

        static int madvise(long address, long length, int advice) {
            try {
                return (int) MADVISE.invokeExact(address, length, advice);
            } catch (Throwable t) {
                throw new Error(t); // Should not happen.
            }
        }
    }
}
