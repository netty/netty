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
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.StringJoiner;

final class SubmissionQueue {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(SubmissionQueue.class);

    static final int SQE_SIZE = 64;

    // Used to signal that io_uring_enter(...) should be called without a timeout.
    private static final long NO_TIMEOUT = -1;

    //these offsets are used to access specific properties
    //SQE https://github.com/axboe/liburing/blob/liburing-2.6/src/include/liburing/io_uring.h#L30
    private static final int SQE_OP_CODE_FIELD = 0;
    private static final int SQE_FLAGS_FIELD = 1;
    private static final int SQE_IOPRIO_FIELD = 2; // u16
    private static final int SQE_FD_FIELD = 4; // s32
    private static final int SQE_UNION1_FIELD = 8;
    private static final int SQE_UNION2_FIELD = 16;
    private static final int SQE_LEN_FIELD = 24;
    private static final int SQE_UNION3_FIELD = 28;
    private static final int SQE_USER_DATA_FIELD = 32;
    private static final int SQE_UNION4_FIELD = 40;
    private static final int SQE_PERSONALITY_FIELD = 42;
    private static final int SQE_UNION5_FIELD = 44;
    private static final int SQE_UNION6_FIELD = 48;

    // These unsigned integer pointers(shared with the kernel) will be changed by the kernel and us
    // using a VarHandle.
    private static final VarHandle INT_HANDLE =
            MethodHandles.byteBufferViewVarHandle(int[].class, ByteOrder.nativeOrder());
    private final ByteBuffer kHead;
    private final ByteBuffer kTail;
    private final ByteBuffer kflags;
    private final ByteBuffer submissionQueueArray;

    final int ringEntries;
    private final int ringMask; // = ringEntries - 1

    final int ringSize;
    final long ringAddress;
    final int ringFd;
    int enterRingFd;
    private int enterFlags;
    private int head;
    private int tail;

    private boolean closed;

    SubmissionQueue(ByteBuffer khead, ByteBuffer ktail, int ringMask, int ringEntries, ByteBuffer kflags,
                    ByteBuffer submissionQueueArray,
                    int ringSize, long ringAddress,
                    int ringFd) {
        this.kHead = khead;
        this.kTail = ktail;
        this.submissionQueueArray = submissionQueueArray;
        this.ringSize = ringSize;
        this.ringAddress = ringAddress;
        this.ringFd = ringFd;
        this.enterRingFd = ringFd;
        this.ringEntries = ringEntries;
        this.kflags = kflags;
        this.ringMask = ringMask;
        this.head = (int) INT_HANDLE.getVolatile(khead, 0);
        this.tail = (int) INT_HANDLE.getVolatile(ktail, 0);
    }

    int flags() {
        if (closed) {
            return 0;
        }
        // we only need memory_order_relaxed
        return (int) INT_HANDLE.getOpaque(kflags, 0);
    }

    long submissionQueueArrayAddress() {
        return Buffer.memoryAddress(submissionQueueArray);
    }

    void close() {
        closed = true;
    }

    private void checkClosed() {
        if (closed) {
            throw new IllegalStateException();
        }
    }

    void tryRegisterRingFd() {
        checkClosed();
        // Try to use IORING_REGISTER_RING_FDS.
        // See https://manpages.debian.org/unstable/liburing-dev/io_uring_register.2.en.html#IORING_REGISTER_RING_FDS
        int enterRingFd = Native.ioUringRegisterRingFds(ringFd);
        int enterFlags;
        if (enterRingFd < 0) {
            // Use of IORING_REGISTER_RING_FDS failed, just use the ring fd directly.
            enterRingFd = ringFd;
            enterFlags = 0;
        } else {
            enterFlags = Native.IORING_ENTER_REGISTERED_RING;
        }
        // Opt out of iowait accounting while waiting on CQEs for pure networking workloads.
        // See https://github.com/netty/netty/issues/16655
        if (IoUring.isIoringEnterNoIoWaitEnabled()) {
            enterFlags |= Native.IORING_ENTER_NO_IOWAIT;
        }
        this.enterRingFd = enterRingFd;
        this.enterFlags = enterFlags;
    }

