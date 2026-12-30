/*
 * Copyright 2025 The Netty Project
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

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoEvent;
import io.netty.channel.IoHandler;
import io.netty.channel.IoHandlerContext;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.IoRegistration;
import io.netty.channel.ManualIoEventLoop;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.unix.Buffer;
import io.netty.channel.unix.Errors;
import io.netty.channel.unix.FileDescriptor;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.Promise;
import io.netty.util.concurrent.ThreadAwareExecutor;
import io.netty.util.internal.CleanableDirectBuffer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;


import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class IoUringIoHandlerTest {
    private static final byte IOSQE_IO_HARDLINK = 1 << 3;

    @BeforeAll
    public static void loadJNI() {
        assumeTrue(IoUring.isAvailable());
    }

    @Test
    public void testOptions() {
        IoUringIoHandlerConfig config = new IoUringIoHandlerConfig();
        config.setMaxBoundedWorker(2)
                .setMaxUnboundedWorker(2)
                .setRingSize(4);
        IoHandlerFactory ioHandlerFactory = IoUringIoHandler.newFactory(config);
        IoHandler handler = ioHandlerFactory.newHandler(new ThreadAwareExecutor() {

            @Override
            public boolean isExecutorThread(Thread thread) {
                return false;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        });
        handler.initialize();
        handler.prepareToDestroy();
        handler.destroy();
    }

    @Test
    public void testSkipNotSupported() throws Exception {
        IoHandlerFactory ioHandlerFactory = IoUringIoHandler.newFactory();
        IoHandler handler = ioHandlerFactory.newHandler(new ThreadAwareExecutor() {

            @Override
            public boolean isExecutorThread(Thread thread) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        });
        handler.initialize();
        IoRegistration registration = handler.register(new IoUringIoHandle() {
            @Override
            public void handle(IoRegistration registration, IoEvent ioEvent) {
                fail();
            }

            @Override
            public void close() {
                // Noop
            }
        });
        assertThrows(IllegalArgumentException.class, () ->
                registration.submit(new IoUringIoOps(Native.IORING_OP_NOP, (byte) Native.IOSQE_CQE_SKIP_SUCCESS,
                            (short) 0, -1, 0, 0, 0, 0, (short) 0, (short) 0, (short) 0, 0, 0)));
        assertTrue(registration.cancel());
        assertFalse(registration.isValid());
        handler.prepareToDestroy();
        handler.destroy();
    }

    @Test
    @DisabledIf("setUpCQSizeUnavailable")
    public void testSetCqSizeOptions() {
        IoUringIoHandlerConfig config = new IoUringIoHandlerConfig();
        config.setMaxBoundedWorker(2)
                .setMaxUnboundedWorker(2)
                .setRingSize(4)
                .setCqSize(32);
        IoHandlerFactory ioHandlerFactory = IoUringIoHandler.newFactory(config);
        IoHandler handler = ioHandlerFactory.newHandler(new ThreadAwareExecutor() {

            @Override
            public boolean isExecutorThread(Thread thread) {
                return false;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        });
        handler.initialize();
        handler.prepareToDestroy();
        handler.destroy();
    }

    @Test
    public void testMinWaitTimeoutOptions() {
        IoUringIoHandlerConfig config = new IoUringIoHandlerConfig();
        assertEquals(0, config.getMinWaitTimeout(TimeUnit.MICROSECONDS));
        assertEquals(1, config.getMinWaitBatchSize());

        assertThrows(IllegalArgumentException.class, () -> config.setMinWaitTimeout(-1, TimeUnit.MILLISECONDS, 2));
        // A batch of 1 would never wait.
        assertThrows(IllegalArgumentException.class, () -> config.setMinWaitTimeout(1, TimeUnit.MILLISECONDS, 1));
        // Less than a microsecond.
        assertThrows(IllegalArgumentException.class, () -> config.setMinWaitTimeout(1, TimeUnit.NANOSECONDS, 2));
        // More than Integer.MAX_VALUE microseconds.
        assertThrows(IllegalArgumentException.class, () -> config.setMinWaitTimeout(1, TimeUnit.DAYS, 2));
        // Failed calls must not change anything.
        assertEquals(0, config.getMinWaitTimeout(TimeUnit.MICROSECONDS));
        assertEquals(1, config.getMinWaitBatchSize());

        config.setMinWaitTimeout(2, TimeUnit.MILLISECONDS, 16);
        assertEquals(2000, config.getMinWaitTimeout(TimeUnit.MICROSECONDS));
        assertEquals(16, config.getMinWaitBatchSize());

        if (IoUring.isMinWaitTimeoutSupported()) {
            IoHandler handler = IoUringIoHandler.newFactory(config.setRingSize(4)).newHandler(
                    new ThreadAwareExecutor() {
                        @Override
                        public boolean isExecutorThread(Thread thread) {
                            return false;
                        }

                        @Override
                        public void execute(Runnable command) {
                            command.run();
                        }
                    });
            handler.initialize();
            handler.prepareToDestroy();
            handler.destroy();

            // Without IORING_SETUP_DEFER_TASKRUN the kernel may not wake up for a single completion after the
            // minimum wait time, so we don't allow it.
            assertThrows(UnsupportedOperationException.class, () -> IoUringIoHandler.newFactory(
                    new IoUringIoHandlerConfig().setSingleIssuer(false)
                            .setMinWaitTimeout(2, TimeUnit.MILLISECONDS, 16)));
        } else {
            assertThrows(UnsupportedOperationException.class, () -> IoUringIoHandler.newFactory(config));
        }

        // 0 disables it again.
        config.setMinWaitTimeout(0, TimeUnit.MILLISECONDS, 16);
        assertEquals(0, config.getMinWaitTimeout(TimeUnit.MICROSECONDS));
        assertEquals(1, config.getMinWaitBatchSize());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    public void testMinWaitTimeoutWakeup() throws Exception {
        assumeTrue(IoUring.isMinWaitTimeoutSupported());
        // Use a minimum wait time that is much longer than the test timeout: wakeup() must still make the event loop
        // return right away, even if there are not enough completions.
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, IoUringIoHandler.newFactory(
                new IoUringIoHandlerConfig().setMinWaitTimeout(30, TimeUnit.MINUTES, 1024)));
        try {
            EventLoop loop = group.next();
            // Make sure the event loop is started.
            loop.submit(() -> { }).sync();
            for (int i = 0; i < 10; i++) {
                // Tasks that are submitted from another thread.
                loop.submit(() -> { }).sync();
                // Scheduled tasks that are scheduled from another thread and need to run before the minimum wait
                // time expired.
                loop.schedule(() -> { }, 10, TimeUnit.MILLISECONDS).sync();
            }
        } finally {
            group.shutdownGracefully(0, 0, TimeUnit.SECONDS).sync();
        }
    }

    @Test
    public void testMinWaitTimeoutNeedsRingSizeOfTwo() {
        assumeTrue(IoUring.isMinWaitTimeoutSupported());
        assertThrows(IllegalArgumentException.class, () -> IoUringIoHandler.newFactory(
                new IoUringIoHandlerConfig().setRingSize(1).setMinWaitTimeout(1, TimeUnit.MILLISECONDS, 2)));
    }

    @Test
    public void testSubmitAfterDestroy() throws  Exception {
        IoHandlerFactory ioHandlerFactory = IoUringIoHandler.newFactory();
        IoHandler handler = ioHandlerFactory.newHandler(new ThreadAwareExecutor() {

            @Override
            public boolean isExecutorThread(Thread thread) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        });
        handler.initialize();
        IoRegistration registration = handler.register(new IoUringIoHandle() {
            @Override
            public void handle(IoRegistration registration, IoEvent ioEvent) {
                fail();
            }

            @Override
            public void close() {
                // Noop
            }
        });
        handler.prepareToDestroy();
        handler.destroy();
        assertThrows(IllegalStateException.class,  () ->
                registration.submit(new IoUringIoOps(Native.IORING_OP_NOP, (byte) 0,
                        (short) 0, -1, 0, 0, 0, 0, (short) 0, (short) 0, (short) 0, 0, 0)));
    }

    // See https://github.com/netty/netty/issues/18483
    @ParameterizedTest
    // A regression blocks in io_uring_enter(...), which can't be interrupted. Run in a separate thread, so the test
    // still fails instead of hanging the build.
    @Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ValueSource(booleans = { true, false })
    public void testDestroyWithEventFdPoll(boolean multishot) throws Exception {
        assumeTrue(!multishot || IoUring.isPollAddMultishotSupported());
        // Use a tiny ring and only a few iterations: the kernel releases the memory of a closed ring asynchronously, so
        // creating many rings in a row can hit the memlock / memory limits of CI runners (ENOMEM in io_uring_setup).
        IoHandlerFactory factory = IoUringIoHandler.newFactory(new IoUringIoHandlerConfig().setRingSize(4)
                .setEventFdPollMultishot(multishot));
        for (int i = 0; i < 10; i++) {
            IoUringIoHandler handler = (IoUringIoHandler) factory.newHandler(
                    new ThreadAwareExecutor() {
                        @Override
                        public boolean isExecutorThread(Thread thread) {
                            return true;
                        }

                        @Override
                        public void execute(Runnable command) {
                            command.run();
                        }
                    });
            handler.initialize();
            handler.register(new IoUringIoHandle() {
                @Override
                public void handle(IoRegistration registration, IoEvent ioEvent) {
                    // Noop
                }

                @Override
                public void close() {
                    // Noop
                }
            });
            // The eventfd poll is only submitted from run(), so run once to make sure it's actually in flight.
            runOnceWithoutBlocking(handler);
            assertTrue(handler.isEventFdPollArmed());
            // ManualIoEventLoop calls prepareToDestroy() several times in a row before destroy(). With the eventfd
            // read we used before, the kernel could still write to its buffer after destroy() returned. The eventfd
            // poll is never cancelled and the kernel never writes to our memory for it, so there is nothing to wait
            // for in prepareToDestroy() and destroy().
            handler.prepareToDestroy();
            assertTrue(handler.isEventFdPollArmed());
            handler.prepareToDestroy();
            assertTrue(handler.isEventFdPollArmed());
            handler.destroy();
        }
    }

    // See https://github.com/netty/netty/issues/18483
    @ParameterizedTest
    // A regression blocks in io_uring_enter(...), which can't be interrupted. Run in a separate thread, so the test
    // still fails instead of hanging the build.
    @Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ValueSource(booleans = { true, false })
    public void testDestroyWithEventFdPollAndPendingWakeup(boolean multishot) throws Exception {
        assumeTrue(!multishot || IoUring.isPollAddMultishotSupported());
        // Use a tiny ring and only a few iterations, see testDestroyWithEventFdPoll.
        IoHandlerFactory factory = IoUringIoHandler.newFactory(new IoUringIoHandlerConfig().setRingSize(4)
                .setEventFdPollMultishot(multishot));
        for (int i = 0; i < 10; i++) {
            IoUringIoHandler handler = (IoUringIoHandler) factory.newHandler(
                    new ThreadAwareExecutor() {
                        @Override
                        public boolean isExecutorThread(Thread thread) {
                            // Not the executor thread, so wakeup() writes to the eventfd.
                            return false;
                        }

                        @Override
                        public void execute(Runnable command) {
                            command.run();
                        }
                    });
            handler.initialize();
            runOnceWithoutBlocking(handler);
            assertTrue(handler.isEventFdPollArmed());
            // Close the wakeup gate with an event written but its completion not yet processed.
            handler.wakeup();
            handler.destroy();
        }
    }

    // After prepareToDestroy() the event loop keeps running until the quiet period is over, so it must still be woken
    // up. The eventfd poll stays armed until destroy().
    @ParameterizedTest
    // A regression blocks in io_uring_enter(...), which can't be interrupted. Run in a separate thread, so the test
    // still fails instead of hanging the build.
    @Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ValueSource(booleans = { true, false })
    public void testEventFdWakeupAfterPrepareToDestroy(boolean multishot) {
        assumeTrue(!multishot || IoUring.isPollAddMultishotSupported());
        IoUringIoHandler handler = (IoUringIoHandler) IoUringIoHandler.newFactory(new IoUringIoHandlerConfig()
                .setRingSize(4).setEventFdPollMultishot(multishot)).newHandler(
                new ThreadAwareExecutor() {
                    @Override
                    public boolean isExecutorThread(Thread thread) {
                        // Not the executor thread, so wakeup() writes to the eventfd.
                        return false;
                    }

                    @Override
                    public void execute(Runnable command) {
                        command.run();
                    }
                });
        handler.initialize();
        try {
            runOnceWithoutBlocking(handler);
            assertTrue(handler.isEventFdPollArmed());
            handler.prepareToDestroy();
            for (int i = 0; i < 3; i++) {
                handler.wakeup();
                // Blocks until the wakeup arrives, there is no deadline.
                assertEquals(0, runBlocking(handler));
            }
        } finally {
            handler.destroy();
        }
    }

    // Each wakeup must wake up the event loop, which also means that the eventfd poll must be armed again after each
    // completion (single shot) or stay armed (multishot), and that the wakeup flag is reset. Otherwise one of the
    // run() calls below blocks forever, as there is no deadline.
    @ParameterizedTest
    // A regression blocks in io_uring_enter(...), which can't be interrupted. Run in a separate thread, so the test
    // still fails instead of hanging the build.
    @Timeout(value = 1, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @ValueSource(booleans = { true, false })
    public void testEventFdWakeup(boolean multishot) {
        assumeTrue(!multishot || IoUring.isPollAddMultishotSupported());
        IoUringIoHandler handler = (IoUringIoHandler) IoUringIoHandler.newFactory(new IoUringIoHandlerConfig()
                .setRingSize(4).setEventFdPollMultishot(multishot)).newHandler(
                new ThreadAwareExecutor() {
                    @Override
                    public boolean isExecutorThread(Thread thread) {
                        // Not the executor thread, so wakeup() writes to the eventfd.
                        return false;
                    }

                    @Override
                    public void execute(Runnable command) {
                        command.run();
                    }
                });
        handler.initialize();
        try {
            for (int i = 0; i < 5; i++) {
                handler.wakeup();
                // Blocks until the wakeup arrives, there is no deadline.
                assertEquals(0, runBlocking(handler));
                assertTrue(handler.isEventFdPollArmed());
            }
        } finally {
            handler.prepareToDestroy();
            handler.destroy();
        }
    }

    // A timeout of more than Integer.MAX_VALUE seconds (about 68 years) could produce a negative tv_nsec. The kernel
    // rejected the timeout with EINVAL, so run() returned at once and the event loop busy-spun.
    @ParameterizedTest
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    @ValueSource(longs = {
            // About 68 years. Without a scheduled task this is the exact timeout the handler gets. The seconds are
            // capped at Integer.MAX_VALUE, which leaves a remainder of 2^31 ns that used to be truncated to a
            // negative int.
            Integer.MAX_VALUE * 1000000000L + (1L << 31),
            // The kernel saturates this to KTIME_MAX and then adds the current time, which overflows if we don't cap
            // the timeout ourselves.
            Long.MAX_VALUE
    })
    public void testVeryLongTimeoutBlocks(long timeoutNanos) throws Exception {
        ManualIoEventLoop loop = new ManualIoEventLoop(Thread.currentThread(), IoUringIoHandler.newFactory());
        try {
            // Let the loop submit its eventfd read first, so the task below can wake it up.
            loop.runNow();
            AtomicBoolean taskRan = new AtomicBoolean();
            CountDownLatch aboutToBlock = new CountDownLatch(1);
            Thread waker = new Thread(() -> {
                try {
                    aboutToBlock.await();
                    // The fixed loop blocks until the task arrives whatever this delay is. It only gives the buggy
                    // loop time to return early, so that the test can detect it.
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                loop.execute(() -> taskRan.set(true));
            });
            waker.start();

            aboutToBlock.countDown();
            loop.run(timeoutNanos);
            assertTrue(taskRan.get(), "run() returned before it was woken up");
            waker.join();
        } finally {
            loop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
            while (!loop.isTerminated()) {
                loop.runNow();
            }
        }
    }

    private enum ShutdownEvent {
        WRITE_COMPLETE,
        CHANNEL_INACTIVE,
        CHANNEL_UNREGISTERED
    }

    @Test
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    public void testShutdownWithOnlyCloseInFlight() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, IoUringIoHandler.newFactory());
        CleanableDirectBuffer timespec = Buffer.allocateDirectBufferWithNativeOrder(2 * Long.BYTES);
        try {
            AtomicBoolean unregistered = new AtomicBoolean();
            IoUringDatagramChannel channel = (IoUringDatagramChannel) new Bootstrap().group(group)
                    .channel(IoUringDatagramChannel.class).option(ChannelOption.AUTO_READ, false)
                    .handler(new ChannelInboundHandler() {
                        @Override
                        public void channelUnregistered(ChannelHandlerContext ctx) {
                            unregistered.set(true);
                            ctx.fireChannelUnregistered();
                        }
                    }).bind(NetUtil.LOCALHOST, 0).sync().getNow();
            await(group, channel.executor().submit(() -> {
                // Even without pending reads or writes, the close promise needs a CQE before it can
                // schedule deregistration. Keep CLOSE out of the first non-blocking drain.
                channel.registration().submit(newTimeout(timespec, IOSQE_IO_HARDLINK));
                channel.close();
                group.shutdownGracefully(0, 0, TimeUnit.SECONDS);
            }));
            await(group, group.terminationFuture());

            assertThat(channel.closeFuture().isSuccess()).isTrue();
            assertThat(unregistered.get()).isTrue();
            assertThat(channel.isRegistered()).isFalse();
        } finally {
            await(group, group.shutdownGracefully(0, 0, TimeUnit.SECONDS));
            timespec.clean();
        }
    }

    // The threaded loop rejects deregistration tasks once it enters cleanup. The manual loop leaves the eventfd
    // read unarmed, so draining the eventfd cannot incidentally submit a late CLOSE before the ring is destroyed.
    @ParameterizedTest(name = "shutdown with a channel write in flight (manual={0}, drainTimeoutMillis={1})")
    @CsvSource({ "false, 1000", "true, 1000", "false, -1", "true, -1" })
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    public void testShutdownWithChannelWriteInFlight(boolean manual, int drainTimeoutMillis) throws Exception {
        IoHandlerFactory factory = IoUringIoHandler.newFactory(new IoUringIoHandlerConfig()
                .setRingSize(32).setChannelDrainTimeoutMillis(drainTimeoutMillis).setCustomHandleDrainTimeoutMillis(0));
        EventLoopGroup group = manual ? new ManualIoEventLoop(Thread.currentThread(), factory) :
                new MultiThreadIoEventLoopGroup(1, factory);
        CleanableDirectBuffer timespec = Buffer.allocateDirectBufferWithNativeOrder(2 * Long.BYTES);
        try (ServerSocket server = new ServerSocket(0, 1, NetUtil.LOCALHOST)) {
            server.setSoTimeout(10_000);
            List<ShutdownEvent> events = new ArrayList<>();
            Future<Channel> connect = new Bootstrap().group(group).channel(IoUringSocketChannel.class)
                    .option(ChannelOption.AUTO_READ, false)
                    .handler(new ChannelInboundHandler() {
                        @Override
                        public void channelInactive(ChannelHandlerContext ctx) {
                            events.add(ShutdownEvent.CHANNEL_INACTIVE);
                            ctx.fireChannelInactive();
                        }

                        @Override
                        public void channelUnregistered(ChannelHandlerContext ctx) {
                            events.add(ShutdownEvent.CHANNEL_UNREGISTERED);
                            ctx.fireChannelUnregistered();
                        }
                    }).connect(server.getLocalSocketAddress());
            await(group, connect);
            IoUringSocketChannel channel = (IoUringSocketChannel) connect.getNow();
            try (Socket peer = server.accept()) {
                int fd = channel.fd().intValue();
                Promise<Void> write = channel.newPromise();
                write.addListener(f -> events.add(ShutdownEvent.WRITE_COMPLETE));
                // A plain SEND can complete in the first non-blocking drain. Hold it behind a short timeout.
                // A hard link lets the SEND run even though the timeout completes with -ETIME.
                await(group, channel.executor().submit(() -> {
                    channel.registration().submit(newTimeout(timespec, IOSQE_IO_HARDLINK));
                    channel.writeAndFlush(channel.alloc().directBuffer(1).writeByte(42), write);
                    assertThat(channel.writeId).isNotZero();
                    assertThat(write.isDone()).isFalse();
                    group.shutdownGracefully(0, 0, TimeUnit.SECONDS);
                }));
                await(group, group.terminationFuture());

                assertThat(events).containsExactly(ShutdownEvent.WRITE_COMPLETE, ShutdownEvent.CHANNEL_INACTIVE,
                        ShutdownEvent.CHANNEL_UNREGISTERED);
                assertThat(channel.isRegistered()).isFalse();
                assertThat(channel.closeFuture().isSuccess()).isTrue();
                // markClosed() clears isOpen() before the kernel has executed the CLOSE.
                int duplicate = Native.duplicateFd(fd);
                if (duplicate >= 0) {
                    Native.close(duplicate);
                    // Another thread may have reused the fd. Query the socket directly to bypass the channel cache.
                    assertThat(channel.socket.localAddress()).as("socket fd %s after shutdown", fd)
                            .isNotEqualTo(peer.getRemoteSocketAddress());
                } else {
                    assertThat(duplicate).isEqualTo(Errors.ERRNO_EBADF_NEGATIVE);
                }
                peer.setSoTimeout(10_000);
                // Shutdown may have successfully cancelled the SEND. Either way, the peer must observe EOF.
                if (write.isSuccess()) {
                    assertThat(peer.getInputStream().read()).isEqualTo(42);
                }
                assertThat(peer.getInputStream().read()).isEqualTo(-1);
            }
        } finally {
            await(group, group.shutdownGracefully(0, 0, TimeUnit.SECONDS));
            timespec.clean();
        }
    }

    private static void await(EventLoopGroup group, Future<?> future) throws InterruptedException {
        if (group instanceof ManualIoEventLoop) {
            ManualIoEventLoop loop = (ManualIoEventLoop) group;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!future.isDone() && deadline - System.nanoTime() > 0) {
                loop.runNow();
            }
            assertThat(future.isDone()).isTrue();
        } else {
            assertThat(future.await(10, TimeUnit.SECONDS)).isTrue();
        }
        future.sync();
    }

    private static IoUringIoOps newTimeout(CleanableDirectBuffer timespec, byte flags) {
        timespec.buffer().putLong(0, 0).putLong(Long.BYTES, TimeUnit.MILLISECONDS.toNanos(20));
        return new IoUringIoOps(Native.IORING_OP_TIMEOUT, flags, (short) 0, -1, 0,
                Buffer.memoryAddress(timespec.buffer()), 1, 0, 0L, (short) 0, (short) 0, 0, 0);
    }

    @ParameterizedTest
    @ValueSource(ints = { 1000, -1 })
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    public void testDestroyWaitsForIoSubmittedFromCompletion(int drainTimeoutMillis) throws Exception {
        IoUringIoHandler handler = newHandlerForDestroyTest(new IoUringIoHandlerConfig()
                .setChannelDrainTimeoutMillis(0).setCustomHandleDrainTimeoutMillis(drainTimeoutMillis));
        CleanableDirectBuffer timespec = Buffer.allocateDirectBufferWithNativeOrder(2 * Long.BYTES);
        FileDescriptor fd = Native.newBlockingEventFd();
        try {
            AtomicInteger pollInResult = new AtomicInteger();
            AtomicBoolean unregistered = new AtomicBoolean();
            IoRegistration registration = handler.register(new IoUringIoHandle() {
                @Override
                public void handle(IoRegistration registration, IoEvent ioEvent) {
                    IoUringIoEvent event = (IoUringIoEvent) ioEvent;
                    if (event.opcode() == Native.IORING_OP_TIMEOUT) {
                        assertThat(event.res()).isEqualTo(Native.ERRNO_ETIME_NEGATIVE);
                        // Like a delayed close, this is submitted while destroy() processes the first completion.
                        registration.submit(IoUringIoOps.newPollAdd(fd.intValue(), (byte) 0, Native.POLLIN, 0,
                                (short) 2));
                        registration.cancel();
                    } else {
                        pollInResult.set(event.res());
                    }
                }

                @Override
                public void close() {
                    // Noop, so we can still submit after prepareToDestroy().
                }

                @Override
                public void unregistered() {
                    unregistered.set(true);
                }
            });
            // Leave the internal eventfd read unarmed so drainEventFd() won't process the poll.
            handler.prepareToDestroy();

            // The first completion requires a wait. The poll submitted from its callback is immediately ready.
            registration.submit(newTimeout(timespec, (byte) 0));
            Native.eventFdWrite(fd.intValue(), 1L);
            handler.destroy();

            assertThat(pollInResult.get() & Native.POLLIN).isEqualTo(Native.POLLIN);
            assertTrue(unregistered.get());
        } finally {
            timespec.clean();
            fd.close();
        }
    }

    @Test
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    public void testDestroyReapsReadyCompletionAfterDrainTimeout() throws Exception {
        IoUringIoHandler handler = newHandlerForDestroyTest(new IoUringIoHandlerConfig()
                .setCustomHandleDrainTimeoutMillis(0));
        // Each NOP takes two iterations of processCompletionsAndHandleOverflow, one to handle its CQE
        // and one to submit the next NOP. The 128th iteration leaves the last CQE ready for the final pass.
        IoUringIoOps nop = new IoUringIoOps(Native.IORING_OP_NOP, (byte) 0, (short) 0, -1, 0, 0, 0, 0,
                0L, (short) 0, (short) 0, 0, 0);
        AtomicInteger completions = new AtomicInteger();
        AtomicBoolean unregistered = new AtomicBoolean();
        IoRegistration registration = handler.register(new IoUringIoHandle() {
            @Override
            public void handle(IoRegistration registration, IoEvent ioEvent) {
                if (completions.incrementAndGet() < 65) {
                    registration.submit(nop);
                } else {
                    registration.cancel();
                }
            }

            @Override
            public void close() {
                // Submit the first NOP after prepareToDestroy().
            }

            @Override
            public void unregistered() {
                unregistered.set(true);
            }
        });
        handler.prepareToDestroy();
        registration.submit(nop);
        handler.destroy();

        assertThat(completions.get()).isEqualTo(65);
        assertThat(unregistered.get()).isTrue();
    }

    @Test
    @Timeout(value = 1, unit = TimeUnit.MINUTES)
    public void testDestroyDoesNotWaitForeverForUncancelledPoll() throws Exception {
        IoUringIoHandler handler = newHandlerForDestroyTest(new IoUringIoHandlerConfig()
                .setCustomHandleDrainTimeoutMillis(20));
        FileDescriptor fd = Native.newBlockingEventFd();
        try {
            AtomicBoolean completed = new AtomicBoolean();
            IoRegistration registration = handler.register(new IoUringIoHandle() {
                @Override
                public void handle(IoRegistration registration, IoEvent ioEvent) {
                    completed.set(true);
                }

                @Override
                public void close() {
                    // Noop, so the poll stays in flight.
                }
            });
            // Nobody writes to the eventfd, so the poll will never complete.
            registration.submit(IoUringIoOps.newPollAdd(fd.intValue(), (byte) 0, Native.POLLIN, 0, (short) 1));
            handler.prepareToDestroy();
            handler.destroy();

            assertFalse(completed.get());
        } finally {
            fd.close();
        }
    }

    private static IoUringIoHandler newHandlerForDestroyTest(IoUringIoHandlerConfig config) {
        IoUringIoHandler handler = (IoUringIoHandler) IoUringIoHandler.newFactory(config.setRingSize(4)).newHandler(
                new ThreadAwareExecutor() {
                    @Override
                    public boolean isExecutorThread(Thread thread) {
                        return true;
                    }

                    @Override
                    public void execute(Runnable command) {
                        command.run();
                    }
                });
        handler.initialize();
        return handler;
    }

    // Runs the handler once so that it submits its eventfd poll. The context pretends to be allowed to block but has
    // an already expired deadline, so run() returns immediately and the eventfd poll stays armed.
    private static void runOnceWithoutBlocking(IoUringIoHandler handler) {
        handler.run(new IoHandlerContext() {
            @Override
            public boolean canBlock() {
                return true;
            }

            @Override
            public long delayNanos(long currentTimeNanos) {
                return 0;
            }

            @Override
            public long deadlineNanos() {
                return 0;
            }
        });
    }

    private static int runBlocking(IoUringIoHandler handler) {
        return handler.run(new IoHandlerContext() {
            @Override
            public boolean canBlock() {
                return true;
            }

            @Override
            public long delayNanos(long currentTimeNanos) {
                return Long.MAX_VALUE;
            }

            @Override
            public long deadlineNanos() {
                return -1;
            }
        });
    }

    private static boolean setUpCQSizeUnavailable() {
        return !IoUring.isSetupCqeSizeSupported();
    }
}
