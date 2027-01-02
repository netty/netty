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
import io.netty.channel.AddressedEnvelope;
import io.netty.channel.ChannelException;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelMetadata;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultAddressedEnvelope;
import io.netty.channel.IoRegistration;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.DatagramChannelConfig;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.SocketProtocolFamily;
import io.netty.channel.unix.Errors;
import io.netty.channel.unix.Errors.NativeIoException;
import io.netty.channel.unix.SegmentedDatagramPacket;
import io.netty.channel.unix.Socket;
import io.netty.channel.unix.UnixChannelUtil;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.ReferenceCounted;
import io.netty.util.UncheckedBooleanSupplier;
import io.netty.util.internal.ObjectUtil;
import io.netty.util.internal.StringUtil;
import io.netty.util.internal.SystemPropertyUtil;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.PortUnreachableException;
import java.net.SocketAddress;
import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.StringJoiner;

import static io.netty.channel.unix.Errors.ioResult;

public final class IoUringDatagramChannel extends AbstractIoUringChannel implements DatagramChannel {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(IoUringDatagramChannel.class);
    private static final boolean IP_MULTICAST_ALL =
            SystemPropertyUtil.getBoolean("io.netty.channel.iouring.ipMulticastAll", false);
    private static final ChannelMetadata METADATA = new ChannelMetadata(true, 16);
    // The largest payload of a datagram, or of the datagrams the kernel coalesces because of UDP_GRO.
    static final int MAX_PAYLOAD_SIZE = 65535;
    private static final String EXPECTED_TYPES =
            " (expected: " + StringUtil.simpleClassName(DatagramPacket.class) + ", " +
            StringUtil.simpleClassName(AddressedEnvelope.class) + '<' +
            StringUtil.simpleClassName(ByteBuf.class) + ", " +
            StringUtil.simpleClassName(InetSocketAddress.class) + ">, " +
            StringUtil.simpleClassName(ByteBuf.class) + ')';

    private final IoUringDatagramChannelConfig config;
    // Set if IoUringChannelOption.IO_URING_BUFFER_GROUP_ID is configured, only accessed from the event loop.
    private IoUringBufferRing bufferRing;
    // Set if we can't use a multishot recvmsg with the buffer ring, only accessed from the event loop.
    private boolean multishotRecvmsgDisabled;
    private volatile boolean connected;

    static {
        if (logger.isDebugEnabled()) {
            logger.debug("-Dio.netty.channel.iouring.ipMulticastAll: {}", IP_MULTICAST_ALL);
        }
    }

    // These buffers are used for msghdr, iov, sockaddr_in / sockaddr_in6 when doing recvmsg / sendmsg
    //
    // TODO: Alternative we could also allocate these every time from the ByteBufAllocator or we could use
    //       some sort of other pool. Let's keep it simple for now.
    //
    // Consider exposing some configuration for that.
    private final MsgHdrMemoryArray recvmsgHdrs = new MsgHdrMemoryArray((short) 256);
    private final MsgHdrMemoryArray sendmsgHdrs = new MsgHdrMemoryArray((short) 256);
    private final int[] sendmsgResArray = new int[sendmsgHdrs.capacity()];

    /**
     * Create a new instance which selects the {@link SocketProtocolFamily} to use depending
     * on the Operation Systems default which will be chosen.
     */
    public IoUringDatagramChannel() {
        this(null);
    }

    /**
     * Create a new instance using the given {@link SocketProtocolFamily}. If {@code null} is used it will depend
     * on the Operation Systems default which will be chosen.
     */
    public IoUringDatagramChannel(SocketProtocolFamily family) {
        this(LinuxSocket.newSocketDgram(useIpv6(family)), false);
    }

    private static boolean useIpv6(SocketProtocolFamily family) {
        if (family == null) {
            return Socket.isIPv6Preferred();
        }
        return family == SocketProtocolFamily.INET6;
    }

    /**
     * Create a new instance which selects the {@link SocketProtocolFamily} to use depending
     * on the Operation Systems default which will be chosen.
     */
    public IoUringDatagramChannel(int fd) {
        this(new LinuxSocket(fd), true);
    }

    private IoUringDatagramChannel(LinuxSocket fd, boolean active) {
        // Always use a blocking fd and so make use of fast-poll.
        super(null, fd, active);

        // Configure IP_MULTICAST_ALL - disable by default to match the behaviour of NIO.
        try {
            fd.setIpMulticastAll(IP_MULTICAST_ALL);
        } catch (IOException | ChannelException e) {
            logger.debug("Failed to set IP_MULTICAST_ALL to {}", IP_MULTICAST_ALL, e);
        }

        config = new IoUringDatagramChannelConfig(this);
    }

    @Override
    protected boolean isStreamSocket() {
        return false;
    }

    @Override
    public InetSocketAddress remoteAddress() {
        return (InetSocketAddress) super.remoteAddress();
    }

    @Override
    public InetSocketAddress localAddress() {
        return (InetSocketAddress) super.localAddress();
    }

    @Override
    public ChannelMetadata metadata() {
        return METADATA;
    }

