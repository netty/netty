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

import io.netty.channel.IoHandle;
import io.netty.channel.IoHandler;
import io.netty.channel.IoHandlerContext;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.IoOps;
import io.netty.channel.IoRegistration;
import io.netty.channel.unix.Buffer;
import io.netty.channel.unix.Errors;
import io.netty.channel.unix.FileDescriptor;
import io.netty.channel.unix.IovArray;
import io.netty.util.collection.IntObjectHashMap;
import io.netty.util.collection.IntObjectMap;
import io.netty.util.concurrent.ThreadAwareExecutor;
import io.netty.util.internal.ObjectUtil;
import io.netty.util.internal.StringUtil;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.Objects.requireNonNull;

/**
 * {@link IoHandler} which is implemented in terms of the Linux-specific {@code io_uring} API.
 */
public final class IoUringIoHandler implements IoHandler {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(IoUringIoHandler.class);
    private static final int WAKEUP_CLOSED = 1 << 30;

    private final RingBuffer ringBuffer;
    private final IntObjectMap<IoUringBufferRing> registeredIoUringBufferRing;
    private final IntObjectMap<DefaultIoUringIoRegistration> registrations;
    // The maximum number of bytes for an InetAddress / Inet6Address
    private final byte[] inet4AddressArray = new byte[SockaddrIn.IPV4_ADDRESS_LENGTH];
    private final byte[] inet6AddressArray = new byte[SockaddrIn.IPV6_ADDRESS_LENGTH];

    // Set while a wakeup is pending, so other threads don't need to wake up the event loop again.
    private final AtomicBoolean wakeupPending = new AtomicBoolean();
    private final AtomicInteger wakeupWriters = new AtomicInteger();
    // If true we wake up the event loop by posting a completion to its ring via IORING_REGISTER_SEND_MSG_RING.
    // Otherwise we write to the eventfd, which we watch with IORING_OP_POLL_ADD.
    private final boolean msgRingWakeup;
    // The ring fd that other threads send wakeups to if msgRingWakeup is true.
    private final int wakeupRingFd;
    // Set once initialize() enabled the ring. We must not send wakeups to the ring before: the kernel rejects them
    // while the ring is disabled, and before Linux 7.0 a wakeup that races with enabling the ring may see it as enabled
    // before the kernel set the submitter task, which it then dereferences. Writing this after enabling the ring and
    // reading it before sending a wakeup gives us the ordering these kernels are missing.
    private volatile boolean ringEnabled;
    // So we only log the first failed wakeup at warn level.
    private final AtomicBoolean wakeupFailureLogged = new AtomicBoolean();
    // Only used if msgRingWakeup is false.
    private final FileDescriptor eventfd;
    // If true we use a multishot poll for the eventfd, otherwise we submit a new poll after each completion.
    private final boolean eventfdPollMultishot;
    private final IoUringSharedIovArray iovArray;
    // Set while the poll for the eventfd is armed.
    private boolean eventfdPollArmed;
    // So we only log the first failed eventfd poll at warn level.
    private boolean eventfdPollFailureLogged;
    private boolean wakeupClosing;
    private volatile boolean shuttingDown;
    // Number of IOSQE_IO_DRAIN NOPs (submitted with RINGFD_TOKEN) for which we did not see the completion yet.
    private int pendingDrains;
    private boolean closeCompleted;
    private final PendingOpMap pendingOps;
    private int nextRegistrationId = 1;

    private static final long INVALID_ID = 0;
    // Used for the completions of the eventfd poll, or of the wakeups that are posted to the ring.
    private static final long WAKEUP_TOKEN = PendingOpMap.token(1);
    private static final long RINGFD_TOKEN = PendingOpMap.token(2);
    // Used for NOPs whose completion we don't care about.
    private static final long NOP_TOKEN = PendingOpMap.token(3);
    private static final long DESTROY_DRAIN_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(200);

    private final ThreadAwareExecutor executor;

    // Caching completion callback to avoid creating a new instance for each poll.
    private final CompletionCallback completionCallback = this::handle;

