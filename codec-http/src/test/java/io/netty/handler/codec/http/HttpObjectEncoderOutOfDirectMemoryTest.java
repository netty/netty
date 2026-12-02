/*
 * Copyright 2026 The Netty Project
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
package io.netty.handler.codec.http;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class HttpObjectEncoderOutOfDirectMemoryTest {

    @Test
    @Timeout(value = 2, unit = TimeUnit.MINUTES)
    public void encoderWorksAfterFirstUseWithoutDirectMemory(@TempDir Path tempDir) throws Exception {
        // A class is initialized once per JVM, so the first use of the encoder has to happen in a JVM of its own.
        File output = tempDir.resolve("output.txt").toFile();
        Process process = new ProcessBuilder(
                Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:MaxDirectMemorySize=16m",
                "-cp", System.getProperty("java.class.path"),
                FirstUseWithoutDirectMemory.class.getName())
                .redirectErrorStream(true)
                .redirectOutput(output)
                .start();
        try {
            int exitCode = process.waitFor();
            assertThat(exitCode)
                    .as(new String(Files.readAllBytes(output.toPath()), CharsetUtil.UTF_8))
                    .isZero();
        } finally {
            process.destroyForcibly();
        }
    }

    public static final class FirstUseWithoutDirectMemory {

        public static void main(String[] args) {
            List<ByteBuf> filler = new ArrayList<ByteBuf>();
            fillDirectMemory(filler, 64 * 1024);
            fillDirectMemory(filler, 1);

            // The first use of the class, while no direct memory is left.
            HttpRequestEncoder encoder = new HttpRequestEncoder();

            for (ByteBuf buf : filler) {
                buf.release();
            }

            EmbeddedChannel channel = new EmbeddedChannel(encoder);
            HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/");
            HttpUtil.setTransferEncodingChunked(request, true);
            channel.writeOutbound(
                    request,
                    new DefaultHttpContent(Unpooled.copiedBuffer("x", CharsetUtil.US_ASCII)),
                    LastHttpContent.EMPTY_LAST_CONTENT);

            ByteBuf encoded = Unpooled.buffer();
            for (;;) {
                ByteBuf buf = channel.readOutbound();
                if (buf == null) {
                    break;
                }
                encoded.writeBytes(buf);
                buf.release();
            }
            assertThat(encoded.toString(CharsetUtil.US_ASCII))
                    .isEqualTo("POST / HTTP/1.1\r\ntransfer-encoding: chunked\r\n\r\n1\r\nx\r\n0\r\n\r\n");
            encoded.release();
            channel.finishAndReleaseAll();
        }

        private static void fillDirectMemory(List<ByteBuf> filler, int size) {
            try {
                for (;;) {
                    filler.add(UnpooledByteBufAllocator.DEFAULT.directBuffer(size, size));
                }
            } catch (OutOfMemoryError expected) {
                // No direct memory is left for a buffer of this size.
            }
        }
    }
}
