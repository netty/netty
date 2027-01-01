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

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.DefaultFileRegion;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.unix.FileDescriptor;
import io.netty.util.NetUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.URI;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;


public class IoUringFileRegionTest {

    @Test
    public void testSharedFileRegionClosesEachPipe(@TempDir Path dir) throws IOException {
        assumeTrue(IoUring.isAvailable());

        // ChannelGroup.write() hands each channel a reference to the same file region.
        DefaultFileRegion region = new DefaultFileRegion(Files.createFile(dir.resolve("file")).toFile(), 0, 0);
        region.retain();
        IoUringFileRegion first = new IoUringFileRegion(region);
        IoUringFileRegion second = new IoUringFileRegion(region);
        try {
            first.open();
            second.open();
        } finally {
            first.release();
            second.release();
        }
        assertThat(first.pipe).noneMatch(FileDescriptor::isOpen);
        assertThat(second.pipe).noneMatch(FileDescriptor::isOpen);
        assertThat(region.refCnt()).isZero();
    }

    @Test
    public void testSendFile() throws IOException, InterruptedException {
        MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1, IoUringIoHandler.newFactory());
        String sampleString = "hello netty io_uring sendFile!";
        File inFile = File.createTempFile(UUID.randomUUID().toString(), ".tmp");
        inFile.deleteOnExit();
        Files.write(inFile.toPath(), sampleString.getBytes());
        BlockingQueue<ByteBuf> sendFileResult = new LinkedBlockingQueue<>();

        ServerBootstrap serverBootstrap = new ServerBootstrap();
        serverBootstrap.channel(IoUringServerSocketChannel.class);
        Channel serverChannel = serverBootstrap.group(group)
                .childHandler(new ChannelInboundHandlerAdapter() {
                    private CompositeByteBuf compositeByteBuf;

                    @Override
                    public void handlerAdded(ChannelHandlerContext ctx) throws Exception {
                        compositeByteBuf = ctx.alloc().compositeBuffer();
                    }

                    @Override
                    public void handlerRemoved(ChannelHandlerContext ctx) throws Exception {
                        if (compositeByteBuf != null) {
                            compositeByteBuf.release();
                        }
                    }

                    @Override
                    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                        ByteBuf buf = (ByteBuf) msg;
                        compositeByteBuf.addComponent(true, buf);
                        if (compositeByteBuf.readableBytes() == inFile.length()) {
                            sendFileResult.put(compositeByteBuf);
                            compositeByteBuf = null;
                        }
                    }
                })
                .bind(NetUtil.LOCALHOST, 0)
                .syncUninterruptibly().channel();

        Bootstrap clientBoostrap = new Bootstrap();
        clientBoostrap.group(group)
                .channel(IoUringSocketChannel.class)
                .handler(new ChannelInboundHandlerAdapter());
        Channel clientChannel = clientBoostrap.connect(serverChannel.localAddress()).syncUninterruptibly().channel();
        clientChannel.writeAndFlush(new DefaultFileRegion(inFile, 0, Files.size(inFile.toPath()))).sync();
        ByteBuf result = sendFileResult.take();
        ByteBuf expected = Unpooled.copiedBuffer(sampleString, StandardCharsets.US_ASCII);
        try {
            assertEquals(expected, result);
        } finally {
            result.release();
            expected.release();
        }

        serverChannel.close().syncUninterruptibly();
        clientChannel.close().syncUninterruptibly();
        group.shutdownGracefully();
    }

    @Test
    public void testGetFdRejectsNonFileChannelImpl(@TempDir File dir) throws Exception {
        assumeTrue(IoUring.isAvailable());

        File file = new File(dir, "file");
        Files.write(file.toPath(), new byte[] { 1, 2, 3 });
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            DefaultFileRegion region = new DefaultFileRegion(raf.getChannel(), 0, 3);
            assertThat(Native.getFd(region)).isGreaterThanOrEqualTo(0);
        }

        // The zip file system provides a FileChannel which is not a sun.nio.ch.FileChannelImpl, and so must be
        // rejected by the native code.
        URI uri = URI.create("jar:" + new File(dir, "file.zip").toURI());
        try (FileSystem zip = FileSystems.newFileSystem(uri, Collections.singletonMap("create", "true"))) {
            Path path = zip.getPath("/file");
            Files.write(path, new byte[] { 1, 2, 3 });
            try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
                DefaultFileRegion region = new DefaultFileRegion(channel, 0, 3);
                assertThatThrownBy(() -> Native.getFd(region))
                        .isInstanceOf(RuntimeException.class)
                        .hasMessageContaining("FileChannelImpl");
            }
        }
    }
}