    IoUringIoHandler(ThreadAwareExecutor executor, IoUringIoHandlerConfig config) {
        // Ensure that we load all native bits as otherwise it may fail when try to use native methods in IovArray
        IoUring.ensureAvailability();
        this.executor = requireNonNull(executor, "executor");
        requireNonNull(config, "config");
        int setupFlags = Native.setupFlags(config.singleIssuer());

        //The default cq size is always twice the ringSize.
        // It only makes sense when the user actually specifies the cq ring size.
        int cqSize = 2 * config.getRingSize();
        if (config.needSetupCqeSize()) {
            assert IoUring.isSetupCqeSizeSupported();
            setupFlags |= Native.IORING_SETUP_CQSIZE;
            cqSize = config.getCqSize();
        }
        this.ringBuffer = Native.createRingBuffer(config.getRingSize(), cqSize, setupFlags);
        if (IoUring.isRegisterIowqMaxWorkersSupported() && config.needRegisterIowqMaxWorker()) {
            int maxBoundedWorker = Math.max(config.getMaxBoundedWorker(), 0);
            int maxUnboundedWorker = Math.max(config.getMaxUnboundedWorker(), 0);
            int result = Native.ioUringRegisterIoWqMaxWorkers(ringBuffer.fd(), maxBoundedWorker, maxUnboundedWorker);
            if (result < 0) {
                // Close ringBuffer before throwing to ensure we release all memory on failure.
                ringBuffer.close();
                throw new UncheckedIOException(Errors.newIOException("io_uring_register", result));
            }
        }

        registeredIoUringBufferRing = new IntObjectHashMap<>();
        Collection<IoUringBufferRingConfig> bufferRingConfigs = config.getInternBufferRingConfigs();
        if (bufferRingConfigs != null && !bufferRingConfigs.isEmpty()) {
            for (IoUringBufferRingConfig bufferRingConfig : bufferRingConfigs) {
                try {
                    IoUringBufferRing ring = newBufferRing(ringBuffer.fd(), bufferRingConfig);
                    registeredIoUringBufferRing.put(bufferRingConfig.bufferGroupId(), ring);
                } catch (Errors.NativeIoException e) {
                    for (IoUringBufferRing bufferRing : registeredIoUringBufferRing.values()) {
                        bufferRing.close();
                    }
                    // Close ringBuffer before throwing to ensure we release all memory on failure.
                    ringBuffer.close();
                    throw new UncheckedIOException(e);
                }
            }
        }

        registrations = new IntObjectHashMap<>();
        pendingOps = new PendingOpMap(IoUring.DEFAULT_PENDING_OPS_INITIAL_CAPACITY);
        msgRingWakeup = config.msgRingWakeup();
        wakeupRingFd = ringBuffer.fd();
        if (msgRingWakeup) {
            eventfd = null;
            eventfdPollMultishot = false;
        } else {
            // Non-blocking, as we read it ourselves once the poll told us it's readable.
            eventfd = Native.newNonBlockingEventFd();
            eventfdPollMultishot = config.eventFdPollMultishot();
        }
        iovArray = new IoUringSharedIovArray(IoUring.NUM_ELEMENTS_IOVEC);
    }

    @Override
    public void initialize() {
        ringBuffer.enable();
        ringEnabled = true;
        // Fill all buffer rings now.
        for (IoUringBufferRing bufferRing : registeredIoUringBufferRing.values()) {
            bufferRing.initialize();
        }
    }

    @Override
    public int run(IoHandlerContext context) {
        if (closeCompleted) {
            if (context.shouldReportActiveIoTime()) {
                context.reportActiveIoTime(0);
            }
            return 0;
        }
        SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
        CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();
        if (!completionQueue.hasCompletions() && context.canBlockUntilNextDeadline()) {
            if (!msgRingWakeup && !eventfdPollArmed && canSubmitEventFdPoll()) {
                submitEventFdPoll();
            }
            long timeoutNanos = context.deadlineNanos() == -1 ? -1 : context.delayNanos(System.nanoTime());
            submitAndWaitWithTimeout(submissionQueue, timeoutNanos);
        } else {
            // Even if we have some completions already pending we can still try to even fetch more.
            submitAndClearNow(submissionQueue);
        }

        int ioCompletions;
        if (context.shouldReportActiveIoTime()) {
            long activeIoStartTimeNanos = System.nanoTime();
            ioCompletions = processCompletionsAndHandleOverflow(
                    submissionQueue, completionQueue, completionCallback);
            long activeIoEndTimeNanos = System.nanoTime();
            context.reportActiveIoTime(activeIoEndTimeNanos - activeIoStartTimeNanos);
        } else {
            ioCompletions = processCompletionsAndHandleOverflow(
                    submissionQueue, completionQueue, completionCallback);
        }
        return ioCompletions;
    }

