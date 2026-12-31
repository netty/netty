/*
 * Copyright 2020 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License, version
 * 2.0 (the "License"); you may not use this file except in compliance with the
 * License. You may obtain a copy of the License at:
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package io.netty.handler.traffic;

import io.netty.channel.ChannelFuture;
import io.netty.channel.DefaultFileRegion;
import io.netty.channel.FileRegion;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.util.internal.PlatformDependent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Random;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class FileRegionThrottleTest {
    private static final byte[] BYTES = new byte[64 * 1024 * 4];
    private static final long WRITE_LIMIT = 64 * 1024;
    private static File tmp;

    @BeforeAll
    public static void beforeClass() throws IOException {
        final Random r = new Random();
        for (int i = 0; i < BYTES.length; i++) {
            BYTES[i] = (byte) r.nextInt(255);
        }

        tmp = PlatformDependent.createTempFile("netty-traffic", ".tmp", null);
        tmp.deleteOnExit();
        FileOutputStream out = new FileOutputStream(tmp);
        try {
            out.write(BYTES);
            out.flush();
        } finally {
            out.close();
        }
    }

    @Test
    public void testGlobalWriteThrottle() {
        EmbeddedChannel channel = new EmbeddedChannel();
        // Scheduled tasks, so also the delayed write, only run once we advance the time.
        channel.freezeTime();
        GlobalTrafficShapingHandler gtsh = new GlobalTrafficShapingHandler(channel.eventLoop(), WRITE_LIMIT, 0);
        try {
            channel.pipeline().addLast(gtsh);

            FileRegion region = new DefaultFileRegion(tmp, 0, tmp.length());
            ChannelFuture future = channel.writeAndFlush(region);

            // The size of the FileRegion must be taken into account.
            assertThat(gtsh.trafficCounter().cumulativeWrittenBytes()).isEqualTo(tmp.length());
            // Writing four times the write limit at once must delay the write. The exact delay depends on the real
            // time that passed since the TrafficCounter started (it uses System.nanoTime()), so don't assert on it.
            assertThat(future.isDone()).isFalse();
            assertThat((Object) channel.readOutbound()).isNull();

            // The delay can never be longer than the max time to wait.
            channel.advanceTimeBy(gtsh.getMaxTimeWait(), TimeUnit.MILLISECONDS);
            channel.runScheduledPendingTasks();

            assertThat(future.isSuccess()).isTrue();
            FileRegion written = channel.readOutbound();
            assertThat(written).isSameAs(region);
            written.release();
        } finally {
            gtsh.release();
            channel.finishAndReleaseAll();
        }
    }
}