    @Override
    public boolean isActive() {
        return socket.isOpen() && (config.getActiveOnOpen() && isRegistered() || super.isActive());
    }

    @Override
    public boolean isConnected() {
        return connected;
    }

    @Override
    public ChannelFuture joinGroup(InetAddress multicastAddress) {
        return joinGroup(multicastAddress, newPromise());
    }

    @Override
    public ChannelFuture joinGroup(InetAddress multicastAddress, ChannelPromise promise) {
        try {
            return joinGroup(multicastAddress, defaultMulticastInterface(), null, promise);
        } catch (IOException e) {
            promise.setFailure(e);
        }
        return promise;
    }

    /**
     * Returns the interface to use when none was given: the one set via
     * {@link io.netty.channel.ChannelOption#IP_MULTICAST_IF} or, if unset, the interface of the local address.
     */
    private NetworkInterface defaultMulticastInterface() throws SocketException {
        NetworkInterface iface = config().getNetworkInterface();
        if (iface == null) {
            iface = NetworkInterface.getByInetAddress(localAddress().getAddress());
        }
        return iface;
    }

    @Override
    public ChannelFuture joinGroup(
            InetSocketAddress multicastAddress, NetworkInterface networkInterface) {
        return joinGroup(multicastAddress, networkInterface, newPromise());
    }

    @Override
    public ChannelFuture joinGroup(
            InetSocketAddress multicastAddress, NetworkInterface networkInterface,
            ChannelPromise promise) {
        return joinGroup(multicastAddress.getAddress(), networkInterface, null, promise);
    }

    @Override
    public ChannelFuture joinGroup(
            InetAddress multicastAddress, NetworkInterface networkInterface, InetAddress source) {
        return joinGroup(multicastAddress, networkInterface, source, newPromise());
    }

    @Override
    public ChannelFuture joinGroup(
            final InetAddress multicastAddress, final NetworkInterface networkInterface,
            final InetAddress source, final ChannelPromise promise) {

        ObjectUtil.checkNotNull(multicastAddress, "multicastAddress");
        ObjectUtil.checkNotNull(networkInterface, "networkInterface");

        try {
            socket.joinGroup(multicastAddress, networkInterface, source);
            promise.setSuccess();
        } catch (IOException e) {
            promise.setFailure(e);
        }
        return promise;
    }

    @Override
    public ChannelFuture leaveGroup(InetAddress multicastAddress) {
        return leaveGroup(multicastAddress, newPromise());
    }

    @Override
    public ChannelFuture leaveGroup(InetAddress multicastAddress, ChannelPromise promise) {
        try {
            return leaveGroup(multicastAddress, defaultMulticastInterface(), null, promise);
        } catch (IOException e) {
            promise.setFailure(e);
        }
        return promise;
    }

    @Override
    public ChannelFuture leaveGroup(
            InetSocketAddress multicastAddress, NetworkInterface networkInterface) {
        return leaveGroup(multicastAddress, networkInterface, newPromise());
    }

    @Override
    public ChannelFuture leaveGroup(
            InetSocketAddress multicastAddress,
            NetworkInterface networkInterface, ChannelPromise promise) {
        return leaveGroup(multicastAddress.getAddress(), networkInterface, null, promise);
    }

    @Override
    public ChannelFuture leaveGroup(
            InetAddress multicastAddress, NetworkInterface networkInterface, InetAddress source) {
        return leaveGroup(multicastAddress, networkInterface, source, newPromise());
    }

    @Override
    public ChannelFuture leaveGroup(
            final InetAddress multicastAddress, final NetworkInterface networkInterface, final InetAddress source,
            final ChannelPromise promise) {
        ObjectUtil.checkNotNull(multicastAddress, "multicastAddress");
        ObjectUtil.checkNotNull(networkInterface, "networkInterface");

        try {
            socket.leaveGroup(multicastAddress, networkInterface, source);
            promise.setSuccess();
        } catch (IOException e) {
            promise.setFailure(e);
        }
        return promise;
    }

    @Override
    public ChannelFuture block(
            InetAddress multicastAddress, NetworkInterface networkInterface,
            InetAddress sourceToBlock) {
        return block(multicastAddress, networkInterface, sourceToBlock, newPromise());
    }

    @Override
    public ChannelFuture block(
            final InetAddress multicastAddress, final NetworkInterface networkInterface,
            final InetAddress sourceToBlock, final ChannelPromise promise) {
        ObjectUtil.checkNotNull(multicastAddress, "multicastAddress");
        ObjectUtil.checkNotNull(sourceToBlock, "sourceToBlock");
        ObjectUtil.checkNotNull(networkInterface, "networkInterface");

        promise.setFailure(new UnsupportedOperationException("Multicast not supported"));
        return promise;
    }

    @Override
    public ChannelFuture block(InetAddress multicastAddress, InetAddress sourceToBlock) {
        return block(multicastAddress, sourceToBlock, newPromise());
    }