    int submitIfFullAndGetRemaining() {
        SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
        if (submissionQueue.remaining() == 0) {
            if (submitAndClearNow(submissionQueue) == 0) {
                throw new IllegalStateException("Submission queue is full and no submissions were accepted");
            }
        }
        return submissionQueue.remaining();
    }

    private boolean needSubmit(int sqFlags) {
        SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
        return submissionQueue.count() > 0
                || (sqFlags & (Native.IORING_SQ_CQ_OVERFLOW | Native.IORING_SQ_TASKRUN)) != 0;
    }

    private int processCompletionsAndHandleOverflow(SubmissionQueue submissionQueue, CompletionQueue completionQueue,
                                         CompletionCallback callback) {
        int ioCompletions = 0;
        for (int i = 0; i < 128; i++) {
            long packed = completionQueue.process(callback);
            int total = (int) (packed >>> 32);
            ioCompletions += (int) packed;
            int sqFlags = submissionQueue.flags();
            if ((sqFlags & Native.IORING_SQ_CQ_OVERFLOW) != 0) {
                logger.warn("CompletionQueue overflow detected, consider increasing size: {} ",
                        completionQueue.ringEntries);
            }
            if (total == 0) {
                if (!needSubmit(sqFlags)) {
                    break;
                }
                submitAndClearNow0(submissionQueue);
            }
        }
        return ioCompletions;
    }

    private int submitAndClearNow(SubmissionQueue submissionQueue) {
        if (needSubmit(submissionQueue.flags())) {
            return submitAndClearNow0(submissionQueue);
        }
        return 0;
    }

    private int submitAndClearNow0(SubmissionQueue submissionQueue) {

        int submitted = submissionQueue.submitAndGetNow();

        // Clear the iovArray as we can re-use it now as things are considered stable after submission:
        // See https://man7.org/linux/man-pages/man3/io_uring_prep_sendmsg.3.html
        iovArray.clear();
        return submitted;
    }

    private static IoUringBufferRing newBufferRing(int ringFd, IoUringBufferRingConfig bufferRingConfig)
            throws Errors.NativeIoException {
        short bufferRingSize = bufferRingConfig.bufferRingSize();
        short bufferGroupId = bufferRingConfig.bufferGroupId();
        int flags = bufferRingConfig.isIncremental() ? Native.IOU_PBUF_RING_INC : 0;
        long ioUringBufRingAddr = Native.ioUringRegisterBufRing(ringFd, bufferRingSize, bufferGroupId, flags);
        if (ioUringBufRingAddr < 0) {
            throw Errors.newIOException("ioUringRegisterBufRing", (int) ioUringBufRingAddr);
        }
        return new IoUringBufferRing(ringFd,
                Buffer.wrapMemoryAddressWithNativeOrder(ioUringBufRingAddr, Native.ioUringBufRingSize(bufferRingSize)),
                bufferRingSize, bufferRingConfig.batchSize(),
                bufferGroupId, bufferRingConfig.isIncremental(), bufferRingConfig.allocator(),
                bufferRingConfig.isBatchAllocation()
        );
    }

    IoUringBufferRing findBufferRing(short bgId) {
        IoUringBufferRing cached = registeredIoUringBufferRing.get(bgId);
        if (cached != null) {
            return cached;
        }
        throw new IllegalArgumentException(
                String.format("Cant find bgId:%d, please register it in ioUringIoHandler", bgId)
        );
    }

    private static void handleLoopException(Throwable throwable) {
        logger.warn("Unexpected exception in the IO event loop.", throwable);

        // Prevent possible consecutive immediate failures that lead to
        // excessive CPU consumption.
        try {
            Thread.sleep(100);
        } catch (InterruptedException ignore) {
            // ignore
        }
    }

    private boolean handle(int res, int flags, long udata, ByteBuffer extraCqeData) {
        try {
            if (udata == WAKEUP_TOKEN) {
                if (msgRingWakeup) {
                    handleMsgRingWakeup();
                } else {
                    handleEventFdPoll(res, flags);
                }
                return false;
            }
            if (udata == NOP_TOKEN) {
                return false;
            }
            if (udata == RINGFD_TOKEN) {
                pendingDrains--;
                return false;
            }
            if (udata >= 0) {
                handleFastPath(res, flags, udata, extraCqeData);
                return true;
            }
            handleSlowPath(res, flags, udata, extraCqeData);
            return true;
        } catch (Error e) {
            throw e;
        } catch (Throwable throwable) {
            handleLoopException(throwable);
            return true;
        }
    }

