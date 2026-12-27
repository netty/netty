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

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufHolder;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.AbstractChannel;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.ConnectTimeoutException;
import io.netty.channel.EventLoop;
import io.netty.channel.IoEvent;
import io.netty.channel.IoEventLoop;
import io.netty.channel.IoRegistration;
import io.netty.channel.RecvByteBufAllocator;
import io.netty.channel.ServerChannel;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.channel.socket.ChannelInputShutdownReadComplete;
import io.netty.channel.socket.SocketChannelConfig;
import io.netty.channel.unix.Buffer;
import io.netty.channel.unix.DomainSocketAddress;
import io.netty.channel.unix.Errors;
import io.netty.channel.unix.FileDescriptor;
import io.netty.channel.unix.IovArray;
import io.netty.channel.unix.UnixChannel;
import io.netty.channel.unix.UnixChannelUtil;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ReferenceCounted;
import io.netty.util.concurrent.PromiseNotifier;
import io.netty.util.internal.CleanableDirectBuffer;
import io.netty.util.internal.StringUtil;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.AlreadyConnectedException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ConnectionPendingException;
import java.nio.channels.NotYetConnectedException;
import java.nio.channels.UnresolvedAddressException;
import java.util.Collections;
import java.util.List;
import java.util.StringJoiner;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static io.netty.channel.unix.Errors.ERRNO_EINPROGRESS_NEGATIVE;
import static io.netty.channel.unix.Errors.ERROR_EALREADY_NEGATIVE;
import static io.netty.channel.unix.UnixChannelUtil.computeRemoteAddr;
import static io.netty.util.internal.ObjectUtil.checkNotNull;
import static io.netty.util.internal.StringUtil.className;


abstract class AbstractIoUringChannel extends AbstractChannel implements UnixChannel {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(AbstractIoUringChannel.class);
    final LinuxSocket socket;
    protected volatile boolean active;

    // Different masks for outstanding I/O operations.
    private static final int POLL_IN_SCHEDULED = 1;
    private static final int POLL_OUT_SCHEDULED = 1 << 2;
    private static final int POLL_RDHUP_SCHEDULED = 1 << 3;

    // The data of the user_data of each kind of poll. A channel has at most one poll of each kind in flight, and the
    // user_data also holds the registration id and the opcode, so these tell the polls of a channel apart, in their
    // completions and in their cancellation.
    private static final short POLL_IN_DATA = 1;
    private static final short POLL_OUT_DATA = 2;
    private static final short POLL_RDHUP_DATA = 3;
    private static final int WRITE_SCHEDULED = 1 << 4;
    private static final int READ_SCHEDULED = 1 << 5;
    private static final int CONNECT_SCHEDULED = 1 << 6;

    private short opsId = Short.MIN_VALUE;

    private long pollInId;
    private long pollOutId;
    private long pollRdhupId;
    private long connectId;

    // A byte is enough for now.
    private byte ioState;

    // It's possible that multiple read / writes are issued. We need to keep track of these.
    // Let's limit the amount of pending writes and reads by Short.MAX_VALUE. Maybe Byte.MAX_VALUE would also be good
    // enough but let's be a bit more flexible for now.
    private short numOutstandingWrites;
    // A value of -1 means that multi-shot is used and so reads will be issued as long as the request is not canceled.
    private short numOutstandingReads;

    private boolean readPending;
    // Set if read() was called while handling a completion that was not the last one of the outstanding reads (which
    // is possible if reads are batched, like for datagrams). In this case readPending is still set for the reads that
    // are in flight, so the request would be lost once the last completion resets readPending.
    private boolean readRequestedDuringRead;
    private boolean inReadComplete;
    private boolean socketHasMoreData;

    private static final class DelayedClose {
        private final ChannelPromise promise;
        private final Throwable cause;
        private final ClosedChannelException closeCause;

        DelayedClose(ChannelPromise promise, Throwable cause, ClosedChannelException closeCause) {
            this.promise = promise;
            this.cause = cause;
            this.closeCause = closeCause;
        }
    }
    private DelayedClose delayedClose;
    private boolean inputClosedSeenErrorOnRead;

    /**
     * The future of the current connection attempt.  If not null, subsequent connection attempts will fail.
     */
    private ChannelPromise connectPromise;
    private ScheduledFuture<?> connectTimeoutFuture;

    // How long to wait before the poll that watches for a reset is armed again, if the kernel completed it directly
    // because of a state it reports for as long as it lasts (like POLLRDHUP). Only used if multishot polls can't be
    // used, as a multishot poll is edge-triggered and so does not complete over and over again.
    private static final long RESET_WATCH_RETRY_MILLIS = 5000;
    private ScheduledFuture<?> resetWatchRetryFuture;
    // true if the poll in the POLLRDHUP slot is the one that watches for a reset (and not the one for the FIN).
    private boolean watchingForReset;
    private SocketAddress requestedRemoteAddress;
    private CleanableDirectBuffer cleanable;
    private ByteBuffer remoteAddressMemory;
    private MsgHdrMemoryArray msgHdrMemoryArray;

    // The initial data of a TCP_FASTOPEN_CONNECT and the number of its bytes that were sent. These bytes are only
    // removed from the ChannelOutboundBuffer once the connect is complete, so listeners of the initial write see an
    // active channel.
    private ChannelOutboundBuffer fastOpenOutboundBuffer;
    private Object fastOpenData;
    private long fastOpenBytes;

    private IoRegistration registration;

    private volatile SocketAddress local;
    private volatile SocketAddress remote;

    AbstractIoUringChannel(final Channel parent, LinuxSocket socket, boolean active) {
        super(parent);
        this.socket = checkNotNull(socket, "fd");

        if (active) {
            // Directly cache the remote and local addresses
            // See https://github.com/netty/netty/issues/2359
            this.active = true;
            this.local = socket.localAddress();
            this.remote = socket.remoteAddress();
        }

        logger.trace("Create {} Socket: {}", this instanceof ServerChannel ? "Server" : "Channel", socket.intValue());
    }

    AbstractIoUringChannel(Channel parent, LinuxSocket fd, SocketAddress remote) {
        super(parent);
        this.socket = checkNotNull(fd, "fd");
        this.active = true;

        // Directly cache the remote and local addresses
        // See https://github.com/netty/netty/issues/2359
        this.remote = remote;
        this.local = fd.localAddress();
    }

    // Called once a Channel changed from AUTO_READ=true to AUTO_READ=false
    final void autoReadCleared() {
        if (!isRegistered()) {
            return;
        }
        IoRegistration registration = this.registration;
        if (registration == null || !registration.isValid()) {
            return;
        }
        if (eventLoop().inEventLoop()) {
            clearRead();
        } else {
            eventLoop().execute(this::clearRead);
        }
    }

    private void clearRead() {
        assert eventLoop().inEventLoop();
        readPending = false;
        readRequestedDuringRead = false;
        IoRegistration registration = this.registration;
        if (registration == null || !registration.isValid()) {
            return;
        }
        // Also cancel all outstanding reads as the user did signal there is no more desire to read.
        cancelOutstandingReads(registration(), numOutstandingReads);
    }

    /**
     * Returns the next id that should be used when submitting {@link IoUringIoOps}.
     *
     * @return  opsId
     */
    protected final short nextOpsId() {
        short id = opsId++;

        // We use 0 for "none".
        if (id == 0) {
            id = opsId++;
        }
        return id;
    }

    public final boolean isOpen() {
        return socket.isOpen();
    }

    @Override
    public boolean isActive() {
        return active;
    }

    @Override
    public final FileDescriptor fd() {
        return socket;
    }

    private AbstractUringUnsafe ioUringUnsafe() {
        return (AbstractUringUnsafe) unsafe();
    }