    @Override
    public ChannelFuture block(
            InetAddress multicastAddress, InetAddress sourceToBlock, ChannelPromise promise) {
        try {
            return block(multicastAddress, defaultMulticastInterface(), sourceToBlock, promise);
        } catch (Throwable e) {
            promise.setFailure(e);
        }
        return promise;
    }

    @Override
    protected AbstractUnsafe newUnsafe() {
        return new IoUringDatagramChannelUnsafe();
    }

    @Override
    protected void doBind(SocketAddress localAddress) throws Exception {
        if (localAddress instanceof InetSocketAddress) {
            InetSocketAddress socketAddress = (InetSocketAddress) localAddress;
            if (socketAddress.getAddress().isAnyLocalAddress() &&
                    socketAddress.getAddress() instanceof Inet4Address) {
                if (socket.family() == SocketProtocolFamily.INET6) {
                    localAddress = new InetSocketAddress(LinuxSocket.INET6_ANY, socketAddress.getPort());
                }
            }
        }
        super.doBind(localAddress);
        active = true;
    }

    @Override
    protected Object filterOutboundMessage(Object msg) {
        if (msg instanceof DatagramPacket) {
            DatagramPacket packet = (DatagramPacket) msg;
            UnixChannelUtil.checkDatagramRecipient(packet.recipient(), socket.family());
            ByteBuf content = packet.content();
            return !content.hasMemoryAddress() ?
                    packet.replace(newDirectBuffer(packet, content)) : msg;
        }

        if (msg instanceof ByteBuf) {
            ByteBuf buf = (ByteBuf) msg;
            return !buf.hasMemoryAddress()? newDirectBuffer(buf) : buf;
        }

        if (msg instanceof AddressedEnvelope) {
            @SuppressWarnings("unchecked")
            AddressedEnvelope<Object, SocketAddress> e = (AddressedEnvelope<Object, SocketAddress>) msg;
            UnixChannelUtil.checkDatagramRecipient(e.recipient(), socket.family());
            if (e.content() instanceof ByteBuf &&
                (e.recipient() == null || e.recipient() instanceof InetSocketAddress)) {

                ByteBuf content = (ByteBuf) e.content();
                return !content.hasMemoryAddress()?
                        new DefaultAddressedEnvelope<>(
                            newDirectBuffer(e, content), (InetSocketAddress) e.recipient()) : e;
            }
        }

        throw new UnsupportedOperationException(
                "unsupported message type: " + StringUtil.simpleClassName(msg) + EXPECTED_TYPES);
    }

    @Override
    public DatagramChannelConfig config() {
        return config;
    }

    @Override
    protected void doDisconnect() throws Exception {
        // TODO: use io_uring for this too...
        socket.disconnect();
        connected = active = false;

        resetCachedAddresses();
    }

    @Override
    protected void doRegister(ChannelPromise promise) {
        short bgid = config.getBufferGroupId();
        if (bgid < 0) {
            super.doRegister(promise);
            return;
        }
        ChannelPromise registerPromise = newPromise();
        // Ensure that the buffer ring is resolved before the first read.
        registerPromise.addListener(f -> {
            if (f.isSuccess()) {
                try {
                    IoUringIoHandler ioUringIoHandler = registration().attachment();
                    bufferRing = ioUringIoHandler.findBufferRing(bgid);
                    if (bufferRing.isIncremental() && bufferRing.minLeft() < incrementalMinLeft() &&
                            logger.isDebugEnabled()) {
                        logger.debug("{} Not using the incremental buffer ring {} for receiving datagrams, as its " +
                                        "minLeft of {} is smaller than {}", this, bgid, bufferRing.minLeft(),
                                incrementalMinLeft());
                    }
                } finally {
                    promise.setSuccess();
                }
            } else {
                promise.setFailure(f.cause());
            }
        });
        super.doRegister(registerPromise);
    }

    // The minLeft an incremental buffer ring needs, so that the kernel never puts a datagram into a buffer that does
    // not have enough space left for it. Otherwise it would truncate the datagram, just because of where in the buffer
    // it ends up. This is checked whenever we submit a multishot recvmsg, so changing UDP_GRO or
    // MAX_DATAGRAM_PAYLOAD_SIZE only has an effect on the next one.
    private int incrementalMinLeft() {
        int maxPayloadSize = config.getMaxDatagramPayloadSize();
        if (config.isUdpGro() || maxPayloadSize == 0) {
            // We don't know how large the datagrams are, or how many of them the kernel coalesces.
            maxPayloadSize = MAX_PAYLOAD_SIZE;
        }
        return MsgHdrMemory.multishotMetadataLength(socket.isIpv6()) + maxPayloadSize;
    }

    @Override
    protected void doClose() throws Exception {
        super.doClose();
        connected = false;
    }

    private final class IoUringDatagramChannelUnsafe extends AbstractUringUnsafe {
        private final WriteProcessor writeProcessor = new WriteProcessor();

        private ByteBuf readBuffer;

        @Override
        void appendPendingReadsAndWrites(StringJoiner pending, boolean readScheduled, boolean writeScheduled) {
            if (readScheduled) {
                pending.add(Native.opToStr(Native.IORING_OP_RECVMSG));
            }
            if (writeScheduled) {
                pending.add(Native.opToStr(Native.IORING_OP_SENDMSG));
            }
        }