    private void handleFastPath(int res, int flags, long udata, ByteBuffer extraCqeData) {
        int id = UserData.decodeId(udata);
        byte op = UserData.decodeOp(udata);
        long userData = UserData.decodeData(udata);
        DefaultIoUringIoRegistration registration = registrations.get(id);
        if (registration != null) {
            traceCompletion(registration, id, op, res);
            registration.handle(res, flags, op, userData, extraCqeData);
            return;
        }
        if (logger.isDebugEnabled()) {
            logger.debug("ignoring packed completion for unknown registration (registrationId={}, op={}, userData={},"
                            + " res={})",
                    id, Native.opToStr(op), userData, res);
        }
    }

    private void handleSlowPath(int res, int flags, long udata, ByteBuffer extraCqeData) {
        long sequence = PendingOpMap.tokenSequence(udata);
        int slot = pendingOps.findSlot(udata);
        if (slot != -1) {
            int registrationId = pendingOps.registrationId(slot);
            DefaultIoUringIoRegistration registration = registrations.get(registrationId);
            byte op = pendingOps.op(slot);
            long userData = pendingOps.userData(slot);

            // Recycle if this completion is terminal (no more CQEs expected for this SQE).
            if ((flags & Native.IORING_CQE_F_MORE) == 0) {
                pendingOps.release(slot);
            }

            // Resolve slow-path completions through the live registration table to align with the fast path.
            if (registration != null) {
                traceCompletion(registration, registrationId, op, res);
                registration.handle(res, flags, op, userData, extraCqeData);
                return;
            }
            if (logger.isDebugEnabled()) {
                logger.debug("ignoring slow-path completion for missing registration (registrationId={}, seq={}, "
                                + "op={}, userData={}, res={})",
                        registrationId, sequence, Native.opToStr(op), userData, res);
            }
            return;
        }
        if (logger.isDebugEnabled()) {
            logger.debug("ignoring slow-path completion for unknown sequence (seq={}, res={})", sequence, res);
        }
    }

    private void traceCompletion(DefaultIoUringIoRegistration registration, int registrationId, byte op, int res) {
        if (!logger.isTraceEnabled()) {
            return;
        }
        int fd = registration.fd();
        if (fd != -1) {
            logger.trace("completed(ring {}): {}(fd={}, res={})",
                    ringBuffer.fd(), Native.opToStr(op), fd, res);
        } else {
            logger.trace("completed(ring {}): {}(registrationId={}, res={})",
                    ringBuffer.fd(), Native.opToStr(op), registrationId, res);
        }
    }

    private void handleMsgRingWakeup() {
        if (!wakeupClosing) {
            wakeupPending.set(false);
        }
    }

    private void handleEventFdPoll(int res, int flags) {
        if ((flags & Native.IORING_CQE_F_MORE) == 0) {
            // Either a single shot poll, or the multishot poll was terminated (for example because the completion
            // queue overflowed, or we cancelled it). We need to submit a new one.
            eventfdPollArmed = false;
        }
        if (wakeupClosing) {
            // The eventfd is closed once the ring is closed, so there is no need to read it or poll it again.
            return;
        }
        if (res < 0 && res != Native.ERRNO_ECANCELED_NEGATIVE) {
            // This should not happen. Don't submit a new poll directly, as it might fail the same way again and so
            // keep us busy here. run() submits a new one before it blocks the next time.
            if (!eventfdPollFailureLogged) {
                eventfdPollFailureLogged = true;
                logger.warn("Unexpected result for eventfd poll: {}", res);
            } else {
                logger.debug("Unexpected result for eventfd poll: {}", res);
            }
            wakeupPending.set(false);
            return;
        }
        // Read the eventfd ourselves, so the kernel never writes to our memory. This means that there is nothing we
        // need to wait for when we destroy the ring. Read before we reset the flag: other threads only write after
        // they set the flag, so the poll sees every write that happens once we reset it. The eventfd is non-blocking,
        // so -EAGAIN just means that there was nothing to read.
        Native.eventFdRead(eventfd.intValue());
        wakeupPending.set(false);
        if (!eventfdPollArmed && canSubmitEventFdPoll()) {
            submitEventFdPoll();
        }
    }

    // A request that is submitted while a drain is pending is held back until everything before the drain completed.
    // Since Linux 6.16 the kernel then also holds back every request that is submitted after it until no other request
    // is in flight anymore. As the eventfd poll never completes on its own, this would hold back every later request
    // for good, including the cancel for the poll itself and so the drains of prepareToDestroy() and destroy().
    // So only submit the poll once all our drains completed. As prepareToDestroy() closed all registrations before it
    // submitted the drain, nothing else is in flight by then. run() submits the poll before it blocks, and a wakeup
    // that happens in the meantime is not lost, as the poll completes right away if the eventfd is readable.
    private boolean canSubmitEventFdPoll() {
        return pendingDrains == 0;
    }

