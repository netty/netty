/*
 * Copyright 2012 The Netty Project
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
package io.netty.channel.local;

import io.netty.buffer.ByteBuf;
import io.netty.channel.AbstractChannel;
import io.netty.channel.Channel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelShutdownType;
import io.netty.channel.DefaultChannelConfig;
import io.netty.channel.EventLoop;
import io.netty.channel.IoEvent;
import io.netty.channel.IoRegistration;
import io.netty.channel.PreferHeapByteBufAllocator;
import io.netty.channel.RecvByteBufAllocator;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.CompletionHandler;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import io.netty.util.internal.InternalThreadLocalMap;
import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.SystemPropertyUtil;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.net.ConnectException;
import java.net.SocketAddress;
import java.nio.channels.AlreadyConnectedException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ConnectionPendingException;
import java.nio.channels.NotYetConnectedException;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * A {@link Channel} for the local transport.
 */
public class LocalChannel extends AbstractChannel {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(LocalChannel.class);
    @SuppressWarnings({ "rawtypes" })
    private static final AtomicReferenceFieldUpdater<LocalChannel, Future> FINISH_READ_FUTURE_UPDATER =
            AtomicReferenceFieldUpdater.newUpdater(LocalChannel.class, Future.class, "finishReadFuture");
    private static final AtomicReferenceFieldUpdater<LocalChannel, State> STATE_UPDATER =
            AtomicReferenceFieldUpdater.newUpdater(LocalChannel.class, State.class, "state");
    private static final int MAX_READER_STACK_DEPTH = 8;
    private static final int CHUNK_SIZE;

    static {
        int defChunkSize = 128;
        int chunkSize = SystemPropertyUtil.getInt("io.netty.local.channel.chunkSize", defChunkSize);
        CHUNK_SIZE = chunkSize <= 0 || chunkSize > 32 * 1024 ? defChunkSize : chunkSize;
    }

    private enum State { OPEN, BOUND, CONNECTED, CLOSED }

    private final ChannelConfig config = new DefaultChannelConfig(this);
    final Queue<Object> inboundBuffer = newQueue();
    private final Runnable readTask = new Runnable() {
        @Override
        public void run() {
            // Ensure the inboundBuffer is not empty as readInbound() will always call fireChannelReadComplete()
            if (!inboundBuffer.isEmpty()) {
                readInbound();
            }
        }
    };

    private final LocalIoHandle ioHandle = new LocalIoHandleImpl();

    private final Runnable finishReadTask = new Runnable() {
        @Override
        public void run() {
            finishPeerRead0(LocalChannel.this);
        }
    };

    private IoRegistration registration;

    private volatile State state;
    private volatile LocalChannel peer;
    private volatile LocalAddress localAddress;
    private volatile LocalAddress remoteAddress;
    private volatile Promise<Void> connectPromise;
    private volatile boolean readInProgress;
    private volatile boolean writeInProgress;
    private volatile Future<?> finishReadFuture;

    /**
     * Create a new instance.
     *
     * @param eventLoop             the {@link EventLoop} to use for the {@link LocalChannel}
     */
    public LocalChannel(EventLoop eventLoop) {
        super(eventLoop, LocalIoHandle.class, null);
        config().setAllocator(new PreferHeapByteBufAllocator(config.getAllocator()));
    }

    protected LocalChannel(EventLoop eventLoop, LocalServerChannel parent, LocalChannel peer) {
        super(eventLoop, LocalIoHandle.class, parent);
        config().setAllocator(new PreferHeapByteBufAllocator(config.getAllocator()));
        this.peer = peer;
        localAddress = parent.localAddress();
        remoteAddress = peer.localAddress();
    }

    @Override
    protected void doShutdown(ChannelShutdownType type, Promise<Void> promise) {
        promise.setFailure(new UnsupportedOperationException());
    }

    @Override
    public ChannelConfig config() {
        return config;
    }

    @Override
    public LocalServerChannel parent() {
        return (LocalServerChannel) super.parent();
    }

    @Override
    public LocalAddress localAddress() {
        return (LocalAddress) super.localAddress();
    }