    @Override
    protected boolean isCompatible(final EventLoop loop) {
        return loop instanceof IoEventLoop && ((IoEventLoop) loop).isCompatible(AbstractUringUnsafe.class);
    }

    protected final ByteBuf newDirectBuffer(ByteBuf buf) {
        return newDirectBuffer(buf, buf);
    }

    protected boolean allowMultiShotPollIn() {
        return IoUring.isPollAddMultishotEnabled();
    }

    protected final ByteBuf newDirectBuffer(Object holder, ByteBuf buf) {
        final int readableBytes = buf.readableBytes();
        if (readableBytes == 0) {
            ReferenceCountUtil.release(holder);
            return Unpooled.EMPTY_BUFFER;
        }

        final ByteBufAllocator alloc = alloc();
        if (alloc.isDirectBufferPooled()) {
            return newDirectBuffer0(holder, buf, alloc, readableBytes);
        }

        final ByteBuf directBuf = ByteBufUtil.threadLocalDirectBuffer();
        if (directBuf == null) {
            return newDirectBuffer0(holder, buf, alloc, readableBytes);
        }

        directBuf.writeBytes(buf, buf.readerIndex(), readableBytes);
        ReferenceCountUtil.safeRelease(holder);
        return directBuf;
    }

    private static ByteBuf newDirectBuffer0(Object holder, ByteBuf buf, ByteBufAllocator alloc, int capacity) {
        final ByteBuf directBuf = alloc.directBuffer(capacity);
        directBuf.writeBytes(buf, buf.readerIndex(), capacity);
        ReferenceCountUtil.safeRelease(holder);
        return directBuf;
    }

    /**
     * Cancel all outstanding reads
     *
     * @param registration          the {@link IoRegistration}.
     * @param numOutstandingReads   the number of outstanding reads, or {@code -1} if multi-shot was used.
     */
    protected abstract void cancelOutstandingReads(IoRegistration registration, int numOutstandingReads);

    /**
     * Cancel all outstanding writes
     *
     * @param registration          the {@link IoRegistration}.
     * @param numOutstandingWrites  the number of outstanding writes.
     */
    protected abstract void cancelOutstandingWrites(IoRegistration registration, int numOutstandingWrites);

    @Override
    protected void doDisconnect() throws Exception {
    }

    private void freeRemoteAddressMemory() {
        if (remoteAddressMemory != null) {
            cleanable.clean();
            cleanable = null;
            remoteAddressMemory = null;
        }
    }

    final MsgHdrMemory writeMsgHdr() {
        if (msgHdrMemoryArray == null) {
            msgHdrMemoryArray = new MsgHdrMemoryArray((short) 1);
        }
        return msgHdrMemoryArray.hdr(0);
    }

    private void freeMsgHdrArray() {
        if (msgHdrMemoryArray != null) {
            msgHdrMemoryArray.release();
            msgHdrMemoryArray = null;
        }
    }

    @Override
    protected void doClose() throws Exception {
        active = false;

        if (registration != null) {
            if (socket.markClosed()) {
                int fd = fd().intValue();
                IoUringIoOps ops = IoUringIoOps.newClose(fd, (byte) 0, nextOpsId());
                registration.submit(ops);
            }
        } else {
            // This one was never registered just use a syscall to close.
            socket.close();
            ioUringUnsafe().unregistered();
        }
    }

    @Override
    protected final void doShutdownOutput() throws Exception {
        // The initial data that was sent by TCP_FASTOPEN_CONNECT must not be failed when shutting down the output.
        removeFastOpenData();
        // AbstractUnsafe has already cleared outboundBuffer and fails flushed messages after this method returns.
        AbstractUringUnsafe unsafe = ioUringUnsafe();
        unsafe.prepareToDiscardOutboundMessages(unsafe.originalOutboundBuffer);
        doShutdownOutput0();
    }

    /**
     * Removes the bytes that were sent by a TCP_FASTOPEN_CONNECT from the {@link ChannelOutboundBuffer} if the
     * channel was connected, and forgets about them otherwise. Must be called before the
     * {@link ChannelOutboundBuffer} is written or its messages are failed.
     */
    private void removeFastOpenData() {
        ChannelOutboundBuffer in = fastOpenOutboundBuffer;
        if (in == null) {
            return;
        }
        Object data = fastOpenData;
        long bytes = fastOpenBytes;
        fastOpenOutboundBuffer = null;
        fastOpenData = null;
        fastOpenBytes = 0;
        if (bytes > 0 && isActive() && in.current() == data) {
            in.removeBytes(bytes);
        }
    }

    /**
     * Performs the actual output shutdown. Overridden by subclasses that support it.
     */
    protected void doShutdownOutput0() throws Exception {
        super.doShutdownOutput();
    }

    @Override
    protected final void doBeginRead() {
        if (inputClosedSeenErrorOnRead) {
            // We did see an error while reading and so closed the input. Stop reading.
            return;
        }
        if (readPending) {
            // We already have a read pending.
            if (inReadComplete && numOutstandingReads > 0) {
                // We are handling one of multiple outstanding completions (the last one has numOutstandingReads == 0
                // and multi-shot uses -1), so the read is still pending for the remaining ones. Remember that the
                // user wants to read again, as the user may have requested this read in a channelRead(...) call and
                // we reset readPending once the last completion is handled.
                // This must not be done while the last completion is handled: the flag was consumed already and it
                // would stay set, which triggers a read the user did not request once the next batch is done.
                readRequestedDuringRead = true;
            }
            return;
        }
        readPending = true;
        if (inReadComplete || !isActive()) {
            // We are currently in the readComplete(...) callback which might issue more reads by itself.
            // If readComplete(...) will not issue more reads itself it will pick up the readPending flag, reset it and
            // call doBeginReadNow().
            return;
        }
        doBeginReadNow();
    }

    private void doBeginReadNow() {
        if (inputClosedSeenErrorOnRead) {
            // We did see an error while reading and so closed the input.
            return;
        }
        if (!isPollInFirst() ||
                // If the socket was not empty, and we stopped reading we need to ensure we just force the
                // read as POLLIN might be edge-triggered (in case of POLL_ADD_MULTI).
                socketHasMoreData) {
            // If the socket is blocking we will directly call scheduleFirstReadIfNeeded() as we can use FASTPOLL.
            ioUringUnsafe().scheduleFirstReadIfNeeded();
        } else if ((ioState & POLL_IN_SCHEDULED) == 0) {
            ioUringUnsafe().schedulePollIn();
        }
    }

    @Override
    protected void doWrite(ChannelOutboundBuffer in) {
        scheduleWriteIfNeeded(in, true);
    }

    protected void scheduleWriteIfNeeded(ChannelOutboundBuffer in, boolean submitAndRunNow) {
        if ((ioState & WRITE_SCHEDULED) != 0) {
            return;
        }
        if (scheduleWrite(in) > 0) {
            ioState |= WRITE_SCHEDULED;
            if (submitAndRunNow && !isWritable()) {
                submitAndRunNow();
            }
        }
    }

    protected void submitAndRunNow() {
        // NOOP
    }