    private void submitEventFdPoll() {
        SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
        submissionQueue.enqueueSqe(Native.IORING_OP_POLL_ADD, (byte) 0, (short) 0, eventfd.intValue(), 0, 0,
                eventfdPollMultishot ? Native.IORING_POLL_ADD_MULTI : 0, Native.POLLIN, WAKEUP_TOKEN,
                (short) 0, (short) 0, 0, 0);
        eventfdPollArmed = true;
    }

    private void submitAndWaitWithTimeout(SubmissionQueue submissionQueue, long timeoutNanos) {
        if (timeoutNanos == -1) {
            submissionQueue.submitAndGet();
        } else if (timeoutNanos == 0) {
            submissionQueue.submitAndGetNow();
        } else {
            // The timeout is passed to io_uring_enter(...) directly via IORING_ENTER_EXT_ARG, so we don't need to
            // submit an extra IORING_OP_TIMEOUT.
            submissionQueue.submitAndGet(timeoutNanos);
        }
        // Clear the iovArray as we can re-use it now as things are considered stable after submission:
        // See https://man7.org/linux/man-pages/man3/io_uring_prep_sendmsg.3.html
        iovArray.clear();
    }

    @Override
    public void prepareToDestroy() {
        shuttingDown = true;
        CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();
        SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();

        List<DefaultIoUringIoRegistration> copy = new ArrayList<>(registrations.values());

        for (DefaultIoUringIoRegistration registration: copy) {
            registration.close();
        }

        // The eventfd poll never completes on its own, so it would hold back the drain below and so all requests that
        // are submitted after it. Cancel it, run() submits a new one once the drain completed.
        cancelEventFdPoll(submissionQueue);

        // Make sure that submitAndGet() below returns even if nothing else completes. This must be submitted
        // before the drain, as the drain holds back all requests after it until everything before it completed.
        submissionQueue.addNop((byte) 0, NOP_TOKEN);

        // Ensure all previously submitted IOs get to complete before tearing down everything.
        submitDrain(submissionQueue);

        // Submit everything and wait until we could drain i.
        submissionQueue.submitAndGet();

        while (completionQueue.hasCompletions()) {
            processCompletionsAndHandleOverflow(submissionQueue, completionQueue, completionCallback);
            if (submissionQueue.count() > 0) {
                submissionQueue.submitAndGetNow();
            }
        }
    }

    @Override
    public void destroy() {
        SubmissionQueue submissionQueue = ringBuffer.ioUringSubmissionQueue();
        CompletionQueue completionQueue = ringBuffer.ioUringCompletionQueue();
        closeWakeup();
        // Try to drain all the IO from the queue first, but only wait for 200 milliseconds on this.
        // The drain submitted by prepareToDestroy() may also still be pending, we wait for all of them.
        //
        // We don't use an IORING_OP_LINK_TIMEOUT that is linked to the drain NOP here: the NOP is only issued once all
        // previous requests completed, and the linked timeout is only armed when the NOP is issued. So it would not
        // limit how long we wait for the drain at all.
        submitDrain(submissionQueue);
        long deadlineNanos = System.nanoTime() + DESTROY_DRAIN_TIMEOUT_NANOS;
        long remainingNanos = DESTROY_DRAIN_TIMEOUT_NANOS;
        do {
            submitAndWaitWithTimeout(submissionQueue, remainingNanos);
            completionQueue.process(completionCallback);
            remainingNanos = deadlineNanos - System.nanoTime();
        } while (pendingDrains > 0 && remainingNanos > 0);
        for (IoUringBufferRing ioUringBufferRing : registeredIoUringBufferRing.values()) {
            ioUringBufferRing.close();
        }
        completeRingClose();
    }

    private void submitDrain(SubmissionQueue submissionQueue) {
        submissionQueue.addNop((byte) Native.IOSQE_IO_DRAIN, RINGFD_TOKEN);
        pendingDrains++;
    }