    @Override
    public LocalAddress remoteAddress() {
        return (LocalAddress) super.remoteAddress();
    }

    @Override
    public boolean isOpen() {
        return state != State.CLOSED;
    }

    @Override
    public boolean isActive() {
        return state == State.CONNECTED;
    }

    /**
     * Create the message queue for the channel.
     * The queue must have at least single-producer/single-consumer safety properties.
     * <p>
     * <strong>Note:</strong> This method is called during object construction,
     * and must not share the {@code this} reference.
     * @return The queue implementation to use.
     */
    protected Queue<Object> newQueue() {
        return PlatformDependent.newChunkedSpscQueue(CHUNK_SIZE);
    }

    protected SocketAddress localAddress0() {
        return localAddress;
    }

    @Override
    protected SocketAddress remoteAddress0() {
        return remoteAddress;
    }

    @Override
    protected void doRegister(Promise<Void> promise) {
        EventLoop loop = executor();
        assert registration == null;
        loop.register(ioHandle).addListener(f -> {
            if (f.isSuccess()) {
                registration = (IoRegistration) f.getNow();
                promise.setSuccess(null);
            } else {
                promise.setFailure(f.cause());
            }
        });
    }

    @Override
    protected void doDeregister(Promise<Void> promise) {
        IoRegistration registration = this.registration;
        if (registration != null) {
            this.registration = null;
            registration.cancel();
        }
        promise.setSuccess(null);
    }

    @Override
    protected void doBind(SocketAddress localAddress, Promise<Void> promise) {
        try {
            doBind0(localAddress);
        } catch (Throwable cause) {
            promise.setFailure(cause);
            return;
        }
        promise.setSuccess(null);
    }

    private void doBind0(SocketAddress localAddress) throws Exception {
        this.localAddress =
                LocalChannelRegistry.register(this, this.localAddress,
                        localAddress);
        state = State.BOUND;
    }

    @Override
    protected void doDisconnect(Promise<Void> promise) {
        doClose(promise);
    }

    @Override
    protected void doClose(Promise<Void> promise) {
        final LocalChannel peer = this.peer;
        State oldState = state;
        State closedFrom = oldState;
        try {
            if (oldState != State.CLOSED) {
                // Update all internal state before the closeFuture is notified.
                if (localAddress != null) {
                    if (parent() == null) {
                        LocalChannelRegistry.unregister(localAddress);
                    }
                    localAddress = null;
                }

                // State change must happen before finishPeerRead to ensure writes are released either in doWrite or
                // channelRead.
                // Use getAndSet() as an accepted channel may concurrently move this channel from BOUND to CONNECTED
                // when it is registered. See LocalUnsafe.registered().
                closedFrom = STATE_UPDATER.getAndSet(this, State.CLOSED);

                // Preserve order of event and force a read operation now before the close operation is processed.
                if (writeInProgress && peer != null) {
                    finishPeerRead(peer);
                }

                Promise<Void> connectPromise = this.connectPromise;
                if (connectPromise != null) {
                    // Use tryFailure() instead of setFailure() to avoid the race against cancel().
                    connectPromise.tryFailure(new ClosedChannelException());
                    this.connectPromise = null;
                }
            }

            if (peer != null && parent() == null && closedFrom != State.CONNECTED) {
                // The accepted channel did not complete the connection. Don't touch it: it may not have an event
                // loop yet and is owned by the server channel or its own event loop. When it is registered it sees
                // that this channel is closed and closes itself. If it was closed already, its close has notified
                // this channel or will do so.
                this.peer = null;
            } else if (peer != null) {
                this.peer = null;
                // Always call peer.eventLoop().execute() even if peer.eventLoop().inEventLoop() is true.
                // This ensures that if both channels are on the same event loop, the peer's channelInActive
                // event is triggered *after* this peer's channelInActive event
                EventLoop peerEventLoop = peer.executor();
                final boolean peerIsActive = peer.isActive();
                try {
                    peerEventLoop.execute(new Runnable() {
                        @Override
                        public void run() {
                            peer.tryClose(peerIsActive);
                        }
                    });
                } catch (Throwable cause) {
                    logger.warn("Releasing Inbound Queues for channels {}-{} because exception occurred!",
                            this, peer, cause);
                    if (peerEventLoop.inEventLoop()) {
                        peer.releaseInboundBuffers();
                    } else {
                        // inboundBuffers is a SPSC so we may leak if the event loop is shutdown prematurely or
                        // rejects the close Runnable but give a best effort.
                        peer.close();
                    }
                    promise.setFailure(cause);
                    return;
                }
            }
            promise.setSuccess(null);
        } finally {
            // Release all buffers if the Channel was already registered in the past and if it was not closed before.
            if (oldState != null && oldState != State.CLOSED) {
                // We need to release all the buffers that may be put into our inbound queue since we closed the Channel
                // to ensure we not leak any memory. This is fine as it basically gives the same guarantees as TCP which
                // means even if the promise was notified before its not really guaranteed that the "remote peer" will
                // see the buffer at all.
                releaseInboundBuffers();
            }
        }
    }

