/*
 * Copyright 2013 The Netty Project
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
package io.netty.handler.codec;

import io.netty.buffer.AbstractByteBufAllocator;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.buffer.UnpooledHeapByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.socket.ChannelInputShutdownEvent;
import io.netty.util.CharsetUtil;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static io.netty.buffer.Unpooled.wrappedBuffer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ByteToMessageDecoderTest {

    @Test
    public void testRemoveItself() {
        EmbeddedChannel channel = new EmbeddedChannel(new ByteToMessageDecoder() {
            private boolean removed;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                assertFalse(removed);
                in.readByte();
                ctx.pipeline().remove(this);
                removed = true;
            }
        });

        ByteBuf buf = Unpooled.wrappedBuffer(new byte[] {'a', 'b', 'c'});
        channel.writeInbound(buf.copy());
        ByteBuf b = channel.readInbound();
        assertEquals(b, buf.skipBytes(1));
        b.release();
        buf.release();
    }

    @Test
    public void testRemoveItselfWriteBuffer() {
        final ByteBuf buf = Unpooled.buffer().writeBytes(new byte[] {'a', 'b', 'c'});
        EmbeddedChannel channel = new EmbeddedChannel(new ByteToMessageDecoder() {
            private boolean removed;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                assertFalse(removed);
                in.readByte();
                ctx.pipeline().remove(this);

                // This should not let it keep call decode
                buf.writeByte('d');
                removed = true;
            }
        });

        channel.writeInbound(buf.copy());
        ByteBuf expected = Unpooled.wrappedBuffer(new byte[] {'b', 'c'});
        ByteBuf b = channel.readInbound();
        assertEquals(expected, b);
        expected.release();
        buf.release();
        b.release();
    }

    /**
     * Verifies that internal buffer of the ByteToMessageDecoder is released once decoder is removed from pipeline. In
     * this case input is read fully.
     */
    @Test
    public void testInternalBufferClearReadAll() {
        final ByteBuf buf = Unpooled.buffer().writeBytes(new byte[] {'a'});
        EmbeddedChannel channel = newInternalBufferTestChannel();
        assertFalse(channel.writeInbound(buf));
        assertFalse(channel.finish());
    }

    /**
     * Verifies that internal buffer of the ByteToMessageDecoder is released once decoder is removed from pipeline. In
     * this case input was not fully read.
     */
    @Test
    public void testInternalBufferClearReadPartly() {
        final ByteBuf buf = Unpooled.buffer().writeBytes(new byte[] {'a', 'b'});
        EmbeddedChannel channel = newInternalBufferTestChannel();
        assertTrue(channel.writeInbound(buf));
        assertTrue(channel.finish());
        ByteBuf expected = Unpooled.wrappedBuffer(new byte[] {'b'});
        ByteBuf b = channel.readInbound();
        assertEquals(expected, b);
        assertNull(channel.readInbound());
        expected.release();
        b.release();
    }

    private EmbeddedChannel newInternalBufferTestChannel() {
        return new EmbeddedChannel(new ByteToMessageDecoder() {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                ByteBuf byteBuf = internalBuffer();
                assertEquals(1, byteBuf.refCnt());
                in.readByte();
                // Removal from pipeline should clear internal buffer
                ctx.pipeline().remove(this);
            }

            @Override
            protected void handlerRemoved0(ChannelHandlerContext ctx) throws Exception {
                assertCumulationReleased(internalBuffer());
            }
        });
    }

    @Test
    public void handlerRemovedWillNotReleaseBufferIfDecodeInProgress() {
        EmbeddedChannel channel = new EmbeddedChannel(new ByteToMessageDecoder() {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                ctx.pipeline().remove(this);
                assertTrue(in.refCnt() != 0);
            }

            @Override
            protected void handlerRemoved0(ChannelHandlerContext ctx) throws Exception {
                assertCumulationReleased(internalBuffer());
            }
        });
        byte[] bytes = new byte[1024];
        ThreadLocalRandom.current().nextBytes(bytes);

        assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(bytes)));
        assertTrue(channel.finishAndReleaseAll());
    }

    private static void assertCumulationReleased(ByteBuf byteBuf) {
        assertTrue(byteBuf == null || byteBuf == Unpooled.EMPTY_BUFFER || byteBuf.refCnt() == 0,
                "unexpected value: " + byteBuf);
    }

    @Test
    public void testFireChannelReadCompleteOnInactive() throws InterruptedException {
        final BlockingQueue<Integer> queue = new LinkedBlockingDeque<Integer>();
        final ByteBuf buf = Unpooled.buffer().writeBytes(new byte[] {'a', 'b'});
        EmbeddedChannel channel = new EmbeddedChannel(new ByteToMessageDecoder() {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                int readable = in.readableBytes();
                assertTrue(readable > 0);
                in.skipBytes(readable);
            }

            @Override
            protected void decodeLast(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                assertFalse(in.isReadable());
                out.add("data");
            }
        }, new ChannelInboundHandlerAdapter() {
            @Override
            public void channelInactive(ChannelHandlerContext ctx) throws Exception {
                queue.add(3);
            }

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                queue.add(1);
            }

            @Override
            public void channelReadComplete(ChannelHandlerContext ctx) throws Exception {
                if (!ctx.channel().isActive()) {
                    queue.add(2);
                }
            }
        });
        assertFalse(channel.writeInbound(buf));
        channel.finish();
        assertEquals(1, (int) queue.take());
        assertEquals(2, (int) queue.take());
        assertEquals(3, (int) queue.take());
        assertTrue(queue.isEmpty());
    }

    // See https://github.com/netty/netty/issues/4635
    @Test
    public void testRemoveWhileInCallDecode() {
        final Object upgradeMessage = new Object();
        final ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                assertEquals('a', in.readByte());
                out.add(upgradeMessage);
            }
        };

        EmbeddedChannel channel = new EmbeddedChannel(decoder, new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                if (msg == upgradeMessage) {
                    ctx.pipeline().remove(decoder);
                    return;
                }
                ctx.fireChannelRead(msg);
            }
        });

        ByteBuf buf = Unpooled.wrappedBuffer(new byte[] { 'a', 'b', 'c' });
        assertTrue(channel.writeInbound(buf.copy()));
        ByteBuf b = channel.readInbound();
        assertEquals(b, buf.skipBytes(1));
        assertFalse(channel.finish());
        buf.release();
        b.release();
    }

    @Test
    public void testDecodeLastEmptyBuffer() {
        EmbeddedChannel channel = new EmbeddedChannel(new ByteToMessageDecoder() {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                int readable = in.readableBytes();
                assertTrue(readable > 0);
                out.add(in.readBytes(readable));
            }
        });
        byte[] bytes = new byte[1024];
        ThreadLocalRandom.current().nextBytes(bytes);

        assertTrue(channel.writeInbound(Unpooled.copiedBuffer(bytes)));
        assertBuffer(Unpooled.wrappedBuffer(bytes), (ByteBuf) channel.readInbound());
        assertNull(channel.readInbound());
        assertFalse(channel.finish());
        assertNull(channel.readInbound());
    }

    @Test
    public void testDecodeLastNonEmptyBuffer() {
        EmbeddedChannel channel = new EmbeddedChannel(new ByteToMessageDecoder() {
            private boolean decodeLast;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                int readable = in.readableBytes();
                assertTrue(readable > 0);
                if (!decodeLast && readable == 1) {
                    return;
                }
                out.add(in.readBytes(decodeLast ? readable : readable - 1));
            }

            @Override
            protected void decodeLast(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                assertFalse(decodeLast);
                decodeLast = true;
                super.decodeLast(ctx, in, out);
            }
        });
        byte[] bytes = new byte[1024];
        ThreadLocalRandom.current().nextBytes(bytes);

        assertTrue(channel.writeInbound(Unpooled.copiedBuffer(bytes)));
        assertBuffer(Unpooled.wrappedBuffer(bytes, 0, bytes.length - 1), (ByteBuf) channel.readInbound());
        assertNull(channel.readInbound());
        assertTrue(channel.finish());
        assertBuffer(Unpooled.wrappedBuffer(bytes, bytes.length - 1, 1), (ByteBuf) channel.readInbound());
        assertNull(channel.readInbound());
    }

    private static void assertBuffer(ByteBuf expected, ByteBuf buffer) {
        try {
            assertEquals(expected, buffer);
        } finally {
            buffer.release();
            expected.release();
        }
    }

    @Test
    public void testReadOnlyBuffer() {
        EmbeddedChannel channel = new EmbeddedChannel(new ByteToMessageDecoder() {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
            }
        });
        assertFalse(channel.writeInbound(Unpooled.buffer(8).writeByte(1).asReadOnly()));
        assertFalse(channel.writeInbound(Unpooled.wrappedBuffer(new byte[] { (byte) 2 })));
        assertFalse(channel.finish());
    }

    static class WriteFailingByteBuf extends UnpooledHeapByteBuf {
        private final Error error = new Error();
        private int untilFailure;

        WriteFailingByteBuf(int untilFailure, int capacity) {
            super(UnpooledByteBufAllocator.DEFAULT, capacity, capacity);
            this.untilFailure = untilFailure;
        }

        @Override
        public ByteBuf setBytes(int index, ByteBuf src, int srcIndex, int length) {
            if (--untilFailure <= 0) {
                throw error;
            }
            return super.setBytes(index, src, srcIndex, length);
        }

        Error writeError() {
            return error;
        }
    }

    @Test
    public void releaseWhenMergeCumulateThrows() {
        WriteFailingByteBuf oldCumulation = new WriteFailingByteBuf(1, 64);
        oldCumulation.writeZero(1);
        ByteBuf in = Unpooled.buffer().writeZero(12);

        Throwable thrown = null;
        try {
            ByteToMessageDecoder.MERGE_CUMULATOR.cumulate(UnpooledByteBufAllocator.DEFAULT, oldCumulation, in);
        } catch (Throwable t) {
            thrown = t;
        }

        assertSame(oldCumulation.writeError(), thrown);
        assertEquals(0, in.refCnt());
        assertEquals(1, oldCumulation.refCnt());
        oldCumulation.release();
    }

    @Test
    public void releaseWhenMergeCumulateThrowsInExpand() {
        releaseWhenMergeCumulateThrowsInExpand(1, true);
        releaseWhenMergeCumulateThrowsInExpand(2, true);
        releaseWhenMergeCumulateThrowsInExpand(3, false); // sentinel test case
    }

    private void releaseWhenMergeCumulateThrowsInExpand(int untilFailure, boolean shouldFail) {
        ByteBuf oldCumulation = UnpooledByteBufAllocator.DEFAULT.heapBuffer(8, 8).writeZero(1);
        final WriteFailingByteBuf newCumulation = new WriteFailingByteBuf(untilFailure, 16);

        ByteBufAllocator allocator = new AbstractByteBufAllocator(false) {
            @Override
            public boolean isDirectBufferPooled() {
                return false;
            }

            @Override
            protected ByteBuf newHeapBuffer(int initialCapacity, int maxCapacity) {
                return newCumulation;
            }

            @Override
            protected ByteBuf newDirectBuffer(int initialCapacity, int maxCapacity) {
                throw new UnsupportedOperationException();
            }
        };

        ByteBuf in = Unpooled.buffer().writeZero(12);
        Throwable thrown = null;
        try {
            ByteToMessageDecoder.MERGE_CUMULATOR.cumulate(allocator, oldCumulation, in);
        } catch (Throwable t) {
            thrown = t;
        }

        assertEquals(0, in.refCnt());

        if (shouldFail) {
            assertSame(newCumulation.writeError(), thrown);
            assertEquals(1, oldCumulation.refCnt());
            oldCumulation.release();
            assertEquals(0, newCumulation.refCnt());
        } else {
            assertNull(thrown);
            assertEquals(0, oldCumulation.refCnt());
            assertEquals(1, newCumulation.refCnt());
            newCumulation.release();
        }
    }

    @Test
    public void releaseWhenCompositeCumulateThrows() {
        final Error error = new Error();

        ByteBuf cumulation = new CompositeByteBuf(UnpooledByteBufAllocator.DEFAULT, false, 64) {
            @Override
            public CompositeByteBuf addComponent(boolean increaseWriterIndex, ByteBuf buffer) {
                throw error;
            }
            @Override
            public CompositeByteBuf addFlattenedComponents(boolean increaseWriterIndex, ByteBuf buffer) {
                throw error;
            }
        }.writeZero(1);
        ByteBuf in = Unpooled.buffer().writeZero(12);
        Error expected = assertThrows(Error.class, () ->
                ByteToMessageDecoder.COMPOSITE_CUMULATOR.cumulate(UnpooledByteBufAllocator.DEFAULT, cumulation, in));
        assertSame(error, expected);
        assertEquals(0, in.refCnt());
        cumulation.release();
    }

    private static final class ReadInterceptingHandler extends ChannelOutboundHandlerAdapter {
        private int readsTriggered;

        @Override
        public void read(ChannelHandlerContext ctx) throws Exception {
            readsTriggered++;
            super.read(ctx);
        }
    }

    @Test
    public void testDoesNotOverRead() {
        ReadInterceptingHandler interceptor = new ReadInterceptingHandler();

        EmbeddedChannel channel = new EmbeddedChannel();
        channel.config().setAutoRead(false);
        channel.pipeline().addLast(interceptor, new FixedLengthFrameDecoder(3));
        assertEquals(0, interceptor.readsTriggered);

        // 0 complete frames, 1 partial frame: SHOULD trigger a read
        channel.writeInbound(wrappedBuffer(new byte[] { 0, 1 }));
        assertEquals(1, interceptor.readsTriggered);

        // 2 complete frames, 0 partial frames: should NOT trigger a read
        channel.writeInbound(wrappedBuffer(new byte[] { 2 }), wrappedBuffer(new byte[] { 3, 4, 5 }));
        assertEquals(1, interceptor.readsTriggered);

        // 1 complete frame, 1 partial frame: should NOT trigger a read
        channel.writeInbound(wrappedBuffer(new byte[] { 6, 7, 8 }), wrappedBuffer(new byte[] { 9 }));
        assertEquals(1, interceptor.readsTriggered);

        // 1 complete frame, 1 partial frame: should NOT trigger a read
        channel.writeInbound(wrappedBuffer(new byte[] { 10, 11 }), wrappedBuffer(new byte[] { 12 }));
        assertEquals(1, interceptor.readsTriggered);

        // 0 complete frames, 1 partial frame: SHOULD trigger a read
        channel.writeInbound(wrappedBuffer(new byte[] { 13 }));
        assertEquals(2, interceptor.readsTriggered);

        // 1 complete frame, 0 partial frames: should NOT trigger a read
        channel.writeInbound(wrappedBuffer(new byte[] { 14 }));
        assertEquals(2, interceptor.readsTriggered);

        for (int i = 0; i < 5; i++) {
            ByteBuf read = channel.readInbound();
            assertEquals(i * 3 + 0, read.getByte(0));
            assertEquals(i * 3 + 1, read.getByte(1));
            assertEquals(i * 3 + 2, read.getByte(2));
            read.release();
        }
        assertFalse(channel.finish());
    }

    @Test
    public void testDoesNotOverReadOnChannelReadComplete() {
        ReadInterceptingHandler interceptor = new ReadInterceptingHandler();
        EmbeddedChannel channel = new EmbeddedChannel(interceptor, new ByteToMessageDecoder() {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
                // NOOP
            }
        });
        channel.config().setAutoRead(false);
        assertEquals(1, interceptor.readsTriggered);
        channel.pipeline().fireChannelReadComplete();
        assertEquals(1, interceptor.readsTriggered);
        channel.pipeline().fireChannelRead(Unpooled.buffer().writeZero(8));
        assertEquals(1, interceptor.readsTriggered);
        // This should trigger a read() as we did not forward any message.
        channel.pipeline().fireChannelReadComplete();
        assertEquals(2, interceptor.readsTriggered);
        // Explicit calling fireChannelReadComplete() again without calling fireChannelRead(...) before should
        // not trigger another read()
        channel.pipeline().fireChannelReadComplete();
        assertEquals(2, interceptor.readsTriggered);
        channel.pipeline().fireChannelRead(Unpooled.buffer().writeZero(8));
        assertEquals(2, interceptor.readsTriggered);

        // This should trigger a read() as we did not forward any message.
        channel.pipeline().fireChannelReadComplete();
        assertEquals(3, interceptor.readsTriggered);
        channel.finishAndReleaseAll();
    }

    @Test
    public void testDisorder() {
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            int count;

            //read 4 byte then remove this decoder
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
                out.add(in.readByte());
                if (++count >= 4) {
                    ctx.pipeline().remove(this);
                }
            }
        };
        EmbeddedChannel channel = new EmbeddedChannel(decoder);
        assertTrue(channel.writeInbound(Unpooled.wrappedBuffer(new byte[]{1, 2, 3, 4, 5})));
        assertEquals((byte) 1, (Byte) channel.readInbound());
        assertEquals((byte) 2, (Byte) channel.readInbound());
        assertEquals((byte) 3, (Byte) channel.readInbound());
        assertEquals((byte) 4, (Byte) channel.readInbound());
        ByteBuf buffer5 = channel.readInbound();
        assertEquals((byte) 5, buffer5.readByte());
        assertFalse(buffer5.isReadable());
        assertTrue(buffer5.release());
        assertFalse(channel.finish());
    }

    @Test
    public void testDecodeLast() {
        final AtomicBoolean removeHandler = new AtomicBoolean();
        EmbeddedChannel channel = new EmbeddedChannel(new ByteToMessageDecoder() {

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
                if (removeHandler.get()) {
                    ctx.pipeline().remove(this);
                }
            }
        });
        byte[] bytes = new byte[1024];
        ThreadLocalRandom.current().nextBytes(bytes);

        assertFalse(channel.writeInbound(Unpooled.copiedBuffer(bytes)));
        assertNull(channel.readInbound());
        removeHandler.set(true);
        // This should trigger channelInputClosed(...)
        channel.pipeline().fireUserEventTriggered(ChannelInputShutdownEvent.INSTANCE);

        assertTrue(channel.finish());
        assertBuffer(Unpooled.wrappedBuffer(bytes), (ByteBuf) channel.readInbound());
        assertNull(channel.readInbound());
    }

    @Test
    void testUnexpectRead() {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.config().setAutoRead(false);
        ReadInterceptingHandler interceptor = new ReadInterceptingHandler();
        channel.pipeline().addLast(
                interceptor,
                new SimpleChannelInboundHandler<ByteBuf>() {
                    @Override
                    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) throws Exception {
                        ctx.pipeline().replace(this, "fix", new FixedLengthFrameDecoder(3));
                    }
                }
        );

        assertFalse(channel.writeInbound(Unpooled.wrappedBuffer(new byte[]{1})));
        assertEquals(0, interceptor.readsTriggered);
        assertNotNull(channel.pipeline().get(FixedLengthFrameDecoder.class));
        assertFalse(channel.finish());
    }

    @Test
    public void testReuseInputBufferJustLargeEnoughToContainMessage_MergeCumulator() {
        testReusedBuffer(Unpooled.buffer(16), false, ByteToMessageDecoder.MERGE_CUMULATOR);
    }

    @Test
    public void testReuseInputBufferJustLargeEnoughToContainMessagePartiallyReceived2x_MergeCumulator() {
        testReusedBuffer(Unpooled.buffer(16), true, ByteToMessageDecoder.MERGE_CUMULATOR);
    }

    @Test
    public void testReuseInputBufferSufficientlyLargeToContainDuplicateMessage_MergeCumulator() {
        testReusedBuffer(Unpooled.buffer(1024), false, ByteToMessageDecoder.MERGE_CUMULATOR);
    }

    @Test
    public void testReuseInputBufferSufficientlyLargeToContainDuplicateMessagePartiallyReceived2x_MergeCumulator() {
        testReusedBuffer(Unpooled.buffer(1024), true, ByteToMessageDecoder.MERGE_CUMULATOR);
    }

    @Test
    public void testReuseInputBufferJustLargeEnoughToContainMessage_CompositeCumulator() {
        testReusedBuffer(Unpooled.buffer(16), false, ByteToMessageDecoder.COMPOSITE_CUMULATOR);
    }

    @Test
    public void testReuseInputBufferJustLargeEnoughToContainMessagePartiallyReceived2x_CompositeCumulator() {
        testReusedBuffer(Unpooled.buffer(16), true, ByteToMessageDecoder.COMPOSITE_CUMULATOR);
    }

    @Test
    public void testReuseInputBufferSufficientlyLargeToContainDuplicateMessage_CompositeCumulator() {
        testReusedBuffer(Unpooled.buffer(1024), false, ByteToMessageDecoder.COMPOSITE_CUMULATOR);
    }

    @Test
    public void testReuseInputBufferSufficientlyLargeToContainDuplicateMessagePartiallyReceived2x_CompositeCumulator() {
        testReusedBuffer(Unpooled.buffer(1024), true, ByteToMessageDecoder.COMPOSITE_CUMULATOR);
    }

    static void testReusedBuffer(ByteBuf buffer, boolean secondPartial, ByteToMessageDecoder.Cumulator cumulator) {
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
                while (in.readableBytes() >= 4) {
                    int index = in.readerIndex();
                    int len = in.readInt();
                    assert len < (1 << 30) : "In-plausibly long message: " + len;
                    if (in.readableBytes() >= len) {
                        byte[] bytes = new byte[len];
                        in.readBytes(bytes);
                        String message = new String(bytes, CharsetUtil.UTF_8);
                        out.add(message);
                    } else {
                        in.readerIndex(index);
                        return;
                    }
                }
            }
        };
        decoder.setCumulator(cumulator);
        EmbeddedChannel channel = new EmbeddedChannel(decoder);

        buffer.retain(); // buffer is allocated from the pool, the pool would call retain()
        buffer.writeInt(11); // total length of message
        buffer.writeByte('h').writeByte('e').writeByte('l').writeByte('l');
        if (secondPartial) {
            assertFalse(channel.writeInbound(buffer)); // try reading incomplete message
            assertTrue(channel.inboundMessages().isEmpty());
            assertEquals(0, buffer.readerIndex(), "Incomplete message should still be readable in buffer");
            buffer.retain(); // buffer is allocated from the pool - reusing same buffer, the pool would call retain()
        }
        buffer.writeByte('o').writeByte(' ');
        assertFalse(channel.writeInbound(buffer)); // try reading incomplete message
        assertTrue(channel.inboundMessages().isEmpty());
        assertEquals(0, buffer.readerIndex(), "Incomplete message should still be readable in buffer");

        buffer.retain(); // buffer is allocated from the pool - reusing same buffer, the pool would call retain()
        buffer.writeByte('w').writeByte('o').writeByte('r').writeByte('l').writeByte('d');
        assertTrue(channel.writeInbound(buffer));
        assertFalse(channel.inboundMessages().isEmpty(), "Message should be received");
        assertEquals("hello world", channel.inboundMessages().poll(), "Message should be received correctly");
        assertTrue(channel.inboundMessages().isEmpty(), "Only a single message should be received");
        assertFalse(buffer.isReadable(), "Buffer should not have remaining data after reading complete message");

        buffer.release(); // we are done with the buffer - release it from the pool
        assertEquals(0, buffer.refCnt(), "Buffer should be released");
        assertFalse(channel.finish());
    }

    @Test
    void reentrantReadSafety() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            int reentrancy;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                reentrancy++;
                if (reentrancy == 1) {
                    ByteBuf buf2 = channel.alloc().buffer();
                    buf2.writeLong(42); // Adding 8 bytes.
                    assertFalse(channel.writeInbound(buf2)); // Reentrant call back into ByteToMessageDecoder
                    ctx.read();
                }
                int bytes = in.readableBytes();
                out.add(bytes);
                in.skipBytes(bytes);
            }
        };
        channel.pipeline().addLast(decoder);
        ByteBuf buf1 = channel.alloc().buffer();
        buf1.writeInt(42); // Adding 4 bytes.
        assertTrue(channel.writeInbound(buf1));
        Integer first = channel.readInbound();
        Integer second = channel.readInbound();
        assertEquals(4, first);
        assertEquals(8, second);
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantReadThenRemoveSafety() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            boolean removed;
            int reentrancy;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                assertFalse(removed);
                reentrancy++;
                if (reentrancy == 1) {
                    ByteBuf buf2 = channel.alloc().buffer();
                    buf2.writeLong(42); // Adding 8 bytes.
                    assertFalse(channel.writeInbound(buf2)); // Reentrant call back into ByteToMessageDecoder
                    ByteBuf buf3 = channel.alloc().buffer();
                    buf3.writeShort(42); // Adding 2 bytes.
                    assertFalse(channel.writeInbound(buf3)); // Reentrant call back into ByteToMessageDecoder
                    ctx.read();
                } else if (reentrancy == 2) {
                    ctx.pipeline().remove(this);
                }
                int bytes = in.readableBytes();
                out.add(bytes);
                in.skipBytes(bytes);
            }

            @Override
            protected void handlerRemoved0(ChannelHandlerContext ctx) throws Exception {
                removed = true;
            }
        };
        channel.pipeline().addLast(decoder);
        ByteBuf buf1 = channel.alloc().buffer();
        buf1.writeInt(42); // Adding 4 bytes.
        assertTrue(channel.writeInbound(buf1));
        Integer first = channel.readInbound();
        Integer second = channel.readInbound();
        assertEquals(4, first);
        assertEquals(8, second);
        // The decoder was removed while decoding the second message, so the message that is still queued is
        // forwarded as it is.
        ByteBuf third = channel.readInbound();
        try {
            assertEquals(2, third.readableBytes());
        } finally {
            third.release();
        }
        assertNull(channel.readInbound());
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantEmptyReadDoesNotStallDecoder() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            int reentrancy;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                if (++reentrancy == 1) {
                    // Reentrant call back into ByteToMessageDecoder, which is queued and so decode(...) is never
                    // called for it as there is nothing to decode.
                    assertFalse(channel.writeInbound(Unpooled.EMPTY_BUFFER));
                }
                int bytes = in.readableBytes();
                out.add(bytes);
                in.skipBytes(bytes);
            }
        };
        channel.pipeline().addLast(decoder);
        assertTrue(channel.writeInbound(Unpooled.buffer().writeInt(42)));
        assertEquals(4, (Integer) channel.readInbound());

        // The decoder must not have stalled because of the empty message.
        assertTrue(channel.writeInbound(Unpooled.buffer().writeLong(42)));
        assertEquals(8, (Integer) channel.readInbound());
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantNonByteBufReadDoesNotStallDecoder() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            int reentrancy;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                if (++reentrancy == 1) {
                    // Reentrant call back into ByteToMessageDecoder, which is queued and then passed on as it is not
                    // a ByteBuf, so decode(...) is never called for it.
                    assertFalse(channel.writeInbound("not a ByteBuf"));
                }
                int bytes = in.readableBytes();
                out.add(bytes);
                in.skipBytes(bytes);
            }
        };
        channel.pipeline().addLast(decoder);
        assertTrue(channel.writeInbound(Unpooled.buffer().writeInt(42)));
        assertEquals(4, (Integer) channel.readInbound());
        assertEquals("not a ByteBuf", channel.readInbound());

        // The decoder must not have stalled because of the message.
        assertTrue(channel.writeInbound(Unpooled.buffer().writeLong(42)));
        assertEquals(8, (Integer) channel.readInbound());
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantReadThenDecodeExceptionHandlesQueuedMessagesInOrder() throws Exception {
        EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            int reentrancy;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                if (++reentrancy == 1) {
                    // Reentrant calls back into ByteToMessageDecoder, which are queued.
                    assertFalse(channel.writeInbound(Unpooled.buffer().writeLong(42)));
                    assertFalse(channel.writeInbound(Unpooled.buffer().writeShort(42)));
                    in.skipBytes(in.readableBytes());
                    throw new IllegalStateException("expected");
                }
                int bytes = in.readableBytes();
                out.add(bytes);
                in.skipBytes(bytes);
            }
        };
        channel.pipeline().addLast(decoder);
        assertThrows(DecoderException.class, () -> channel.writeInbound(Unpooled.buffer().writeInt(42)));

        // The messages that were queued while decoding failed must be handled, in the order they were received.
        assertEquals(8, (Integer) channel.readInbound());
        assertEquals(2, (Integer) channel.readInbound());
        assertNull(channel.readInbound());

        // The decoder must not have stalled.
        assertTrue(channel.writeInbound(Unpooled.buffer().writeInt(42)));
        assertEquals(4, (Integer) channel.readInbound());
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantReadThenDecodeExceptionThenRemoveSafety() throws Exception {
        final AtomicBoolean removedCalled = new AtomicBoolean();
        EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            boolean removed;
            int reentrancy;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                assertFalse(removed);
                if (++reentrancy == 1) {
                    // Reentrant call back into ByteToMessageDecoder, which is queued.
                    assertFalse(channel.writeInbound(Unpooled.buffer().writeLong(42)));
                    ctx.pipeline().remove(this);
                    in.skipBytes(in.readableBytes());
                    throw new IllegalStateException("expected");
                }
                int bytes = in.readableBytes();
                out.add(bytes);
                in.skipBytes(bytes);
            }

            @Override
            protected void handlerRemoved0(ChannelHandlerContext ctx) {
                removed = true;
                removedCalled.set(true);
            }
        };
        channel.pipeline().addLast(decoder);
        assertThrows(DecoderException.class, () -> channel.writeInbound(Unpooled.buffer().writeInt(42)));

        // The decoder was removed, so the message that was queued must be forwarded as it is, and not decoded.
        ByteBuf queued = channel.readInbound();
        try {
            assertEquals(8, queued.readableBytes());
        } finally {
            queued.release();
        }
        assertNull(channel.readInbound());
        assertTrue(removedCalled.get());
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantReadThenRemoveThenDecodeQueuedCompletesRemoval() throws Exception {
        final AtomicBoolean removed = new AtomicBoolean();
        final EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            int reentrancy;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                if (++reentrancy == 1) {
                    // Reentrant call back into ByteToMessageDecoder, which is queued, followed by the removal of
                    // the handler, which is pending until decoding is done.
                    assertFalse(channel.writeInbound(Unpooled.buffer().writeInt(1).writeInt(2)));
                    ctx.pipeline().remove(this);
                }
                out.add(in.readInt());
            }

            @Override
            protected void handlerRemoved0(ChannelHandlerContext ctx) {
                removed.set(true);
            }
        };
        channel.pipeline().addLast(decoder);
        assertTrue(channel.writeInbound(Unpooled.buffer().writeInt(0)));

        assertEquals(0, (Integer) channel.readInbound());
        // The decoder was removed, so the queued message is not decoded but forwarded as it is, after the bytes that
        // were left in the cumulation, and handlerRemoved0(...) must be called.
        ByteBuf queued = channel.readInbound();
        assertNotNull(queued);
        try {
            assertEquals(8, queued.readableBytes());
            assertEquals(1, queued.readInt());
            assertEquals(2, queued.readInt());
        } finally {
            queued.release();
        }
        assertNull(channel.readInbound());
        assertTrue(removed.get());
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantReadThenRemoveForwardsQueuedMessagesAfterLeftover() throws Exception {
        final AtomicBoolean removed = new AtomicBoolean();
        final EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                if (in.readableBytes() < 4) {
                    return;
                }
                // Reentrant call back into ByteToMessageDecoder, which is queued, followed by the removal of the
                // handler, which is pending until decoding is done.
                assertFalse(channel.writeInbound("not a ByteBuf"));
                ctx.pipeline().remove(this);
                out.add(in.readInt());
            }

            @Override
            protected void handlerRemoved0(ChannelHandlerContext ctx) {
                removed.set(true);
            }
        };
        channel.pipeline().addLast(decoder);
        assertTrue(channel.writeInbound(Unpooled.buffer().writeInt(0).writeShort(7)));

        assertEquals(0, (Integer) channel.readInbound());
        // The bytes that are left in the cumulation were received before the queued message.
        ByteBuf leftover = channel.readInbound();
        assertNotNull(leftover);
        try {
            assertEquals(2, leftover.readableBytes());
            assertEquals(7, leftover.readShort());
        } finally {
            leftover.release();
        }
        assertEquals("not a ByteBuf", channel.readInbound());
        assertNull(channel.readInbound());
        assertTrue(removed.get());
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantNonByteBufReadThenRemoveCompletesRemoval() throws Exception {
        final AtomicBoolean removed = new AtomicBoolean();
        final EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                // Reentrant call back into ByteToMessageDecoder, which is queued and so decode(...) is never called
                // for it, followed by the removal of the handler, which is pending until decoding is done.
                assertFalse(channel.writeInbound("not a ByteBuf"));
                ctx.pipeline().remove(this);
                out.add(in.readInt());
            }

            @Override
            protected void handlerRemoved0(ChannelHandlerContext ctx) {
                removed.set(true);
            }
        };
        channel.pipeline().addLast(decoder);
        assertTrue(channel.writeInbound(Unpooled.buffer().writeInt(0)));

        assertEquals(0, (Integer) channel.readInbound());
        assertEquals("not a ByteBuf", channel.readInbound());
        assertNull(channel.readInbound());
        // The removal is completed even though decode(...) is not called again.
        assertTrue(removed.get());
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantReadThenRemovalFailureIsWrappedInDecoderException() throws Exception {
        final EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                assertFalse(channel.writeInbound("not a ByteBuf"));
                ctx.pipeline().remove(this);
                out.add(in.readInt());
            }

            @Override
            protected void handlerRemoved0(ChannelHandlerContext ctx) throws Exception {
                throw new IOException("expected");
            }
        };
        channel.pipeline().addLast(decoder);
        Throwable cause = assertThrows(DecoderException.class,
                () -> channel.writeInbound(Unpooled.buffer().writeInt(0)));
        assertThat(cause).hasCauseInstanceOf(IOException.class);
        assertEquals(0, (Integer) channel.readInbound());
        assertEquals("not a ByteBuf", channel.readInbound());
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantReadThenDecodeExceptionIsReportedBeforeQueuedMessages() throws Exception {
        final List<Object> events = new ArrayList<>();
        final EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            int reentrancy;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                int call = ++reentrancy;
                if (call == 1) {
                    // Reentrant call back into ByteToMessageDecoder, which is queued, and then decoding fails.
                    assertFalse(channel.writeInbound(Unpooled.buffer().writeLong(42)));
                    in.skipBytes(in.readableBytes());
                    throw new IllegalStateException("expected");
                }
                if (call == 2) {
                    // Received while the queued messages are handled after the failure, so it must be handled after
                    // the messages that are still queued.
                    assertFalse(channel.writeInbound(Unpooled.buffer().writeShort(42)));
                }
                int bytes = in.readableBytes();
                out.add(bytes);
                in.skipBytes(bytes);
            }
        };
        channel.pipeline().addLast(decoder, new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) {
                events.add(msg);
            }

            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                events.add(cause);
            }
        });
        channel.writeInbound(Unpooled.buffer().writeInt(42));

        // The failure is reported first, the way it is if nothing was queued, and then the messages that were queued
        // are handled in the order they were received.
        assertEquals(3, events.size(), events.toString());
        assertThat(events.get(0)).isInstanceOf(DecoderException.class);
        assertEquals(8, events.get(1));
        assertEquals(2, events.get(2));
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantReadsThenManyDecodeExceptionsDoNotRecurse() throws Exception {
        // More than a stack can hold if each failure would be handled by a nested call.
        final int messages = 10000;
        final AtomicInteger channelReads = new AtomicInteger();
        final AtomicInteger decodes = new AtomicInteger();
        final List<Throwable> exceptions = new ArrayList<>();
        final List<ByteBuf> buffers = new ArrayList<>();
        final EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            boolean first = true;

            @Override
            public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                // Must be called once for every message that is received, and not again when it is handled later.
                channelReads.incrementAndGet();
                super.channelRead(ctx, msg);
            }

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                decodes.incrementAndGet();
                if (first) {
                    first = false;
                    // Reentrant calls back into ByteToMessageDecoder, which are queued.
                    for (int i = 0; i < messages; i++) {
                        ByteBuf buffer = Unpooled.buffer().writeInt(i);
                        buffers.add(buffer.retain());
                        assertFalse(channel.writeInbound(buffer));
                    }
                }
                in.skipBytes(in.readableBytes());
                throw new IllegalStateException("expected");
            }
        };
        channel.pipeline().addLast(decoder, new ChannelInboundHandlerAdapter() {
            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                exceptions.add(cause);
            }
        });
        channel.writeInbound(Unpooled.buffer().writeInt(-1));

        // The first failure is reported when it happens, the others one after the other once the queued messages
        // are handled, which does not nest.
        assertEquals(messages + 1, channelReads.get());
        assertEquals(messages + 1, decodes.get());
        assertEquals(messages + 1, exceptions.size());
        for (Throwable exception : exceptions) {
            assertThat(exception).isInstanceOf(DecoderException.class).hasNoSuppressedExceptions();
        }
        for (ByteBuf buffer : buffers) {
            assertEquals(1, buffer.refCnt());
            buffer.release();
        }
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantReadThenDecodeExceptionThenCloseHandlesQueuedMessages() throws Exception {
        final EmbeddedChannel channel = new EmbeddedChannel();
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            int reentrancy;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                if (++reentrancy == 1) {
                    // Reentrant call back into ByteToMessageDecoder, which is queued.
                    assertFalse(channel.writeInbound(Unpooled.buffer().writeLong(42)));
                    in.skipBytes(in.readableBytes());
                    throw new IllegalStateException("expected");
                }
                int bytes = in.readableBytes();
                out.add(bytes);
                in.skipBytes(bytes);
            }
        };
        channel.pipeline().addLast(decoder, new ChannelInboundHandlerAdapter() {
            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                // Close the channel instead of waiting for the queued messages to be handled.
                ctx.close();
            }
        });
        channel.writeInbound(Unpooled.buffer().writeInt(42));
        assertFalse(channel.isActive());
        // The queued message was received before the channel was closed, so it must be decoded and not lost.
        assertEquals(8, (Integer) channel.readInbound());
        assertNull(channel.readInbound());
        assertFalse(channel.finishAndReleaseAll());
    }

    @Test
    void reentrantReadThenDecodeExceptionHandlesQueuedMessagesWithoutReadComplete() throws Exception {
        final EmbeddedChannel channel = new EmbeddedChannel();
        // Like SslHandler, which does not call super.channelReadComplete(...).
        ByteToMessageDecoder decoder = new ByteToMessageDecoder() {
            int reentrancy;

            @Override
            protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) throws Exception {
                if (++reentrancy == 1) {
                    assertFalse(channel.writeInbound(Unpooled.buffer().writeLong(42)));
                    in.skipBytes(in.readableBytes());
                    throw new IllegalStateException("expected");
                }
                int bytes = in.readableBytes();
                out.add(bytes);
                in.skipBytes(bytes);
            }

            @Override
            public void channelReadComplete(ChannelHandlerContext ctx) {
                ctx.fireChannelReadComplete();
            }
        };
        channel.pipeline().addLast(decoder);
        // EmbeddedChannel runs the pending tasks of its event loop after writeInbound(...), which handles the queue.
        assertThrows(DecoderException.class, () -> channel.writeInbound(Unpooled.buffer().writeInt(42)));
        assertEquals(8, (Integer) channel.readInbound());
        assertNull(channel.readInbound());
        assertFalse(channel.finishAndReleaseAll());
    }
}