    // Stop other threads from waking us up. The wakeup gate makes sure that no other thread still sends a wakeup once
    // we close the ring and the eventfd, as their fd numbers may be reused. Neither the eventfd poll nor the wakeups
    // that are posted to the ring make the kernel write to our memory, so there is nothing we need to wait for here.
    // Completions that still arrive are ignored, and the kernel cancels the eventfd poll when we close the ring.
    private void closeWakeup() {
        assert !wakeupClosing;
        wakeupClosing = true;
        wakeupPending.set(true);
        // The eventfd poll would hold back the drain that destroy() submits. As wakeupClosing is set, its completion
        // does not submit a new one.
        cancelEventFdPoll(ringBuffer.ioUringSubmissionQueue());
    }

    private void cancelEventFdPoll(SubmissionQueue submissionQueue) {
        if (eventfdPollArmed) {
            // We don't care about the result of the cancel itself. We only submit the poll if no drain is pending, see
            // canSubmitEventFdPoll(), so the poll is not held back and the kernel can find it.
            submissionQueue.addCancel(WAKEUP_TOKEN, NOP_TOKEN);
        }
    }

    // Visible for testing.
    boolean isEventFdPollArmed() {
        return eventfdPollArmed;
    }

    // Visible for testing.
    int pendingDrains() {
        return pendingDrains;
    }

    private void completeRingClose() {
        if (closeCompleted) {
            // already done.
            return;
        }
        closeCompleted = true;
        // Close the gate before we close the ring and the eventfd, so no other thread is still sending a wakeup to
        // either of them. Otherwise the wakeup could hit an unrelated fd that reuses the same number.
        closeWakeupGate();
        ringBuffer.close();
        if (eventfd != null) {
            try {
                eventfd.close();
            } catch (IOException e) {
                logger.warn("Failed to close eventfd", e);
            }
        }
        iovArray.release();
    }

    @Override
    public IoRegistration register(IoHandle handle) throws Exception {
        IoUringIoHandle ioHandle = cast(handle);
        if (shuttingDown) {
            throw new IllegalStateException("IoUringIoHandler is shutting down");
        }
        int startId = nextRegistrationId;
        DefaultIoUringIoRegistration registration = new DefaultIoUringIoRegistration(executor, ioHandle);
        for (;;) {
            int id = nextRegistrationId();
            DefaultIoUringIoRegistration old = registrations.put(id, registration);
            if (old != null) {
                assert old.handle != registration.handle;
                registrations.put(id, old);
                if (nextRegistrationId == startId) {
                    throw new IllegalStateException("registration id space exhausted");
                }
            } else {
                registration.setId(id);
                ioHandle.registered();
                break;
            }
        }

        return registration;
    }

    private int nextRegistrationId() {
        //registrationId must stay positive because id > 0
        //it is used to distinguish normal fast-path completions from non-registration tokens.
        int id = nextRegistrationId;
        nextRegistrationId = id == Integer.MAX_VALUE ? 1 : id + 1;
        return id;
    }

    private final class DefaultIoUringIoRegistration implements IoRegistration {
        private final AtomicBoolean canceled = new AtomicBoolean();
        private final ThreadAwareExecutor executor;
        private final IoUringIoEvent event = new IoUringIoEvent(0, 0, (byte) 0, 0L);
        final IoUringIoHandle handle;

        private boolean removeLater;
        private int outstandingCompletions;
        private int id;

        DefaultIoUringIoRegistration(ThreadAwareExecutor executor, IoUringIoHandle handle) {
            this.executor = executor;
            this.handle = handle;
        }

        void setId(int id) {
            this.id = id;
        }

        @Override
        public long submit(IoOps ops) {
            IoUringIoOps ioOps = (IoUringIoOps) ops;
            if (!isValid()) {
                return INVALID_ID;
            }
            if ((ioOps.flags() & Native.IOSQE_CQE_SKIP_SUCCESS) != 0) {
                // Because we expect at least 1 completion per submission we can't support IOSQE_CQE_SKIP_SUCCESS
                // as it will only produce a completion on failure.
                throw new IllegalArgumentException("IOSQE_CQE_SKIP_SUCCESS not supported");
            }
            long userData = ioOps.userData();
            // Use the fast path when the full submission can still be encoded into packed UserData.
            if (canUseFastPath(userData)) {
                long packedSeq = UserData.encode(id, ioOps.opcode(), (short) userData);
                if (executor.isExecutorThread(Thread.currentThread())) {
                    submitFastPath0(ioOps, packedSeq);
                } else {
                    executor.execute(() -> submitFastPath0(ioOps, packedSeq));
                }
                return packedSeq;
            }
            long token = pendingOps.nextToken();
            if (executor.isExecutorThread(Thread.currentThread())) {
                submitSlowPath0(ioOps, token, userData);
            } else {
                executor.execute(() -> submitSlowPath0(ioOps, token, userData));
            }
            return token;
        }