    private void tryClose(boolean isActive) {
        if (isActive) {
            // Data the peer wrote before it closed must be delivered before we close, like TCP does for data that
            // arrived before the FIN. The finishReadTask may have been re-queued behind this task by
            // finishPeerRead0(...) if we were writing while the peer wrote, and a read may still be pending in a
            // readTask (see doBeginRead()) if more was queued than one read delivers. In both cases the data would
            // otherwise be dropped by releaseInboundBuffers(), so read everything that is left now.
            finishPeerRead0(this);
            readInboundBeforeClose();
            ioTransport().close(CompletionHandler.ignore());
        } else if (connectPromise != null) {
            // The accepted channel was closed before the connection was established, for example because the server
            // channel was closed. It is closed already, so don't notify it again. Fail the connect like a refused
            // connection and close this channel.
            Promise<Void> promise = connectPromise;
            connectPromise = null;
            peer = null;
            promise.tryFailure(new ConnectException("connection refused: the accepted channel was closed"));
            ioTransport().close(CompletionHandler.ignore());
        } else {
            releaseInboundBuffers();
        }
    }

    private void readInboundBeforeClose() {
        // The peer is closed, so nothing is added to the inboundBuffer anymore. Stop if a handler closed this
        // channel, in which case the inboundBuffer was released.
        while (!inboundBuffer.isEmpty() && isOpen()) {
            readInProgress = false;
            readInbound();
        }
    }

    private void readInbound() {
        RecvByteBufAllocator.Handle handle = recvBufAllocHandle();
        handle.reset(config());
        ChannelPipeline pipeline = pipeline();
        do {
            Object received = inboundBuffer.poll();
            if (received == null) {
                break;
            }
            if (received instanceof ByteBuf && inboundBuffer.peek() instanceof ByteBuf) {
                ByteBuf msg = (ByteBuf) received;
                ByteBuf output = handle.allocate(alloc());
                if (msg.readableBytes() < output.writableBytes()) {
                    // We have an opportunity to coalesce buffers.
                    output.writeBytes(msg, msg.readerIndex(), msg.readableBytes());
                    msg.release();
                    while ((received = inboundBuffer.peek()) instanceof ByteBuf &&
                            ((ByteBuf) received).readableBytes() < output.writableBytes()) {
                        inboundBuffer.poll();
                        msg = (ByteBuf) received;
                        output.writeBytes(msg, msg.readerIndex(), msg.readableBytes());
                        msg.release();
                    }
                    handle.lastBytesRead(output.readableBytes());
                    received = output; // Send the coalesced buffer down the pipeline.
                } else {
                    // It won't be profitable to coalesce buffers this time around.
                    handle.lastBytesRead(output.capacity());
                    output.release();
                }
            }
            handle.incMessagesRead(1);
            pipeline.fireChannelRead(received);
        } while (handle.continueReading());
        handle.readComplete();
        pipeline.fireChannelReadComplete();
    }