    private int scheduleWrite(ChannelOutboundBuffer in) {
        if (delayedClose != null || numOutstandingWrites == Short.MAX_VALUE) {
            return 0;
        }
        if (in == null) {
            return 0;
        }

        int msgCount = in.size();
        if (msgCount == 0) {
            return 0;
        }
        Object msg = in.current();

        int scheduled;
        if (msgCount > 1 && in.current() instanceof ByteBuf) {
            scheduled = ioUringUnsafe().scheduleWriteMultiple(in);
        } else if (msg instanceof ByteBuf && ((ByteBuf) msg).nioBufferCount() > 1 ||
                    (msg instanceof ByteBufHolder && ((ByteBufHolder) msg).content().nioBufferCount() > 1)) {
            // We also need some special handling for CompositeByteBuf
            scheduled = ioUringUnsafe().scheduleWriteMultiple(in);
        } else {
            scheduled = ioUringUnsafe().scheduleWriteSingle(msg);
        }
        // A zero return means the write could not be scheduled: registration.submit(...) failed because the
        // registration is no longer valid, a FileRegion's open() threw, or transferTo(...) produced no bytes or
        // threw. numOutstandingWrites is a short, so guard the narrowing before it happens: a future
        // scheduleWriteSingle/scheduleWriteMultiple override that batches more writes than a short can hold must
        // not silently wrap around.
        assert scheduled <= Short.MAX_VALUE;
        numOutstandingWrites = (short) scheduled;
        return numOutstandingWrites;
    }

    protected final IoRegistration registration() {
        assert registration != null;
        return registration;
    }

    private void schedulePollOut() {
        pollOutId = schedulePollAdd(POLL_OUT_SCHEDULED, Native.POLLOUT, false, POLL_OUT_DATA);
    }

    final void schedulePollRdHup() {
        pollRdhupId = schedulePollAdd(POLL_RDHUP_SCHEDULED, Native.POLLRDHUP, false, POLL_RDHUP_DATA);
    }

    protected abstract boolean isStreamSocket();

    private long schedulePollAdd(int ioMask, int mask, boolean multishot, short data) {
        assert (ioState & ioMask) == 0;
        if (delayedClose != null) {
            // A pending close has already cancelled the polls, so nothing would cancel a new one, and it would keep
            // the socket open after its fd is closed.
            return 0;
        }
        int fd = fd().intValue();
        IoRegistration registration = registration();
        IoUringIoOps ops = IoUringIoOps.newPollAdd(
                fd, (byte) 0, mask, multishot ? Native.IORING_POLL_ADD_MULTI : 0, data);
        long id = registration.submit(ops);
        if (id != 0) {
            ioState |= (byte) ioMask;
        }
        return id;
    }

    final void resetCachedAddresses() {
        local = socket.localAddress();
        remote = socket.remoteAddress();
    }

    // Write completions may carry an id that fell back out of the short range, so they get the untruncated
    // user_data. Connect completions always submit a short id, but connectComplete(...) takes a long to stay
    // consistent with writeComplete(...), so it is also handed the untruncated value. The remaining completions
    // (read, poll, cancel) only ever submit short ids, so narrowUserData(...) below asserts and narrows those.
    private static short narrowUserData(long userData) {
        assert userData == (short) userData : "user_data does not fit a short: " + userData;
        return (short) userData;
    }

    protected abstract class AbstractUringUnsafe extends AbstractUnsafe implements IoUringIoHandle {
        private IoUringRecvByteAllocatorHandle allocHandle;
        private boolean closed;
        private boolean socketIsEmpty;
        private ChannelPromise deregisterPromise;
        // Only one primary write batch is submitted at a time. Notifications belong to older zero-copy writes.
        final WriteOpsSnapshot currentWrite = new WriteOpsSnapshot();
        // Never null, unlike outboundBuffer(). Only used to retain in-flight writes after shutdownOutput().
        final ChannelOutboundBuffer originalOutboundBuffer = outboundBuffer();
        // References retained before outbound messages are released. Non-null until the batch completes,
        // even when empty, so subsequent completions no longer consume the outbound queue.
        List<ReferenceCounted> retainedWriteBuffers;

        final long submitWrite(IoUringIoOps ops) {
            long id = registration().submit(ops);
            if (id != 0) {
                currentWrite.copyFrom(ops);
            }
            return id;
        }

        // Must be called before AbstractUnsafe fails flushed messages that in-flight writes may still use.
        final void prepareToDiscardOutboundMessages(ChannelOutboundBuffer buffer) {
            if (retainedWriteBuffers != null || (ioState & WRITE_SCHEDULED) == 0) {
                return;
            }
            retainedWriteBuffers = numOutstandingWrites != 0 ? retainWriteBuffers(buffer) :
                    Collections.<ReferenceCounted>emptyList();
        }

        List<ReferenceCounted> retainWriteBuffers(ChannelOutboundBuffer buffer) {
            return Collections.emptyList();
        }

        void releaseWriteBuffers(List<ReferenceCounted> buffers, long data) {
            for (ReferenceCounted buffer : buffers) {
                ReferenceCountUtil.safeRelease(buffer);
            }
        }

        /**
         * Schedule the write of multiple messages in the {@link ChannelOutboundBuffer} and returns the number of
         * {@link #writeComplete(byte, int, int, long)} calls that are expected because of the scheduled write.
         */
        protected abstract int scheduleWriteMultiple(ChannelOutboundBuffer in);

        /**
         * Schedule the write of a single message and returns the number of
         * {@link #writeComplete(byte, int, int, long)} calls that are expected because of the scheduled write.
         */
        protected abstract int scheduleWriteSingle(Object msg);

        @Override
        public final void handle(IoRegistration registration, IoEvent ioEvent) {
            IoUringIoEvent event = (IoUringIoEvent) ioEvent;
            byte op = event.opcode();
            int res = event.res();
            int flags = event.flags();
            long userData = event.userData();
            switch (op) {
                case Native.IORING_OP_RECV:
                case Native.IORING_OP_ACCEPT:
                case Native.IORING_OP_RECVMSG:
                case Native.IORING_OP_READ:
                    readComplete(op, res, flags, narrowUserData(userData));
                    break;
                case Native.IORING_OP_WRITEV:
                case Native.IORING_OP_SEND:
                case Native.IORING_OP_SENDMSG:
                case Native.IORING_OP_WRITE:
                case Native.IORING_OP_SPLICE:
                case Native.IORING_OP_SEND_ZC:
                case Native.IORING_OP_SENDMSG_ZC:
                    writeComplete(op, res, flags, userData);
                    break;
                case Native.IORING_OP_POLL_ADD:
                    pollAddComplete(res, flags, narrowUserData(userData));
                    break;
                case Native.IORING_OP_ASYNC_CANCEL:
                    // We ignore the result of a cancel, as it's only best effort. Still make sure the kernel did
                    // accept the request, as otherwise an invalid request would go unnoticed.
                    assert res == 0 || res == Errors.ERRNO_ENOENT_NEGATIVE || res == Errors.ERROR_EALREADY_NEGATIVE :
                            "Unexpected result for cancel: " + res;
                    cancelComplete0(op, res, flags, narrowUserData(userData));
                    break;
                case Native.IORING_OP_CONNECT:
                    connectComplete(op, res, flags, userData);

                    break;
                case Native.IORING_OP_CLOSE:
                    if (res != Native.ERRNO_ECANCELED_NEGATIVE) {
                        if (delayedClose != null) {
                            delayedClose.promise.setSuccess();
                        }
                        closed = true;
                    }
                    break;
                default:
                    break;
            }

            // We delay the actual close if there is still a write or read scheduled, let's see if there
            // was a close that needs to be done now.
            handleDelayedClosed();

            if (ioState == 0 && (closed || !isRegistered())) {
                // Cancel the registration now.
                registration.cancel();
            }
        }

        @Override
        public void unregistered() {
            freeMsgHdrArray();
            freeRemoteAddressMemory();
            assert retainedWriteBuffers == null;

            // Check if we need to notify about the deregistration.
            if (deregisterPromise != null) {
                ChannelPromise promise = deregisterPromise;
                deregisterPromise = null;
                promise.setSuccess();
            }
        }

        private void handleDelayedClosed() {
            if (delayedClose != null && canCloseNow()) {
                closeNow();
            }
        }