        private void submitFastPath0(IoUringIoOps ioOps, long seq) {
            ringBuffer.ioUringSubmissionQueue().enqueueSqe(ioOps.opcode(), ioOps.flags(), ioOps.ioPrio(),
                    ioOps.fd(), ioOps.union1(), ioOps.union2(), ioOps.len(), ioOps.union3(), seq,
                    ioOps.union4(), ioOps.personality(), ioOps.union5(), ioOps.union6()
            );
            outstandingCompletions++;
        }

        private void submitSlowPath0(IoUringIoOps ioOps, long token, long userData) {
            pendingOps.registerNormal(token, id, ioOps.opcode(), userData);
            ringBuffer.ioUringSubmissionQueue().enqueueSqe(ioOps.opcode(), ioOps.flags(), ioOps.ioPrio(),
                    ioOps.fd(), ioOps.union1(), ioOps.union2(), ioOps.len(), ioOps.union3(), token,
                    ioOps.union4(), ioOps.personality(), ioOps.union5(), ioOps.union6()
            );
            outstandingCompletions++;
        }

        private boolean canUseFastPath(long userData) {
            return ((short) userData) == userData;
        }

        private int fd() {
            if (handle instanceof AbstractIoUringChannel) {
                return ((AbstractIoUringChannel) handle).fd().intValue();
            }
            return -1;
        }

        @SuppressWarnings("unchecked")
        @Override
        public <T> T attachment() {
            return (T) IoUringIoHandler.this;
        }

        @Override
        public boolean isValid() {
            return !canceled.get();
        }

        @Override
        public boolean cancel() {
            if (!canceled.compareAndSet(false, true)) {
                // Already cancelled.
                return false;
            }
            if (executor.isExecutorThread(Thread.currentThread())) {
                tryRemove();
            } else {
                executor.execute(this::tryRemove);
            }
            return true;
        }

        private void tryRemove() {
            if (outstandingCompletions > 0) {
                // We have some completions outstanding, we will remove the id <-> registration mapping
                // once these are done.
                removeLater = true;
                return;
            }
            remove();
        }

        private void remove() {
            DefaultIoUringIoRegistration old = registrations.remove(id);
            assert old == this;
            handle.unregistered();
        }

        void close() {
            // Closing the handle will also cancel the registration.
            // It's important that we not manually cancel as close() might need to submit some work to the ring.
            assert executor.isExecutorThread(Thread.currentThread());
            try {
                handle.close();
            } catch (Exception e) {
                logger.debug("Exception during closing " + handle, e);
            }
        }

        void handle(int res, int flags, byte op, long userData, ByteBuffer extraCqeData) {
            event.update(res, flags, op, userData, extraCqeData);
            handle.handle(this, event);
            // Only decrement outstandingCompletions if IORING_CQE_F_MORE is not set as otherwise we know that we will
            // receive more completions for the initial request.
            if ((flags & Native.IORING_CQE_F_MORE) == 0 && --outstandingCompletions == 0 && removeLater) {
                // No more outstanding completions, remove the registration now.
                removeLater = false;
                remove();
            }
        }
    }

    private static IoUringIoHandle cast(IoHandle handle) {
        if (handle instanceof IoUringIoHandle) {
            return (IoUringIoHandle) handle;
        }
        throw new IllegalArgumentException("IoHandle of type " + StringUtil.simpleClassName(handle) + " not supported");
    }

    @Override
    public void wakeup() {
        if (!executor.isExecutorThread(Thread.currentThread()) &&
            !wakeupPending.getAndSet(true)) {
            // Reserve a writer slot so the event-loop thread cannot close the ring or the eventfd while we are in
            // the middle of sending the wakeup. If the gate has already been closed (loop is being destroyed),
            // simply drop the wakeup: there is no loop left to wake up, and writing to a closed (and
            // possibly recycled) fd would either throw EBADF or, worse, hit an unrelated fd.
            int s;
            do {
                s = wakeupWriters.get();
                if ((s & WAKEUP_CLOSED) != 0) {
                    return;
                }
            } while (!wakeupWriters.compareAndSet(s, s + 1));
            try {
                if (msgRingWakeup) {
                    if (ringEnabled) {
                        sendMsgRingWakeup();
                    } else {
                        // initialize() was not called yet, so the event loop is not running and there is nothing to
                        // wake up. It will run its tasks once it started. Reset the flag, so we send the next wakeup.
                        wakeupPending.set(false);
                    }
                } else {
                    // write to the eventfd which will then trigger an eventfd poll completion.
                    Native.eventFdWrite(eventfd.intValue(), 1L);
                }
            } finally {
                wakeupWriters.decrementAndGet();
            }
        }
    }

