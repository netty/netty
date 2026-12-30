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
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelException;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelShutdownType;
import io.netty.channel.DefaultFileRegion;
import io.netty.channel.EventLoop;
import io.netty.channel.FileRegion;
import io.netty.channel.IoRegistration;
import io.netty.channel.socket.ServerSocketChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.SocketProtocolFamily;
import io.netty.channel.unix.DomainSocketReadMode;
import io.netty.channel.unix.Errors;
import io.netty.channel.unix.FileDescriptor;
import io.netty.channel.unix.IovArray;
import io.netty.channel.unix.UnixChannelUtil;
import io.netty.util.ReferenceCounted;
import io.netty.util.concurrent.Promise;
import io.netty.util.internal.SystemPropertyUtil;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.io.IOException;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.NotYetConnectedException;
import java.nio.channels.WritableByteChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.StringJoiner;

import static io.netty.channel.unix.Errors.ioResult;

public final class IoUringSocketChannel extends AbstractIoUringChannel implements SocketChannel {

    private static final InternalLogger logger = InternalLoggerFactory.getInstance(IoUringSocketChannel.class);
    private final IoUringSocketChannelConfig config;

    /**
     * Maximum bytes per chunk when converting a generic {@link FileRegion} to a {@link ByteBuf}
     * for the io_uring async send path. Overridable via the {@code io.netty.iouring.fileRegionChunkSize}
     * system property; capped at 16 MiB to guard against pathological configurations that would
     * risk direct-memory OOM.
     */
    private static final int FILE_REGION_MAX_CHUNK_SIZE = Math.min(16 * 1024 * 1024,
            Math.max(1, SystemPropertyUtil.getInt("io.netty.iouring.fileRegionChunkSize", 64 * 1024)));

    private MsgHdrMemory writeMsgHdrMemory;
    private MsgHdrMemory readMsgHdrMemory;
    private FileDescriptor pendingSendFd;
    /**
     * Holds buffers that we can't release yet as the kernel still holds a reference to these.
     */
    private PendingZeroCopyWrites pendingZeroCopyWrites;
    private ZeroCopyBatch zeroCopyBatch;

    // Store the opCode so we know if we used WRITE or WRITEV.
    byte writeOpCode;
    // Keep track of the ids used for write and read so we can cancel these when needed.
    long writeId;
    byte readOpCode;
    long readId;

    private ByteBuf readBuffer;
    // Chunk buffer for generic FileRegion writes. Non-null while a send is in flight.
    private ByteBuf fileRegionChunkBuf;

    // The configured buffer ring if any
    private IoUringBufferRing bufferRing;

    public IoUringSocketChannel(EventLoop eventLoop) {
       this(eventLoop, null);
    }

    public IoUringSocketChannel(EventLoop eventLoop, SocketProtocolFamily family) {
        super(eventLoop, null, LinuxSocket.newSocket(family), false, false);
        this.config = new IoUringSocketChannelConfig(this);
    }

    IoUringSocketChannel(EventLoop eventLoop, Channel parent, LinuxSocket fd) {
        super(eventLoop, parent, fd, true, false);
        this.config = new IoUringSocketChannelConfig(this);
    }

    IoUringSocketChannel(EventLoop eventLoop, Channel parent, LinuxSocket fd, SocketAddress remote) {
        super(eventLoop, parent, fd, remote, false);
        this.config = new IoUringSocketChannelConfig(this);
    }

    @Override
    protected boolean isStreamSocket() {
        return true;
    }

    /**
     * Returns the {@code TCP_INFO} for the current socket.
     * See <a href="https://linux.die.net//man/7/tcp">man 7 tcp</a>.
     */
    public IoUringTcpInfo tcpInfo() {
        return tcpInfo(new IoUringTcpInfo());
    }

    /**
     * Updates and returns the {@code TCP_INFO} for the current socket.
     * See <a href="https://linux.die.net//man/7/tcp">man 7 tcp</a>.
     */
    public IoUringTcpInfo tcpInfo(IoUringTcpInfo info) {
        try {
            socket.getTcpInfo(info);
            return info;
        } catch (IOException e) {
            throw new ChannelException(e);
        }
    }

    @Override
    public ServerSocketChannel parent() {
        return (ServerSocketChannel) super.parent();
    }

    @Override
    protected void doRegister(Promise<Void> promise) {
        Promise<Void> registerPromise = this.newPromise();
        // Ensure that the buffer group is properly set before channel::read
        registerPromise.addListener(f -> {
            if (f.isSuccess()) {
                try {
                    short bgid = ((IoUringSocketChannelConfig) config()).getBufferGroupId();
                    if (bgid >= 0) {
                        final IoUringIoHandler ioUringIoHandler = registration().attachment();
                        bufferRing = ioUringIoHandler.findBufferRing(bgid);
                    }
                    if (active) {
                        // Register for POLLRDHUP if this channel is already considered active.
                        schedulePollRdHup();
                    }
                } finally {
                    promise.setSuccess(null);
                }
            } else {
                promise.setFailure(f.cause());
            }
        });

        super.doRegister(registerPromise);
    }

    @Override
    protected void doShutdown0(ChannelShutdownType type, Promise<Void> promise) {
        if (type.data() != null) {
            promise.setFailure(new IllegalArgumentException("ChannelShutdownType with data is not supported: " + type));
            return;
        }
        boolean read = false;
        boolean write = false;
        switch (type.direction()) {
            case Outbound:
                write = true;
                break;
            case Inbound:
                read = true;
                break;
        }
        try {
            socket.shutdown(read, write);
        } catch (NotYetConnectedException ex) {
            // We attempted to shutdown and failed, which means the input has already effectively been
            // shutdown.
        } catch (Throwable cause) {
            promise.setFailure(cause);
            return;
        }
        promise.setSuccess(null);
    }

    @Override
    protected Object filterOutboundMessage(Object msg) {
        if (IoUring.isSpliceSupported() && msg instanceof DefaultFileRegion) {
            DefaultFileRegion region = (DefaultFileRegion) msg;
            FileChannel fileChannel = fileChannel(region);
            // An unopened region uses RandomAccessFile when opened. Keep opening it deferred until the write.
            if (fileChannel == null || UnixChannelUtil.isFileChannelImpl(fileChannel)) {
                return new IoUringFileRegion(region);
            }
        }
        if (msg instanceof FileRegion) {
            // Generic FileRegion -- pass through to the write path for chunked conversion.
            return msg;
        }

        if (socket.protocolFamily() == SocketProtocolFamily.UNIX && msg instanceof FileDescriptor) {
            return msg;
        }
        return super.filterOutboundMessage(msg);
    }