        private void pollAddComplete(int res, int flags, short data) {
            // A completion belongs to the poll whose ops id it carries, and only completes that poll. Its result is
            // not always that poll's own event: it can be an error, such as -ECANCELED, or carry POLLRDHUP, which the
            // kernel reports with any poll. Read as a mask, it would complete other polls that are still armed, and
            // those would then never be cancelled.
            if ((ioState & POLL_IN_SCHEDULED) != 0 && data == POLL_IN_DATA) {
                pollIn(res, flags, data);
            } else if ((ioState & POLL_OUT_SCHEDULED) != 0 && data == POLL_OUT_DATA) {
                pollOut(res);
            } else if ((ioState & POLL_RDHUP_SCHEDULED) != 0 && data == POLL_RDHUP_DATA) {
                pollRdHup(res, flags);
                return;
            } else {
                // No armed poll carries this id, so there is no state left to update.
                logger.debug("{} ignoring the result {} of poll {}, which is not armed",
                        AbstractIoUringChannel.this, res, data);
                return;
            }
            if (res > 0 && (res & Native.POLLRDHUP) != 0) {
                handleRdHup();
            }
        }

        @Override
        public final void close() throws Exception {
            close(voidPromise());
        }

        @Override
        protected void close(ChannelPromise promise, Throwable cause, ClosedChannelException closeCause) {
            if (closeFuture().isDone()) {
                // Closed already before.
                safeSetSuccess(promise);
                return;
            }
            if (delayedClose == null) {
                // We have a write operation pending that should be completed asap.
                // We will do the actual close operation one this write result is returned as otherwise
                // we may get into trouble as we may close the fd while we did not process the write yet.
                delayedClose = new DelayedClose(promise.isVoid() ? newPromise() : promise, cause, closeCause);
            } else {
                delayedClose.promise.addListener(new PromiseNotifier<>(false, promise));
                return;
            }

            cancelResetWatchRetry();

            boolean cancelConnect = connectId != 0;
            try {
                ChannelPromise connectPromise = AbstractIoUringChannel.this.connectPromise;
                if (connectPromise != null) {
                    // Use tryFailure() instead of setFailure() to avoid the race against cancel().
                    connectPromise.tryFailure(new ClosedChannelException());
                    AbstractIoUringChannel.this.connectPromise = null;
                    cancelConnect = true;
                }

                cancelConnectTimeoutFuture();
            } finally {
                // It's important we cancel all outstanding connect, write and read operations now so
                // we will be able to process a delayed close if needed.
                cancelOps(cancelConnect);
            }

            if (canCloseNow()) {
                // Currently there are is no WRITE and READ scheduled so we can start to teardown the channel.
                closeNow();
            }
        }

        private boolean cancelOps(boolean cancelConnect) {
            if (registration == null || !registration.isValid()) {
                return false;
            }
            boolean cancelled = false;
            byte flags = (byte) 0;
            if ((ioState & POLL_RDHUP_SCHEDULED) != 0 && pollRdhupId != 0) {
                long id = registration.submit(
                        IoUringIoOps.newAsyncCancel(flags, pollRdhupId, Native.IORING_OP_POLL_ADD));
                assert id != 0;
                pollRdhupId = 0;
                cancelled = true;
            }
            if ((ioState & POLL_IN_SCHEDULED) != 0 && pollInId != 0) {
                long id = registration.submit(
                        IoUringIoOps.newAsyncCancel(flags, pollInId, Native.IORING_OP_POLL_ADD));
                assert id != 0;
                pollInId = 0;
                cancelled = true;
            }
            if ((ioState & POLL_OUT_SCHEDULED) != 0 && pollOutId != 0) {
                long id = registration.submit(
                        IoUringIoOps.newAsyncCancel(flags, pollOutId, Native.IORING_OP_POLL_ADD));
                assert id != 0;
                pollOutId = 0;
                cancelled = true;
            }
            if (cancelConnect && connectId != 0) {
                // Best effort to cancel the already submitted connect request.
                long id = registration.submit(IoUringIoOps.newAsyncCancel(flags, connectId, Native.IORING_OP_CONNECT));
                assert id != 0;
                connectId = 0;
                cancelled = true;
            }
            if (numOutstandingReads != 0 || numOutstandingWrites != 0) {
                cancelled = true;
            }
            cancelOutstandingReads(registration, numOutstandingReads);
            cancelOutstandingWrites(registration, numOutstandingWrites);
            return cancelled;
        }

        final boolean canCloseNow() {
            // Currently there are is no WRITE and READ scheduled, we can close the channel now without
            // problems related to re-ordering of completions.
            return canCloseNow0() && (ioState & (WRITE_SCHEDULED | READ_SCHEDULED)) == 0;
        }

        // Only called on a drain timeout. Use the channel's state instead of tracking every submitted SQE.
        final String describePendingOperations() {
            StringJoiner pending = new StringJoiner(", ").setEmptyValue("unknown");
            boolean writeScheduled = (ioState & WRITE_SCHEDULED) != 0;
            appendPendingReadsAndWrites(pending, (ioState & READ_SCHEDULED) != 0, writeScheduled);
            if ((ioState & (POLL_IN_SCHEDULED | POLL_OUT_SCHEDULED | POLL_RDHUP_SCHEDULED)) != 0) {
                pending.add(Native.opToStr(Native.IORING_OP_POLL_ADD));
            }
            // TCP Fast Open uses a single SENDMSG for the connect and the initial write.
            if ((ioState & CONNECT_SCHEDULED) != 0 && !(writeScheduled && isFastOpenWrite(currentWrite.opcode()))) {
                pending.add(Native.opToStr(Native.IORING_OP_CONNECT));
            }
            if (!isOpen() && !closed) {
                pending.add(Native.opToStr(Native.IORING_OP_CLOSE));
            }
            AbstractIoUringChannel channel = AbstractIoUringChannel.this;
            return StringUtil.simpleClassName(channel) + ' ' + channel +
                    (closed ? "" : ", socketFd=" + fd().intValue()) + ", pendingOps=[" + pending + ']';
        }

        abstract void appendPendingReadsAndWrites(StringJoiner pending, boolean readScheduled, boolean writeScheduled);

        protected boolean canCloseNow0() {
            return true;
        }

        private void closeNow() {
            super.close(newPromise(), delayedClose.cause, delayedClose.closeCause);
        }

        @Override
        protected final void flush0() {
            // Flush immediately only when there's no pending flush.
            // If there's a pending flush operation, event loop will call forceFlush() later,
            // and thus there's no need to call it now.
            if ((ioState & POLL_OUT_SCHEDULED) == 0) {
                ChannelOutboundBuffer in = outboundBuffer();
                if (in != null && !in.isEmpty() && !isActive()) {
                    // super.flush0() fails flushed messages when the channel is inactive.
                    prepareToDiscardOutboundMessages(in);
                }
                super.flush0();
            }
        }

        private void fulfillConnectPromise(ChannelPromise promise, Throwable cause) {
            if (promise == null) {
                // Closed via cancellation and the promise has been notified already.
                return;
            }

            // Use tryFailure() instead of setFailure() to avoid the race against cancel().
            promise.tryFailure(cause);
            closeIfClosed();
        }

        private void fulfillConnectPromise(ChannelPromise promise, boolean wasActive) {
            if (promise == null) {
                // Closed via cancellation and the promise has been notified already.
                return;
            }
            active = true;

            if (local == null) {
                local = socket.localAddress();
            }
            computeRemote();

            if (isStreamSocket()) {
                // Register POLLRDHUP
                schedulePollRdHup();
            }

            // Get the state as trySuccess() may trigger an ChannelFutureListener that will close the Channel.
            // We still need to ensure we call fireChannelActive() in this case.
            boolean active = isActive();

            // trySuccess() will return false if a user cancelled the connection attempt.
            boolean promiseSet = promise.trySuccess();

            // Regardless if the connection attempt was cancelled, channelActive() event should be triggered,
            // because what happened is what happened.
            if (!wasActive && active) {
                pipeline().fireChannelActive();
            }

            // If a user cancelled the connection attempt, close the channel, which is followed by channelInactive().
            if (!promiseSet) {
                close(voidPromise());
            }
        }