    private void sendMsgRingWakeup() {
        int res = Native.ioUringSendMsgRing(wakeupRingFd, WAKEUP_TOKEN, 0);
        if (res < 0) {
            // This should not happen. It fails if the event loop thread already exited (-EOWNERDEAD), in which case
            // there is nothing to wake up, or if the kernel is out of memory (-ENOMEM, -EOVERFLOW), in which case this
            // wakeup is lost. Reset the flag, so at least the next wakeup is sent again.
            wakeupPending.set(false);
            // If the event loop thread exited, every following wakeup fails the same way. Only warn once.
            if (!wakeupFailureLogged.getAndSet(true)) {
                logger.warn("Failed to wake up ring {}: {}", wakeupRingFd, Errors.newIOException(
                        "io_uring_register(IORING_REGISTER_SEND_MSG_RING)", res).getMessage());
            } else if (logger.isDebugEnabled()) {
                logger.debug("Failed to wake up ring {}: {}", wakeupRingFd, Errors.newIOException(
                        "io_uring_register(IORING_REGISTER_SEND_MSG_RING)", res).getMessage());
            }
        }
    }

    private void closeWakeupGate() {
        int s;
        do {
            s = wakeupWriters.get();
        } while (!wakeupWriters.compareAndSet(s, s | WAKEUP_CLOSED));
        // Wait for any thread still sending a wakeup to leave. This is a single write(2) on an eventfd or
        // io_uring_register(2) syscall, so this spin is bounded to a few microseconds in practice.
        while ((wakeupWriters.get() & ~WAKEUP_CLOSED) != 0) {
            Thread.onSpinWait();
        }
    }

    @Override
    public boolean isCompatible(Class<? extends IoHandle> handleType) {
        return IoUringIoHandle.class.isAssignableFrom(handleType);
    }

    IovArray iovArray() {
        if (iovArray.isFull()) {
            // Submit so we can reuse the iovArray.
            submitAndClearNow(ringBuffer.ioUringSubmissionQueue());
            // Without anything to submit all the entries were submitted already, so they can be reused too.
            iovArray.clear();
        }
        IovArray next = iovArray.next();
        return next;
    }

    /**
     * {@code byte[]} that can be used as temporary storage to encode the ipv4 address
     */
    byte[] inet4AddressArray() {
        return inet4AddressArray;
    }

    /**
     * {@code byte[]} that can be used as temporary storage to encode the ipv6 address
     */
    byte[] inet6AddressArray() {
        return inet6AddressArray;
    }

    /**
     * Create a new {@link IoHandlerFactory} that can be used to create {@link IoUringIoHandler}s.
     *
     * @return factory
     */
    public static IoHandlerFactory newFactory() {
        return newFactory(new IoUringIoHandlerConfig());
    }

    /**
     * Create a new {@link IoHandlerFactory} that can be used to create {@link IoUringIoHandler}s.
     * Each {@link IoUringIoHandler} will use a ring of size {@code ringSize}.
     *
     * @param  ringSize     the size of the ring.
     * @return              factory
     */
    public static IoHandlerFactory newFactory(int ringSize) {
        IoUringIoHandlerConfig configuration = new IoUringIoHandlerConfig();
        configuration.setRingSize(ringSize);
        return eventLoop -> new IoUringIoHandler(eventLoop, configuration);
    }

    /**
     * Create a new {@link IoHandlerFactory} that can be used to create {@link IoUringIoHandler}s.
     * Each {@link IoUringIoHandler} will use same option
     * @param config the io_uring configuration
     * @return factory
     */
    public static IoHandlerFactory newFactory(IoUringIoHandlerConfig config) {
        IoUring.ensureAvailability();
        final IoUringIoHandlerConfig copy = ObjectUtil.checkNotNull(config, "config").verifyAndClone();
        return new IoHandlerFactory() {
            @Override
            public IoHandler newHandler(ThreadAwareExecutor eventLoop) {
                return new IoUringIoHandler(eventLoop, copy);
            }

            @Override
            public boolean isChangingThreadSupported() {
                return !copy.singleIssuer();
            }
        };
    }
}
