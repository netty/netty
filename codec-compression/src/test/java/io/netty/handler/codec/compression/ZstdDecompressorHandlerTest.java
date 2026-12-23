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
package io.netty.handler.codec.compression;

import io.netty.channel.ChannelHandler;
import io.netty.channel.embedded.EmbeddedChannel;

public class ZstdDecompressorHandlerTest extends ZstdDecoderTest {

    public ZstdDecompressorHandlerTest() throws Exception {
    }

    @Override
    public EmbeddedChannel createChannel() {
        return new EmbeddedChannel(BackpressureDecompressionHandler.create(ZstdDecompressor.builder()));
    }

    @Override
    protected ChannelHandler createDecoder(int maxWindowLog) {
        return BackpressureDecompressionHandler.create(ZstdDecompressor.builder().maxWindowLog(maxWindowLog));
    }

    @Override
    protected ChannelHandler createUnlimitedDecoder() {
        return BackpressureDecompressionHandler.create(ZstdDecompressor.builder());
    }
}