        @Override
        public final IoUringRecvByteAllocatorHandle recvBufAllocHandle() {
            if (allocHandle == null) {
                allocHandle = new IoUringRecvByteAllocatorHandle(
                        (RecvByteBufAllocator.ExtendedHandle) super.recvBufAllocHandle());
            }
            return allocHandle;
        }

        final void shutdownInput(boolean allDataRead) {
            logger.trace("shutdownInput Fd: {}", fd().intValue());
            if (!socket.isInputShutdown()) {
                if (isAllowHalfClosure(config())) {
                    try {
                        socket.shutdown(true, false);
                    } catch (IOException ignored) {
                        // We attempted to shutdown and failed, which means the input has already effectively been
                        // shutdown.
                        fireEventAndClose(ChannelInputShutdownEvent.INSTANCE);
                        return;
                    } catch (NotYetConnectedException ignore) {
                        // We attempted to shutdown and failed, which means the input has already effectively been
                        // shutdown.
                    }
                    pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
                } else {
                    // Handle this same way as if we did read all data so we don't schedule another read.
                    inputClosedSeenErrorOnRead = true;
                    close(voidPromise());
                    return;
                }
            }
            if (allDataRead && !inputClosedSeenErrorOnRead) {
                inputClosedSeenErrorOnRead = true;
                // Nothing reads from the socket anymore, so make sure we still notice if the connection is reset.
                watchForReset();
                pipeline().fireUserEventTriggered(ChannelInputShutdownReadComplete.INSTANCE);
            }
        }

        /**
         * Once the input of a half-closed {@link Channel} was shut down no read is scheduled anymore, and the
         * {@code POLLRDHUP} poll was consumed by the FIN. Nothing would notice that the connection is reset after
         * this, which would leak the {@link Channel} and its fd. Arm a poll that only reports the events poll always
         * reports ({@code POLLERR} and {@code POLLHUP}) to be able to close the {@link Channel} in this case.
         * <p>
         * The kernel completes a poll directly if the state it checks is already there, and {@code POLLRDHUP} is
         * reported for as long as the input is shut down. So a oneshot poll armed again from its completion would
         * spin. A multishot poll reports the current state once when it is armed and then stays armed, it only
         * completes again when the kernel wakes it up for one of the events it watches (POLLERR, POLLHUP and
         * POLLRDHUP), which is not the case for reads and writes. So it is used if possible. Otherwise the poll is
         * armed again after a delay.
         * <p>
         * The slot of the {@code POLLRDHUP} poll is re-used, so it is cancelled when the {@link Channel} is closed.
         */
        private void watchForReset() {
            if (inputClosedSeenErrorOnRead && (ioState & POLL_RDHUP_SCHEDULED) == 0 && fd().isOpen() &&
                    registration != null && registration.isValid() &&
                    socket.isInputShutdown() && isAllowHalfClosure(config())) {
                long id = schedulePollAdd(POLL_RDHUP_SCHEDULED, 0, IoUring.isPollAddMultishotEnabled(),
                        POLL_RDHUP_DATA);
                if (id != 0) {
                    pollRdhupId = id;
                    watchingForReset = true;
                }
            }
        }

        private void scheduleResetWatchRetry() {
            if (resetWatchRetryFuture != null || delayedClose != null) {
                return;
            }
            resetWatchRetryFuture = eventLoop().schedule(new Runnable() {
                @Override
                public void run() {
                    resetWatchRetryFuture = null;
                    watchForReset();
                }
            }, RESET_WATCH_RETRY_MILLIS, TimeUnit.MILLISECONDS);
        }

        private void cancelResetWatchRetry() {
            ScheduledFuture<?> future = resetWatchRetryFuture;
            if (future != null) {
                resetWatchRetryFuture = null;
                future.cancel(false);
            }
        }

        /**
         * Called when reading failed with an {@link IOException}, for example because the connection was reset or
         * timed out. The connection is broken at this point, so half-closing the {@link Channel} would only leave
         * the {@link Channel} and its fd open without anything left that would ever notice it (the error is consumed
         * by the failed read). Close it instead.
         */
        final void closeAfterReadFailure() {
            if (!socket.isInputShutdown() && isAllowHalfClosure(config())) {
                // Keep notifying the user about the input being shut down, as it was done before.
                pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);
            }
            close(voidPromise());
        }

        private void fireEventAndClose(Object evt) {
            pipeline().fireUserEventTriggered(evt);
            close(voidPromise());
        }

        final void schedulePollIn() {
            assert (ioState & POLL_IN_SCHEDULED) == 0;
            if (!isActive() || shouldBreakIoUringInReady(config())) {
                return;
            }
            pollInId = schedulePollAdd(POLL_IN_SCHEDULED, Native.POLLIN, allowMultiShotPollIn(), POLL_IN_DATA);
        }

        protected final boolean isReadMultishot() {
            return numOutstandingReads == -1;
        }

        private void readComplete(byte op, int res, int flags, short data) {
            assert numOutstandingReads > 0 || numOutstandingReads == -1 : numOutstandingReads;

            boolean multishot = isReadMultishot();
            boolean rearm = (flags & Native.IORING_CQE_F_MORE) == 0;
            boolean pending = readPending;
            if (multishot) {
                if (rearm) {
                    // Reset READ_SCHEDULED if there is nothing more to handle and so we need to re-arm.
                    ioState &= ~READ_SCHEDULED;
                }
                // Reset readPending so we can still keep track if we might need to cancel the multi-shot read or
                // not.
                readPending = false;
            } else if (--numOutstandingReads == 0) {
                // We received all outstanding completions. Only keep readPending if the user did request another read
                // while an earlier completion was handled, as we can't tell this apart from the read which triggered
                // the completions otherwise.
                readPending = readRequestedDuringRead;
                readRequestedDuringRead = false;
                ioState &= ~READ_SCHEDULED;
            }
            inReadComplete = true;
            try {
                socketIsEmpty = socketIsEmpty(flags);
                socketHasMoreData = IoUring.isCqeFSockNonEmptySupported() &&
                        (flags & Native.IORING_CQE_F_SOCK_NONEMPTY) != 0;
                readComplete0(op, res, flags, data, numOutstandingReads);
            } finally {
                try {
                    // Check if we should consider the read loop to be done.
                    if (recvBufAllocHandle().isReadComplete()) {
                        // Reset the handle as we are done with the read-loop.
                        recvBufAllocHandle().reset(config());

                        // Check if this was a readComplete(...) triggered by a read or multi-shot read.
                        if (!multishot) {
                            if (readPending) {
                                // This was a "normal" read and the user did signal we should continue reading.
                                // Let's schedule the read now.
                                doBeginReadNow();
                            }
                        } else {
                            // The readComplete(...) was triggered by a multi-shot read. Because of this the state
                            // machine is a bit more complicated.

                            if (res == Native.ERRNO_ECANCELED_NEGATIVE) {
                                // The readComplete(...) was triggered because the previous read was cancelled.
                                // In this case we we need to check if the user did signal the desire to read again
                                // in the meantime. If this is the case we need to schedule the read to ensure
                                // we do not stall.
                                if (pending) {
                                    readPending = true;
                                    doBeginReadNow();
                                }
                            } else if (rearm) {
                                // We need to rearm the multishot as otherwise we might miss some data.
                                doBeginReadNow();
                            } else if (!readPending) {
                                // Cancel the multi-shot read now as the user did not signal that we want to keep
                                // reading while we handle the completion event.
                                cancelOutstandingReads(registration, numOutstandingReads);
                            }
                        }
                    } else if (res == Native.ERRNO_ECANCELED_NEGATIVE) {
                        // The readComplete(...) was triggered because the previous read was cancelled.
                        // In this case we we need to check if the user did signal the desire to read again
                        // in the meantime. If this is the case we need to schedule the read to ensure
                        // we do not stall.
                        if (pending) {
                            readPending = true;
                            doBeginReadNow();
                        }
                    } else if (multishot && rearm) {
                        // We need to rearm the multishot as otherwise we might miss some data.
                        doBeginReadNow();
                    }
                } finally {
                    inReadComplete = false;
                    socketIsEmpty = false;
                }
            }
        }

