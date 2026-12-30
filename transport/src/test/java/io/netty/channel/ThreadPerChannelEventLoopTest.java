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
package io.netty.channel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class ThreadPerChannelEventLoopTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    public void testKeepsRunningAfterTaskThrows() throws Exception {
        ThreadPerChannelEventLoopGroup group = new ThreadPerChannelEventLoopGroup(1);
        ThreadPerChannelEventLoop loop = new ThreadPerChannelEventLoop(group);
        try {
            loop.execute(new Runnable() {
                @Override
                public void run() {
                    throw new IllegalStateException("expected");
                }
            });

            assertThat(loop.submit(new Callable<String>() {
                @Override
                public String call() {
                    return "ran";
                }
            }).get()).isEqualTo("ran");
            assertThat(loop.isShuttingDown()).isFalse();
        } finally {
            loop.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
        }
    }
}