    long enqueueSqe(byte opcode, byte flags, short ioPrio, int fd, long union1, long union2, int len,
                             int union3, long udata, short union4, short personality, int union5, long union6) {
        checkClosed();
        int pending = tail - head;
        if (pending == ringEntries) {
            int submitted = submit();
            if (submitted == 0) {
                // We have a problem, could not submit to make more room in the ring
                throw new RuntimeException("SQ ring full and no submissions accepted");
            }
        }
        int sqe = sqeIndex(tail++, ringMask);

        //set sqe(submission queue) properties
        submissionQueueArray.put(sqe + SQE_OP_CODE_FIELD, opcode);
        submissionQueueArray.put(sqe + SQE_FLAGS_FIELD, flags);
        // This constant is set up-front
        submissionQueueArray.putShort(sqe + SQE_IOPRIO_FIELD, ioPrio);
        submissionQueueArray.putInt(sqe + SQE_FD_FIELD, fd);
        submissionQueueArray.putLong(sqe + SQE_UNION1_FIELD, union1);
        submissionQueueArray.putLong(sqe + SQE_UNION2_FIELD, union2);
        submissionQueueArray.putInt(sqe + SQE_LEN_FIELD, len);
        submissionQueueArray.putInt(sqe + SQE_UNION3_FIELD, union3);
        submissionQueueArray.putLong(sqe + SQE_USER_DATA_FIELD, udata);
        submissionQueueArray.putShort(sqe + SQE_UNION4_FIELD, union4);
        submissionQueueArray.putShort(sqe + SQE_PERSONALITY_FIELD, personality);
        submissionQueueArray.putInt(sqe + SQE_UNION5_FIELD, union5);
        submissionQueueArray.putLong(sqe + SQE_UNION6_FIELD, union6);

        if (logger.isTraceEnabled()) {
            if (opcode == Native.IORING_OP_WRITEV || opcode == Native.IORING_OP_READV) {
                logger.trace("add(ring={}, enterRing:{} ): {}(fd={}, len={}, off={}, data={})",
                        ringFd, enterRingFd, Native.opToStr(opcode), fd, len, union1, udata);
            } else {
                logger.trace("add(ring={}, enterRing:{}): {}(fd={}, len={}, off={}, data={})",
                        ringFd, enterRingFd, Native.opToStr(opcode), fd, len, union1, udata);
            }
        }
        return udata;
    }

    @Override
    public String toString() {
        StringJoiner sb = new StringJoiner(", ", "SubmissionQueue [", "]");
        if (closed) {
            sb.add("closed");
        } else {
            int pending = tail - head;
            int idx = head;
            for (int i = 0; i < pending; i++) {
                int sqe = sqeIndex(idx++, ringMask);
                sb.add(Native.opToStr(submissionQueueArray.get(sqe + SQE_OP_CODE_FIELD)) +
                        "(fd=" + submissionQueueArray.getInt(sqe + SQE_FD_FIELD) + ')');
            }
        }
        return sb.toString();
    }

    private static int sqeIndex(int tail, int ringMask) {
        return (tail & ringMask) * SQE_SIZE;
    }

    long addNop(byte flags, long udata) {
        return addNop(flags, 0, udata);
    }

    long addNop(byte flags, int nopFlags, long udata) {
        // Mimic what liburing does:
        // https://github.com/axboe/liburing/blob/liburing-2.8/src/include/liburing.h#L592
        return enqueueSqe(Native.IORING_OP_NOP, flags, (short) 0, -1, 0, 0, 0, nopFlags, udata,
                (short) 0, (short) 0, 0, 0);
    }

    /**
     * Add a poll of the eventfd for {@code POLLIN}. A multishot poll stays armed and completes for every write to
     * the eventfd, a single shot poll completes once.
     *
     * @return the {@code udata} of the poll.
     */
    long addEventFdPoll(int fd, boolean multishot, long udata) {
        return addEventFdPoll((byte) 0, fd, multishot, udata);
    }