        private final class WriteProcessor implements ChannelOutboundBuffer.MessageProcessor {
            private int written;
            @Override
            public boolean processMessage(Object msg) {
                if (scheduleWrite(msg, written == 0)) {
                    written++;
                    return true;
                }
                return false;
            }

            int write(ChannelOutboundBuffer in) {
                written = 0;
                try {
                    in.forEachFlushedMessage(this);
                } catch (Exception e) {
                    // This should never happen as our processMessage(...) never throws.
                    throw new IllegalStateException(e);
                }
                return written;
            }
        }

        @Override
        protected void readComplete0(byte op, int res, int flags, short data, int outstanding) {
            if (outstanding == -1) {
                readCompleteMultishot(res, flags, data);
                return;
            }

            final IoUringRecvByteAllocatorHandle allocHandle = recvBufAllocHandle();
            final ChannelPipeline pipeline = pipeline();
            ByteBuf byteBuf = this.readBuffer;
            assert byteBuf != null;
            MsgHdrMemory hdr = recvmsgHdrs.hdr(data);
            // Reset the id as this read was completed and so don't need to be cancelled later.
            recvmsgHdrs.setId(data, MsgHdrMemoryArray.NO_ID);

            try {
                if (res < 0) {
                    if (res != Native.ERRNO_ECANCELED_NEGATIVE) {
                        // If res is negative we should pass it to ioResult(...) which will either throw
                        // or convert it to 0 if we could not read because the socket was not readable.
                        allocHandle.lastBytesRead(ioResult("io_uring recvmsg", res));
                    }
                } else {
                    allocHandle.lastBytesRead(res);
                    if (hdr.hasPort(IoUringDatagramChannel.this)) {
                        DatagramPacket packet = hdr.get(
                                IoUringDatagramChannel.this, registration().attachment(), byteBuf, res);
                        // If UDP_GRO is enabled, the kernel may have coalesced multiple datagrams into this one. We
                        // don't check if it's enabled, as it might have been changed while this receive was in flight.
                        fireDatagram(pipeline, allocHandle, packet, hdr.udpGroSegmentSize(), hdr.isTruncated(), res);
                    }
                }
            } catch (Throwable t) {
                Throwable e = (connected && t instanceof NativeIoException) ?
                        translateForConnected((NativeIoException) t) : t;
                pipeline.fireExceptionCaught(e);
            }

            if (outstanding == 0) {
                // There are no outstanding completion events, release the readBuffer and see if we need to schedule
                // another one or if the user will do it.
                this.readBuffer.release();
                this.readBuffer = null;
                recvmsgHdrs.clear();

                if (res != Native.ERRNO_ECANCELED_NEGATIVE) {
                    if (allocHandle.lastBytesRead() > 0 &&
                            allocHandle.continueReading(UncheckedBooleanSupplier.TRUE_SUPPLIER) &&
                            // If IORING_CQE_F_SOCK_NONEMPTY is supported we should check for it first before
                            // trying to schedule a read. If it's supported and not part of the flags we know for sure
                            // that the next read (which would be using Native.MSG_DONTWAIT) will complete without
                            // be able to read any data. This is useless work and we can skip it.
                            (!IoUring.isCqeFSockNonEmptySupported() ||
                                    (flags & Native.IORING_CQE_F_SOCK_NONEMPTY) != 0)) {
                        // Let's schedule another read.
                        scheduleRead(false);
                    } else {
                        // the read was completed with EAGAIN.
                        allocHandle.readComplete();
                        pipeline.fireChannelReadComplete();
                    }
                }
            }
        }

        // Pass the received datagram on. If segmentSize is not 0, the kernel coalesced multiple datagrams into this one
        // because of UDP_GRO, which we split up again.
        private void fireDatagram(ChannelPipeline pipeline, IoUringRecvByteAllocatorHandle allocHandle,
                                  DatagramPacket packet, int segmentSize, boolean truncated, int length) {
            if (segmentSize > 0 && segmentSize < length) {
                fireSegments(pipeline, allocHandle, packet, segmentSize, truncated);
            } else if (segmentSize > 0 && length < segmentSize && truncated) {
                // Not even the first of the coalesced datagrams did fit into our buffer, drop it instead of passing on
                // a partial datagram.
                if (logger.isDebugEnabled()) {
                    logger.debug("{} Dropped {} bytes of a truncated UDP_GRO datagram, the receive buffer is too small",
                            IoUringDatagramChannel.this, length);
                }
                packet.release();
            } else {
                allocHandle.incMessagesRead(1);
                pipeline.fireChannelRead(packet);
            }
        }

