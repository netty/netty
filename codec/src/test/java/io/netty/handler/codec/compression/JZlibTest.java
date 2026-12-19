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
package io.netty.handler.codec.compression;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.zip.Inflater;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class JZlibTest extends ZlibTest {

    @Override
    protected ZlibEncoder createEncoder(ZlibWrapper wrapper) {
        return new JZlibEncoder(wrapper);
    }

    @Override
    protected ZlibDecoder createDecoder(ZlibWrapper wrapper, int maxAllocation) {
        return new JZlibDecoder(wrapper, maxAllocation);
    }

    @Test
    public void testIncompressibleDataWithSmallWindowAndMemLevelPreservesAllWrites() throws Exception {
        byte[] random = new byte[5000];
        new Random(7).nextBytes(random);
        ByteArrayOutputStream expected = new ByteArrayOutputStream();

        EmbeddedChannel channel = new EmbeddedChannel(new JZlibEncoder(ZlibWrapper.NONE, 6, 10, 2));
        Inflater inflater = new Inflater(true);
        ByteArrayOutputStream inflated = new ByteArrayOutputStream();
        try {
            byte[] buf = new byte[8192];
            for (int write = 0; write < 6; write++) {
                byte[] input = write == 0
                        ? random
                        : ("{\"n\":" + write + "}").getBytes(StandardCharsets.US_ASCII);
                expected.write(input);
                assertTrue(channel.writeOutbound(Unpooled.wrappedBuffer(input)));

                ByteArrayOutputStream chunkOut = new ByteArrayOutputStream();
                ByteBuf part;
                while ((part = channel.readOutbound()) != null) {
                    int readable = part.readableBytes();
                    byte[] bytes = new byte[readable];
                    part.readBytes(bytes);
                    part.release();
                    chunkOut.write(bytes);
                }

                byte[] chunk = chunkOut.toByteArray();
                assertTrue(chunk.length >= 4, "chunk too short: " + chunk.length);
                assertEquals(0x00, chunk[chunk.length - 4] & 0xff);
                assertEquals(0x00, chunk[chunk.length - 3] & 0xff);
                assertEquals(0xff, chunk[chunk.length - 2] & 0xff);
                assertEquals(0xff, chunk[chunk.length - 1] & 0xff);

                inflater.setInput(chunk);
                int n;
                while ((n = inflater.inflate(buf)) > 0) {
                    inflated.write(buf, 0, n);
                }
            }

            assertTrue(channel.finish());
            ByteBuf trailer;
            while ((trailer = channel.readOutbound()) != null) {
                byte[] bytes = new byte[trailer.readableBytes()];
                trailer.readBytes(bytes);
                trailer.release();
                inflater.setInput(bytes);
                int n;
                while ((n = inflater.inflate(buf)) > 0) {
                    inflated.write(buf, 0, n);
                }
            }
            assertTrue(inflater.finished());
            assertArrayEquals(expected.toByteArray(), inflated.toByteArray());
        } finally {
            inflater.end();
            channel.finishAndReleaseAll();
        }
    }
}