    private long addEventFdPoll(byte flags, int fd, boolean multishot, long udata) {
        return enqueueSqe(Native.IORING_OP_POLL_ADD, flags, (short) 0, fd, 0, 0,
                multishot ? Native.IORING_POLL_ADD_MULTI : 0, Native.POLLIN, udata, (short) 0, (short) 0, 0, 0);
    }

    /**
     * Add a single shot poll of the eventfd for {@code POLLIN}, and link an {@code IORING_OP_TIMEOUT} to it that uses
     * the {@code __kernel_timespec} at {@code timespecAddress}. The timeout is only started once the poll completed.
     * Both are always submitted together, as otherwise the link would be lost.
     *
     * @return the {@code udata} of the poll.
     */
    long addEventFdPollWithLinkedTimeout(int fd, long udata, long timespecAddress, long timeoutUdata) {
        // Make room for both, so they end up in the same submission.
        while (remaining() < 2) {
            if (submit() == 0) {
                throw new RuntimeException("SQ ring full and no submissions accepted");
            }
        }
        addEventFdPoll((byte) Native.IOSQE_LINK, fd, false, udata);
        addTimeout(timespecAddress, timeoutUdata);
        return udata;
    }

    // Mimic what liburing does:
    // https://github.com/axboe/liburing/blob/liburing-2.8/src/include/liburing.h#L654
    private long addTimeout(long timespecAddress, long udata) {
        // A count (off) of 0 means it only completes once the timer expired.
        return enqueueSqe(Native.IORING_OP_TIMEOUT, (byte) 0, (short) 0, -1, 0, timespecAddress, 1, 0,
                udata, (short) 0, (short) 0, 0, 0);
    }

    // Mimic what liburing does:
    // https://github.com/axboe/liburing/blob/liburing-2.8/src/include/liburing.h#L673
    long addCancel(long sqeToCancel, long udata) {
        return enqueueSqe(Native.IORING_OP_ASYNC_CANCEL, (byte) 0, (short) 0, -1, 0, sqeToCancel, 0, 0,
                udata, (short) 0, (short) 0, 0, 0);
    }

    /**
     * Submit entries.
     *
     * @return  the number of submitted entries.
     */
    int submit() {
        checkClosed();
        int submit = tail - head;
        return submit > 0 ? submit(submit, 0, 0, NO_TIMEOUT, 0) : 0;
    }

    /**
     * Submit entries and fetch completions. This method will block until there is at least one completion ready to be
     * processed.
     *
     * @return  the number of submitted entries.
     */
    int submitAndGet() {
        return submitAndGet0(1);
    }

    /**
     * Submit entries and fetch completions.
     *
     * @return  the number of submitted entries.
     */
    int submitAndGetNow() {
        return submitAndGet0(0);
    }

    /**
     * Submit entries and fetch completions. This method will block until there is at least one completion ready to be
     * processed or the given timeout expired. The timeout is passed to {@code io_uring_enter(...)} via
     * {@code IORING_ENTER_EXT_ARG}, so no extra {@code IORING_OP_TIMEOUT} needs to be submitted.
     *
     * @param timeoutNanos  the maximum time to wait for a completion, in nanoseconds.
     * @return  the number of submitted entries.
     */
    int submitAndGet(long timeoutNanos) {
        return submitAndGet0(1, timeoutNanos, 0);
    }

    /**
     * Submit entries and wait for up to {@code minWaitUsec} for {@code minComplete} completions. Once
     * {@code minWaitUsec} expired, this returns as soon as there is at least one completion, or the given timeout
     * expired. See {@code min_wait_usec} in {@code io_uring_enter(2)}.
     * <p>
     * This must only be used if {@link IoUring#isMinWaitTimeoutSupported()} returns {@code true}.
     *
     * @param minComplete   the number of completions to wait for during {@code minWaitUsec}.
     * @param timeoutNanos  the maximum time to wait for a completion, in nanoseconds.
     * @param minWaitUsec   the time to wait for {@code minComplete} completions, in microseconds.
     * @return  the number of submitted entries.
     */
    int submitAndGet(int minComplete, long timeoutNanos, int minWaitUsec) {
        assert minWaitUsec > 0;
        return submitAndGet0(minComplete, timeoutNanos, minWaitUsec);
    }