        // Split up the datagrams that the kernel coalesced because of UDP_GRO. All but the last one have the given
        // segment size.
        private void fireSegments(ChannelPipeline pipeline, IoUringRecvByteAllocatorHandle allocHandle,
                                  DatagramPacket packet, int segmentSize, boolean truncated) {
            ByteBuf content = packet.content();
            InetSocketAddress recipient = packet.recipient();
            InetSocketAddress sender = packet.sender();
            try {
                do {
                    int length = Math.min(content.readableBytes(), segmentSize);
                    if (truncated && length < segmentSize) {
                        // The coalesced datagrams did not fit into our buffer, so the kernel dropped what did not
                        // fit. The last one is cut off, so drop it instead of passing on a partial datagram.
                        if (logger.isDebugEnabled()) {
                            logger.debug("{} Dropped {} bytes of a truncated UDP_GRO datagram, the receive buffer " +
                                    "is too small", IoUringDatagramChannel.this, length);
                        }
                        break;
                    }
                    allocHandle.incMessagesRead(1);
                    pipeline.fireChannelRead(new DatagramPacket(content.readRetainedSlice(length), recipient, sender));
                } while (content.isReadable());
            } finally {
                packet.release();
            }
        }

        private void readCompleteMultishot(int res, int flags, short data) {
            if ((flags & Native.IORING_CQE_F_MORE) == 0) {
                // The multishot receive was terminated, AbstractIoUringChannel submits a new one if needed. The kernel
                // also does this after an error, and after a zero-sized datagram.
                recvmsgHdrs.setId(data, MsgHdrMemoryArray.NO_ID);
                recvmsgHdrs.clear();
            }
            if (res == Native.ERRNO_ECANCELED_NEGATIVE) {
                return;
            }
            if (res == Native.ERRNO_EFAULT_NEGATIVE) {
                // Most likely the buffer the kernel selected is too small for the header, the sender address and the
                // control messages. The kernel puts it back into the buffer ring, so it would just fail again. Stop
                // using the buffer ring and receive like we do without one.
                multishotRecvmsgDisabled = true;
                logger.warn("{} The buffers of buffer ring {} are too small to receive datagrams, not using it",
                        IoUringDatagramChannel.this, bufferRing.bufferGroupId());
                return;
            }
            final IoUringRecvByteAllocatorHandle allocHandle = recvBufAllocHandle();
            final ChannelPipeline pipeline = pipeline();
            boolean failed = false;
            try {
                if (res < 0) {
                    if (res == Native.ERRNO_NOBUFS_NEGATIVE) {
                        // All buffers are in use. Try to expand the buffer ring if there is any space left, and let the
                        // user know otherwise. If this happens to often the buffer ring should be larger. The multishot
                        // receive was terminated, AbstractIoUringChannel submits a new one.
                        if (!bufferRing.expand()) {
                            pipeline.fireUserEventTriggered(bufferRing.getExhaustedEvent());
                        }
                        return;
                    }
                    // If res is negative we should pass it to ioResult(...) which will either throw
                    // or convert it to 0 if we could not read because the socket was not readable.
                    allocHandle.lastBytesRead(ioResult("io_uring recvmsg", res));
                } else if (res > 0 && (flags & Native.IORING_CQE_F_BUFFER) != 0) {
                    short bid = (short) (flags >> Native.IORING_CQE_BUFFER_SHIFT);
                    allocHandle.attemptedBytesRead(bufferRing.attemptedBytesRead(bid));
                    // If the buffer ring is incremental, the kernel may use the rest of the buffer for the next
                    // datagrams.
                    boolean more = (flags & Native.IORING_CQE_F_BUF_MORE) != 0;
                    ByteBuf buffer = bufferRing.useBuffer(bid, res, more);
                    try {
                        fireMultishotBuffer(pipeline, allocHandle, buffer, recvmsgHdrs.hdr(data));
                    } finally {
                        buffer.release();
                    }
                } else {
                    allocHandle.lastBytesRead(0);
                }
            } catch (Throwable t) {
                failed = true;
                Throwable e = (connected && t instanceof NativeIoException) ?
                        translateForConnected((NativeIoException) t) : t;
                pipeline.fireExceptionCaught(e);
            }
            if (failed || socketIsEmpty(flags) ||
                    !allocHandle.continueReading(UncheckedBooleanSupplier.TRUE_SUPPLIER)) {
                // Mimic the end of a read loop. AbstractIoUringChannel cancels the multishot receive if the user does
                // not want to read more.
                allocHandle.readComplete();
                pipeline.fireChannelReadComplete();
            }
        }

