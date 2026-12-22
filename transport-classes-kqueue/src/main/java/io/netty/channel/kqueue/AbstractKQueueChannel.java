/*
 * Copyright 2016 The Netty Project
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
package io.netty.channel.kqueue;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.channel.AbstractChannel;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelException;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.ChannelShutdownDirection;
import io.netty.channel.ChannelShutdownType;
import io.netty.channel.EventLoop;
import io.netty.channel.IoEvent;
import io.netty.channel.IoRegistration;
import io.netty.channel.RecvByteBufAllocator;
import io.netty.channel.unix.FileDescriptor;
import io.netty.channel.unix.UnixChannel;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.CompletionHandler;
import io.netty.util.concurrent.Promise;

import java.io.IOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.AlreadyConnectedException;
import java.nio.channels.UnresolvedAddressException;

import static io.netty.channel.internal.ChannelUtils.WRITE_STATUS_SNDBUF_FULL;
import static io.netty.channel.unix.UnixChannelUtil.computeRemoteAddr;
import static io.netty.util.internal.ObjectUtil.checkNotNull;

abstract class AbstractKQueueChannel extends AbstractChannel implements UnixChannel {

    /**
     * The future of the current connection attempt.  If not null, subsequent
     * connection attempts will fail.
     */
    private Promise<Void> connectPromise;
    private SocketAddress requestedRemoteAddress;

    // The initial data that was sent by a TCP_FASTOPEN_CONNECT. Its bytes are only removed from the
    // ChannelOutboundBuffer once the connect is complete, so listeners of the initial write see an active channel.
    private ChannelOutboundBuffer fastOpenOutboundBuffer;
    private Object fastOpenData;
    private long fastOpenBytes;

    private final KQueueIoHandle ioHandle = new KQueueIoHandleImpl();
    final BsdSocket socket;
    private IoRegistration registration;
    private boolean readFilterEnabled;
    private boolean writeFilterEnabled;

    boolean readReadyRunnablePending;
    boolean inputClosedSeenErrorOnRead;
    protected volatile boolean active;
    private volatile SocketAddress local;
    private volatile SocketAddress remote;

    AbstractKQueueChannel(EventLoop eventLoop, Channel parent, BsdSocket fd, boolean active, boolean hasDisconnect) {
        super(eventLoop, KQueueIoHandle.class, parent, DefaultChannelId.newInstance(), hasDisconnect);
        socket = checkNotNull(fd, "fd");
        this.active = active;
        if (active) {
            // Directly cache the remote and local addresses
            // See https://github.com/netty/netty/issues/2359
            local = fd.localAddress();
            remote = fd.remoteAddress();
        }
    }

    AbstractKQueueChannel(EventLoop eventLoop, Channel parent, BsdSocket fd, SocketAddress remote,
                          boolean hasDisconnect) {
        super(eventLoop, KQueueIoHandle.class, parent, DefaultChannelId.newInstance(), hasDisconnect);
        socket = checkNotNull(fd, "fd");
        active = true;
        // Directly cache the remote and local addresses
        // See https://github.com/netty/netty/issues/2359
        this.remote = remote;
        local = fd.localAddress();
    }

    static boolean isSoErrorZero(BsdSocket fd) {
        try {
            return fd.getSoError() == 0;
        } catch (IOException e) {
            throw new ChannelException(e);
        }
    }

    protected final IoRegistration registration() {
        assert registration != null;
        return registration;
    }

    @Override
    public final FileDescriptor fd() {
        return socket;
    }

    @Override
    public boolean isActive() {
        return active;
    }

    /**
     * Remember that {@code bytes} of {@code data}, the current message of {@code in}, were sent by a
     * TCP_FASTOPEN_CONNECT.
     */
    final void fastOpenDataSent(ChannelOutboundBuffer in, Object data, long bytes) {
        fastOpenOutboundBuffer = in;
        fastOpenData = data;
        fastOpenBytes = bytes;
    }

    /**
     * Removes the bytes that were sent by a TCP_FASTOPEN_CONNECT from the {@link ChannelOutboundBuffer} if the
     * channel was connected, and forgets about them otherwise. Must be called before the
     * {@link ChannelOutboundBuffer} is written or its messages are failed.
     *
     * @return {@code true} if bytes were removed.
     */
    final boolean removeFastOpenData() {
        ChannelOutboundBuffer in = fastOpenOutboundBuffer;
        if (in == null) {
            return false;
        }
        Object data = fastOpenData;
        long bytes = fastOpenBytes;
        fastOpenOutboundBuffer = null;
        fastOpenData = null;
        fastOpenBytes = 0;
        if (!isActive() || in.current() != data) {
            return false;
        }
        in.removeBytes(bytes);
        return true;
    }

    @Override
    protected void doClose(Promise<Void> promise) {
        // Clear kqueue registrations *before* we close the file descriptor.
        // Otherwise, the filter removals might hit a reused file descriptor.
        doDeregister(newPromise());

        active = false;
        // Even if we allow half closed sockets we should give up on reading. Otherwise we may allow a read attempt on a
        // socket which has not even been connected yet. This has been observed to block during unit tests.
        inputClosedSeenErrorOnRead = true;
        try {
            socket.close();
        } catch (Throwable cause) {
            promise.setFailure(cause);
            return;
        }
        promise.setSuccess(null);
    }

    @Override
    protected void doDisconnect(Promise<Void> promise)  {
        doClose(promise);
    }

    void resetCachedAddresses() {
        local = socket.localAddress();
        remote = socket.remoteAddress();
    }

    @Override
    public boolean isOpen() {
        return socket.isOpen();
    }

    @Override
    protected void doDeregister(Promise<Void> promise) {
        IoRegistration registration = this.registration;
        if (registration != null) {
            // As unregisteredFilters() may have not been called because isOpen() returned false we just set both
            // filters to false, to ensure a consistent state in all cases.
            // Make sure we unregister our filters from kqueue!
            readFilter(false);
            writeFilter(false);
            clearRdHup0();

            registration.cancel();
            this.registration = null;
        }
        promise.setSuccess(null);
    }

    private void clearRdHup0() {
        submit(KQueueIoOps.newOps(Native.EVFILT_SOCK, Native.EV_DELETE_DISABLE, Native.NOTE_RDHUP));
    }

    /**
     * Stop getting notified about the remote peer closing its write side, but keep getting notified if the connection
     * is reset or disconnected. This is needed once the input is shut down on a half-closed channel as there is
     * nothing else that would notice the reset, which would leave the channel (and its file descriptor) open forever.
     */
    private void watchForReset0() {
        submit(KQueueIoOps.newOps(Native.EVFILT_SOCK, Native.EV_ADD, Native.NOTE_RESET_MASK));
    }

    private void submit(KQueueIoOps ops) {
        if (!isOpen()) {
            // If the channel was closed in the meantime we should just drop the ops as otherwise we might end up
            // affected another channel that re-used the fd.
            return;
        }
        IoRegistration registration = this.registration;
        if (registration == null) {
            // Not registered yet. The filters will be submitted as part of doRegister(...) once the registration
            // is done.
            return;
        }
        try {
            registration.submit(ops);
        } catch (Exception e) {
            throw new ChannelException(e);
        }
    }

    @Override
    protected final void doBeginRead() throws Exception {
        // Channel.read() or ChannelHandlerContext.read() was called
        readPending = true;

        // We must set the read flag here as it is possible the user didn't read in the last read loop, the
        // executeReadReadyRunnable could read nothing, and if the user doesn't explicitly call read they will
        // never get data after this.
        readFilter(true);
    }

    @Override
    protected void doRegister(Promise<Void> promise) {
        executor().register(ioHandle).addListener(f -> {
            if (f.isSuccess()) {
                this.registration = (IoRegistration) f.getNow();
                // Just in case the previous EventLoop was shutdown abruptly, or an event is still pending on the old
                // EventLoop make sure the readReadyRunnablePending variable is reset so we will be able to execute
                // the Runnable on the new EventLoop.
                readReadyRunnablePending = false;

                submit(KQueueIoOps.newOps(Native.EVFILT_SOCK, Native.EV_ADD, Native.NOTE_RDHUP));

                // Add the write event first so we get notified of connection refused on the client side!
                if (writeFilterEnabled) {
                    submit(Native.WRITE_ENABLED_OPS);
                }
                if (readFilterEnabled) {
                    submit(Native.READ_ENABLED_OPS);
                }
                promise.setSuccess(null);
            } else {
                promise.setFailure(f.cause());
            }
        });
    }

    /**
     * Returns an off-heap copy of the specified {@link ByteBuf}, and releases the original one.
     */
    protected final ByteBuf newDirectBuffer(ByteBuf buf) {
        return newDirectBuffer(buf, buf);
    }

    /**
     * Returns an off-heap copy of the specified {@link ByteBuf}, and releases the specified holder.
     * The caller must ensure that the holder releases the original {@link ByteBuf} when the holder is released by
     * this method.
     */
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

    protected static void checkResolvable(InetSocketAddress addr) {
        if (addr.isUnresolved()) {
            throw new UnresolvedAddressException();
        }
    }

    /**
     * Read bytes into the given {@link ByteBuf} and return the amount.
     */
    protected final int doReadBytes(ByteBuf byteBuf) throws Exception {
        int writerIndex = byteBuf.writerIndex();
        int localReadAmount;
        recvBufAllocHandle().attemptedBytesRead(byteBuf.writableBytes());
        if (byteBuf.hasMemoryAddress()) {
            localReadAmount = socket.readAddress(byteBuf.memoryAddress(), writerIndex, byteBuf.capacity());
        } else {
            ByteBuffer buf = byteBuf.internalNioBuffer(writerIndex, byteBuf.writableBytes());
            localReadAmount = socket.read(buf, buf.position(), buf.limit());
        }
        if (localReadAmount > 0) {
            byteBuf.writerIndex(writerIndex + localReadAmount);
        }
        return localReadAmount;
    }

    protected final int doWriteBytes(ChannelOutboundBuffer in, ByteBuf buf) throws Exception {
        if (buf.hasMemoryAddress()) {
            int localFlushedAmount = socket.writeAddress(buf.memoryAddress(), buf.readerIndex(), buf.writerIndex());
            if (localFlushedAmount > 0) {
                in.removeBytes(localFlushedAmount);
                return 1;
            }
        } else {
            final ByteBuffer nioBuf = buf.nioBufferCount() == 1?
                    buf.internalNioBuffer(buf.readerIndex(), buf.readableBytes()) : buf.nioBuffer();
            int localFlushedAmount = socket.write(nioBuf, nioBuf.position(), nioBuf.limit());
            if (localFlushedAmount > 0) {
                nioBuf.position(nioBuf.position() + localFlushedAmount);
                in.removeBytes(localFlushedAmount);
                return 1;
            }
        }
        return WRITE_STATUS_SNDBUF_FULL;
    }

    final boolean shouldBreakReadReady() {
        return isShutdown(ChannelShutdownDirection.Inbound) && (inputClosedSeenErrorOnRead || !isAllowHalfClosure());
    }

    protected boolean isAllowHalfClosure() {
        return false;
    }

    final void clearReadFilter() {
        // Only clear if registered with an EventLoop as otherwise
        if (isRegistered()) {
            final EventLoop loop = executor();
            if (loop.inEventLoop()) {
                clearReadFilter0();
            } else {
                // schedule a task to clear the EPOLLIN as it is not safe to modify it directly
                loop.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (!readPending && !config().isAutoRead()) {
                            // Still no read triggered so clear it now
                            clearReadFilter0();
                        }
                    }
                });
            }
        } else  {
            // The EventLoop is not registered atm so just update the flags so the correct value
            // will be used once the channel is registered
            readFilterEnabled = false;
        }
    }

    void readFilter(boolean readFilterEnabled) {
        if (this.readFilterEnabled != readFilterEnabled) {
            this.readFilterEnabled = readFilterEnabled;
            submit(readFilterEnabled ? Native.READ_ENABLED_OPS : Native.READ_DISABLED_OPS);
        }
    }

    void writeFilter(boolean writeFilterEnabled) {
        if (this.writeFilterEnabled != writeFilterEnabled) {
            this.writeFilterEnabled = writeFilterEnabled;
            submit(writeFilterEnabled ? Native.WRITE_ENABLED_OPS : Native.WRITE_DISABLED_OPS);
        }
    }

    @Override
    protected void doConnect(
            final SocketAddress remoteAddress, final SocketAddress localAddress, final Promise<Void> promise) {
        final boolean connected;
        requestedRemoteAddress = remoteAddress;
        try {
            connected = doConnect(remoteAddress, localAddress);
        } catch (Throwable cause) {
            // The connect failed, so we don't know if the initial data that was sent by TCP_FASTOPEN_CONNECT
            // was received.
            removeFastOpenData();
            promise.setFailure(cause);
            return;
        }
        if (connected) {
            promise.setSuccess(null);
            completeFastOpenConnect();
        } else {
            connectPromise = promise;
        }
    }

    /**
     * The connect is complete and the channel was notified, so remove the initial data that was sent by
     * TCP_FASTOPEN_CONNECT now and write what is left of it.
     */
    private void completeFastOpenConnect() {
        if (removeFastOpenData()) {
            writeFlushed();
        }
    }

    @Override
    protected boolean isWriteFlushedScheduled() {
        return writeFilterEnabled;
    }

    private final class KQueueIoHandleImpl  implements KQueueIoHandle {
        @Override
        public int ident() {
            return fd().intValue();
        }

        @Override
        public void close() {
            ioTransport().close(CompletionHandler.ignore());
        }

        @Override
        public void handle(IoRegistration registration, IoEvent event) {
            KQueueIoEvent kqueueEvent = (KQueueIoEvent) event;
            final short filter = kqueueEvent.filter();
            final short flags = kqueueEvent.flags();
            final int fflags = kqueueEvent.fflags();
            final long data = kqueueEvent.data();

            // First check for EPOLLOUT as we may need to fail the connect Promise<Void> before try
            // to read from the file descriptor.
            if (filter == Native.EVFILT_WRITE) {
                writeReady();
            } else if (filter == Native.EVFILT_READ) {
                // Check READ before EOF to ensure all data is read before shutting down the input.
                readReady();
            } else if (filter == Native.EVFILT_SOCK && (fflags & (Native.NOTE_RDHUP | Native.NOTE_RESET_MASK)) != 0) {
                readEOF(fflags);
                return;
            }

            // Check if EV_EOF was set, this will notify us for connection-reset in which case
            // we may close the channel directly or try to read more data depending on the state of the
            // Channel and also depending on the AbstractKQueueChannel subtype.
            if ((flags & Native.EV_EOF) != 0) {
                readEOF();
            }
        }
    }

    boolean readPending;
    private KQueueRecvByteAllocatorHandle allocHandle;

    final void readReady() {
        if (connectPromise != null) {
            // Defer reads until finishConnect(). With half-closure disabled, shouldBreakReadReady() treats
            // the inactive channel as shut down, clearing readPending and disabling the filter before any
            // socket read. Our read filter is level-triggered, so it reports unread data again after
            // finishConnect() and may repeat READ on each poll until WRITE or EOF arrives.
            return;
        }
        // Check READ before EOF to ensure all data is read before shutting down the input.
        KQueueRecvByteAllocatorHandle allocHandle = (KQueueRecvByteAllocatorHandle) recvBufAllocHandle();
        readReady(allocHandle);
    }

    abstract void readReady(KQueueRecvByteAllocatorHandle allocHandle);

    final boolean shouldStopReading(ChannelConfig config) {
        // Check if there is a readPending which was not processed yet.
        // This could be for two reasons:
        // * The user called Channel.read() or ChannelHandlerContext.read() in channelRead(...) method
        // * The user called Channel.read() or ChannelHandlerContext.read() in channelReadComplete(...) method
        //
        // See https://github.com/netty/netty/issues/2254
        return !readPending && !config.isAutoRead();
    }

    final boolean failConnectPromise(Throwable cause) {
        if (connectPromise != null) {
            // readReady() defers normal reads until finishConnect(). If a read still fails during connect,
            // fail the promise here. On macOS, read() can consume the error and leave SO_ERROR at zero, making
            // finishConnect() incorrectly report success. See https://github.com/netty/netty/pull/7738.
            Promise<Void> connectPromise = AbstractKQueueChannel.this.connectPromise;
            AbstractKQueueChannel.this.connectPromise = null;
            // The connect failed, so we don't know if the initial data that was sent by TCP_FASTOPEN_CONNECT
            // was received.
            removeFastOpenData();
            if (connectPromise.tryFailure((cause instanceof ConnectException) ? cause
                            : new ConnectException("failed to connect").initCause(cause))) {
                return true;
            }
        }
        return false;
    }

    private void writeReady() {
        if (connectPromise != null) {
            // pending connect which is now complete so handle it.
            finishConnect();
        } else if (!socket.isOutputShutdown()) {
            // directly call writeFlushedNow() to force a flush now
            writeFlushedNow();
        }
    }

    /**
     * Shutdown the input side of the channel.
     */
    void shutdownInput(boolean readEOF) {
        // We need to take special care of calling finishConnect() if readEOF is true and we not
        // fulfilled the connectPromise yet. If we fail to do so the connectPromise will be failed
        // with a ClosedChannelException as a close() will happen and so the FD is closed before we
        // have a chance to call finishConnect() later on. Calling finishConnect() here will ensure
        // we observe the correct exception in case of a connect failure.
        if (readEOF && connectPromise != null) {
            finishConnect();
        }
        if (!socket.isInputShutdown()) {
            if (isAllowHalfClosure()) {
                ioTransport().shutdown(ChannelShutdownType.newInbound(), CompletionHandler.ignore());
                if (shouldStopReading(config())) {
                    clearReadFilter0();
                 }
            } else {
                close(CompletionHandler.ignore());
                return;
            }
        }
        if (!readEOF && !inputClosedSeenErrorOnRead) {
            inputClosedSeenErrorOnRead = true;
            pipeline().fireChannelShutdown(ChannelShutdownType.newInbound());
        }
    }

    private void readEOF() {
        readEOF(0);
    }

    private void readEOF(int fflags) {
        if (inputClosedSeenErrorOnRead && (fflags & Native.NOTE_RESET_MASK) != 0) {
            // The input was already shut down (half-closed) and the connection was reset or disconnected
            // afterwards. readReady(...) will bail out early in this state, so nothing else would ever notice and
            // we would leak the Channel. Close it, which also removes the remaining filters.
            close(CompletionHandler.ignore());
            return;
        }
        // This must happen before we attempt to read. This will ensure reading continues until an error occurs.
        final KQueueRecvByteAllocatorHandle allocHandle = (KQueueRecvByteAllocatorHandle) recvBufAllocHandle();
        allocHandle.readEOF();

        // kqueue reports each filter as its own event, so the EOF may be processed before the EVFILT_WRITE event
        // that completes the connect. Finish the connect first so the data that the remote peer sent before it
        // closed the connection is read, and not dropped by shutting down the input.
        if (connectPromise != null) {
            finishConnect();
        }

        if (isActive()) {
            // If it is still active, we need to call readReady as otherwise we may miss to
            // read pending data from the underlying file descriptor.
            // See https://github.com/netty/netty/issues/3709
            readReady(allocHandle);
        } else {
            // Just to be safe make sure the input marked as closed.
            shutdownInput(true);
        }

        if ((fflags & Native.NOTE_RESET_MASK) != 0 && isOpen()) {
            // The connection was reset or disconnected together with (or right after) the FIN, before we
            // started to watch for it. The notification was delivered with this event and will not be sent again,
            // so watching for it now would leak the Channel. Close it.
            close(CompletionHandler.ignore());
            return;
        }

        if (Native.NOTE_RESET_MASK != 0 && isOpen() && inputClosedSeenErrorOnRead && isAllowHalfClosure()) {
            // We are half-closed. Prevent continuously getting woken up for the remote peer closing its write
            // side, but keep watching for a reset as otherwise we would never notice it.
            watchForReset0();
        } else {
            // Clear the RDHUP flag to prevent continuously getting woken up on this event.
            clearRdHup0();
        }
    }

    /**
     * Called when reading failed with an {@link IOException}, for example because the connection was reset or
     * timed out. The connection is broken at this point, so half-closing the {@link Channel} would only leave
     * the {@link Channel} and its fd open without anything left that would ever notice it (the error is consumed
     * by the failed read). Close it instead.
     */
    final void closeAfterReadFailure() {
        if (!inputClosedSeenErrorOnRead && isAllowHalfClosure()) {
            inputClosedSeenErrorOnRead = true;
            // Keep notifying the user about the input being shut down, as it was done before.
            pipeline().fireChannelShutdown(ChannelShutdownType.newInbound());
        }
        close(CompletionHandler.ignore());
    }

    @Override
    protected RecvByteBufAllocator.Handle newRecvBufAllocHandle() {
        return new KQueueRecvByteAllocatorHandle(
                (RecvByteBufAllocator.ExtendedHandle) super.newRecvBufAllocHandle());
    }

    protected final void clearReadFilter0() {
        assert executor().inEventLoop();
        readPending = false;
        readFilter(false);
    }

    private void fireEventAndClose(Object evt) {
        pipeline().fireUserEventTriggered(evt);
        close(CompletionHandler.ignore());
    }

    private void finishConnect() {
        // Note this method is invoked by the event loop only if the connection attempt was
        // neither cancelled nor timed out.

        assert executor().inEventLoop();
        assert connectPromise != null;
        Promise<Void> promise = connectPromise;
        final boolean connected;
        try {
            connected = doFinishConnect();
        } catch (Throwable cause) {
            // The connect failed, so we don't know if the initial data that was sent by TCP_FASTOPEN_CONNECT
            // was received.
            removeFastOpenData();
            connectPromise = null;
            promise.setFailure(cause);
            return;
        }
        if (connected) {
            active = true;
            connectPromise = null;
            promise.setSuccess(null);
            completeFastOpenConnect();
        }
    }

    private boolean doFinishConnect() throws Exception {
        if (socket.finishConnect()) {
            writeFilter(false);
            if (requestedRemoteAddress instanceof InetSocketAddress) {
                remote = computeRemoteAddr((InetSocketAddress) requestedRemoteAddress,
                        (InetSocketAddress) socket.remoteAddress());
            }
            requestedRemoteAddress = null;
            return true;
        }
        writeFilter(true);
        return false;
    }

    @Override
    protected void doBind(SocketAddress local, Promise<Void> promise) {
        try {
            if (local instanceof InetSocketAddress) {
                checkResolvable((InetSocketAddress) local);
            }
            socket.bind(local);
            this.local = socket.localAddress();
        } catch (Throwable cause) {
            promise.setFailure(cause);
            return;
        }
        promise.setSuccess(null);
    }

    /**
     * Connect to the remote peer
     */
    protected boolean doConnect(SocketAddress remoteAddress, SocketAddress localAddress) throws Exception {
        if (localAddress instanceof InetSocketAddress) {
            checkResolvable((InetSocketAddress) localAddress);
        }

        InetSocketAddress remoteSocketAddr = remoteAddress instanceof InetSocketAddress
                ? (InetSocketAddress) remoteAddress : null;
        if (remoteSocketAddr != null) {
            checkResolvable(remoteSocketAddr);
        }

        if (remote != null) {
            // Check if already connected before trying to connect. This is needed as connect(...) will not return -1
            // and set errno to EISCONN if a previous connect(...) attempt was setting errno to EINPROGRESS and finished
            // later.
            throw new AlreadyConnectedException();
        }

        if (localAddress != null) {
            socket.bind(localAddress);
        }

        boolean connected = doConnect0(remoteAddress, localAddress);
        if (connected) {
            remote = remoteSocketAddr == null?
                    remoteAddress : computeRemoteAddr(remoteSocketAddr, (InetSocketAddress) socket.remoteAddress());
            active = true;
        }
        // We always need to set the localAddress even if not connected yet as the bind already took place.
        //
        // See https://github.com/netty/netty/issues/3463
        local = socket.localAddress();
        return connected;
    }

    protected boolean doConnect0(SocketAddress remoteAddress, SocketAddress localAddress) throws Exception {
        boolean success = false;
        try {
            boolean connected = socket.connect(remoteAddress);
            if (!connected) {
                writeFilter(true);
            }
            success = true;
            return connected;
        } finally {
            if (!success) {
                doClose(newPromise());
            }
        }
    }

    @Override
    protected SocketAddress localAddress0() {
        return local;
    }

    @Override
    protected SocketAddress remoteAddress0() {
        return remote;
    }
}