    private int submitAndGet0(int minComplete) {
        return submitAndGet0(minComplete, NO_TIMEOUT, 0);
    }

    private int submitAndGet0(int minComplete, long timeoutNanos, int minWaitUsec) {
        checkClosed();
        int flags = Native.IORING_ENTER_GETEVENTS;
        if (timeoutNanos != NO_TIMEOUT) {
            flags |= Native.IORING_ENTER_EXT_ARG;
        }
        int submit = tail - head;
        if (submit > 0) {
            return submit(submit, minComplete, flags, timeoutNanos, minWaitUsec);
        }
        assert submit == 0;
        int ret = ioUringEnter(0, minComplete, flags, timeoutNanos, minWaitUsec);
        if (ret < 0) {
            throw new UncheckedIOException(Errors.newIOException("io_uring_enter", ret));
        }
        return ret; // should be 0
    }

    private int submit(int toSubmit, int minComplete, int flags, long timeoutNanos, int minWaitUsec) {
        INT_HANDLE.setRelease(kTail, 0, tail);
        int ret = ioUringEnter(toSubmit, minComplete, flags, timeoutNanos, minWaitUsec);
        head = (int) INT_HANDLE.getVolatile(kHead, 0); // acquire memory barrier
        if (ret != toSubmit) {
            if (ret < 0) {
                throw new UncheckedIOException(Errors.newIOException("io_uring_enter", ret));
            }
        }
        return ret;
    }

    private int ioUringEnter(int toSubmit, int minComplete, int flags, long timeoutNanos, int minWaitUsec) {
        int f = enterFlags | flags;

        if (IoUring.isSetupSubmitAllSupported()) {
            return ioUringEnter0(toSubmit, minComplete, f, timeoutNanos, minWaitUsec);
        }
        // If IORING_SETUP_SUBMIT_ALL is not supported we need to loop until we submitted everything as
        // io_uring_enter(...) will stop submitting once the first inline executed submission fails.
        int submitted = 0;
        for (;;) {
            int ret = ioUringEnter0(toSubmit, minComplete, f, timeoutNanos, minWaitUsec);
            if (ret < 0) {
                return ret;
            }
            submitted += ret;
            if (ret == toSubmit) {
                return submitted;
            }
            if (ret == 0 && timeoutNanos != NO_TIMEOUT) {
                // The timeout expired, or we were interrupted, before anything was submitted. Return so the caller
                // can process its tasks. The remaining entries are submitted by the next io_uring_enter(...) call.
                return submitted;
            }
            if (logger.isTraceEnabled()) {
                // some submission might fail if these are done inline and failed.
                logger.trace("Not all submissions succeeded. Only {} of {} SQEs were submitted.", ret, toSubmit);
            }
            toSubmit -= ret;
        }
    }

    private int ioUringEnter0(int toSubmit, int minComplete, int f, long timeoutNanos, int minWaitUsec) {
        if (logger.isTraceEnabled()) {
            logger.trace("io_uring_enter(ring={}, enterRing={}, toSubmit={}, minComplete={}, flags={}, " +
                            "timeoutNanos={}, minWaitUsec={}): {}", ringFd, enterRingFd, toSubmit, minComplete, f,
                    timeoutNanos, minWaitUsec, toString());
        }
        if (timeoutNanos == NO_TIMEOUT) {
            assert minWaitUsec == 0;
            return Native.ioUringEnter(enterRingFd, toSubmit, minComplete, f);
        }
        return Native.ioUringEnterWithTimeout(enterRingFd, toSubmit, minComplete, f, timeoutNanos, minWaitUsec);
    }

    public int count() {
        return tail - head;
    }

    public int remaining() {
        return ringEntries - count();
    }
}