    /**
     * Collects and retains the messages backing a submitted iov prefix. Keep the non-empty NIO segment
     * counting aligned with {@link IovArray#add(ByteBuf, int, int)}. The readable ranges must still match
     * those used at submission; the shared iov memory itself may already have been reused.
     */
    static final class IovBufferCollector implements ChannelOutboundBuffer.MessageProcessor {
        private List<ReferenceCounted> buffers;
        private int remaining;

        List<ReferenceCounted> collect(ChannelOutboundBuffer buffer, int count) {
            if (count == 0) {
                return Collections.emptyList();
            }
            ByteBuf first = (ByteBuf) buffer.current();
            // A single message or iov only needs one retained owner, even for a partial composite write.
            if (buffer.size() == 1 || count == 1 && first.isReadable()) {
                return Collections.<ReferenceCounted>singletonList(first.retain());
            }
            buffers = new ArrayList<>(Math.min(count, buffer.size()));
            remaining = count;
            try {
                buffer.forEachFlushedMessage(this);
                return buffers;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public boolean processMessage(Object msg) {
            ByteBuf buf = (ByteBuf) msg;
            if (buf.isReadable()) {
                buffers.add(buf.retain());
                remaining = remainingIovs(buf, remaining);
            }
            return remaining != 0;
        }

        static int remainingIovs(ByteBuf buf, int remaining) {
            if (buf.nioBufferCount() == 1) {
                return remaining - 1;
            }
            for (ByteBuffer nioBuffer : buf.nioBuffers(buf.readerIndex(), buf.readableBytes())) {
                if (nioBuffer.remaining() != 0 && --remaining == 0) {
                    break;
                }
            }
            return remaining;
        }
    }

    private static boolean isZeroCopyWrite(byte op) {
        return op == Native.IORING_OP_SEND_ZC || op == Native.IORING_OP_SENDMSG_ZC;
    }

    @Override
    void appendPendingReadsAndWrites(StringJoiner pending, boolean readScheduled, boolean writeScheduled) {
        if (readScheduled) {
            pending.add(Native.opToStr(readOpCode));
        }
        if (writeScheduled) {
            pending.add(describePendingWrite());
        }
        if (pendingZeroCopyWrites != null) {
            long pendingPrimaryId = writeScheduled && isZeroCopyWrite(currentWrite.opcode()) ?
                    currentWrite.userData() : 0;
            int notifications = pendingZeroCopyWrites.pendingNotificationCount(pendingPrimaryId);
            if (notifications != 0) {
                pending.add(Native.cqeFlagToStr(Native.IORING_CQE_F_NOTIF) + "(count=" + notifications + ')');
            }
        }
    }

    private String describePendingWrite() {
        byte op = currentWrite.opcode();
        if (op == Native.IORING_OP_SEND_ZC) {
            return Native.opToStr(op) + "(bytes=" + currentWrite.len() + ')';
        }
        if (op == Native.IORING_OP_SENDMSG_ZC) {
            return Native.opToStr(op) + "(iovCount=" + writeMsgHdr().iovLength() + ')';
        }
        if (op == Native.IORING_OP_SPLICE) {
            Object msg = retainedWriteBuffers != null && !retainedWriteBuffers.isEmpty() ?
                    retainedWriteBuffers.get(0) : outboundBuffer().current();
            if (msg instanceof IoUringFileRegion) {
                return ((IoUringFileRegion) msg).describeSplice();
            }
        }
        return Native.opToStr(op);
    }

    @Override
    protected int scheduleWriteMultiple(ChannelOutboundBuffer in) {
        assert writeId == 0;

        int threshold = config.getWriteZeroCopyThreshold();
        boolean useZeroCopy = isSendmsgZcSupported() && threshold != IoUringSocketChannelConfig.DISABLE_WRITE_ZERO_COPY;
        IoUringIoHandler handler = registration().attachment();
        IovArray iovArray = handler.iovArray();
        int offset = iovArray.count();
        if (useZeroCopy && zeroCopyBatch == null) {
            zeroCopyBatch = new ZeroCopyBatch();
        }
        try {
            in.forEachFlushedMessage(useZeroCopy ? zeroCopyBatch.scan(threshold, iovArray) : iovArray);
        } catch (Exception e) {
            // This should never happen, anyway fallback to single write.
            return scheduleWriteSingle(in.current());
        }
        // Only use zero copy if collection can reach a large buffer.
        if (useZeroCopy && zeroCopyBatch.scannedLarge() && zeroCopyBatch.allocateMerged(alloc())) {
            try {
                zeroCopyBatch.collect(in, iovArray, offset);
            } catch (Exception e) {
                // This should never happen, anyway fallback to single write.
                zeroCopyBatch.release();
                return scheduleWriteSingle(in.current());
            }
            long iovArrayAddress = iovArray.memoryAddress(offset);
            int iovArrayLength = iovArray.count() - offset;

            MsgHdrMemory hdr = writeMsgHdr();
            hdr.set(iovArrayAddress, iovArrayLength);
            long opsId = nextZeroCopyUserData();
            IoUringIoOps ops = IoUringIoOps.newSendmsgZc(
                    fd().intValue(), (byte) 0, 0, hdr.address(), opsId);
            byte opCode = ops.opcode();
            writeId = submitWrite(ops);
            writeOpCode = opCode;
            if (writeId == 0) {
                pendingZeroCopyWrites.recycle(opsId);
                zeroCopyBatch.release();
                return 0;
            }
            return 1;
        }
        long iovArrayAddress = iovArray.memoryAddress(offset);
        int iovArrayLength = iovArray.count() - offset;
        // Should not use sendmsg_zc, just use normal writev.
        IoUringIoOps ops = IoUringIoOps.newWritev(fd().intValue(), (byte) 0, 0,
                iovArrayAddress, iovArrayLength, nextOpsId());
        byte opCode = ops.opcode();
        writeId = submitWrite(ops);
        writeOpCode = opCode;
        if (writeId == 0) {
            return 0;
        }
        return 1;
    }

    @Override
    protected int scheduleWriteSingle(Object msg) {
        assert writeId == 0;

        if (socket.protocolFamily() == SocketProtocolFamily.UNIX) {
            if (msg instanceof FileDescriptor) {
                // we can reuse the same memory for any fd
                // because we never have more than a single outstanding write.
                if (writeMsgHdrMemory == null) {
                    writeMsgHdrMemory = new MsgHdrMemory();
                }
                int fd = Native.duplicateFd(((FileDescriptor) msg).intValue());
                if (fd < 0) {
                    handleWriteError(Errors.newIOException("fcntl(F_DUPFD_CLOEXEC)", fd));
                    return 0;
                }
                // Keep a private fd until SENDMSG completes, even if a failed write listener closes the original.
                pendingSendFd = new FileDescriptor(fd);
                try {
                    IoUringIoOps ioUringIoOps = prepSendFdIoOps(pendingSendFd, writeMsgHdrMemory);
                    writeId = submitWrite(ioUringIoOps);
                    writeOpCode = Native.IORING_OP_SENDMSG;
                    if (writeId == 0) {
                        MsgHdrMemory memory = writeMsgHdrMemory;
                        writeMsgHdrMemory = null;
                        memory.release();
                        return 0;
                    }
                    return 1;
                } finally {
                    if (writeId == 0) {
                        closePendingSendFd();
                    }
                }
            }
        } else if (IoUring.isSendZcSupported() && msg instanceof ByteBuf) {
            ByteBuf buf = (ByteBuf) msg;
            int length = buf.readableBytes();
            if (((IoUringSocketChannelConfig) config()).shouldWriteZeroCopy(length)) {
                long address = IoUring.memoryAddress(buf) + buf.readerIndex();
                long opsId = nextZeroCopyUserData();
                IoUringIoOps ops = IoUringIoOps.newSendZc(fd().intValue(), address, length, 0, opsId, 0);
                byte opCode = ops.opcode();
                writeId = submitWrite(ops);
                writeOpCode = opCode;
                if (writeId == 0) {
                    pendingZeroCopyWrites.recycle(opsId);
                    return 0;
                }
                return 1;
            }
            // Should not use send_zc, just use normal write.
        }

        int fd = fd().intValue();
        IoRegistration registration = registration();
        final IoUringIoOps ops;
        if (msg instanceof IoUringFileRegion) {
            IoUringFileRegion fileRegion = (IoUringFileRegion) msg;
            try {
                fileRegion.open();
            } catch (IOException e) {
                this.handleWriteError(e);
                return 0;
            }
            ops = fileRegion.splice(fd);
        } else if (msg instanceof FileRegion) {
            return scheduleWriteFileRegion(fd, registration, (FileRegion) msg);
        } else {
            ByteBuf buf = (ByteBuf) msg;
            long address = IoUring.memoryAddress(buf) + buf.readerIndex();
            int length = buf.readableBytes();
            short opsid = nextOpsId();

            ops = IoUringIoOps.newSend(fd, (byte) 0, 0, address, length, opsid);
        }
        byte opCode = ops.opcode();
        writeId = submitWrite(ops);
        writeOpCode = opCode;
        if (writeId == 0) {
            return 0;
        }
        return 1;
    }

    // Read a chunk from a generic FileRegion into a direct ByteBuf and submit it as an
    // io_uring async send. If fileRegionChunkBuf is non-null, re-submits the remaining
    // bytes from a previous partial/failed send.
    private int scheduleWriteFileRegion(int fd, IoRegistration registration, FileRegion region) {
        ByteBuf buf = fileRegionChunkBuf;
        if (buf == null) {
            long remaining = region.count() - region.transferred();
            if (remaining > 0) {
                int chunkSize = (int) Math.min(remaining, FILE_REGION_MAX_CHUNK_SIZE);
                buf = alloc().directBuffer(chunkSize);
                try {
                    ByteBufWritableByteChannel ch = new ByteBufWritableByteChannel(buf);
                    // Mirror epoll's writeFileRegion(): stop calling transferTo() once
                    // the region reports it has been fully transferred. The FileRegion
                    // contract permits implementations to assume no further invocations
                    // past transferred() == count().
                    while (buf.writableBytes() > 0 && region.transferred() < region.count()) {
                        long t = region.transferTo(ch, region.transferred());
                        if (t <= 0) {
                            break;
                        }
                    }
                    if (buf.readableBytes() == 0) {
                        buf.release();
                        handleWriteError(new ChannelException(
                                "FileRegion.transferTo(...) produced 0 bytes (count="
                                        + region.count() + ", transferred=" + region.transferred() + ')'));
                        return 0;
                    }
                } catch (Exception e) {
                    buf.release();
                    handleWriteError(e);
                    return 0;
                }
            } else {
                // Empty or fully-transferred region. Submit a 0-byte send so the completion
                // path removes it from the outbound buffer via the normal async flow.
                buf = alloc().directBuffer(0);
            }
            fileRegionChunkBuf = buf;
        }
        long address = IoUring.memoryAddress(buf) + buf.readerIndex();
        int length = buf.readableBytes();
        IoUringIoOps ops = IoUringIoOps.newSend(fd, (byte) 0, 0, address, length, nextOpsId());
        try {
            byte opCode = ops.opcode();
            writeId = submitWrite(ops);
            writeOpCode = opCode;
            if (writeId == 0) {
                return 0;
            }
            return 1;
        } finally {
            if (writeId == 0) {
                releaseFileRegionChunkBuf();
            }
        }
    }

    private void closePendingSendFd() {
        FileDescriptor fd = pendingSendFd;
        pendingSendFd = null;
        try {
            fd.close();
        } catch (IOException e) {
            logger.debug("Error while closing a duplicated file descriptor", e);
        }
    }

    private long nextZeroCopyUserData() {
        PendingZeroCopyWrites pendingWrites = pendingZeroCopyWrites;
        if (pendingWrites == null) {
            pendingWrites = new PendingZeroCopyWrites();
            pendingZeroCopyWrites = pendingWrites;
        }
        return pendingWrites.nextUserData();
    }

    @Override
    List<ReferenceCounted> retainWriteBuffers(ChannelOutboundBuffer buffer) {
        if (currentWrite.opcode() == Native.IORING_OP_WRITEV) {
            return new IovBufferCollector().collect(buffer, currentWrite.len());
        }
        if (currentWrite.opcode() == Native.IORING_OP_SENDMSG_ZC) {
            return zeroCopyBatch.retain();
        }
        Object msg = buffer.current();
        // A generic FileRegion owns an independent chunk buffer until its SEND completes.
        if (msg instanceof ByteBuf || msg instanceof IoUringFileRegion) {
            return Collections.singletonList(((ReferenceCounted) msg).retain());
        }
        return Collections.emptyList();
    }

    private int calculateRecvFlags(boolean first) {
        // Depending on if this is the first read or not we will use Native.MSG_DONTWAIT.
        // The idea is that if the socket is blocking we can do the first read in a blocking fashion
        // and so not need to also register POLLIN. As we can not 100 % sure if reads after the first will
        // be possible directly we schedule these with Native.MSG_DONTWAIT. This allows us to still be
        // able to signal the fireChannelReadComplete() in a timely manner and be consistent with other
        // transports.
        if (first) {
            return 0;
        }
        return Native.MSG_DONTWAIT;
    }

    private short calculateRecvIoPrio(boolean first, boolean socketIsEmpty) {
        // Depending on if socketIsEmpty is true we will arm the poll upfront and skip the initial transfer
        // attempt.
        // See https://github.com/axboe/liburing/wiki/io_uring-and-networking-in-2023#socket-state
        if (first) {
            // IORING_RECVSEND_POLL_FIRST and IORING_CQE_F_SOCK_NONEMPTY were added in the same release (5.19).
            // We need to check if it's supported as otherwise providing these would result in an -EINVAL.
            return socketIsEmpty && IoUring.isCqeFSockNonEmptySupported() ?
                    Native.IORING_RECVSEND_POLL_FIRST : 0;
        }
        return 0;
    }

    @Override
    protected int scheduleRead0(boolean first, boolean socketIsEmpty) {
        if (socket.protocolFamily() == SocketProtocolFamily.UNIX &&
                config.getReadMode() == DomainSocketReadMode.FILE_DESCRIPTORS) {
            return scheduleRecvReadFd();
        }
        assert readBuffer == null;
        assert readId == 0 : readId;
        final IoUringRecvByteAllocatorHandle allocHandle = (IoUringRecvByteAllocatorHandle) recvBufAllocHandle();

        if (bufferRing != null && bufferRing.isUsable()) {
            return scheduleReadProviderBuffer(bufferRing, first, socketIsEmpty);
        }

        // We either have no buffer ring configured or we force a recv without using a buffer ring.
        ByteBuf byteBuf = allocHandle.allocate(alloc());
        try {
            int fd = fd().intValue();
            IoRegistration registration = registration();
            short ioPrio = calculateRecvIoPrio(first, socketIsEmpty);
            int recvFlags = calculateRecvFlags(first);

            IoUringIoOps ops = IoUringIoOps.newRecv(fd, (byte) 0, ioPrio, recvFlags,
                    IoUring.memoryAddress(byteBuf) + byteBuf.writerIndex(), byteBuf.writableBytes(), nextOpsId());
            readId = registration.submit(ops);
            readOpCode = Native.IORING_OP_RECV;
            if (readId == 0) {
                return 0;
            }
            readBuffer = byteBuf;
            byteBuf = null;
            return 1;
        } finally {
            if (byteBuf != null) {
                byteBuf.release();
            }
        }
    }

    private int scheduleReadProviderBuffer(IoUringBufferRing bufferRing, boolean first, boolean socketIsEmpty) {
        short bgId = bufferRing.bufferGroupId();
        try {
            boolean multishot = IoUring.isRecvMultishotEnabled();
            byte flags = (byte) Native.IOSQE_BUFFER_SELECT;
            short ioPrio;
            final int recvFlags;
            if (multishot) {
                ioPrio = Native.IORING_RECV_MULTISHOT;
                recvFlags = 0;
            } else {
                // We should only use the calculate*() methods if this is not a multishot recv, as otherwise
                // the would be applied until the multishot will be re-armed.
                ioPrio = calculateRecvIoPrio(first, socketIsEmpty);
                recvFlags = calculateRecvFlags(first);
            }
            if (IoUring.isRecvsendBundleEnabled()) {
                // See https://github.com/axboe/liburing/wiki/
                // What's-new-with-io_uring-in-6.10#add-support-for-sendrecv-bundles
                ioPrio |= Native.IORING_RECVSEND_BUNDLE;
            }
            IoRegistration registration = registration();
            int fd = fd().intValue();
            IoUringIoOps ops = IoUringIoOps.newRecv(
                    fd, flags, ioPrio, recvFlags, 0,
                    0, nextOpsId(), bgId
            );
            readId = registration.submit(ops);
            readOpCode = Native.IORING_OP_RECV;
            if (readId == 0) {
                return 0;
            }
            if (multishot) {
                // Return -1 to signal we used multishot and so expect multiple recvComplete(...) calls.
                return -1;
            }
            return 1;
        } catch (IllegalArgumentException illegalArgumentException) {
            this.handleReadException(pipeline(), null, illegalArgumentException, false,
                    (IoUringRecvByteAllocatorHandle) recvBufAllocHandle());
            return 0;
        }
    }

    @Override
    protected void readComplete0(byte op, int res, int flags, short data, int outstanding) {
        if (op == Native.IORING_OP_RECVMSG) {
            readId = 0;
            if (res == Native.ERRNO_ECANCELED_NEGATIVE) {
                return;
            }
            final IoUringRecvByteAllocatorHandle allocHandle = (IoUringRecvByteAllocatorHandle) recvBufAllocHandle();
            final ChannelPipeline pipeline = pipeline();
            try {
                int nativeCallResult = res >= 0 ? res : Errors.ioResult("io_uring recvmsg", res);
                if (nativeCallResult == 0) {
                    // EOF: the peer closed the connection, so there is no control message to inspect.
                    shutdownInput(true);
                    return;
                }
                int nativeFd = readMsgHdrMemory.getScmRightsFd();
                allocHandle.lastBytesRead(nativeFd);
                allocHandle.incMessagesRead(1);
                pipeline.fireChannelRead(new FileDescriptor(nativeFd));
            } catch (Throwable throwable) {
                handleReadException(pipeline, null, throwable, false, allocHandle);
            } finally {
                allocHandle.readComplete();
                pipeline.fireChannelReadComplete();
            }
            return;
        }

        ByteBuf byteBuf = readBuffer;
        readBuffer = null;
        if (res == Native.ERRNO_ECANCELED_NEGATIVE) {
            readId = 0;
            // In case of cancellation we should reset the last used buffer ring to null as we will select a new one
            // when calling scheduleRead(..)
            if (byteBuf != null) {
                //recv without buffer ring
                byteBuf.release();
            }
            return;
        }
        boolean rearm = (flags & Native.IORING_CQE_F_MORE) == 0;
        boolean useBufferRing = (flags & Native.IORING_CQE_F_BUFFER) != 0;
        short bid = (short) (flags >> Native.IORING_CQE_BUFFER_SHIFT);
        boolean more = (flags & Native.IORING_CQE_F_BUF_MORE) != 0;

        boolean completeRead = shouldCompleteReadLoop(flags, isReadMultishot());
        if (rearm) {
            // Only reset if we don't use multi-shot or we need to re-arm because the multi-shot was cancelled.
            readId = 0;
        }

        boolean allDataRead = false;

        final IoUringRecvByteAllocatorHandle allocHandle = (IoUringRecvByteAllocatorHandle) recvBufAllocHandle();
        final ChannelPipeline pipeline = pipeline();

        try {
            if (res < 0) {
                if (res == Native.ERRNO_NOBUFS_NEGATIVE) {
                    // try to expand the buffer ring by adding more buffers to it if there is any space left.
                    if (!bufferRing.expand()) {
                        // We couldn't expand the ring anymore so notify the user that we did run out of buffers
                        // without the ability to expand it.
                        // If this happens to often the user should most likely increase the buffer ring size.
                        pipeline.fireUserEventTriggered(bufferRing.getExhaustedEvent());
                    }

                    // Let's trigger a read again without consulting the RecvByteBufAllocator.Handle as
                    // we can't count this as a "real" read operation.
                    // Because of how our BufferRing works we should have it filled again.
                    scheduleRead(allocHandle.isFirstRead());
                    return;
                }

                // If res is negative we should pass it to ioResult(...) which will either throw
                // or convert it to 0 if we could not read because the socket was not readable.
                allocHandle.lastBytesRead(ioResult("io_uring read", res));
            } else if (res > 0) {
                if (useBufferRing) {
                    // If RECVSEND_BUNDLE is used we need to do a bit more work here.
                    // In this case we might need to obtain multiple buffers out of the buffer ring as
                    // multiple of them might have been filled for one recv operation.
                    // See https://github.com/axboe/liburing/wiki/
                    // What's-new-with-io_uring-in-6.10#add-support-for-sendrecv-bundles
                    int read = res;
                    for (;;) {
                        int attemptedBytesRead = bufferRing.attemptedBytesRead(bid);
                        // Snapshot the number of allocated buffers before calling useBuffer(...) as that call
                        // might grow the ring (and so change allocatedBuffers) once the last posted buffer is
                        // consumed. The bundle completion we are walking here was produced by the kernel using
                        // the ring size as it was *before* any such growth, so the wrap-around for the next bid
                        // in this bundle must be computed with that same (old) size to stay in sync with the
                        // kernel.
                        int allocatedBuffers = bufferRing.allocatedBuffers();
                        byteBuf = bufferRing.useBuffer(bid, read, more);
                        read -= byteBuf.readableBytes();
                        allocHandle.attemptedBytesRead(attemptedBytesRead);
                        allocHandle.lastBytesRead(byteBuf.readableBytes());

                        assert read >= 0;
                        if (read == 0) {
                            // Just break here, we will handle the byteBuf below and also fill the bufferRing
                            // if needed later.
                            break;
                        }
                        allocHandle.incMessagesRead(1);
                        pipeline.fireChannelRead(byteBuf);
                        byteBuf = null;
                        bid = bufferRing.nextBid(bid, allocatedBuffers);
                        if (!allocHandle.continueReading()) {
                            // We should call fireChannelReadComplete() to mimic a normal read loop.
                            allocHandle.readComplete();
                            pipeline.fireChannelReadComplete();
                            allocHandle.reset(config());
                        }
                    }
                } else {
                    int attemptedBytesRead = byteBuf.writableBytes();
                    byteBuf.writerIndex(byteBuf.writerIndex() + res);
                    allocHandle.attemptedBytesRead(attemptedBytesRead);
                    allocHandle.lastBytesRead(res);
                }
            } else {
                // EOF which we signal with -1.
                allocHandle.lastBytesRead(-1);
            }
            if (allocHandle.lastBytesRead() <= 0) {
                // byteBuf might be null if we used a buffer ring.
                if (byteBuf != null) {
                    // nothing was read, release the buffer.
                    byteBuf.release();
                    byteBuf = null;
                }
                allDataRead = allocHandle.lastBytesRead() < 0;
                if (allDataRead) {
                    // There is nothing left to read as we received an EOF.
                    shutdownInput(true);
                }
                allocHandle.readComplete();
                pipeline.fireChannelReadComplete();
                return;
            }

            allocHandle.incMessagesRead(1);
            pipeline.fireChannelRead(byteBuf);
            byteBuf = null;
            scheduleNextRead(pipeline, allocHandle, rearm, completeRead);
        } catch (Throwable t) {
            handleReadException(pipeline, byteBuf, t, allDataRead, allocHandle);
        }
    }

    private boolean shouldCompleteReadLoop(int flags, boolean multishot) {
        if (socket.protocolFamily() == SocketProtocolFamily.UNIX && !IoUring.isUnixDomainSocketInqSupported()) {
            // Older kernels cannot report IORING_CQE_F_SOCK_NONEMPTY for UDS, so the read-loop boundary cannot be
            // determined reliably.
            // Multishot recv does not produce an EAGAIN completion while it remains armed, so
            // complete the read loop for each multishot completion. A one-shot recv can continue until EAGAIN.
            return multishot;
        }
        return socketIsEmpty(flags);
    }

    private void scheduleNextRead(ChannelPipeline pipeline, IoUringRecvByteAllocatorHandle allocHandle,
                                  boolean rearm, boolean completeRead) {
        // After POLLRDHUP the last bytes can arrive without IORING_CQE_F_SOCK_NONEMPTY.
        // We still need another recv to observe the pending reset or EOF.
        if (allocHandle.continueReading() && (!completeRead || allocHandle.isRdHupReceived())) {
            if (rearm) {
                // We only should schedule another read if we need to rearm.
                // See https://github.com/axboe/liburing/wiki/io_uring-and-networking-in-2023#multi-shot
                scheduleRead(false);
            }
        } else {
            // We did not fill the whole ByteBuf so we should break the "read loop" and try again later.
            allocHandle.readComplete();
            pipeline.fireChannelReadComplete();
        }
    }

    private void handleReadException(ChannelPipeline pipeline, ByteBuf byteBuf,
                                             Throwable cause, boolean allDataRead,
                                             IoUringRecvByteAllocatorHandle allocHandle) {
        if (byteBuf != null) {
            if (byteBuf.isReadable()) {
                pipeline.fireChannelRead(byteBuf);
            } else {
                byteBuf.release();
            }
        }
        allocHandle.readComplete();
        pipeline.fireChannelReadComplete();
        pipeline.fireExceptionCaught(cause);
        if (cause instanceof IOException) {
            // The connection is broken (for example reset), so there is nothing to half-close.
            closeAfterReadFailure();
        } else if (allDataRead) {
            shutdownInput(true);
        }
    }

    private boolean handleWriteCompleteFileRegion(ChannelOutboundBuffer channelOutboundBuffer,
                                                  IoUringFileRegion fileRegion, int res, short data) {
        try {
            if (res == Native.ERRNO_ECANCELED_NEGATIVE) {
                return true;
            }
            int result = res >= 0 ? res : ioResult("io_uring splice", res);
            if (result == 0 && fileRegion.count() > 0) {
                validateFileRegion(fileRegion.fileRegion, fileRegion.transfered());
                return false;
            }
            int progress = fileRegion.handleResult(result, data);
            if (progress == -1) {
                // Done with writing
                channelOutboundBuffer.remove();
            }
        } catch (Throwable cause) {
            handleWriteError(cause);
        }
        return true;
    }

    @Override
    boolean writeComplete0(byte op, int res, int flags, long data, int outstanding) {
        if ((flags & Native.IORING_CQE_F_NOTIF) == 0) {
            // We only want to reset these if IORING_CQE_F_NOTIF is not set.
            // If it's set we know this is only an extra notification for a write but we already handled
            // the write completions before.
            // See https://man7.org/linux/man-pages/man2/io_uring_enter.2.html section: IORING_OP_SEND_ZC
            writeId = 0;
            writeOpCode = 0;
        }
        if (isZeroCopyWrite(op)) {
            return handleWriteCompleteZeroCopy(op, res, flags, data);
        }
        ChannelOutboundBuffer channelOutboundBuffer = outboundBuffer();
        if (op == Native.IORING_OP_SENDMSG) {
            closePendingSendFd();
            // A failed batch may still return an error after shutdownOutput(). It must not close the input.
            if (channelOutboundBuffer == null || res == Native.ERRNO_ECANCELED_NEGATIVE) {
                return true;
            }
            try {
                int nativeCallResult = res >= 0 ? res : Errors.ioResult("io_uring sendmsg", res);
                if (nativeCallResult >= 0) {
                    channelOutboundBuffer.remove();
                }
            } catch (Throwable throwable) {
                handleWriteError(throwable);
            }
            return true;
        }
        if (channelOutboundBuffer == null) {
            // The completion may arrive after close() or shutdownOutput() already dropped the buffer.
            releaseFileRegionChunkBuf();
            return true;
        }

        Object current = channelOutboundBuffer.current();
        if (current instanceof IoUringFileRegion) {
            IoUringFileRegion fileRegion = (IoUringFileRegion) current;
            // A splice picks its own data to tell its two stages apart, so narrowing here can not drop bits.
            return handleWriteCompleteFileRegion(channelOutboundBuffer, fileRegion, res, (short) data);
        }

        if (current instanceof FileRegion) {
            return handleWriteCompleteGenericFileRegion(
                    channelOutboundBuffer, (FileRegion) current, res);
        }

        if (res >= 0) {
            channelOutboundBuffer.removeBytes(res);
        } else if (res == Native.ERRNO_ECANCELED_NEGATIVE) {
            return true;
        } else {
            try {
                if (ioResult("io_uring write", res) == 0) {
                    return false;
                }
            } catch (Throwable cause) {
                handleWriteError(cause);
            }
        }
        return true;
    }

    @Override
    protected void cancelOutstandingReads(IoRegistration registration, int numOutstandingReads) {
        if (readId != 0) {
            // Let's try to cancel outstanding reads as these might be submitted and waiting for data (via fastpoll).
            assert numOutstandingReads == 1 || numOutstandingReads == -1;
            IoUringIoOps ops = IoUringIoOps.newAsyncCancel((byte) 0, readId, readOpCode);
            long id = registration.submit(ops);
            assert id != 0;
            readId = 0;
        }
    }

    @Override
    protected void cancelOutstandingWrites(IoRegistration registration, int numOutstandingWrites) {
        if (writeId != 0) {
            // Let's try to cancel outstanding writes as these might be submitted and waiting to finish writing
            // (via fastpoll).
            assert numOutstandingWrites == 1;
            assert writeOpCode != 0;
            long id = registration.submit(IoUringIoOps.newAsyncCancel((byte) 0, writeId, writeOpCode));
            assert id != 0;
            writeId = 0;
        }
    }

    @Override
    protected boolean socketIsEmpty(int flags) {
        if (socket.protocolFamily() == SocketProtocolFamily.UNIX && !IoUring.isUnixDomainSocketInqSupported()) {
            return false;
        }
        return IoUring.isCqeFSockNonEmptySupported() && (flags & Native.IORING_CQE_F_SOCK_NONEMPTY) == 0;
    }

    @Override
    protected boolean allowMultiShotPollIn() {
        if (socket.protocolFamily() == SocketProtocolFamily.UNIX) {
            // UNIX domain sockets do not support IORING_CQE_F_SOCK_NONEMPTY and POLL_ADD_MULTI is edge-triggered
            // so we should disable it
            return false;
        }
        return super.allowMultiShotPollIn();
    }

    @Override
    public ChannelConfig config() {
        return config;
    }

    private boolean isSendmsgZcSupported() {
        return IoUring.isSendmsgZcSupported() && socket.protocolFamily() != SocketProtocolFamily.UNIX;
    }

    private IoUringIoOps prepSendFdIoOps(FileDescriptor fileDescriptor, MsgHdrMemory msgHdrMemory) {
        msgHdrMemory.setScmRightsFd(fileDescriptor.intValue());
        return IoUringIoOps.newSendmsg(
                fd().intValue(), (byte) 0, 0, msgHdrMemory.address(), msgHdrMemory.idx());
    }

    private void takeSendZCBuffers(long data) {
        PendingZeroCopyWrites.PendingWrite write = pendingZeroCopyWrites.register(data);
        if (retainedWriteBuffers == null) {
            if (currentWrite.opcode() == Native.IORING_OP_SENDMSG_ZC) {
                zeroCopyBatch.transferTo(write);
            } else {
                write.add(((ByteBuf) outboundBuffer().current()).retain());
            }
        } else {
            // Shutdown may have cleared the outbound buffer before the primary CQE; use the retained buffers.
            for (int i = 0; i < retainedWriteBuffers.size(); i++) {
                write.add(retainedWriteBuffers.get(i));
            }
            retainedWriteBuffers = Collections.emptyList();
        }
    }

    private boolean handleWriteCompleteZeroCopy(byte op, int res, int flags, long data) {
        if ((flags & Native.IORING_CQE_F_NOTIF) != 0) {
            pendingZeroCopyWrites.release(data);
            return true;
        }
        if ((flags & Native.IORING_CQE_F_MORE) != 0) {
            // Establish notification ownership before removeBytes() can notify a write listener.
            takeSendZCBuffers(data);
        } else {
            pendingZeroCopyWrites.recycle(data);
            if (op == Native.IORING_OP_SENDMSG_ZC) {
                zeroCopyBatch.release();
            }
        }
        ChannelOutboundBuffer channelOutboundBuffer = outboundBuffer();
        if (channelOutboundBuffer == null) {
            return true;
        }
        if (res >= 0) {
            channelOutboundBuffer.removeBytes(res);
            return true;
        }
        if (res == Native.ERRNO_ECANCELED_NEGATIVE) {
            return true;
        }
        try {
            String msg = op == Native.IORING_OP_SEND_ZC ? "io_uring sendzc" : "io_uring sendmsg_zc";
            return ioResult(msg, res) != 0;
        } catch (Throwable cause) {
            handleWriteError(cause);
            return true;
        }
    }

    private int scheduleRecvReadFd() {
        // we can reuse the same memory for any fd
        // because we only submit one outstanding read
        if (readMsgHdrMemory == null) {
            readMsgHdrMemory = new MsgHdrMemory();
        }
        readMsgHdrMemory.prepRecvReadFd();
        IoRegistration registration = registration();
        IoUringIoOps ioUringIoOps = IoUringIoOps.newRecvmsg(
                fd().intValue(), (byte) 0, 0, readMsgHdrMemory.address(), readMsgHdrMemory.idx());
        readId = registration.submit(ioUringIoOps);
        readOpCode = Native.IORING_OP_RECVMSG;
        if (readId == 0) {
            MsgHdrMemory memory = readMsgHdrMemory;
            readMsgHdrMemory = null;
            memory.release();
            return 0;
        }
        return 1;
    }

    // Returns true when the completion can be treated as "written all" for this SQE
    // (the framework may still schedule further writes from the outbound buffer); returns
    // false to signal the framework that POLLOUT should be armed so the chunk buffer is
    // resubmitted once the socket becomes writable again.
    private boolean handleWriteCompleteGenericFileRegion(
            ChannelOutboundBuffer channelOutboundBuffer, FileRegion region, int res) {
        try {
            if (res == Native.ERRNO_ECANCELED_NEGATIVE) {
                releaseFileRegionChunkBuf();
                return true;
            }
            if (res >= 0) {
                ByteBuf buf = fileRegionChunkBuf;
                assert buf != null;
                buf.skipBytes(res);
                if (!buf.isReadable()) {
                    // Chunk fully sent.
                    releaseFileRegionChunkBuf();
                    if (region.transferred() >= region.count()) {
                        channelOutboundBuffer.remove();
                    }
                } else {
                    // Partial send -- schedule POLLOUT to re-send the remainder.
                    return false;
                }
            } else {
                // Keep the chunk buffer -- on retryable errors (EAGAIN) ioResult returns 0
                // and scheduleWriteFileRegion() will re-submit the same fileRegionChunkBuf
                // once POLLOUT fires. On a non-retryable error ioResult throws, and the
                // outer catch releases the buffer.
                if (ioResult("io_uring write", res) == 0) {
                    return false;
                }
            }
        } catch (Throwable cause) {
            releaseFileRegionChunkBuf();
            handleWriteError(cause);
        }
        return true;
    }

    private void releaseFileRegionChunkBuf() {
        if (fileRegionChunkBuf != null) {
            fileRegionChunkBuf.release();
            fileRegionChunkBuf = null;
        }
    }

    @Override
    protected void unregistered() {
        super.unregistered();
        releaseFileRegionChunkBuf();
        if (readMsgHdrMemory != null) {
            readMsgHdrMemory.release();
            readMsgHdrMemory = null;
        }
        if (writeMsgHdrMemory != null) {
            writeMsgHdrMemory.release();
            writeMsgHdrMemory = null;
        }
    }

    @Override
    boolean isPollInFirst() {
        if (socket.protocolFamily() == SocketProtocolFamily.UNIX &&
                config.getReadMode() == DomainSocketReadMode.FILE_DESCRIPTORS) {
            return false;
        }
        return bufferRing == null || !bufferRing.isUsable();
    }

    /**
     * A {@link WritableByteChannel} backed by a {@link ByteBuf}.
     * Writes are capped to {@link ByteBuf#writableBytes()} to prevent overflow
     * when {@link FileRegion#transferTo} writes more than the chunk size.
     */
    private static final class ByteBufWritableByteChannel implements WritableByteChannel {
        private final ByteBuf buf;

        ByteBufWritableByteChannel(ByteBuf buf) {
            this.buf = buf;
        }

        @Override
        public int write(ByteBuffer src) {
            int toWrite = Math.min(src.remaining(), buf.writableBytes());
            if (toWrite == 0) {
                return 0;
            }
            if (toWrite < src.remaining()) {
                int oldLimit = src.limit();
                src.limit(src.position() + toWrite);
                buf.writeBytes(src);
                src.limit(oldLimit);
                return toWrite;
            }
            buf.writeBytes(src);
            return toWrite;
        }

        @Override
        public boolean isOpen() {
            return true;
        }

        @Override
        public void close() {
            // NOOP
        }
    }

    @Override
    protected boolean isAllowHalfClosure() {
        return config.isAllowHalfClosure();
    }

    /**
     * The buffers of the {@code SENDMSG_ZC} that is in flight.
     * <p>
     * A message that reaches the zero-copy threshold is sent from its own memory. Smaller messages are not worth
     * pinning their pages, so every run of adjacent small messages is copied into one buffer and only takes one
     * iovec:
     * <pre>
     * messages: small small LARGE small LARGE LARGE small small
     * iovecs:   [  merged  ] LARGE [mer.] LARGE LARGE [  merged  ]
     * </pre>
     */
    private static final class ZeroCopyBatch implements ChannelOutboundBuffer.MessageProcessor {
        // The pooled allocator pools up to 4MiB, the adaptive allocator only up to 1MiB.
        private static final int MERGED_MAX_SIZE = Math.min(4 * 1024 * 1024,
                Math.max(1, SystemPropertyUtil.getInt("io.netty.iouring.zeroCopyMergedMaxSize", 64 * 1024)));

        // The messages that are sent from their own memory, these are not retained yet.
        private final List<ByteBuf> largeBuffers = new ArrayList<>(4);
        // Holds the bytes of the small messages, the batch owns the reference it was allocated with.
        private ByteBuf merged;
        // Start of the run of small messages in merged that was not added to the iovArray yet.
        private int runStart;
        private IovArray iovArray;
        private int threshold;
        private long smallBytes;
        private boolean hasLarge;
        private boolean scanning;

        /**
         * Returns a {@link ChannelOutboundBuffer.MessageProcessor} that adds the messages to {@code iovArray} like
         * the {@code iovArray} itself would do for a writev. This also tells which messages fit and how many bytes
         * need to be copied, so one allocation is enough.
         */
        ChannelOutboundBuffer.MessageProcessor scan(int threshold, IovArray iovArray) {
            this.iovArray = iovArray;
            this.threshold = threshold;
            smallBytes = 0;
            hasLarge = false;
            scanning = true;
            return this;
        }

        /**
         * Returns {@code true} if a scanned iovec reaches the threshold and the preceding small iovecs fit in the
         * merged buffer. The result is only valid once.
         */
        boolean scannedLarge() {
            boolean large = hasLarge;
            hasLarge = false;
            scanning = false;
            return large;
        }

        /**
         * Allocates the buffer for the scanned small messages. Returns {@code false} if there is no memory for it,
         * the iovArray still holds the entries of the scan then, so the messages can be written with a writev. This
         * must not throw as it also runs while handling a completion, where an {@link Error} ends the event loop.
         */
        boolean allocateMerged(ByteBufAllocator allocator) {
            if (smallBytes != 0) {
                // What does not fit is written later.
                int capacity = (int) Math.min(smallBytes, MERGED_MAX_SIZE);
                try {
                    merged = allocator.directBuffer(capacity, capacity);
                } catch (Exception | OutOfMemoryError e) {
                    return false;
                }
                runStart = 0;
            }
            return true;
        }

        /**
         * Replaces the entries that were added to the iovArray during the scan.
         */
        void collect(ChannelOutboundBuffer in, IovArray iovArray, int offset) throws Exception {
            iovArray.truncate(offset);
            in.forEachFlushedMessage(this);
            addMergedSmallBuffers();
        }

        @Override
        public boolean processMessage(Object msg) throws Exception {
            if (scanning) {
                int count = iovArray.count();
                boolean added = iovArray.processMessage(msg);
                // Look at the entries and not at the message, a message may consist of multiple buffers.
                for (int i = count; i < iovArray.count(); i++) {
                    long length = iovArray.length(i);
                    if (length < threshold) {
                        smallBytes += length;
                    } else if (smallBytes <= MERGED_MAX_SIZE) {
                        hasLarge = true;
                    }
                }
                return added;
            }
            if (!(msg instanceof ByteBuf)) {
                return false;
            }
            ByteBuf buf = (ByteBuf) msg;
            int index = buf.readerIndex();
            int readableBytes = buf.readableBytes();
            // All buffers of a message that is smaller than the threshold are smaller too, so copy it at once.
            if (readableBytes < threshold || buf.nioBufferCount() == 1) {
                return add(buf, index, readableBytes);
            }
            for (ByteBuffer nioBuffer : buf.nioBuffers(index, readableBytes)) {
                int length = nioBuffer.remaining();
                if (!add(buf, index, length)) {
                    return false;
                }
                index += length;
            }
            return true;
        }

        private boolean add(ByteBuf buf, int index, int length) {
            if (length < threshold) {
                if (length == 0) {
                    return true;
                }
                if (merged == null) {
                    return false;
                }
                // Copy what fits, the rest of the buffer is written later.
                int copied = Math.min(length, merged.writableBytes());
                merged.writeBytes(buf, index, copied);
                return copied == length;
            }
            if (!addMergedSmallBuffers()) {
                return false;
            }
            int count = iovArray.count();
            boolean added = iovArray.add(buf, index, length);
            // IovArray.add(...) may return false although the entry was added, so check the count.
            if (iovArray.count() != count
                    && (largeBuffers.isEmpty() || largeBuffers.get(largeBuffers.size() - 1) != buf)) {
                // A message that consists of CompositeByteBuf has one reference count for
                // all of them, and its buffers are added one after another. So it is enough to track it once.
                largeBuffers.add(buf);
            }
            return added;
        }

        private boolean addMergedSmallBuffers() {
            if (merged == null || merged.writerIndex() == runStart) {
                return true;
            }
            if (!iovArray.add(merged, runStart, merged.writerIndex() - runStart)) {
                return false;
            }
            runStart = merged.writerIndex();
            return true;
        }

        void transferTo(PendingZeroCopyWrites.PendingWrite write) {
            for (int i = 0; i < largeBuffers.size(); i++) {
                write.add(largeBuffers.get(i).retain());
            }
            if (merged != null) {
                write.add(merged);
            }
            largeBuffers.clear();
            merged = null;
        }

        /**
         * Same as {@link #transferTo(PendingZeroCopyWrites.PendingWrite)}, but for the case that the outbound
         * messages are released before the write completes.
         */
        List<ReferenceCounted> retain() {
            List<ReferenceCounted> buffers = new ArrayList<>(largeBuffers.size() + 1);
            for (int i = 0; i < largeBuffers.size(); i++) {
                buffers.add(largeBuffers.get(i).retain());
            }
            if (merged != null) {
                buffers.add(merged);
            }
            largeBuffers.clear();
            merged = null;
            return buffers;
        }

        /**
         * Must be called if the kernel doesn't reference the buffers (anymore).
         */
        void release() {
            if (merged != null) {
                merged.release();
                merged = null;
            }
            largeBuffers.clear();
        }
    }
}
