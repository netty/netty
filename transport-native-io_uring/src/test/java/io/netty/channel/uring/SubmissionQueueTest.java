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
package io.netty.channel.uring;

import io.netty.channel.unix.Buffer;
import io.netty.channel.unix.Errors;
import io.netty.channel.unix.FileDescriptor;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class SubmissionQueueTest {

    @BeforeAll
    public static void loadJNI() {
        assumeTrue(IoUring.isAvailable());
    }

    @Test
    public void sqeFullTest() {
        RingBuffer ringBuffer = Native.createRingBuffer(8, Native.IORING_SETUP_R_DISABLED);
        ringBuffer.enable();
        try {
            SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
            final CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();

            assertNotNull(ringBuffer);
            assertNotNull(submissionQueue);
            assertNotNull(completionQueue);

            int counter = 0;
            while (submissionQueue.remaining() > 0) {
                assertThat(submissionQueue.addNop((byte) 0, 1)).isNotZero();
                counter++;
            }
            assertEquals(8, counter);
            assertEquals(8, submissionQueue.count());
            assertThat(submissionQueue.addNop((byte) 0, 1)).isNotZero();
            assertEquals(1, submissionQueue.count());
            submissionQueue.submitAndGet();
            assertEquals(9, completionQueue.count());
        } finally {
            ringBuffer.close();
        }
    }

    @Test
    public void testSubmitAndGetWithTimeoutExpires() {
        RingBuffer ringBuffer = Native.createRingBuffer(8, Native.IORING_SETUP_R_DISABLED);
        ringBuffer.enable();
        try {
            SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
            CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();

            // Nothing was submitted and nothing will complete, so we must return once the timeout expired
            // without an error (the kernel reports this as -ETIME).
            assertEquals(0, submissionQueue.submitAndGet(TimeUnit.MILLISECONDS.toNanos(10)));
            assertEquals(0, submissionQueue.count());
            // No IORING_OP_TIMEOUT was used, so there must not be any completion for it.
            assertEquals(0, completionQueue.count());
        } finally {
            ringBuffer.close();
        }
    }

    @Test
    public void testSubmitAndGetWithTimeoutReturnsOnCompletion() {
        RingBuffer ringBuffer = Native.createRingBuffer(8, Native.IORING_SETUP_R_DISABLED);
        ringBuffer.enable();
        try {
            SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
            CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();

            assertThat(submissionQueue.addNop((byte) 0, 1)).isNotZero();
            assertThat(submissionQueue.addNop((byte) 0, 2)).isNotZero();
            // The timeout is very long, we must return as soon as the NOPs completed.
            assertEquals(2, submissionQueue.submitAndGet(TimeUnit.DAYS.toNanos(1)));
            assertEquals(0, submissionQueue.count());
            // Only the two NOPs, no extra completion for a timeout.
            assertEquals(2, completionQueue.count());
        } finally {
            ringBuffer.close();
        }
    }

    // We wait for a batch of 2 completions, but only one ever completes. Once the minimum wait time expired we must
    // return for this one, and not wait for the much longer timeout.
    @Test
    @Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @DisabledIf("minWaitTimeoutUnsupported")
    public void testSubmitAndGetWithMinWait() {
        RingBuffer ringBuffer = Native.createRingBuffer(8, Native.IORING_SETUP_R_DISABLED);
        ringBuffer.enable();
        try {
            SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
            CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();

            assertThat(submissionQueue.addNop((byte) 0, 1)).isNotZero();
            assertEquals(1, submissionQueue.submitAndGet(2, TimeUnit.DAYS.toNanos(1),
                    (int) TimeUnit.MILLISECONDS.toMicros(10)));
            assertEquals(1, completionQueue.count());
        } finally {
            ringBuffer.close();
        }
    }

    // The kernel did reject the IORING_OP_LINK_TIMEOUT we used in IoUringIoHandler.destroy() with -EINVAL for years
    // without anyone noticing, as we ignored its result. Check that the kernel accepts all the requests whose result
    // we don't look at, so this can't happen again.
    @Test
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    public void testInternalRequestsAreAccepted() throws Exception {
        RingBuffer ringBuffer = Native.createRingBuffer(16, Native.IORING_SETUP_R_DISABLED);
        ringBuffer.enable();
        FileDescriptor eventFd = Native.newBlockingEventFd();
        // A separate eventfd, so the two eventfd reads can't steal the value from each other.
        FileDescriptor wakeupEventFd = Native.newBlockingEventFd();
        ByteBuffer readBuffer = ByteBuffer.allocateDirect(Long.BYTES);
        ByteBuffer wakeupReadBuffer = ByteBuffer.allocateDirect(Long.BYTES);
        // A zeroed __kernel_timespec.
        ByteBuffer timespecBuffer = ByteBuffer.allocateDirect(16);
        int dupFd = Native.duplicateFd(eventFd.intValue());
        try {
            SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
            CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();
            long unknownUserData = 1000;

            // The NOP that IoUringIoHandler uses to drain the ring.
            submissionQueue.addNop((byte) Native.IOSQE_IO_DRAIN, 1);
            // The read that IoUringIoHandler uses to get notified about wakeups.
            Native.eventFdWrite(eventFd.intValue(), 1L);
            submissionQueue.addEventFdRead(eventFd.intValue(), Buffer.memoryAddress(readBuffer), 0, Long.BYTES, 2);
            // Cancels, which channels submit when closing.
            submissionQueue.addCancel(unknownUserData, 3);
            enqueue(submissionQueue, IoUringIoOps.newAsyncCancel((byte) 0, unknownUserData, (short) 0), 4);
            // Close, which channels submit when closing.
            enqueue(submissionQueue, IoUringIoOps.newClose(dupFd, (byte) 0, (short) 0), 5);
            dupFd = -1;
            // Poll, which channels use to wait for the socket to become writable.
            enqueue(submissionQueue, IoUringIoOps.newPollAdd(
                    eventFd.intValue(), (byte) 0, Native.POLLOUT, 0, (short) 0), 6);
            // The read with the linked timeout that IoUringIoHandler uses if the minimum wait time is used.
            Native.eventFdWrite(wakeupEventFd.intValue(), 1L);
            submissionQueue.addEventFdReadWithLinkedTimeout(wakeupEventFd.intValue(),
                    Buffer.memoryAddress(wakeupReadBuffer), 0, Long.BYTES, 7, Buffer.memoryAddress(timespecBuffer), 8);

            Map<Long, Integer> results = new HashMap<>();
            while (results.size() < 8) {
                submissionQueue.submitAndGet();
                completionQueue.process((res, flags, udata, extraCqeData) -> {
                    results.put(udata, res);
                    return true;
                });
            }

            assertThat(results.get(1L)).isZero();
            assertThat(results.get(2L)).isEqualTo(Long.BYTES);
            assertThat(results.get(3L)).isEqualTo(Errors.ERRNO_ENOENT_NEGATIVE);
            assertThat(results.get(4L)).isEqualTo(Errors.ERRNO_ENOENT_NEGATIVE);
            assertThat(results.get(5L)).isZero();
            assertThat(results.get(6L) & Native.POLLOUT).isEqualTo(Native.POLLOUT);
            assertThat(results.get(7L)).isEqualTo(Long.BYTES);
            assertThat(results.get(8L)).isEqualTo(Native.ERRNO_ETIME_NEGATIVE);
        } finally {
            if (dupFd != -1) {
                Native.close(dupFd);
            }
            eventFd.close();
            wakeupEventFd.close();
            ringBuffer.close();
        }
    }

    private static boolean minWaitTimeoutUnsupported() {
        return !IoUring.isMinWaitTimeoutSupported();
    }

    private static void enqueue(SubmissionQueue submissionQueue, IoUringIoOps ops, long userData) {
        submissionQueue.enqueueSqe(ops.opcode(), ops.flags(), ops.ioPrio(), ops.fd(), ops.union1(), ops.union2(),
                ops.len(), ops.union3(), userData, ops.union4(), ops.personality(), ops.union5(), ops.union6());
    }

    @Test
    public void useAfterClose() {
        RingBuffer ringBuffer = Native.createRingBuffer(8, Native.IORING_SETUP_R_DISABLED);
        ringBuffer.enable();
        ringBuffer.close();

        SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
        final CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();

        assertNotNull(ringBuffer);
        assertNotNull(submissionQueue);
        assertNotNull(completionQueue);

        assertThrows(IllegalStateException.class, () -> submissionQueue.addNop((byte) 0, 1));
        assertThrows(IllegalStateException.class, submissionQueue::tryRegisterRingFd);
        assertThrows(IllegalStateException.class, submissionQueue::submit);
        assertThrows(IllegalStateException.class, submissionQueue::submitAndGet);
        assertThrows(IllegalStateException.class, () -> submissionQueue.submitAndGet(1));

        assertEquals(0, completionQueue.count());
        assertFalse(completionQueue.hasCompletions());
        assertEquals(0, completionQueue.process((res, flags, data, cqeExtraData) -> {
            fail("Should not be called");
            return true;
        }));

        // Ensure both return not null and also not segfault.
        assertNotNull(submissionQueue.toString());
        assertNotNull(completionQueue.toString());
    }

    @Test
    @DisabledIf("setUpCQSizeUnavailable")
    public void testSetUpCqSize() {
        int cqSize = 8;
        RingBuffer ringBuffer = Native.createRingBuffer(
                2, cqSize, Native.IORING_SETUP_CQSIZE | Native.IORING_SETUP_R_DISABLED);
        try {
            assertNotNull(ringBuffer);
            ringBuffer.enable();
            assertEquals(cqSize, ringBuffer.ioUringCompletionQueue().ringEntries);

            int count = cqSize;

            while (count > 0) {
                assertThat(ringBuffer.ioUringSubmissionQueue().addNop((byte) 0, 1)).isNotZero();
                count--;
                if (ringBuffer.ioUringSubmissionQueue().remaining() == 0) {
                    ringBuffer.ioUringSubmissionQueue().submitAndGet();
                }
            }

            ringBuffer.ioUringSubmissionQueue().submit();
            assertEquals(cqSize, ringBuffer.ioUringCompletionQueue().count());
        } finally {
            ringBuffer.close();
        }
    }

    @Test
    @DisabledIf("setUpCQSizeUnavailable")
    public void testCqOverflow() {
        int cqSize = 2;
        RingBuffer ringBuffer = Native.createRingBuffer(
                2, cqSize, Native.IORING_SETUP_CQSIZE | Native.IORING_SETUP_R_DISABLED);
        try {
            assertNotNull(ringBuffer);
            ringBuffer.enable();
            assertNotEquals(0, ringBuffer.features() & Native.IORING_FEAT_NODROP);

            CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();
            assertEquals(cqSize, completionQueue.ringEntries);

            SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
            assertThat(submissionQueue.addNop((byte) 0, 1)).isNotZero();
            assertThat(submissionQueue.addNop((byte) 0, 1)).isNotZero();
            submissionQueue.submitAndGet();
            assertEquals(0, submissionQueue.flags() & Native.IORING_SQ_CQ_OVERFLOW);

            assertThat(submissionQueue.addNop((byte) 0, 1)).isNotZero();
            submissionQueue.submitAndGet();
            assertNotEquals(0, ringBuffer.ioUringSubmissionQueue().flags() & Native.IORING_SQ_CQ_OVERFLOW);

            // The completion queue should have only had space for 2 events
            int processed = (int) (completionQueue.process((res, flags, udata, extraCqeData) -> true) >>> 32);
            assertEquals(2, processed);

            // submit again to ensure we flush the event that did overflow
            submissionQueue.submitAndGetNow();
            processed = (int) (completionQueue.process((res, flags, udata, extraCqeData) -> true) >>> 32);
            assertEquals(1, processed);

            // Everything was processed and so the overflow flag should have been cleared
            assertEquals(0, submissionQueue.flags() & Native.IORING_SQ_CQ_OVERFLOW);
        } finally {
            ringBuffer.close();
        }
    }

    private static boolean setUpCQSizeUnavailable() {
        return !IoUring.isSetupCqeSizeSupported();
    }

    @Test
    public void testIoUringProbeSupported() {
        RingBuffer ringBuffer = Native.createRingBuffer(8, 0);
        Native.IoUringProbe ioUringProbe = Native.ioUringProbe(ringBuffer.fd());
        assertNotNull(ioUringProbe);
        assertNotEquals(0, ioUringProbe.lastOp);
        assertNotEquals(0, ioUringProbe.opsLen);
        assertNotNull(ioUringProbe.ops);
        assertFalse(Native.ioUringProbe(ioUringProbe, new int[] {Integer.MAX_VALUE}));
        assertDoesNotThrow(() -> Native.checkAllIOSupported(ioUringProbe));

        // Let's mark it as not supported.
        ioUringProbe.ops[Native.IORING_OP_READ] = new Native.IoUringProbeOp(Native.IORING_OP_READ, 0);
        assertFalse(Native.ioUringProbe(ioUringProbe, new int[] {Native.IORING_OP_READ}));
        assertThrows(UnsupportedOperationException.class, () -> Native.checkAllIOSupported(ioUringProbe));
    }

    public enum CqeSize {
        NORMAL,
        LARGE,
        MIXED;

        int setupFlag() {
            switch (this) {
                case NORMAL: return 0;
                case LARGE: return Native.IORING_SETUP_CQE32;
                case MIXED: return Native.IORING_SETUP_CQE_MIXED;
                default: throw new AssertionError();
            }
        }
    }

    @ParameterizedTest
    @EnumSource(CqeSize.class)
    public void testCqe(CqeSize cqeSize) {
        assumeTrue(Native.ioUringSetupSupportsFlags(cqeSize.setupFlag()));

        RingBuffer ringBuffer = Native.createRingBuffer(8, cqeSize.setupFlag() | Native.IORING_SETUP_R_DISABLED);
        ringBuffer.enable();
        try {
            SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
            final CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();

            assertNotNull(ringBuffer);
            assertNotNull(submissionQueue);
            assertNotNull(completionQueue);

            long result;
            if (cqeSize == CqeSize.MIXED) {
                result = submissionQueue.addNop((byte) 0, Native.IORING_NOP_CQE32, 1);
            } else {
                result = submissionQueue.addNop((byte) 0, 1);
            }
            assertThat(result).isNotZero();
            assertThat(submissionQueue.addNop((byte) 0, 1)).isNotZero();

            assertEquals(2, submissionQueue.submitAndGet());
            assertEquals(cqeSize == CqeSize.MIXED ? 3 : 2, completionQueue.count());
            long packed = completionQueue.process(new CompletionCallback() {
                private boolean first = true;
                @Override
                public boolean handle(int res, int flags, long udata, ByteBuffer extraCqeData) {
                    assertEquals(0, res);
                    assertEquals(cqeSize == CqeSize.MIXED && first ? Native.IORING_CQE_F_32 : 0, flags);
                    assertEquals(1, udata);
                    if (cqeSize == CqeSize.LARGE || (cqeSize == CqeSize.MIXED && first)) {
                        assertNotNull(extraCqeData);
                        assertEquals(0, extraCqeData.position());
                        assertEquals(16, extraCqeData.limit());
                    } else {
                        assertNull(extraCqeData);
                    }
                    first = false;
                    return true;
                }
            });
            assertEquals(2, (int) (packed >>> 32));
            assertFalse(completionQueue.hasCompletions());
        } finally {
            ringBuffer.close();
        }
    }

    @Test
    public void testMixedCqe() {
        assumeTrue(Native.ioUringSetupSupportsFlags(CqeSize.MIXED.setupFlag()));

        RingBuffer ringBuffer = Native.createRingBuffer(8, CqeSize.MIXED.setupFlag() | Native.IORING_SETUP_R_DISABLED);
        ringBuffer.enable();
        try {
            SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
            final CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();

            assertNotNull(ringBuffer);
            assertNotNull(submissionQueue);
            assertNotNull(completionQueue);

            // Loop a few times so that we will get into the situation that we will also receive
            // completion events that are marked as "fillers".
            for (int i = 0; i < 10; i++) {
                int remaining = submissionQueue.remaining();
                int added = 0;

                while (--remaining > 0) {
                    assertNotEquals(0, submissionQueue.addNop(
                            (byte) 0, remaining % 2 != 0 ? Native.IORING_NOP_CQE32 : 0, remaining));
                    added++;
                }

                assertEquals(added, submissionQueue.submitAndGet());
                long packed = completionQueue.process((res, flags, udata, extraCqeData) -> {
                    assertEquals(0, res);
                    // If there is a filler we should not be notified.
                    assertEquals(0, flags & Native.IORING_CQE_F_SKIP);
                    if (udata % 2 != 0) {
                        assertEquals(Native.IORING_CQE_F_32, flags);
                        assertNotNull(extraCqeData);
                        assertEquals(0, extraCqeData.position());
                        assertEquals(16, extraCqeData.limit());
                    } else {
                        assertEquals(0, flags);
                        assertNull(extraCqeData);
                    }
                    return true;
                });
                assertEquals(7, (int) (packed >>> 32));
                assertFalse(completionQueue.hasCompletions());
            }
        } finally {
            ringBuffer.close();
        }
    }

    @Test
    public void testCqe32ExtraData() {
        int entries = 2;
        ByteBuffer cqes = ByteBuffer.allocateDirect(entries * Native.CQE32_SIZE).order(ByteOrder.nativeOrder());
        for (int i = 0; i < entries; i++) {
            int offset = i * Native.CQE32_SIZE;
            cqes.putLong(offset, i);
            cqes.putLong(offset + Native.CQE_SIZE, i + 10);
            cqes.putLong(offset + Native.CQE_SIZE + Long.BYTES, i + 20);
        }
        ByteBuffer head = ByteBuffer.allocateDirect(Integer.BYTES);
        ByteBuffer tail = ByteBuffer.allocateDirect(Integer.BYTES).order(ByteOrder.nativeOrder());
        tail.putInt(0, entries);
        CompletionQueue queue = new CompletionQueue(head, tail, entries - 1, entries, null,
                cqes, cqes.capacity(), 0, -1, entries, Native.CQE32_SIZE, true);

        long packed = queue.process((res, flags, udata, extraCqeData) -> {
            extraCqeData.order(ByteOrder.nativeOrder());
            assertThat(extraCqeData.getLong(0)).isEqualTo(udata + 10);
            assertThat(extraCqeData.getLong(Long.BYTES)).isEqualTo(udata + 20);
            return true;
        });
        assertThat((int) (packed >>> 32)).isEqualTo(entries);
    }

    @Test
    public void testCqe32CompletionQueueRingFullyMapped() {
        // Use IORING_SETUP_NO_SQARRAY as otherwise the submission queue array is placed after the CQEs and
        // so the mapping would always be large enough when IORING_FEAT_SINGLE_MMAP is supported.
        int setupFlags = Native.IORING_SETUP_CQE32 | Native.IORING_SETUP_NO_SQARRAY;
        assumeTrue(Native.ioUringSetupSupportsFlags(setupFlags));

        // Use a ring that is big enough so the CQEs span multiple pages.
        RingBuffer ringBuffer = Native.createRingBuffer(256, setupFlags | Native.IORING_SETUP_R_DISABLED);
        ringBuffer.enable();
        try {
            SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
            CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();

            // Fill every slot of the completion queue so we also access the CQEs at the end of the ring.
            int expected = 0;
            while (expected < completionQueue.ringEntries) {
                int added = 0;
                while (submissionQueue.remaining() > 0 && expected + added < completionQueue.ringEntries) {
                    assertThat(submissionQueue.addNop((byte) 0, 1)).isNotZero();
                    added++;
                }
                assertEquals(added, submissionQueue.submitAndGet());
                expected += added;
            }
            assertEquals(completionQueue.ringEntries, completionQueue.count());

            int[] processed = new int[1];
            completionQueue.process((res, flags, udata, extraCqeData) -> {
                assertEquals(0, res);
                assertEquals(1, udata);
                assertNotNull(extraCqeData);
                assertEquals(16, extraCqeData.limit());
                // Access the extra data of the CQE, this would crash if the ring was not mapped completely.
                extraCqeData.getLong(0);
                extraCqeData.getLong(8);
                processed[0]++;
                return true;
            });
            assertEquals(completionQueue.ringEntries, processed[0]);
            assertFalse(completionQueue.hasCompletions());
        } finally {
            ringBuffer.close();
        }
    }

    @Test
    public void testGetOp() {
        RingBuffer ringBuffer = Native.createRingBuffer(8, 0);
        SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
        submissionQueue.addEventFdRead(10, 0L, 0, 8, 1);
        String expect = "SubmissionQueue [READ(fd=10)]";
        assertEquals(expect, submissionQueue.toString());
    }
}
