/*
 * Copyright 2024 The Netty Project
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
package io.netty.buffer;

import io.netty.util.NettyRuntime;
import io.netty.util.concurrent.FastThreadLocalThread;
import io.netty.util.internal.PlatformDependent;
import io.netty.util.test.DisabledForSlowLeakDetection;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Array;
import java.nio.channels.FileChannel;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import io.netty.buffer.AbstractByteBufTest.TestGatheringByteChannel;

public class AdaptiveByteBufAllocatorTest extends AbstractByteBufAllocatorTest<AdaptiveByteBufAllocator> {
    @Override
    protected AdaptiveByteBufAllocator newAllocator(boolean preferDirect) {
        return new AdaptiveByteBufAllocator(preferDirect);
    }

    @Override
    protected AdaptiveByteBufAllocator newUnpooledAllocator() {
        return newAllocator(false);
    }

    @Override
    protected long expectedUsedMemory(AdaptiveByteBufAllocator allocator, int capacity) {
        return 128 * 1024; // Min chunk size
    }

    @Override
    protected long expectedUsedMemoryAfterRelease(AdaptiveByteBufAllocator allocator, int capacity) {
        return 128 * 1024; // Min chunk size
    }

    @Override
    @Test
    public void testUnsafeHeapBufferAndUnsafeDirectBuffer() {
        AdaptiveByteBufAllocator allocator = newUnpooledAllocator();
        ByteBuf directBuffer = allocator.directBuffer();
        assertInstanceOf(directBuffer, AdaptivePoolingAllocator.AdaptiveByteBuf.class);
        assertTrue(directBuffer.isDirect());
        directBuffer.release();

        ByteBuf heapBuffer = allocator.heapBuffer();
        assertInstanceOf(heapBuffer, AdaptivePoolingAllocator.AdaptiveByteBuf.class);
        assertFalse(heapBuffer.isDirect());
        heapBuffer.release();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void copyFromDirectSliceChecksBothSegmentsAndPreservesIndices(boolean setBytes) {
        AdaptiveByteBufAllocator allocator = newAllocator(true);
        ByteBuf source = allocator.directBuffer(16, 16);
        ByteBuf target = allocator.directBuffer(16, 16);
        try {
            source.writeZero(16).setLong(6, 0x0102030405060708L);
            ByteBuf slice = unwrapToAbstractByteBuf(source).slice(3, 13).slice(2, 10).setIndex(2, 9);
            ByteBuf dst = unwrapToAbstractByteBuf(target).writeZero(16).setIndex(1, 3);

            if (setBytes) {
                assertThat(dst.setBytes(7, slice, 1, 8)).isSameAs(dst);
                assertThrows(IndexOutOfBoundsException.class, () -> dst.setBytes(0, slice, 3, 8));
                assertThrows(IndexOutOfBoundsException.class, () -> dst.setBytes(9, slice, 1, 8));
            } else {
                assertThat(slice.getBytes(1, dst, 7, 8)).isSameAs(slice);
                assertThrows(IndexOutOfBoundsException.class, () -> slice.getBytes(3, dst, 0, 8));
                assertThrows(IndexOutOfBoundsException.class, () -> source.getBytes(9, dst, 0, 8));
                assertThrows(IndexOutOfBoundsException.class, () -> slice.getBytes(1, dst, 9, 8));
            }
            assertThat(dst.getLong(7)).isEqualTo(0x0102030405060708L);
            assertThat(dst.getByte(6)).isZero();
            assertThat(dst.getByte(15)).isZero();
            assertThat(slice.readerIndex()).isEqualTo(2);
            assertThat(slice.writerIndex()).isEqualTo(9);
            assertThat(dst.readerIndex()).isEqualTo(1);
            assertThat(dst.writerIndex()).isEqualTo(3);
        } finally {
            source.release();
            target.release();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void setBytesFromSliceChecksCurrentParentCapacity(boolean direct) {
        assumeTrue(!PlatformDependent.hasUnsafe() && PlatformDependent.javaVersion() >= 16);
        AdaptiveByteBufAllocator allocator = newAllocator(true);
        ByteBuf source = direct ? allocator.directBuffer(16, 16) : allocator.heapBuffer(16, 16);
        ByteBuf target = direct ? allocator.heapBuffer(8, 8) : allocator.directBuffer(8, 8);
        try {
            source.writeZero(16).setLong(8, 0x0102030405060708L);
            ByteBuf slice = unwrapToAbstractByteBuf(source).slice(8, 8);
            target.setBytes(0, slice, 0, 8);
            assertThat(target.getLong(0)).isEqualTo(0x0102030405060708L);

            source.capacity(12);
            target.setZero(0, 8);
            assertThrows(IndexOutOfBoundsException.class, () -> target.setBytes(0, slice, 0, 8));
            assertThat(target.getLong(0)).isZero();
            target.setBytes(0, slice, 0, 4);
            assertThat(target.getInt(0)).isEqualTo(0x01020304);
        } finally {
            source.release();
            target.release();
        }
    }

    @Test
    void getBytesBetweenOverlappingRangesOfDirectBuffer() {
        ByteBuf buffer = newAllocator(true).directBuffer(16, 16);
        try {
            ByteBuf buf = unwrapToAbstractByteBuf(buffer);
            buf.writeLong(0x0102030405060708L);
            buf.getBytes(0, buf, 3, 8);
            assertThat(buf.getLong(3)).isEqualTo(0x0102030405060708L);
            buf.getBytes(3, buf, 0, 8);
            assertThat(buf.getLong(0)).isEqualTo(0x0102030405060708L);
        } finally {
            buffer.release();
        }
    }

    @Test
    public void testDirectBufferMemoryAddressFollowsItsSegment() {
        AdaptiveByteBufAllocator allocator = newAllocator(true);
        // A direct buffer's address is the chunk's address plus the buffer's offset in the chunk. The second buffer
        // is likely at an offset above zero.
        ByteBuf first = allocator.directBuffer(16, 1 << 20);
        ByteBuf second = allocator.directBuffer(16, 1 << 20);
        AbstractByteBuf unwrappedSecond = unwrapToAbstractByteBuf(second);
        try {
            assumeTrue(first.hasMemoryAddress());
            assumeTrue(PlatformDependent.hasDirectByteBufferAddress(first.nioBuffer(0, first.capacity())));
            assertMemoryAddressMatchesTheNioBuffer(first);
            assertMemoryAddressMatchesTheNioBuffer(second);
            // growing beyond its segment moves the buffer to another segment, with another address
            second.ensureWritable(128 * 1024);
            assertMemoryAddressMatchesTheNioBuffer(second);
        } finally {
            first.release();
            second.release();
        }
        // a released buffer has no address
        assertEquals(0L, unwrappedSecond._memoryAddress());
    }

    // The NIO buffer's address is computed from the chunk's buffer separately from memoryAddress(), and comparing the
    // addresses avoids reading memory through a wrong one.
    private static void assertMemoryAddressMatchesTheNioBuffer(ByteBuf buf) {
        assertEquals(PlatformDependent.directBufferAddress(buf.nioBuffer(0, buf.capacity())), buf.memoryAddress());
    }

    // with leak detection, the allocator wraps the AdaptiveByteBuf
    private static AbstractByteBuf unwrapToAbstractByteBuf(ByteBuf buf) {
        ByteBuf unwrapped = buf;
        while (!(unwrapped instanceof AbstractByteBuf)) {
            unwrapped = unwrapped.unwrap();
        }
        return (AbstractByteBuf) unwrapped;
    }

    @Override
    @Test
    public void testUsedDirectMemory() {
        AdaptiveByteBufAllocator allocator =  newAllocator(true);
        ByteBufAllocatorMetric metric = allocator.metric();
        assertEquals(0, metric.usedDirectMemory());
        ByteBuf buffer = allocator.directBuffer(1024, 4096);
        int capacity = buffer.capacity();
        assertEquals(expectedUsedMemory(allocator, capacity), metric.usedDirectMemory());

        // Double the size of the buffer
        buffer.capacity(capacity << 1);
        capacity = buffer.capacity();
        // This is a new size class, and a new magazine with a new chunk
        assertEquals(2 * expectedUsedMemory(allocator, capacity), metric.usedDirectMemory(), buffer.toString());

        buffer.release();
        // Memory is still held by the magazines
        assertEquals(2 * expectedUsedMemory(allocator, capacity), metric.usedDirectMemory());
    }

    @Override
    @Test
    public void testUsedHeapMemory() {
        AdaptiveByteBufAllocator allocator =  newAllocator(true);
        ByteBufAllocatorMetric metric = allocator.metric();
        assertEquals(0, metric.usedHeapMemory());
        ByteBuf buffer = allocator.heapBuffer(1024, 4096);
        int capacity = buffer.capacity();
        assertEquals(expectedUsedMemory(allocator, capacity), metric.usedHeapMemory());

        // Double the size of the buffer
        buffer.capacity(capacity << 1);
        capacity = buffer.capacity();
        // This is a new size class, and a new magazine with a new chunk
        assertEquals(2 * expectedUsedMemory(allocator, capacity), metric.usedHeapMemory(), buffer.toString());

        buffer.release();
        // Memory is still held by the magazines
        assertEquals(2 * expectedUsedMemory(allocator, capacity), metric.usedHeapMemory());
    }

    @Test
    void adaptiveChunkMustDeallocateOrReuseWthBufferRelease() throws Exception {
        AdaptiveByteBufAllocator allocator = newAllocator(false);
        Deque<ByteBuf> bufs = new ArrayDeque<>();
        assertEquals(0, allocator.usedHeapMemory());
        assertEquals(0, allocator.usedHeapMemory());
        bufs.add(allocator.heapBuffer(256));
        long usedHeapMemory = allocator.usedHeapMemory();
        int buffersPerChunk = Math.toIntExact(usedHeapMemory / 256);
        for (int i = 0; i < buffersPerChunk; i++) {
            bufs.add(allocator.heapBuffer(256));
        }
        assertEquals(2 * usedHeapMemory, allocator.usedHeapMemory());
        bufs.pop().release();
        assertEquals(2 * usedHeapMemory, allocator.usedHeapMemory());
        while (!bufs.isEmpty()) {
            bufs.pop().release();
        }
        assertEquals(2 * usedHeapMemory, allocator.usedHeapMemory());
        for (int i = 0; i < 2 * buffersPerChunk; i++) {
            bufs.add(allocator.heapBuffer(256));
        }
        assertEquals(2 * usedHeapMemory, allocator.usedHeapMemory());
        while (!bufs.isEmpty()) {
            bufs.pop().release();
        }
    }

    @Test
    public void getBytesBoundaryCheckWithFileChannel() {
        AdaptiveByteBufAllocator allocator = newAllocator(false);
        final ByteBuf buf = allocator.directBuffer(7);
        try {
            assertThrows(IndexOutOfBoundsException.class, new Executable() {
                @Override
                public void execute() throws IOException {
                    // capacity 7，4+8=12 <= maxFastCapacity 32
                    buf.getBytes(4, (FileChannel) null, 0L, 8);
                }
            });
        } finally {
            buf.release();
        }
    }

    @Test
    public void testGetBytesBoundaryCheckWithGatheringByteChannel() throws Exception {
        AdaptiveByteBufAllocator allocator = newAllocator(false);
        TestGatheringByteChannel channel = new TestGatheringByteChannel();
        final ByteBuf buf = allocator.directBuffer(7);
        try {
            assertThrows(IndexOutOfBoundsException.class, new Executable() {
                @Override
                public void execute() throws IOException {
                    // capacity 7，4+8=12 <= maxFastCapacity 32
                    buf.getBytes(4, channel, 8);
                }
            });
        } finally {
            channel.close();
            buf.release();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void sliceOrDuplicateUnwrapLetNotEscapeRootParent(boolean slice) {
        AdaptiveByteBufAllocator allocator = newAllocator(false);
        ByteBuf buffer = allocator.buffer(8);
        assertInstanceOf(buffer, AdaptivePoolingAllocator.AdaptiveByteBuf.class);
        // Unwrap if this is wrapped by a leak aware buffer.
        if (buffer instanceof SimpleLeakAwareByteBuf) {
            assertNull(buffer.unwrap().unwrap());
        } else {
            assertNull(buffer.unwrap());
        }

        ByteBuf derived = slice ? buffer.slice(0, 4) : buffer.duplicate();
        // When we unwrap the derived buffer we should get our original buffer of type AdaptiveByteBuf back.
        ByteBuf unwrapped = derived instanceof SimpleLeakAwareByteBuf ?
                derived.unwrap().unwrap() : derived.unwrap();
        assertInstanceOf(unwrapped, AdaptivePoolingAllocator.AdaptiveByteBuf.class);
        assertSameBuffer(buffer instanceof SimpleLeakAwareByteBuf ? buffer.unwrap() : buffer, unwrapped);

        ByteBuf retainedDerived = slice ? buffer.retainedSlice(0, 4) : buffer.retainedDuplicate();
        // When we unwrap the derived buffer we should get our original buffer of type AdaptiveByteBuf back.
        ByteBuf unwrappedRetained = retainedDerived instanceof SimpleLeakAwareByteBuf ?
                retainedDerived.unwrap().unwrap() :  retainedDerived.unwrap();
        assertInstanceOf(unwrappedRetained, AdaptivePoolingAllocator.AdaptiveByteBuf.class);
        assertSameBuffer(buffer instanceof SimpleLeakAwareByteBuf ? buffer.unwrap() : buffer, unwrappedRetained);
        retainedDerived.release();

        assertTrue(buffer.release());
    }

    @Test
    public void testAllocateWithoutLock() throws InterruptedException {
        final AdaptiveByteBufAllocator alloc = new AdaptiveByteBufAllocator();
        // Make `threadCount` bigger than `AdaptivePoolingAllocator.MAX_STRIPES`, to let thread collision easily happen.
        int threadCount = NettyRuntime.availableProcessors() * 4;
        final CountDownLatch countDownLatch = new CountDownLatch(threadCount);
        final AtomicReference<Throwable> throwableAtomicReference = new AtomicReference<Throwable>();
        for (int i = 0; i < threadCount; i++) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    for (int j = 0; j < 1024; j++) {
                        try {
                            ByteBuf buffer = null;
                            try {
                                buffer = alloc.heapBuffer(128);
                                buffer.ensureWritable(ThreadLocalRandom.current().nextInt(512, 32769));
                            } finally {
                                if (buffer != null) {
                                    buffer.release();
                                }
                            }
                        } catch (Throwable t) {
                            throwableAtomicReference.set(t);
                        }
                    }
                    countDownLatch.countDown();
                }
            }).start();
        }
        countDownLatch.await();
        Throwable throwable = throwableAtomicReference.get();
        if (throwable != null) {
            fail("Expected no exception, but got", throwable);
        }
    }

    @DisabledForSlowLeakDetection
    @RepeatedTest(100)
    void buddyAllocationConsistency(RepetitionInfo info) {
        SplittableRandom rng = new SplittableRandom(info.getCurrentRepetition());
        AdaptiveByteBufAllocator allocator = newAllocator(true);
        int small = 32768;
        int large = 2 * small;
        int xlarge = 2 * large;

        int[] allocationSizes = {
                small, small, small, small, small, small, small, small,
                large, large, large, large,
                xlarge, xlarge,
        };

        shuffle(rng, allocationSizes);

        ByteBuf[] bufs = new ByteBuf[allocationSizes.length];
        Arrays.setAll(bufs, i -> allocator.buffer(allocationSizes[i], allocationSizes[i]));

        shuffle(rng, bufs);

        int[] reallocations = new int[bufs.length / 2];
        for (int i = 0; i < reallocations.length; i++) {
            reallocations[i] = bufs[i].capacity();
            bufs[i].release();
            bufs[i] = null;
        }
        for (int i = 0; i < reallocations.length; i++) {
            assertNull(bufs[i]);
            bufs[i] = allocator.buffer(reallocations[i], reallocations[i]);
        }

        for (int i = 0; i < bufs.length; i++) {
            while (bufs[i].isWritable()) {
                bufs[i].writeByte(i + 1);
            }
        }
        try {
            for (int i = 0; i < bufs.length; i++) {
                while (bufs[i].isReadable()) {
                    int b = Byte.toUnsignedInt(bufs[i].readByte());
                    if (b != i + 1) {
                        fail("Expected byte " + (i + 1) +
                                " at index " + (bufs[i].readerIndex() - 1) +
                                " but got " + b);
                    }
                }
            }
        } finally {
            for (ByteBuf buf : bufs) {
                buf.release();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void purgeScanShouldEvictIdleChunks(boolean threadLocal) throws Exception {
        // Thread-local magazines require FastThreadLocalThread
        // (allocate() checks currentThreadWillCleanupFastThreadLocals)
        AdaptiveByteBufAllocator allocator = new AdaptiveByteBufAllocator(false, threadLocal);
        long purgePolls = threadLocal ?
                AdaptivePoolingAllocator.CHUNK_PURGE_POLLS_THREAD_LOCAL :
                AdaptivePoolingAllocator.CHUNK_PURGE_POLLS_SHARED;
        Runnable test = () -> assertPurgeScanEvictsIdleChunks(allocator, purgePolls);
        if (threadLocal) {
            FastThreadLocalThread.runWithFastThreadLocal(test);
        } else {
            test.run();
        }
    }

    private static void assertPurgeScanEvictsIdleChunks(AdaptiveByteBufAllocator allocator, long purgePolls) {
        ByteBuf probe = allocator.heapBuffer(256);
        long chunkSize = allocator.usedHeapMemory();
        int buffersPerChunk = (int) (chunkSize / 256);
        probe.release();

        int totalChunks = (int) Math.max(purgePolls, AdaptivePoolingAllocator.CHUNK_REUSE_QUEUE) * 4 + 10;
        int totalBuffers = totalChunks * buffersPerChunk;
        List<ByteBuf> bufs = new ArrayList<>(totalBuffers);
        for (int i = 0; i < totalBuffers; i++) {
            bufs.add(allocator.heapBuffer(256));
        }

        for (ByteBuf buf : bufs) {
            buf.release();
        }
        bufs.clear();
        long memoryAfterRelease = allocator.usedHeapMemory();

        int threshold = AdaptivePoolingAllocator.CHUNK_PURGE_THRESHOLD;
        // Account for pollChunk calls burned during setup (one per chunk created)
        // and partition shuffle: with N notEmpty and P polls, each chunk is polled
        // P/N of the time. Epochs advance at rate 1-P/N per cycle. Need enough cycles
        // for the slowest chunk to reach threshold.
        int setupPolls = totalChunks;
        int notEmpty = totalChunks - AdaptivePoolingAllocator.CHUNK_REUSE_QUEUE;
        double advanceRate = 1.0 - (double) purgePolls / notEmpty;
        int cyclesNeeded = advanceRate > 0 ? (int) Math.ceil((threshold + 1) / advanceRate) + 2 : threshold + 2;
        int pollsNeeded = setupPolls + (int) (cyclesNeeded * purgePolls);
        for (int poll = 0; poll < pollsNeeded; poll++) {
            for (int i = 0; i < buffersPerChunk; i++) {
                bufs.add(allocator.heapBuffer(256));
            }
            for (ByteBuf buf : bufs) {
                buf.release();
            }
            bufs.clear();
        }

        long memoryAfterPurge = allocator.usedHeapMemory();
        assertTrue(memoryAfterPurge < memoryAfterRelease,
                "Memory should decrease after purge scans evict idle chunks. " +
                "Before purge: " + memoryAfterRelease + ", after purge: " + memoryAfterPurge);
    }

    private static void shuffle(SplittableRandom rng, Object array) {
        int len = Array.getLength(array);
        for (int i = 0; i < len; i++) {
            int n = rng.nextInt(i, len);
            Object value = Array.get(array, i);
            Array.set(array, i, Array.get(array, n));
            Array.set(array, n, value);
        }
    }
}
