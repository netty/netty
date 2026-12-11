/*
 * Copyright 2014 The Netty Project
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
package io.netty.channel.epoll;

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
import io.netty.channel.socket.SocketProtocolFamily;
import io.netty.channel.unix.DomainSocketAddress;
import io.netty.channel.unix.FileDescriptor;
import io.netty.channel.unix.IovArray;
import io.netty.channel.unix.Socket;
import io.netty.channel.unix.UnixChannel;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.CompletionHandler;
import io.netty.util.concurrent.Promise;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.AlreadyConnectedException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.UnresolvedAddressException;

import static io.netty.channel.epoll.EpollIoOps.EPOLL_ERR_IN_MASK;
import static io.netty.channel.epoll.EpollIoOps.EPOLL_ERR_OUT_MASK;
import static io.netty.channel.epoll.EpollIoOps.EPOLL_RDHUP_MASK;
import static io.netty.channel.internal.ChannelUtils.WRITE_STATUS_SNDBUF_FULL;
import static io.netty.channel.unix.UnixChannelUtil.computeRemoteAddr;
import static io.netty.util.internal.ObjectUtil.checkNotNull;

abstract class AbstractEpollChannel extends AbstractChannel implements UnixChannel {
    protected final LinuxSocket socket;
    private final EpollIoOps inital;
    private final EpollIoHandleImpl ioHandle = new  EpollIoHandleImpl();
    private Promise<Void> connectPromise;

    private SocketAddress requestedRemoteAddress;
    private volatile SocketAddress local;
    private volatile SocketAddress remote;

    // The initial data that was sent by a TCP_FASTOPEN_CONNECT. Its bytes are only removed from the
    // ChannelOutboundBuffer once the connect is complete, so listeners of the initial write see an active channel.
    private ChannelOutboundBuffer fastOpenOutboundBuffer;
    private Object fastOpenData;
    private long fastOpenBytes;

    private IoRegistration registration;
    boolean inputClosedSeenErrorOnRead;
    private EpollIoOps ops;

    protected volatile boolean active;

    AbstractEpollChannel(EventLoop eventLoop, Channel parent, LinuxSocket fd, boolean active, EpollIoOps initialOps,
                         boolean hasDisconnect) {
        super(eventLoop, EpollIoHandle.class, parent, DefaultChannelId.newInstance(), hasDisconnect);
        this.socket = checkNotNull(fd, "fd");
        this.active = active;
        if (active) {
            // Directly cache the remote and local addresses
            // See https://github.com/netty/netty/issues/2359
            this.local = fd.localAddress();
            this.remote = fd.remoteAddress();
        }
        this.inital = initialOps;
        this.ops = initialOps;
    }

    AbstractEpollChannel(EventLoop eventLoop, Channel parent, LinuxSocket fd,
                         SocketAddress remote, EpollIoOps initialOps, boolean hasDisconnect) {
        super(eventLoop, EpollIoHandle.class, parent, DefaultChannelId.newInstance(), hasDisconnect);
        this.socket = checkNotNull(fd, "fd");
        this.active = true;
        // Directly cache the remote and local addresses
        // See https://github.com/netty/netty/issues/2359
        this.remote = remote;
        this.local = fd.localAddress();
        this.inital = initialOps;
        this.ops = initialOps;
    }

    static boolean isSoErrorZero(Socket fd) {
        try {
            return fd.getSoError() == 0;
        } catch (IOException e) {
            throw new ChannelException(e);
        }
    }

    /**
     * Returns the {@link EpollIoOps} that should be registered with epoll.
     * <p>
     * Once the input of a half-closed {@link Channel} was shut down there is nothing we are interested in anymore,
     * which would lead to registering with an empty event mask and so to the fd being removed from epoll. We still need
     * to be notified about {@code EPOLLERR}, which is always reported by epoll, to be able to detect that the
     * connection was reset and close the {@link Channel}. Otherwise the {@link Channel} and its fd would be leaked
     * if the remote peer sends a RST after the FIN. To not get woken up over and over again for an event that is
     * level-triggered (like {@code EPOLLHUP}), use edge-triggered mode for this case.
     */
    private EpollIoOps opsToSubmit() {
        if (ops.value() == EpollIoOps.NONE.value() && shouldBreakEpollInReady(config())) {
            return EpollIoOps.EPOLLET;
        }
        return ops;
    }

    protected void setFlag(int flag) throws IOException {
        if (ops.contains(flag)) {
            // we can save a syscall if the ops did not change
            return;
        }
        ops = ops.with(EpollIoOps.valueOf(flag));
        if (isRegistered()) {
            IoRegistration registration = registration();
            registration.submit(opsToSubmit());
        } else {
            ops = ops.with(EpollIoOps.valueOf(flag));
        }
    }

    void clearFlag(int flag) throws IOException {
        IoRegistration registration = registration();
        if (!ops.contains(flag)) {
            // we can save a syscall if the ops did not change
            return;
        }
        ops = ops.without(EpollIoOps.valueOf(flag));
        registration.submit(opsToSubmit());
    }

    protected final IoRegistration registration() {
        assert registration != null;
        return registration;
    }

    boolean isFlagSet(int flag) {
        return (ops.value & flag) != 0;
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
        Promise<Void> connectPromise = this.connectPromise;
        if (connectPromise != null) {
            // Use tryFailure() instead of setFailure() to avoid the race against cancel().
            connectPromise.tryFailure(new ClosedChannelException());
            this.connectPromise = null;
        }

        if (isRegistered()) {
            // Need to check if we are on the EventLoop as doClose() may be triggered by the GlobalEventExecutor
            // if SO_LINGER is used.
            //
            // See https://github.com/netty/netty/issues/7159
            EventLoop loop = executor();
            Promise<Void> deregisterPromise = newPromise();
            deregisterPromise.addListener(f -> {
                active = false;
                // Even if we allow half closed sockets we should give up on reading. Otherwise we may allow a read
                // attempt on a socket which has not even been connected yet. This has been observed to block during
                // unit tests.
                inputClosedSeenErrorOnRead = true;
                try {
                    socket.close();
                } catch (Throwable cause) {
                    promise.setFailure(cause);
                    return;
                }
                promise.setSuccess(null);
            });
            if (loop.inEventLoop()) {
                doDeregister(deregisterPromise);
            } else {
                loop.execute(new Runnable() {
                    @Override
                    public void run() {
                        doDeregister(deregisterPromise);
                    }
                });
            }
        } else {
            active = false;
            // Even if we allow half closed sockets we should give up on reading. Otherwise we may allow a read attempt
            // on a socket which has not even been connected yet. This has been observed to block during unit tests.
            inputClosedSeenErrorOnRead = true;
            try {
                socket.close();
            } catch (Throwable cause) {
                promise.setFailure(cause);
                return;
            }
            promise.setSuccess(null);
        }
    }

    void resetCachedAddresses() {
        local = socket.localAddress();
        remote = socket.remoteAddress();
    }

    @Override
    protected void doDisconnect(Promise<Void> promise) {
        doClose(promise);
    }

    @Override
    public boolean isOpen() {
        return socket.isOpen();
    }

    @Override
    protected void doDeregister(Promise<Void> promise) {
        IoRegistration registration = this.registration;
        if (registration != null) {
            ops = inital;
            registration.cancel();
        }
        promise.setSuccess(null);
    }

    @Override
    protected void doBeginRead() throws Exception {
        // Channel.read() or ChannelHandlerContext.read() was called
        readPending = true;

        // We must set the read flag here as it is possible the user didn't read in the last read loop, the
        // executeEpollInReadyRunnable could read nothing, and if the user doesn't explicitly call read they will
        // never get data after this.
        setFlag(Native.EPOLLIN);
    }

    final boolean shouldBreakEpollInReady(ChannelConfig config) {
        return isShutdown(ChannelShutdownDirection.Inbound) && (inputClosedSeenErrorOnRead || !isAllowHalfClosure());
    }

    protected boolean isAllowHalfClosure() {
        return false;
    }

    final void clearEpollIn() {
        // Only clear if registered with an EventLoop as otherwise
        if (isRegistered()) {
            final EventLoop loop = executor();
            if (loop.inEventLoop()) {
                clearEpollIn0();
            } else {
                // schedule a task to clear the EPOLLIN as it is not safe to modify it directly
                loop.execute(new Runnable() {
                    @Override
                    public void run() {
                        if (!readPending && !config().isAutoRead()) {
                            // Still no read triggered so clear it now
                            clearEpollIn0();
                        }
                    }
                });
            }
        } else  {
            // The EventLoop is not registered atm so just update the flags so the correct value
            // will be used once the channel is registered
            ops = ops.without(EpollIoOps.EPOLLIN);
        }
    }

    @Override
    protected void doRegister(Promise<Void> promise) {
        executor().register(ioHandle).addListener(f -> {
            if (f.isSuccess()) {
                registration = (IoRegistration) f.getNow();
                if (isActive()) {
                    // The channel is active, register with current ops now as we are ready to start receiving events.
                    submitCurrentOps();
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
            localReadAmount = socket.recvAddress(byteBuf.memoryAddress(), writerIndex, byteBuf.capacity());
        } else {
            ByteBuffer buf = byteBuf.internalNioBuffer(writerIndex, byteBuf.writableBytes());
            localReadAmount = socket.recv(buf, buf.position(), buf.limit());
        }
        if (localReadAmount > 0) {
            byteBuf.writerIndex(writerIndex + localReadAmount);
        }
        return localReadAmount;
    }

    protected final int doWriteBytes(ChannelOutboundBuffer in, ByteBuf buf) throws Exception {
        if (buf.hasMemoryAddress()) {
            int localFlushedAmount = socket.sendAddress(buf.memoryAddress(), buf.readerIndex(), buf.writerIndex());
            if (localFlushedAmount > 0) {
                in.removeBytes(localFlushedAmount);
                return 1;
            }
        } else {
            final ByteBuffer nioBuf = buf.nioBufferCount() == 1 ?
                    buf.internalNioBuffer(buf.readerIndex(), buf.readableBytes()) : buf.nioBuffer();
            int localFlushedAmount = socket.send(nioBuf, nioBuf.position(), nioBuf.limit());
            if (localFlushedAmount > 0) {
                nioBuf.position(nioBuf.position() + localFlushedAmount);
                in.removeBytes(localFlushedAmount);
                return 1;
            }
        }
        return WRITE_STATUS_SNDBUF_FULL;
    }

    /**
     * Write bytes to the socket, with or without a remote address.
     * Used for datagram and TCP client fast open writes.
     */
    final long doWriteOrSendBytes(ByteBuf data, SocketAddress remoteAddress, boolean fastOpen)
            throws IOException {
        assert !(fastOpen && remoteAddress == null) : "fastOpen requires a remote address";
        if (data.hasMemoryAddress()) {
            long memoryAddress = data.memoryAddress();
            if (remoteAddress == null) {
                return socket.sendAddress(memoryAddress, data.readerIndex(), data.writerIndex());
            }
            if (socket.protocolFamily() == SocketProtocolFamily.UNIX) {
                return socket.sendToAddressDomainSocket(memoryAddress, data.readerIndex(), data.writerIndex(),
                        ((DomainSocketAddress) remoteAddress).path().getBytes(CharsetUtil.UTF_8));
            }
            InetSocketAddress address = (InetSocketAddress) remoteAddress;
            return socket.sendToAddress(memoryAddress, data.readerIndex(), data.writerIndex(),
                    address.getAddress(), address.getPort(), fastOpen);
        }

        if (data.nioBufferCount() > 1) {
            IovArray array = ((NativeArrays) registration.attachment()).cleanIovArray();
            array.add(data, data.readerIndex(), data.readableBytes());
            int cnt = array.count();
            assert cnt != 0;

            if (remoteAddress == null) {
                return socket.writevAddresses(array.memoryAddress(0), cnt);
            }
            if (socket.protocolFamily() == SocketProtocolFamily.UNIX) {
                return socket.sendToAddressesDomainSocket(array.memoryAddress(0), cnt,
                        ((DomainSocketAddress) remoteAddress).path().getBytes(CharsetUtil.UTF_8));
            }
            InetSocketAddress address = (InetSocketAddress) remoteAddress;
            return socket.sendToAddresses(array.memoryAddress(0), cnt,
                    address.getAddress(), address.getPort(), fastOpen);
        }

        ByteBuffer nioData = data.internalNioBuffer(data.readerIndex(), data.readableBytes());
        if (remoteAddress == null) {
            return socket.send(nioData, nioData.position(), nioData.limit());
        }
        if (socket.protocolFamily() == SocketProtocolFamily.UNIX) {
            return socket.sendToDomainSocket(nioData, nioData.position(), nioData.limit(),
                    ((DomainSocketAddress) remoteAddress).path().getBytes(CharsetUtil.UTF_8));
        }
        InetSocketAddress address = (InetSocketAddress) remoteAddress;
        return socket.sendTo(nioData, nioData.position(), nioData.limit(),
                address.getAddress(), address.getPort(), fastOpen);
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
    protected final boolean isWriteFlushedScheduled() {
        return isFlagSet(Native.EPOLLOUT);
    }

    private final class EpollIoHandleImpl implements EpollIoHandle {

        @Override
        public FileDescriptor fd() {
            return AbstractEpollChannel.this.fd();
        }

        @Override
        public void close() {
            ioTransport().close(CompletionHandler.ignore());
        }

        @Override
        public void handle(IoRegistration registration, IoEvent event) {
            EpollIoEvent epollEvent = (EpollIoEvent) event;
            int ops = epollEvent.ops().value;

            // Don't change the ordering of processing EPOLLOUT | EPOLLRDHUP / EPOLLIN if you're not 100%
            // sure about it!
            // Re-ordering can easily introduce bugs and bad side-effects, as we found out painfully in the
            // past.

            // First check for EPOLLOUT as we may need to fail the connect Promise<Void> before try
            // to read from the file descriptor.
            // See https://github.com/netty/netty/issues/3785
            //
            // It is possible for an EPOLLOUT or EPOLLERR to be generated when a connection is refused.
            // In either case epollOutReady() will do the correct thing (finish connecting, or fail
            // the connection).
            // See https://github.com/netty/netty/issues/3848
            if ((ops & EPOLL_ERR_OUT_MASK) != 0) {
                // Force flush of data as the epoll is writable again
                epollOutReady();
            }

            // Check EPOLLIN before EPOLLRDHUP to ensure all data is read before shutting down the input.
            // See https://github.com/netty/netty/issues/4317.
            //
            // If EPOLLIN or EPOLLERR was received and the channel is still open call epollInReady(). This will
            // try to read from the underlying file descriptor and so notify the user about the error.
            if ((ops & EPOLL_ERR_IN_MASK) != 0) {
                // The Channel is still open and there is something to read. Do it now.
                epollInReady();
            }

            // If the input was already shut down (half-closed) epollInReady() will not try to read anymore and so would
            // never notice that the connection was reset. Close the Channel in this case, otherwise we would leak it.
            if ((ops & EpollIoOps.EPOLLERR.value) != 0 && isOpen() && shouldBreakEpollInReady(config())) {
                AbstractEpollChannel.this.close(CompletionHandler.ignore());
                return;
            }

            // Check if EPOLLRDHUP was set, this will notify us for connection-reset in which case
            // we may close the channel directly or try to read more data depending on the state of the
            // Channel and als depending on the AbstractEpollChannel subtype.
            if ((ops & EPOLL_RDHUP_MASK) != 0) {
                epollRdHupReady();
            }
        }
    }

    boolean readPending;

    /**
     * Called once EPOLLIN event is ready to be processed
     */
    abstract void epollInReady();

    final boolean shouldStopReading(ChannelConfig config) {
        // Check if there is a readPending which was not processed yet.
        // This could be for two reasons:
        // * The user called Channel.read() or ChannelHandlerContext.read() in channelRead(...) method
        // * The user called Channel.read() or ChannelHandlerContext.read() in channelReadComplete(...) method
        //
        // See https://github.com/netty/netty/issues/2254
        return !readPending && !config.isAutoRead();
    }

    /**
     * Called once EPOLLRDHUP event is ready to be processed
     */
    final void epollRdHupReady() {
        // This must happen before we attempt to read. This will ensure reading continues until an error occurs.
        ((EpollRecvByteAllocatorHandle) recvBufAllocHandle()).receivedRdHup();

        if (isActive()) {
            // If it is still active, we need to call epollInReady as otherwise we may miss to
            // read pending data from the underlying file descriptor.
            // See https://github.com/netty/netty/issues/3709
            epollInReady();
        } else {
            // Just to be safe make sure the input marked as closed.
            shutdownInput(false);
        }

        // Clear the EPOLLRDHUP flag to prevent continuously getting woken up on this event.
        clearEpollRdHup();
    }

    /**
     * Clear the {@link Native#EPOLLRDHUP} flag from EPOLL, and close on failure.
     */
    private void clearEpollRdHup() {
        try {
            clearFlag(Native.EPOLLRDHUP);
        } catch (IOException e) {
            pipeline().fireExceptionCaught(e);
            close(CompletionHandler.ignore());
        }
    }

    /**
     * Shutdown the input side of the channel.
     */
    void shutdownInput(boolean allDataRead) {
        if (!socket.isInputShutdown()) {
            if (isAllowHalfClosure()) {
                ioTransport().shutdown(ChannelShutdownType.newInbound(), CompletionHandler.ignore());
                if (shouldStopReading(config())) {
                    clearEpollIn0();
                }
            } else {
                close(CompletionHandler.ignore());
                return;
            }
        }

        if (allDataRead && !inputClosedSeenErrorOnRead) {
            inputClosedSeenErrorOnRead = true;
            pipeline().fireChannelShutdown(ChannelShutdownType.newInbound());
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
    protected EpollRecvByteAllocatorHandle newRecvBufAllocHandle() {
        return newEpollHandle((RecvByteBufAllocator.ExtendedHandle) super.newRecvBufAllocHandle());
    }

    /**
     * Create a new {@link EpollRecvByteAllocatorHandle} instance.
     * @param handle The handle to wrap with EPOLL specific logic.
     */
    EpollRecvByteAllocatorHandle newEpollHandle(RecvByteBufAllocator.ExtendedHandle handle) {
        return new EpollRecvByteAllocatorHandle(handle);
    }

    /**
     * Called once a EPOLLOUT event is ready to be processed
     */
    final void epollOutReady() {
        if (connectPromise != null) {
            // pending connect which is now complete so handle it.
            finishConnect();
        } else if (!socket.isOutputShutdown()) {
            // directly call super.flush0() to force a flush now
            writeFlushedNow();
        }
    }

    protected final void clearEpollIn0() {
        assert executor().inEventLoop();
        try {
            readPending = false;
            if (!ops.contains(EpollIoOps.EPOLLIN)) {
                return;
            }
            ops = ops.without(EpollIoOps.EPOLLIN);
            IoRegistration registration = registration();
            registration.submit(opsToSubmit());
        } catch (UncheckedIOException e) {
            // When this happens there is something completely wrong with either the filedescriptor or epoll,
            // so fire the exception through the pipeline and close the Channel.
            pipeline().fireExceptionCaught(e);
            ioTransport().close(CompletionHandler.ignore());
        }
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
            connectPromise = null;
            promise.setSuccess(null);
            completeFastOpenConnect();
        }
    }

    /**
     * Finish the connect
     */
    private boolean doFinishConnect() throws Exception {
        if (socket.finishConnect()) {
            clearFlag(Native.EPOLLOUT);
            if (requestedRemoteAddress instanceof InetSocketAddress) {
                remote = computeRemoteAddr((InetSocketAddress) requestedRemoteAddress,
                        (InetSocketAddress) socket.remoteAddress());
            } else {
                remote = requestedRemoteAddress;
            }
            requestedRemoteAddress = null;
            active = true;

            // The channel is active, register with current ops now as we are ready to start receiving events.
            submitCurrentOps();

            return true;
        }
        setFlag(Native.EPOLLOUT);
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

        boolean connected = doConnect0(remoteAddress);
        if (connected) {
            remote = remoteSocketAddr == null ?
                    remoteAddress : computeRemoteAddr(remoteSocketAddr, (InetSocketAddress) socket.remoteAddress());
            active = true;
            // The channel is active, register with current ops now as we are ready to start receiving events.
            submitCurrentOps();
        }
        // We always need to set the localAddress even if not connected yet as the bind already took place.
        //
        // See https://github.com/netty/netty/issues/3463
        local = socket.localAddress();
        return connected;
    }

    boolean doConnect0(SocketAddress remote) throws Exception {
        boolean success = false;
        try {
            boolean connected = socket.connect(remote);
            if (!connected) {
                setFlag(Native.EPOLLOUT);
            }
            success = true;
            return connected;
        } finally {
            if (!success) {
                doClose(newPromise());
            }
        }
    }

    final void submitCurrentOps() {
        IoRegistration registration = registration();
        registration.submit(opsToSubmit());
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