        // Pass on the datagram in a buffer that the kernel selected for a multishot receive, see RecvmsgOut. Everything
        // in the buffer was written by the kernel and is validated before we use it.
        private void fireMultishotBuffer(ChannelPipeline pipeline, IoUringRecvByteAllocatorHandle allocHandle,
                                         ByteBuf buffer, MsgHdrMemory hdr) {
            int length = buffer.readableBytes();
            int nameAreaLength = MsgHdrMemory.multishotNameAreaLength(socket);
            int controlAreaLength = MsgHdrMemory.multishotControlAreaLength();
            int payloadLength = length < RecvmsgOut.SIZE ? -1 : RecvmsgOut.usablePayloadLength(
                    length, nameAreaLength, controlAreaLength, RecvmsgOut.payloadLength(buffer));
            if (payloadLength < 0) {
                // This should never happen, as the kernel always reserves space for the header, name and control
                // areas. We can't use the buffer.
                allocHandle.lastBytesRead(0);
                logger.debug("{} Dropped malformed buffer of a multishot recvmsg (length: {})",
                        IoUringDatagramChannel.this, length);
                return;
            }
            // Avoid signalling the end of the read loop for zero-sized datagrams.
            allocHandle.lastBytesRead(Math.max(1, payloadLength));

            int readerIndex = buffer.readerIndex();
            long nameLength = RecvmsgOut.nameLength(buffer);
            ByteBuffer name = buffer.nioBuffer(readerIndex + RecvmsgOut.SIZE, nameAreaLength)
                    .order(ByteOrder.nativeOrder());
            boolean ipv6 = socket.isIpv6();
            if (nameLength == 0 || nameLength > nameAreaLength ||
                    !(ipv6 ? SockaddrIn.hasPortIpv6(name) : SockaddrIn.hasPortIpv4(name))) {
                // No (or no complete) sender address, so we can't pass it on.
                return;
            }
            IoUringIoHandler handler = registration().attachment();
            InetSocketAddress sender = ipv6 ?
                    SockaddrIn.getIPv6(name, handler.inet6AddressArray(), handler.inet4AddressArray()) :
                    SockaddrIn.getIPv4(name, handler.inet4AddressArray());

            int segmentSize = 0;
            long controlLength = RecvmsgOut.controlLength(buffer);
            if (controlLength > 0) {
                ByteBuffer control = buffer.nioBuffer(readerIndex + RecvmsgOut.SIZE + nameAreaLength,
                        controlAreaLength).order(ByteOrder.nativeOrder());
                segmentSize = CmsgHdr.readUdpGroSegmentSize(control, hdr.cmsgDataOffset(), controlLength);
            }
            boolean truncated = (RecvmsgOut.flags(buffer) & Native.MSG_TRUNC) != 0;
            ByteBuf content = buffer.retainedSlice(
                    readerIndex + RecvmsgOut.payloadOffset(nameAreaLength, controlAreaLength), payloadLength);
            DatagramPacket packet;
            try {
                packet = new DatagramPacket(content, IoUringDatagramChannel.this.localAddress(), sender);
            } catch (Throwable cause) {
                content.release();
                throw cause;
            }
            fireDatagram(pipeline, allocHandle, packet, segmentSize, truncated, payloadLength);
        }

        // Use a multishot recvmsg with a buffer ring if one is configured. We only use an incremental buffer ring if
        // its minLeft ensures that each datagram fits into what is left of a buffer, see incrementalMinLeft().
        private boolean useMultishotRecvmsg() {
            return bufferRing != null && !multishotRecvmsgDisabled && bufferRing.isUsable() &&
                    (!bufferRing.isIncremental() || bufferRing.minLeft() >= incrementalMinLeft()) &&
                    IoUring.isRecvMultishotEnabled();
        }

        private int scheduleRecvmsgMultishot() {
            MsgHdrMemory hdr = recvmsgHdrs.nextHdr();
            if (hdr == null) {
                return 0;
            }
            hdr.setForMultishotReceive(socket);
            IoUringIoOps ops = IoUringIoOps.newRecvmsgMultishot(
                    fd().intValue(), hdr.address(), hdr.idx(), bufferRing.bufferGroupId());
            long id = registration().submit(ops);
            if (id == 0) {
                recvmsgHdrs.restoreNextHdr(hdr);
                return 0;
            }
            recvmsgHdrs.setId(hdr.idx(), id);
            // Signal that we used multishot and so expect multiple readComplete0(...) calls.
            return -1;
        }

        @Override
        protected int scheduleRead0(boolean first, boolean socketIsEmpty) {
            if (useMultishotRecvmsg()) {
                return scheduleRecvmsgMultishot();
            }
            final IoUringRecvByteAllocatorHandle allocHandle = recvBufAllocHandle();
            IoUringIoHandler ioUringIoHandler = registration().attachment();
            int submissionQueueRemaining = ioUringIoHandler.submitIfFullAndGetRemaining();
            ByteBuf byteBuf = allocHandle.allocate(alloc());
            assert readBuffer == null;
            readBuffer = byteBuf;

            int writable = byteBuf.writableBytes();
            allocHandle.attemptedBytesRead(writable);
            int datagramSize = ((IoUringDatagramChannelConfig) config()).getMaxDatagramPayloadSize();

            int numDatagram = datagramSize == 0 ? 1 : Math.max(1, byteBuf.writableBytes() / datagramSize);
            numDatagram = Math.min(Math.min(submissionQueueRemaining, recvmsgHdrs.capacity()), numDatagram);
            int scheduled = scheduleRecvmsg(byteBuf, numDatagram, datagramSize);
            if (scheduled == 0) {
                // We could not schedule any recvmmsg so we need to release the buffer as there will be no
                // completion event.
                readBuffer = null;
                byteBuf.release();
            }
            return scheduled;
        }

