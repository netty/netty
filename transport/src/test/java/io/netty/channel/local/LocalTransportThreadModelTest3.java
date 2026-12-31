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

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultEventLoopGroup;
import io.netty.channel.EventLoopGroup;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.DefaultEventExecutorGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import io.netty.util.concurrent.EventExecutorGroup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

public class LocalTransportThreadModelTest3 {

    enum EventType {
        EXCEPTION_CAUGHT,
        USER_EVENT,
        MESSAGE_RECEIVED_LAST,
        INACTIVE,
        ACTIVE,
        UNREGISTERED,
        REGISTERED,
        MESSAGE_RECEIVED,
        WRITE,
        READ
    }

    private static EventLoopGroup group;
    private static LocalAddress localAddr;

    @BeforeAll
    public static void init() {
        // Configure a test server
        group = new DefaultEventLoopGroup();
        ServerBootstrap sb = new ServerBootstrap();
        sb.group(group)
                .channel(LocalServerChannel.class)
                .childHandler(new ChannelInitializer<LocalChannel>() {
                    @Override
                    public void initChannel(LocalChannel ch) throws Exception {
                        ch.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                            @Override
                            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                                // Discard
                                ReferenceCountUtil.release(msg);
                            }
                        });
                    }
                });

        localAddr = (LocalAddress) sb.bind(LocalAddress.ANY).syncUninterruptibly().channel().localAddress();
    }

    @AfterAll
    public static void destroy() throws Exception {
        group.shutdownGracefully().sync();
    }

    @Test
    @Timeout(value = 60000, unit = TimeUnit.MILLISECONDS)
    public void testConcurrentAddRemoveInboundEventsMultiple() throws Throwable {
        for (int i = 0; i < 50; i ++) {
            testConcurrentAddRemoveInboundEvents();
        }
    }

    @Test
    @Timeout(value = 60000, unit = TimeUnit.MILLISECONDS)
    public void testConcurrentAddRemoveOutboundEventsMultiple() throws Throwable {
        for (int i = 0; i < 50; i ++) {
            testConcurrentAddRemoveOutboundEvents();
        }
    }

    @Test
    @Timeout(value = 30000, unit = TimeUnit.MILLISECONDS)
    public void testConcurrentAddRemoveInboundEvents() throws Throwable {
        testEvents(true, true);
    }

    @Test
    @Timeout(value = 30000, unit = TimeUnit.MILLISECONDS)
    public void testConcurrentAddRemoveOutboundEvents() throws Throwable {
        testEvents(false, true);
    }

    @Test
    @Timeout(value = 30000, unit = TimeUnit.MILLISECONDS)
    public void testInboundEventsInOrder() throws Throwable {
        testEvents(true, false);
    }

    @Test
    @Timeout(value = 30000, unit = TimeUnit.MILLISECONDS)
    public void testOutboundEventsInOrder() throws Throwable {
        testEvents(false, false);
    }

    /**
     * Fires random events through a pipeline of handlers that run on different executors. If {@code moveHandlers} is
     * {@code true} the handlers are moved to other executors concurrently. Events that are in flight on the executor
     * of a moved handler can then be overtaken by later events, so only verify that no event is lost or duplicated.
     * Otherwise verify that the events are received in the order they were fired.
     */
    private static void testEvents(final boolean inbound, boolean moveHandlers) throws Throwable {
        EventLoopGroup l = new DefaultEventLoopGroup(4, new DefaultThreadFactory("l"));
        EventExecutorGroup e1 = new DefaultEventExecutorGroup(4, new DefaultThreadFactory("e1"));
        EventExecutorGroup e2 = new DefaultEventExecutorGroup(4, new DefaultThreadFactory("e2"));
        EventExecutorGroup e3 = new DefaultEventExecutorGroup(4, new DefaultThreadFactory("e3"));
        EventExecutorGroup e4 = new DefaultEventExecutorGroup(4, new DefaultThreadFactory("e4"));
        EventExecutorGroup e5 = new DefaultEventExecutorGroup(4, new DefaultThreadFactory("e5"));

        final EventExecutorGroup[] groups = {e1, e2, e3, e4, e5};
        try {
            final LinkedList<EventType> expectedEvents = events(inbound, 8192);
            expectedEvents.addFirst(EventType.ACTIVE);
            expectedEvents.addFirst(EventType.REGISTERED);
            expectedEvents.addLast(EventType.INACTIVE);
            expectedEvents.addLast(EventType.UNREGISTERED);

            Queue<EventType> events = new ConcurrentLinkedQueue<EventType>();
            final EventForwarder h1 = new EventForwarder();
            final EventForwarder h2 = new EventForwarder();
            final EventForwarder h3 = new EventForwarder();
            final EventForwarder h4 = new EventForwarder();
            final EventForwarder h5 = new EventForwarder();
            final EventRecorder h6 = new EventRecorder(events, inbound);

            final Channel ch = new LocalChannel();
            if (inbound) {
                // Inbound events travel from the head to the tail, so they pass the forwarders before the recorder.
                ch.pipeline().addLast(e1, h1)
                        .addLast(e1, h2)
                        .addLast(e1, h3)
                        .addLast(e1, h4)
                        .addLast(e1, h5)
                        .addLast(e1, "recorder", h6);
            } else {
                ch.config().setAutoRead(false);
                // Outbound events travel from the tail to the head, so they pass the forwarders before the recorder.
                ch.pipeline().addLast(e1, "recorder", h6)
                        .addLast(e1, h1)
                        .addLast(e1, h2)
                        .addLast(e1, h3)
                        .addLast(e1, h4)
                        .addLast(e1, h5);
            }

            l.register(ch).sync().channel().connect(localAddr).sync();
            // The connect promise is completed before channelActive is fired, so wait until the recorder received
            // REGISTERED and ACTIVE. Otherwise outbound events, which do not pass the event loop of the channel
            // before reaching the forwarders, could be received before ACTIVE.
            awaitReceived(h6, 2, expectedEvents, events);

            // Keep moving the forwarders to other executors while the events travel through the pipeline. A
            // forwarder is always moved next to the recorder, so the events still pass all of them.
            final AtomicReference<Throwable> modifierError = new AtomicReference<Throwable>();
            Thread pipelineModifier = new Thread(new Runnable() {
                @Override
                public void run() {
                    Random random = new Random();
                    try {
                        while (!Thread.currentThread().isInterrupted()) {
                            if (ch.isRegistered()) {
                                EventExecutorGroup executorGroup = groups[random.nextInt(groups.length)];
                                String name = UUID.randomUUID().toString();
                                if (inbound) {
                                    ChannelHandler handler = ch.pipeline().removeFirst();
                                    ch.pipeline().addBefore(executorGroup, "recorder", name, handler);
                                } else {
                                    ChannelHandler handler = ch.pipeline().removeLast();
                                    ch.pipeline().addAfter(executorGroup, "recorder", name, handler);
                                }
                            }
                            Thread.yield();
                        }
                    } catch (Throwable t) {
                        modifierError.set(t);
                    }
                }
            });
            pipelineModifier.setDaemon(true);
            if (moveHandlers) {
                pipelineModifier.start();
            }
            try {
                fireEvents(ch, expectedEvents.subList(2, expectedEvents.size() - 2));
            } finally {
                // Stop moving handlers once all events were fired, while some of them are still travelling through
                // the pipeline. Moving handlers queues tasks on the executors, so the modifier must not keep going
                // while we wait for the close to complete.
                pipelineModifier.interrupt();
                if (moveHandlers) {
                    pipelineModifier.join();
                }
            }
            Throwable error = modifierError.get();
            if (error != null) {
                throw error;
            }

            // Wait until all fired events were received before closing the channel. Events that are still in
            // flight when the channel is unregistered might be dropped, as the pipeline is destroyed then.
            awaitReceived(h6, expectedEvents.size() - 4, expectedEvents, events);
            ch.close().sync();
            awaitReceived(h6, 2, expectedEvents, events);

            if (moveHandlers) {
                assertEquals(countByType(expectedEvents), countByType(events));
            } else {
                assertEquals(expectedEvents, new ArrayList<EventType>(events));
            }
        } finally {
            l.shutdownGracefully(0, 0, TimeUnit.SECONDS);
            e1.shutdownGracefully(0, 0, TimeUnit.SECONDS);
            e2.shutdownGracefully(0, 0, TimeUnit.SECONDS);
            e3.shutdownGracefully(0, 0, TimeUnit.SECONDS);
            e4.shutdownGracefully(0, 0, TimeUnit.SECONDS);
            e5.shutdownGracefully(0, 0, TimeUnit.SECONDS);

            l.terminationFuture().sync();
            e1.terminationFuture().sync();
            e2.terminationFuture().sync();
            e3.terminationFuture().sync();
            e4.terminationFuture().sync();
            e5.terminationFuture().sync();
        }
    }

    private static void awaitReceived(EventRecorder recorder, int count, List<EventType> expectedEvents,
                                      Queue<EventType> events) throws InterruptedException {
        if (!recorder.received.tryAcquire(count, 10, TimeUnit.SECONDS)) {
            fail("Missing events, expected: " + countByType(expectedEvents) +
                    ", received: " + countByType(events));
        }
    }

    private static Map<EventType, Integer> countByType(Collection<EventType> events) {
        Map<EventType, Integer> counts = new EnumMap<EventType, Integer>(EventType.class);
        for (EventType event : events) {
            Integer count = counts.get(event);
            counts.put(event, count == null ? 1 : count + 1);
        }
        return counts;
    }

    private static void fireEvents(Channel ch, List<EventType> events) {
        Throwable cause = new Throwable();
        for (EventType event: events) {
            switch (event) {
                case EXCEPTION_CAUGHT:
                    ch.pipeline().fireExceptionCaught(cause);
                    break;
                case MESSAGE_RECEIVED:
                    ch.pipeline().fireChannelRead("");
                    break;
                case MESSAGE_RECEIVED_LAST:
                    ch.pipeline().fireChannelReadComplete();
                    break;
                case USER_EVENT:
                    ch.pipeline().fireUserEventTriggered("");
                    break;
                case WRITE:
                    ch.pipeline().write("");
                    break;
                case READ:
                    ch.pipeline().read();
                    break;
            }
        }
    }

    private static LinkedList<EventType> events(boolean inbound, int size) {
        EventType[] events;
        if (inbound) {
            events = new EventType[] {
                    EventType.USER_EVENT, EventType.MESSAGE_RECEIVED, EventType.MESSAGE_RECEIVED_LAST,
                    EventType.EXCEPTION_CAUGHT};
        } else {
            // Only outbound events, as there is no ordering guarantee between inbound and outbound events.
            events = new EventType[] { EventType.READ, EventType.WRITE };
        }

        Random random = new Random();
        LinkedList<EventType> expectedEvents = new LinkedList<EventType>();
        for (int i = 0; i < size; i++) {
            expectedEvents.add(events[random.nextInt(events.length)]);
        }
        return expectedEvents;
    }

    @ChannelHandler.Sharable
    private static final class EventForwarder extends ChannelDuplexHandler { }

    private static final class EventRecorder extends ChannelDuplexHandler {
        private final Queue<EventType> events;
        private final boolean inbound;
        final Semaphore received = new Semaphore(0);

        EventRecorder(Queue<EventType> events, boolean inbound) {
            this.events = events;
            this.inbound = inbound;
        }

        private void record(EventType event) {
            events.add(event);
            received.release();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
            record(EventType.EXCEPTION_CAUGHT);
        }

        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
            if (inbound) {
                record(EventType.USER_EVENT);
            }
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
            if (inbound) {
                record(EventType.MESSAGE_RECEIVED_LAST);
            }
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) throws Exception {
            record(EventType.INACTIVE);
        }

        @Override
        public void channelActive(ChannelHandlerContext ctx) throws Exception {
            record(EventType.ACTIVE);
        }

        @Override
        public void channelUnregistered(ChannelHandlerContext ctx) throws Exception {
            record(EventType.UNREGISTERED);
        }

        @Override
        public void channelRegistered(ChannelHandlerContext ctx) throws Exception {
            record(EventType.REGISTERED);
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (inbound) {
                record(EventType.MESSAGE_RECEIVED);
            }
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (!inbound) {
                record(EventType.WRITE);
            }
            promise.setSuccess();
        }

        @Override
        public void read(ChannelHandlerContext ctx) {
            if (!inbound) {
                record(EventType.READ);
            }
        }
    }
}
