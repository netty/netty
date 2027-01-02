/*
 * Copyright 2027 The Netty Project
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
package io.netty.handler.traffic;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

public class TrafficCounterTest {

    private static final long LIMIT = 1000;
    private static final long MAX_TIME = 15000;
    private static final long CHECK_INTERVAL = 1000;

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void delayOfPreviousIntervalIsCountedOnce(boolean write) {
        TrafficCounter counter = newCounter();
        long start = counter.lastTime();

        assertThat(dueTime(counter, write, 3000, start)).isEqualTo(start + 2000);

        counter.resetAccounting(start + CHECK_INTERVAL);

        assertThat(dueTime(counter, write, 100, start + 1005)).isEqualTo(start + 2100);
        assertThat(dueTime(counter, write, 100, start + 1010)).isEqualTo(start + 2200);
        assertThat(dueTime(counter, write, 100, start + 1020)).isEqualTo(start + 2300);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void delayIsKeptAfterIntervalWithoutTraffic(boolean write) {
        TrafficCounter counter = newCounter();
        long start = counter.lastTime();

        assertThat(dueTime(counter, write, 5000, start)).isEqualTo(start + 4000);

        counter.resetAccounting(start + CHECK_INTERVAL);
        counter.resetAccounting(start + 2 * CHECK_INTERVAL);

        assertThat(dueTime(counter, write, 100, start + 2005)).isEqualTo(start + 4100);
        assertThat(dueTime(counter, write, 100, start + 2020)).isEqualTo(start + 4200);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    public void previousIntervalIsUsedWithoutDelay(boolean write) {
        TrafficCounter counter = newCounter();
        long start = counter.lastTime();

        assertThat(dueTime(counter, write, 800, start)).isEqualTo(start);

        counter.resetAccounting(start + CHECK_INTERVAL);

        assertThat(dueTime(counter, write, 100, start + 1005)).isEqualTo(start + 1005);
        assertThat(dueTime(counter, write, 400, start + 1005)).isEqualTo(start + 1300);
    }

    private static TrafficCounter newCounter() {
        TrafficCounter counter = new TrafficCounter(null, "test", CHECK_INTERVAL);
        counter.start();
        return counter;
    }

    private static long dueTime(TrafficCounter counter, boolean write, long size, long now) {
        return now + (write ? counter.writeTimeToWait(size, LIMIT, MAX_TIME, now)
                : counter.readTimeToWait(size, LIMIT, MAX_TIME, now));
    }
}