        private int scheduleRecvmsg(ByteBuf byteBuf, int numDatagram, int datagramSize) {
            int writable = byteBuf.writableBytes();
            long bufferAddress = IoUring.memoryAddress(byteBuf) + byteBuf.writerIndex();
            if (numDatagram <= 1) {
                return scheduleRecvmsg0(bufferAddress, writable, true, false) ? 1 : 0;
            }
            int i = 0;
            // Add multiple IORING_OP_RECVMSG to the submission queue. This basically emulates recvmmsg(...)
            for (; i < numDatagram && writable >= datagramSize; i++) {
                if (!scheduleRecvmsg0(bufferAddress, datagramSize, i == 0, i + 1 < numDatagram)) {
                    break;
                }
                bufferAddress += datagramSize;
                writable -= datagramSize;
            }
            return i;
        }

        private boolean scheduleRecvmsg0(long bufferAddress, int bufferLength, boolean first, boolean more) {
            MsgHdrMemory msgHdrMemory = recvmsgHdrs.nextHdr();
            if (msgHdrMemory == null) {
                // We can not continue reading before we did not submit the recvmsg(s) and received the results.
                return false;
            }
            msgHdrMemory.setForReceive(socket, bufferAddress, bufferLength);

            int fd = fd().intValue();
            int msgFlags = first ? 0 : Native.MSG_DONTWAIT;
            int sqeFlags = more ? Native.IOSQE_HARDLINK : 0;
            IoRegistration registration = registration();
            // We always use idx here so we can detect if no idx was used by checking if data < 0 in
            // readComplete0(...)
            IoUringIoOps ops = IoUringIoOps.newRecvmsg(
                    fd, (byte) sqeFlags, msgFlags, msgHdrMemory.address(), msgHdrMemory.idx());
            long id = registration.submit(ops);
            if (id == 0) {
                // Submission failed we don't used the MsgHdrMemory and so should give it back.
                recvmsgHdrs.restoreNextHdr(msgHdrMemory);
                return false;
            }
            recvmsgHdrs.setId(msgHdrMemory.idx(), id);
            return true;
        }

        @Override
        boolean writeComplete0(byte op, int res, int flags, long data, int outstanding) {
            // data is the MsgHdrMemoryArray index that scheduleSendmsg(...) submitted, so it is always within
            // [0, sendmsgHdrs.capacity()) (256) and never uses the overflow id range. Narrowing to int is safe.
            assert data >= 0 && data < sendmsgHdrs.capacity();
            int idx = (int) data;
            // Reset the id as this write was completed and so don't need to be cancelled later.
            sendmsgHdrs.setId(idx, MsgHdrMemoryArray.NO_ID);
            sendmsgResArray[idx] = res;
            // Store the result so we can handle it as soon as we have no outstanding writes anymore.
            if (outstanding == 0) {
                // All writes are done as part of a batch. Let's remove these from the ChannelOutboundBuffer
                boolean writtenSomething = false;
                int numWritten = sendmsgHdrs.length();
                sendmsgHdrs.clear();
                ChannelOutboundBuffer outboundBuffer = outboundBuffer();
                if (retainedWriteBuffers != null) {
                    // Close, shutdownOutput() or an inactive flush may already have failed this batch.
                    return true;
                }
                for (int i = 0; i < numWritten; i++) {
                    writtenSomething |= removeFromOutboundBuffer(
                            outboundBuffer, sendmsgResArray[i], "io_uring sendmsg");
                }
                return writtenSomething;
            }
            return true;
        }

        private boolean removeFromOutboundBuffer(ChannelOutboundBuffer outboundBuffer, int res, String errormsg) {
            if (res >= 0) {
                // When using Datagram we should consider the message written as long as res is not negative.
                return outboundBuffer.remove();
            }
            if (res == Native.ERRNO_ECANCELED_NEGATIVE) {
                return false;
            }
            try {
                return ioResult(errormsg, res) != 0;
            } catch (Throwable cause) {
                Throwable e = (connected && cause instanceof NativeIoException) ?
                        translateForConnected((NativeIoException) cause) : cause;
                return outboundBuffer.remove(e);
            }
        }

        @Override
        void connectComplete(byte op, int res, int flags, long data) {
            if (res >= 0) {
                connected = true;
            }
            super.connectComplete(op, res, flags, data);
        }

        @Override
        protected int scheduleWriteMultiple(ChannelOutboundBuffer in) {
            return writeProcessor.write(in);
        }

        @Override
        protected int scheduleWriteSingle(Object msg) {
            return scheduleWrite(msg, true) ? 1 : 0;
        }

        private boolean scheduleWrite(Object msg, boolean first) {
            final ByteBuf data;
            final InetSocketAddress remoteAddress;
            final int segmentSize;
            if (msg instanceof AddressedEnvelope) {
                @SuppressWarnings("unchecked")
                AddressedEnvelope<ByteBuf, InetSocketAddress> envelope =
                        (AddressedEnvelope<ByteBuf, InetSocketAddress>) msg;
                data = envelope.content();
                remoteAddress = envelope.recipient();
                if (msg instanceof SegmentedDatagramPacket) {
                    segmentSize = ((SegmentedDatagramPacket) msg).segmentSize();
                } else {
                    segmentSize = 0;
                }
            } else {
                data = (ByteBuf) msg;
                remoteAddress = (InetSocketAddress) remoteAddress();
                segmentSize = 0;
            }

            long bufferAddress = IoUring.memoryAddress(data) + data.readerIndex();
            return scheduleSendmsg(remoteAddress, bufferAddress, data.readableBytes(), segmentSize, first);
        }