    @Override
    protected void doBeginRead() throws Exception {
        if (readInProgress) {
            return;
        }

        Queue<Object> inboundBuffer = this.inboundBuffer;
        if (inboundBuffer.isEmpty()) {
            readInProgress = true;
            return;
        }

        final InternalThreadLocalMap threadLocals = InternalThreadLocalMap.get();
        final int stackDepth = threadLocals.localChannelReaderStackDepth();
        if (stackDepth < MAX_READER_STACK_DEPTH) {
            threadLocals.setLocalChannelReaderStackDepth(stackDepth + 1);
            try {
                readInbound();
            } finally {
                threadLocals.setLocalChannelReaderStackDepth(stackDepth);
            }
        } else {
            try {
                executor().execute(readTask);
            } catch (Throwable cause) {
                logger.warn("Closing Local channels {}-{} because exception occurred!", this, peer, cause);
                close();
                peer.close();
                PlatformDependent.throwException(cause);
            }
        }
    }

    @Override
    protected void doWrite(ChannelOutboundBuffer in) throws Exception {
        switch (state) {
        case OPEN:
        case BOUND:
            throw new NotYetConnectedException();
        case CLOSED:
            throw new ClosedChannelException();
        case CONNECTED:
            break;
        }

        final LocalChannel peer = this.peer;

        writeInProgress = true;
        try {
            ClosedChannelException exception = null;
            for (;;) {
                Object msg = in.current();
                if (msg == null) {
                    break;
                }
                try {
                    // It is possible the peer could have closed while we are writing, and in this case we should
                    // simulate real socket behavior and ensure the write operation is failed.
                    if (peer.state == State.CONNECTED) {
                        peer.inboundBuffer.add(ReferenceCountUtil.retain(msg));
                        in.remove();
                    } else {
                        if (exception == null) {
                            exception = new ClosedChannelException();
                        }
                        in.remove(exception);
                    }
                } catch (Throwable cause) {
                    in.remove(cause);
                }
            }
        } finally {
            // The following situation may cause trouble:
            // 1. Write (with promise X)
            // 2. promise X is completed when in.remove() is called, and a listener on this promise calls close()
            // 3. Then the close event will be executed for the peer before the write events, when the write events
            // actually happened before the close event.
            writeInProgress = false;
        }

        finishPeerRead(peer);
    }

    private void finishPeerRead(final LocalChannel peer) {
        // If the peer is also writing, then we must schedule the event on the event loop to preserve read order.
        if (peer.executor() == executor() && !peer.writeInProgress) {
            finishPeerRead0(peer);
        } else {
            runFinishPeerReadTask(peer);
        }
    }

    private void runFinishTask0() {
        // If the peer is writing, we must wait until after reads are completed for that peer before we can read. So
        // we keep track of the task, and coordinate later that our read can't happen until the peer is done.
        if (writeInProgress) {
            finishReadFuture = executor().submit(finishReadTask);
        } else {
            executor().execute(finishReadTask);
        }
    }

    private void runFinishPeerReadTask(final LocalChannel peer) {
        try {
            peer.runFinishTask0();
        } catch (Throwable cause) {
            logger.warn("Closing Local channels {}-{} because exception occurred!", this, peer, cause);
            close();
            peer.close();
            PlatformDependent.throwException(cause);
        }
    }

    private void releaseInboundBuffers() {
        assert executor() == null || executor().inEventLoop();
        readInProgress = false;
        Queue<Object> inboundBuffer = this.inboundBuffer;
        Object msg;
        while ((msg = inboundBuffer.poll()) != null) {
            ReferenceCountUtil.release(msg);
        }
    }

    private void finishPeerRead0(LocalChannel peer) {
        Future<?> peerFinishReadFuture = peer.finishReadFuture;
        if (peerFinishReadFuture != null) {
            if (!peerFinishReadFuture.isDone()) {
                runFinishPeerReadTask(peer);
                return;
            } else {
                // Lazy unset to make sure we don't prematurely unset it while scheduling a new task.
                FINISH_READ_FUTURE_UPDATER.compareAndSet(peer, peerFinishReadFuture, null);
            }
        }
        // We should only set readInProgress to false if there is any data that was read as otherwise we may miss to
        // forward data later on.
        if (peer.readInProgress && !peer.inboundBuffer.isEmpty()) {
            peer.readInProgress = false;
            peer.readInbound();
        }
    }