        /**
         * Called once a read was completed.
         */
        protected abstract void readComplete0(byte op, int res, int flags, short data, int outstandingCompletes);

        /**
         * Called once POLLRDHUP event is ready to be processed
         */
        private void pollRdHup(int res, int flags) {
            // The poll that watches for a reset can be a multishot poll, it stays armed as long as the kernel says
            // there will be more completions.
            final boolean armed = (flags & Native.IORING_CQE_F_MORE) != 0;
            final boolean wasWatchingForReset = watchingForReset;
            if (!armed) {
                ioState &= ~POLL_RDHUP_SCHEDULED;
                pollRdhupId = 0;
                watchingForReset = false;
            }
            // Only a positive result is a mask of events. This is the same check as for a POLLRDHUP that another poll
            // reported, and it skips -ECANCELED and any other error.
            if (res <= 0) {
                return;
            }
            if (inputClosedSeenErrorOnRead && socket.isInputShutdown()) {
                // We are half-closed and nothing reads from the socket anymore.
                if ((res & Native.POLLERR) != 0) {
                    // The connection was reset after the half-closure, nothing else would ever notice. Close the
                    // Channel to not leak it.
                    close(voidPromise());
                } else if (!armed && (res & Native.POLLHUP) == 0) {
                    // The poll is gone and it was not because the connection is shut down in both directions.
                    if (wasWatchingForReset) {
                        // The kernel completed the poll for a state that lasts (POLLRDHUP), which it will do again
                        // directly if we arm it again right now. Wait a bit.
                        scheduleResetWatchRetry();
                    } else {
                        // This was the POLLRDHUP poll that fired for the FIN, but the FIN was handled already. Arm
                        // the poll that watches for a reset.
                        watchForReset();
                    }
                }
                // Otherwise it was a POLLHUP, which means that both directions are shut down, or the poll is still
                // armed and will report the reset once it happens.
                return;
            }
            handleRdHup();
        }

        /**
         * Called once a poll reported POLLRDHUP.
         */
        private void handleRdHup() {
            // Mark that we received a POLLRDHUP and so need to continue reading until all the input ist drained.
            recvBufAllocHandle().rdHupReceived();

            if (isActive()) {
                scheduleFirstReadIfNeeded();
            } else {
                // Just to be safe make sure the input marked as closed.
                shutdownInput(false);
            }
        }

        /**
         * Called once POLLIN event is ready to be processed
         */
        private void pollIn(int res, int flags, short data) {
            // Check if we need to rearm. This works for both cases, POLL_ADD and POLL_ADD_MULTI.
            boolean rearm = (flags & Native.IORING_CQE_F_MORE) == 0;
            if (rearm) {
                ioState &= ~POLL_IN_SCHEDULED;
                pollInId = 0;
            }
            if (res == Native.ERRNO_ECANCELED_NEGATIVE) {
                return;
            }
            if (!readPending) {
                // We received the POLLIN but the user is not interested yet in reading, just mark socketHasMoreData
                // as true so we will trigger a read directly once the user calls read()
                socketHasMoreData = true;
                return;
            }
            scheduleFirstReadIfNeeded();
        }

        private void scheduleFirstReadIfNeeded() {
            if ((ioState & READ_SCHEDULED) == 0) {
                scheduleFirstRead();
            }
        }

        private void scheduleFirstRead() {
            // This is a new "read loop" so we need to reset the allocHandle.
            final ChannelConfig config = config();
            final IoUringRecvByteAllocatorHandle allocHandle = recvBufAllocHandle();
            allocHandle.reset(config);
            scheduleRead(true);
        }

        protected final void scheduleRead(boolean first) {
            // Only schedule another read if the fd is still open.
            if (delayedClose == null && fd().isOpen() && (ioState & READ_SCHEDULED) == 0) {
                numOutstandingReads = (short) scheduleRead0(first, socketIsEmpty);
                if (numOutstandingReads > 0 || numOutstandingReads == -1) {
                    ioState |= READ_SCHEDULED;
                }
            }
        }

        /**
         * Schedule a read and returns the number of {@link #readComplete(byte, int, int, short)}
         * calls that are expected because of the scheduled read.
         *
         * @param first             {@code true} if this is the first read of a read loop.
         * @param socketIsEmpty     {@code true} if the socket is guaranteed to be empty, {@code false} otherwise.
         * @return                  the number of {@link #readComplete(byte, int, int, short)} calls expected or
         *                          {@code -1} if {@link #readComplete(byte, int, int, short)} is called until
         *                          the read is cancelled (multi-shot).
         */
        protected abstract int scheduleRead0(boolean first, boolean socketIsEmpty);

        /**
         * Called once POLLOUT event is ready to be processed
         *
         * @param res   the result.
         */
        private void pollOut(int res) {
            ioState &= ~POLL_OUT_SCHEDULED;
            pollOutId = 0;
            if (res == Native.ERRNO_ECANCELED_NEGATIVE) {
                return;
            }
            // pending connect
            if (connectPromise != null) {
                // Note this method is invoked by the event loop only if the connection attempt was
                // neither cancelled nor timed out.

                assert eventLoop().inEventLoop();

                boolean connectStillInProgress = false;
                try {
                    boolean wasActive = isActive();
                    if (!socket.finishConnect()) {
                        connectStillInProgress = true;
                        return;
                    }
                    fulfillConnectPromise(connectPromise, wasActive);
                } catch (Throwable t) {
                    fulfillConnectPromise(connectPromise, annotateConnectException(t, requestedRemoteAddress));
                } finally {
                    if (!connectStillInProgress) {
                        // Check for null as the connectTimeoutFuture is only created if a connectTimeoutMillis > 0
                        // is used
                        // See https://github.com/netty/netty/issues/1770
                        cancelConnectTimeoutFuture();
                        connectPromise = null;
                    } else {
                        // The connect was not done yet, register for POLLOUT again
                        schedulePollOut();
                    }
                }
            } else if (!socket.isOutputShutdown()) {
                // Try writing again. POLL_OUT_SCHEDULED is clear, so flush0() retains in-flight writes if inactive.
                flush0();
            }
        }

        private boolean isFastOpenWrite(byte op) {
            return op == Native.IORING_OP_SENDMSG && (currentWrite.union3() & Native.MSG_FASTOPEN) != 0;
        }

