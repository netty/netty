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
package io.netty.handler.codec.compression;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.CompositeByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class Bzip2BitReaderTest {
    @Test
    void hasReadableBitsWithMultipleOf256MiBReadable() {
        // 2^28 readable bytes are 2^31 bits, which does not fit into an int
        ByteBuf chunk = Unpooled.wrappedBuffer(new byte[1024 * 1024]);
        CompositeByteBuf in = Unpooled.compositeBuffer(256);
        for (int i = 0; i < 256; i++) {
            in.addComponent(true, chunk.retainedDuplicate());
        }
        chunk.release();
        try {
            assertThat(in.readableBytes()).isEqualTo(1 << 28);
            Bzip2BitReader reader = new Bzip2BitReader();
            reader.setByteBuf(in);
            assertThat(reader.hasReadableBits(8)).isTrue();
            assertThat(reader.hasReadableBits(Integer.MAX_VALUE)).isTrue();
        } finally {
            in.release();
        }
    }
}
