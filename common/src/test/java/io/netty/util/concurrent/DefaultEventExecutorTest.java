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
package io.netty.util.concurrent;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

public class DefaultEventExecutorTest {

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    public void testKeepsRunningAfterTaskThrows() throws Exception {
        DefaultEventExecutor executor = new DefaultEventExecutor();
        try {
            executor.execute(() -> {
                throw new IllegalStateException("expected");
            });

            assertThat(executor.submit(() -> "ran").get()).isEqualTo("ran");
            assertThat(executor.isShuttingDown()).isFalse();
        } finally {
            executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
        }
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    @SuppressWarnings("deprecation")
    public void testPeriodicTaskIsCancelledWhenExecutorShutsDownDuringRun() throws Exception {
        DefaultEventExecutor executor = new DefaultEventExecutor();
        try {
            // The periodic task is not in the scheduled task queue while it runs, so shutting the
            // executor down from inside it must still complete the task's future.
            ScheduledFuture<?> future = executor.scheduleAtFixedRate(executor::shutdown, 0, 1, TimeUnit.DAYS);

            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            assertThat(future.isDone()).isTrue();
            assertThat(future.isCancelled()).isTrue();
        } finally {
            executor.shutdownGracefully(0, 0, TimeUnit.MILLISECONDS);
        }
    }
}