        /**
         * Called once a write was completed.
         *
         * @param op    the op code.
         * @param res   the result.
         * @param flags the flags.
         * @param data  the data that was passed when submitting the op.
         */
        private void writeComplete(byte op, int res, int flags, long data) {
            // UDP connect and ordinary writes can be in flight together,
            // so CONNECT_SCHEDULED alone cannot identify TFO.
            if ((ioState & CONNECT_SCHEDULED) != 0 && isFastOpenWrite(op)) {
                completeFastOpenWrite(op, res, flags, (short) data);
                return;
            }

            if ((flags & Native.IORING_CQE_F_NOTIF) == 0) {
                assert numOutstandingWrites > 0;
                --numOutstandingWrites;
            }

            boolean writtenAll = retainedWriteBuffers == null ?
                    writeComplete0(op, res, flags, data, numOutstandingWrites) :
                    writeCompleteAndReleaseBuffers(op, res, flags, data);
            if (!writtenAll && delayedClose == null && (ioState & POLL_OUT_SCHEDULED) == 0) {

                // We were not able to write everything, let's register for POLLOUT
                schedulePollOut();
            }

            // We only reset this once we are done with calling removeBytes(...) as otherwise we may trigger a write
            // while still removing messages internally in removeBytes(...) which then may corrupt state.
            if (numOutstandingWrites == 0) {
                retainedWriteBuffers = null;
                ioState &= ~WRITE_SCHEDULED;

                // If we could write all and we did not schedule a pollout yet let us try to write again
                if (writtenAll && (ioState & POLL_OUT_SCHEDULED) == 0) {
                    scheduleWriteIfNeeded(unsafe().outboundBuffer(), false);
                }
            }
        }

        private boolean writeCompleteAndReleaseBuffers(byte op, int res, int flags, long data) {
            // The socket may transfer these references to its zero-copy notification before we release them.
            boolean writtenAll = writeComplete0(op, res, flags, data, numOutstandingWrites);
            if ((flags & Native.IORING_CQE_F_NOTIF) == 0) {
                releaseWriteBuffers(retainedWriteBuffers, data);
            }
            return writtenAll;
        }

        private void completeFastOpenWrite(byte op, int res, int flags, short data) {
            // TFO participates in the write count, but completes through the connect path.
            assert numOutstandingWrites == 1;
            --numOutstandingWrites;
            connectId = 0;
            freeMsgHdrArray();
            try {
                if (res > 0) {
                    // shutdownOutput() or an inactive flush may already have failed this batch.
                    if (retainedWriteBuffers == null) {
                        fastOpenBytes = res;
                    }
                    // Complete connect before notifying the initial write. Keep WRITE_SCHEDULED set so
                    // connect listeners cannot submit the initial data again before it is removed.
                    connectComplete(op, 0, flags, data);
                    removeFastOpenData();
                } else if (res == ERRNO_EINPROGRESS_NEGATIVE || res == 0) {
                    // Without a fast-open cookie, connect normally and send the initial data later.
                    removeFastOpenData();
                    if (connectPromise != null && !connectPromise.isDone()) {
                        submitConnect((InetSocketAddress) requestedRemoteAddress);
                    } else {
                        connectComplete(op, Native.ERRNO_ECANCELED_NEGATIVE, flags, data);
                    }
                } else {
                    // There was an error, handle it as a normal connect error.
                    removeFastOpenData();
                    connectComplete(op, res, flags, data);
                }
            } finally {
                if (retainedWriteBuffers != null) {
                    releaseWriteBuffers(retainedWriteBuffers, data);
                }
                retainedWriteBuffers = null;
                ioState &= ~WRITE_SCHEDULED;
            }
            // Write the remaining initial data and anything flushed by the connect or write listeners.
            if (res > 0 && (ioState & POLL_OUT_SCHEDULED) == 0) {
                scheduleWriteIfNeeded(outboundBuffer(), false);
            }
        }

        /**
         * Called once a write was completed.
         * @param op            the op code
         * @param res           the result.
         * @param flags         the flags.
         * @param data          the data that was passed when submitting the op.
         * @param outstanding   the outstanding write completions.
         */
        abstract boolean writeComplete0(byte op, int res, int flags, long data, int outstanding);

        /**
         * Called once a cancel was completed.
         *
         * @param op            the op code
         * @param res           the result.
         * @param flags         the flags.
         * @param data          the data that was passed when submitting the op.
         */
        void cancelComplete0(byte op, int res, int flags, short data) {
            // NOOP
        }

        /**
         * Called once a connect was completed.
         * @param op            the op code.
         * @param res           the result.
         * @param flags         the flags.
         * @param data          the data that was passed when submitting the op.
         */
        void connectComplete(byte op, int res, int flags, long data) {
            ioState &= ~CONNECT_SCHEDULED;
            connectId = 0;
            freeRemoteAddressMemory();

            if (res == ERRNO_EINPROGRESS_NEGATIVE || res == ERROR_EALREADY_NEGATIVE) {
                // connect not complete yet need to wait for poll_out event
                schedulePollOut();
            } else {
                try {
                    if (res == 0) {
                        fulfillConnectPromise(connectPromise, active);
                        if (readPending) {
                            doBeginReadNow();
                        }
                    } else {
                        try {
                            Errors.throwConnectException("io_uring connect", res);
                        } catch (Throwable cause) {
                            fulfillConnectPromise(connectPromise, cause);
                        }
                    }
                } finally {
                    // Check for null as the connectTimeoutFuture is only created if a connectTimeoutMillis > 0 is
                    // used
                    // See https://github.com/netty/netty/issues/1770
                    cancelConnectTimeoutFuture();
                    connectPromise = null;
                }
            }
        }

        @Override
        public void connect(
                final SocketAddress remoteAddress, final SocketAddress localAddress, final ChannelPromise promise) {
            // Don't mark the connect promise as uncancellable as in fact we can cancel it as it is using
            // non-blocking io.
            if (promise.isDone() || !ensureOpen(promise)) {
                return;
            }

            if (delayedClose != null) {
                promise.tryFailure(annotateConnectException(new ClosedChannelException(), remoteAddress));
                return;
            }
            try {
                if (connectPromise != null) {
                    throw new ConnectionPendingException();
                }
                if (localAddress instanceof InetSocketAddress) {
                    checkResolvable((InetSocketAddress) localAddress);
                }

                if (remoteAddress instanceof InetSocketAddress) {
                    checkResolvable((InetSocketAddress) remoteAddress);
                }

                if (remote != null) {
                    // Check if already connected before trying to connect. This is needed as connect(...) will not#
                    // return -1 and set errno to EISCONN if a previous connect(...) attempt was setting errno to
                    // EINPROGRESS and finished later.
                    throw new AlreadyConnectedException();
                }

                if (localAddress != null) {
                    socket.bind(localAddress);
                }

                if (remoteAddress instanceof InetSocketAddress) {
                    InetSocketAddress inetSocketAddress = (InetSocketAddress) remoteAddress;
                    ByteBuf initialData = null;
                    if (IoUring.isTcpFastOpenClientSideAvailable() &&
                        config().getOption(ChannelOption.TCP_FASTOPEN_CONNECT) == Boolean.TRUE) {
                        ChannelOutboundBuffer outbound = unsafe().outboundBuffer();
                        outbound.addFlush();
                        Object curr;
                        if ((curr = outbound.current()) instanceof ByteBuf) {
                            initialData = (ByteBuf) curr;
                        }
                    }
                    if (initialData != null) {
                        MsgHdrMemory hdr = writeMsgHdr();
                        fillTFOInitData(hdr, inetSocketAddress, initialData);

                        int fd = fd().intValue();
                        IoUringIoOps ops = IoUringIoOps.newSendmsg(fd, (byte) 0, Native.MSG_FASTOPEN,
                                hdr.address(), nextOpsId());
                        try {
                            connectId = submitWrite(ops);
                            if (connectId != 0) {
                                numOutstandingWrites = 1;
                                ioState |= WRITE_SCHEDULED;
                            }
                        } finally {
                            if (connectId == 0) {
                                freeMsgHdrArray();
                            } else {
                                fastOpenOutboundBuffer = unsafe().outboundBuffer();
                                fastOpenData = initialData;
                            }
                        }
                    } else {
                        submitConnect(inetSocketAddress);
                    }
                } else if (remoteAddress instanceof DomainSocketAddress) {
                    DomainSocketAddress unixDomainSocketAddress = (DomainSocketAddress) remoteAddress;
                    submitConnect(unixDomainSocketAddress);
                } else {
                    throw new Error("Unexpected SocketAddress implementation " + className(remoteAddress));
                }

                if (connectId != 0) {
                    ioState |= CONNECT_SCHEDULED;
                }
            } catch (Throwable t) {
                closeIfClosed();
                promise.tryFailure(annotateConnectException(t, remoteAddress));
                return;
            }
            connectPromise = promise;
            requestedRemoteAddress = remoteAddress;
            // Schedule connect timeout.
            int connectTimeoutMillis = config().getConnectTimeoutMillis();
            if (connectTimeoutMillis > 0) {
                connectTimeoutFuture = eventLoop().schedule(new Runnable() {
                    @Override
                    public void run() {
                        ChannelPromise connectPromise = AbstractIoUringChannel.this.connectPromise;
                        if (connectPromise != null && !connectPromise.isDone() &&
                                connectPromise.tryFailure(new ConnectTimeoutException(
                                        "connection timed out: " + remoteAddress))) {
                            close(voidPromise());
                        }
                    }
                }, connectTimeoutMillis, TimeUnit.MILLISECONDS);
            }

            promise.addListener(new ChannelFutureListener() {
                @Override
                public void operationComplete(ChannelFuture future) {
                    // If the connect future is cancelled we also cancel the timeout and close the
                    // underlying socket.
                    if (future.isCancelled()) {
                        cancelConnectTimeoutFuture();
                        connectPromise = null;
                        close(voidPromise());
                    }
                }
            });
        }