        private boolean scheduleSendmsg(InetSocketAddress remoteAddress, long bufferAddress,
                                        int bufferLength, int segmentSize, boolean first) {
            MsgHdrMemory hdr = sendmsgHdrs.nextHdr();
            if (hdr == null) {
                // There is no MsgHdrMemory left to use. We need to submit and wait for the writes to complete
                // before we can write again.
                return false;
            }
            long id = 0;
            try {
                hdr.set(socket, remoteAddress, bufferAddress, bufferLength, (short) segmentSize);
                int msgFlags = first ? 0 : Native.MSG_DONTWAIT;
                IoUringIoOps ops = IoUringIoOps.newSendmsg(
                        fd().intValue(), (byte) 0, msgFlags, hdr.address(), hdr.idx());
                id = submitWrite(ops);
                if (id == 0) {
                    return false;
                }
                sendmsgHdrs.setId(hdr.idx(), id);
                return true;
            } finally {
                if (id == 0) {
                    sendmsgHdrs.restoreNextHdr(hdr);
                }
            }
        }

        @Override
        List<ReferenceCounted> retainWriteBuffers(ChannelOutboundBuffer buffer) {
            final int count = (int) currentWrite.userData() + 1;
            final List<ReferenceCounted> buffers = new ArrayList<>(count);
            try {
                buffer.forEachFlushedMessage(new ChannelOutboundBuffer.MessageProcessor() {
                    @Override
                    public boolean processMessage(Object msg) {
                        int index = buffers.size();
                        buffers.add(sendmsgHdrs.id(index) != MsgHdrMemoryArray.NO_ID ?
                                ((ReferenceCounted) msg).retain() : null);
                        return buffers.size() < count;
                    }
                });
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return buffers;
        }

        @Override
        void releaseWriteBuffers(List<ReferenceCounted> buffers, long data) {
            // Batched SENDMSG requests may complete out of order; clear and release only the slot indexed by data.
            ReferenceCountUtil.safeRelease(buffers.set((int) data, null));
        }

        @Override
        public void unregistered() {
            super.unregistered();
            sendmsgHdrs.release();
            recvmsgHdrs.release();
            assert readBuffer == null;
        }
    }

    private static IOException translateForConnected(NativeIoException e) {
        // We need to correctly translate connect errors to match NIO behaviour.
        if (e.expectedErr() == Errors.ERROR_ECONNREFUSED_NEGATIVE) {
            PortUnreachableException error = new PortUnreachableException(e.getMessage());
            error.initCause(e);
            return error;
        }
        return e;
    }

    /**
     * Returns {@code true} if the usage of {@link io.netty.channel.unix.SegmentedDatagramPacket} is supported.
     *
     * @return {@code true} if supported, {@code false} otherwise.
     */
    public static boolean isSegmentedDatagramPacketSupported() {
        return IoUring.isAvailable();
    }

    @Override
    protected void cancelOutstandingReads(IoRegistration registration, int numOutstandingReads) {
        if (numOutstandingReads > 0) {
            int canceled = cancel(registration, Native.IORING_OP_RECVMSG, recvmsgHdrs);
            assert canceled == numOutstandingReads;
        } else if (numOutstandingReads == -1) {
            // A multishot receive, which might also have been terminated already.
            int canceled = cancel(registration, Native.IORING_OP_RECVMSG, recvmsgHdrs);
            assert canceled <= 1;
        }
    }

    @Override
    protected void cancelOutstandingWrites(IoRegistration registration, int numOutstandingWrites) {
        if (numOutstandingWrites > 0) {
            int canceled = cancel(registration, Native.IORING_OP_SENDMSG, sendmsgHdrs);
            assert canceled == numOutstandingWrites;
        }
    }

    private int cancel(IoRegistration registration, byte op, MsgHdrMemoryArray array) {
        int cancelled = 0;
        for (int idx = 0; idx < array.length(); idx++) {
            long id = array.id(idx);
            if (id == MsgHdrMemoryArray.NO_ID) {
                continue;
            }
            // Let's try to cancel outstanding op as these might be submitted and waiting for data
            // (via fastpoll).
            IoUringIoOps ops = IoUringIoOps.newAsyncCancel((byte) 0, id, op);
            registration.submit(ops);
            cancelled++;
        }
        return cancelled;
    }

    @Override
    protected boolean socketIsEmpty(int flags) {
        return IoUring.isCqeFSockNonEmptySupported() && (flags & Native.IORING_CQE_F_SOCK_NONEMPTY) == 0;
    }

    @Override
    boolean isPollInFirst() {
        return false;
    }
}