    private final class LocalIoHandleImpl implements LocalIoHandle {

        @Override
        public void close() {
            closeNow();
        }

        @Override
        public void handle(IoRegistration registration, IoEvent event) {
            // NOOP
        }

        @Override
        public void registered() {
            // Check if both peer and parent are non-null because this channel was created by a LocalServerChannel.
            // This is needed as a peer may not be null also if a LocalChannel was connected before and
            // deregistered / registered later again.
            //
            // See https://github.com/netty/netty/issues/2400
            //
            // Store the peer in a local variable as it may be set to null if doClose() is called.
            // See https://github.com/netty/netty/issues/2144
            final LocalChannel peer = LocalChannel.this.peer;
            if (peer != null && parent() != null) {
                // Set our state before the peer's, so the peer sees this channel as active once it is connected.
                State oldState = state;
                state = State.CONNECTED;

                // Move the peer from BOUND to CONNECTED atomically, as it may be closed concurrently on its own
                // event loop. If this channel was connected before and is registered again, the peer is CONNECTED
                // already.
                if (STATE_UPDATER.compareAndSet(peer, State.BOUND, State.CONNECTED) ||
                        peer.state == State.CONNECTED) {
                    peer.remoteAddress = parent().localAddress();
                    // Always call peer.eventLoop().execute() even if peer.eventLoop().inEventLoop() is true.
                    // This ensures that if both channels are on the same event loop, the peer's channelActive
                    // event is triggered *after* this channel's channelRegistered event, so that this channel's
                    // pipeline is fully initialized by ChannelInitializer before any channelRead events.
                    peer.executor().execute(new Runnable() {
                        @Override
                        public void run() {
                            Promise<Void> promise = peer.connectPromise;

                            // Only trigger fireChannelActive() if the promise was not null and was not completed
                            // yet. connectPromise may be set to null if doClose() was called in the meantime.
                            if (promise != null) {
                                promise.trySuccess(null);
                            }
                        }
                    });
                } else {
                    // The peer was closed before this channel was registered, so it never uses this channel.
                    // Close this channel once the registration is complete.
                    LocalChannel.this.peer = null;
                    state = oldState;
                    executor().execute(this::closeNow);
                }
            }
        }

        @Override
        public void closeNow() {
           ioTransport().close(CompletionHandler.ignore());
        }
    }

    void closeNow() {
        ioHandle.closeNow();
    }

    @Override
    protected void doConnect(final SocketAddress remoteAddress,
                        SocketAddress localAddress, final Promise<Void> promise) {
        if (state == State.CONNECTED) {
            Exception cause = new AlreadyConnectedException();
            promise.setFailure(cause);
            return;
        }

        if (connectPromise != null) {
            promise.setFailure(new ConnectionPendingException());
            return;
        }

        if (state != State.BOUND) {
            // Not bound yet and no localAddress specified - get one.
            if (localAddress == null) {
                localAddress = new LocalAddress(LocalChannel.this);
            }
        }

        if (localAddress != null) {
            try {
                doBind0(localAddress);
            } catch (Throwable t) {
                promise.setFailure(t);
                return;
            }
        }

        Channel boundChannel = LocalChannelRegistry.get(remoteAddress);
        if (!(boundChannel instanceof LocalServerChannel)) {
            Exception cause = new ConnectException("connection refused: " + remoteAddress);
            promise.setFailure(cause);
            // Nothing is listening on the remote address, so the channel can not be used anymore. Close it, as it is
            // done when the connection is refused after the connect was queued.
            ioTransport().close(CompletionHandler.ignore());
            return;
        }

        LocalServerChannel serverChannel = (LocalServerChannel) boundChannel;
        peer = serverChannel.serve(LocalChannel.this);
        connectPromise = promise;
    }
}