        private void fillTFOInitData(MsgHdrMemory hdr, InetSocketAddress inetSocketAddress,
                                     ByteBuf initialData) throws Exception {
           if (initialData.hasMemoryAddress()) {
               hdr.set(socket, inetSocketAddress,
                       initialData.memoryAddress() + initialData.readerIndex(),
                       initialData.readableBytes(), (short) 0);
           } else {
               // Use an iovec array for CompositeByteBuf and other buffers without a memory address.
               // If the shared IovArray has not enough space, the rest is sent after connect.
               IoUringIoHandler handler = registration().attachment();
               IovArray iovArray = handler.iovArray();
               int iovOffset = iovArray.count();
               iovArray.processMessage(initialData);
               long iovArrayAddress = iovArray.memoryAddress(iovOffset);
               int iovArrayLength = iovArray.count() - iovOffset;
               hdr.setWithIovArrayAddress(socket, inetSocketAddress, iovArrayAddress, iovArrayLength, (short) 0);
           }
        }

        @Override
        public final void deregister(ChannelPromise promise) {
            if (deregisterPromise != null) {
                // A deregistration is already in progress.
                PromiseNotifier.cascade(deregisterPromise, promise);
            } else if (!isRegistered()) {
                promise.setSuccess();
            } else {
                // We need to store a reference to the original promise as we should only notify it once we
                // have handles all pending completions.
                deregisterPromise = promise;
                super.deregister(newPromise().addListener(f -> {
                    if (!f.isSuccess()) {
                        this.deregisterPromise = null;
                        promise.setFailure(f.cause());
                    }
                }));
            }
        }
    }

    private void submitConnect(InetSocketAddress inetSocketAddress) {
        cleanable = Buffer.allocateDirectBufferWithNativeOrder(Native.SIZEOF_SOCKADDR_STORAGE);
        remoteAddressMemory = cleanable.buffer();

        SockaddrIn.set(socket.isIpv6(), remoteAddressMemory, inetSocketAddress);

        int fd = fd().intValue();
        IoRegistration registration = registration();
        IoUringIoOps ops = IoUringIoOps.newConnect(
                fd, (byte) 0, Buffer.memoryAddress(remoteAddressMemory), nextOpsId());
        connectId = registration.submit(ops);
        if (connectId == 0) {
            // Directly release the memory if submitting failed.
            freeRemoteAddressMemory();
        }
    }

    private void submitConnect(DomainSocketAddress unixDomainSocketAddress) {
        cleanable = Buffer.allocateDirectBufferWithNativeOrder(Native.SIZEOF_SOCKADDR_UN);
        remoteAddressMemory = cleanable.buffer();
        int addrLen = SockaddrIn.setUds(remoteAddressMemory, unixDomainSocketAddress);
        int fd = fd().intValue();
        IoRegistration registration = registration();
        long addr = Buffer.memoryAddress(remoteAddressMemory);
        IoUringIoOps ops = IoUringIoOps.newConnect(fd, (byte) 0, addr, addrLen, nextOpsId());
        connectId = registration.submit(ops);
        if (connectId == 0) {
            // Directly release the memory if submitting failed.
            freeRemoteAddressMemory();
        }
    }

    @Override
    protected Object filterOutboundMessage(Object msg) {
        if (msg instanceof ByteBuf) {
            ByteBuf buf = (ByteBuf) msg;
            return UnixChannelUtil.isBufferCopyNeededForWrite(buf)? newDirectBuffer(buf) : buf;
        }
        throw new UnsupportedOperationException("unsupported message type: " + StringUtil.simpleClassName(msg));
    }

    @Override
    protected void doRegister(ChannelPromise promise) {
        IoEventLoop eventLoop = (IoEventLoop) eventLoop();
        eventLoop.register(ioUringUnsafe()).addListener(f -> {
            if (f.isSuccess()) {
                registration = (IoRegistration) f.getNow();
                promise.setSuccess();
            } else {
                promise.setFailure(f.cause());
            }
        });
    }

    @Override
    protected final void doDeregister() {
        // Cancel all previous submitted ops.
        if (!ioUringUnsafe().cancelOps(connectPromise != null)) {
            // It's possible that we never registered anything and so we did not submit any ASYNC_CANCEL.
            // In this case directly call cancel as we will not receive any completion at all.
            if (registration != null) {
                registration.cancel();
            }
        }
    }

    @Override
    protected void doBind(final SocketAddress local) throws Exception {
        if (local instanceof InetSocketAddress) {
            checkResolvable((InetSocketAddress) local);
        }
        socket.bind(local);
        this.local = socket.localAddress();
    }

    protected static void checkResolvable(InetSocketAddress addr) {
        if (addr.isUnresolved()) {
            throw new UnresolvedAddressException();
        }
    }

    @Override
    protected final SocketAddress localAddress0() {
        return local;
    }

    @Override
    protected final SocketAddress remoteAddress0() {
        return remote;
    }

    private static boolean isAllowHalfClosure(ChannelConfig config) {
        return config instanceof SocketChannelConfig &&
               ((SocketChannelConfig) config).isAllowHalfClosure();
    }

    private void cancelConnectTimeoutFuture() {
        if (connectTimeoutFuture != null) {
            connectTimeoutFuture.cancel(false);
            connectTimeoutFuture = null;
        }
    }

    private void computeRemote() {
        if (requestedRemoteAddress instanceof InetSocketAddress) {
            remote = computeRemoteAddr((InetSocketAddress) requestedRemoteAddress, socket.remoteAddress());
        }
    }

    private boolean shouldBreakIoUringInReady(ChannelConfig config) {
        return socket.isInputShutdown() && (inputClosedSeenErrorOnRead || !isAllowHalfClosure(config));
    }

    /**
     * Return if the socket is guaranteed to be empty when the submitted io was executed and the completion event be
     * created.
     * @param flags     the flags that were part of the completion
     * @return          {@code true} if empty.
     */
    protected abstract boolean socketIsEmpty(int flags);

    abstract boolean isPollInFirst();
}
