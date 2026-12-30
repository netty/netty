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
package io.netty.channel.epoll;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

public class EpollIoOpsTest {

    private static final EpollIoOps[] FLAGS = {
            EpollIoOps.EPOLLIN, EpollIoOps.EPOLLOUT, EpollIoOps.EPOLLERR, EpollIoOps.EPOLLRDHUP
    };

    @Test
    public void testNoneIsCached() {
        assertThat(EpollIoOps.valueOf(0)).isSameAs(EpollIoOps.NONE);
        assertThat(EpollIoOps.eventOf(0)).isSameAs(EpollIoOps.eventOf(0));
    }

    @Test
    public void testSingleFlagsReturnConstants() {
        for (EpollIoOps flag : FLAGS) {
            assertThat(EpollIoOps.valueOf(flag.value)).isSameAs(flag);
        }
    }

    @Test
    public void testAllCombinationsAreCached() {
        for (int i = 0; i < 1 << FLAGS.length; i++) {
            int value = 0;
            for (int j = 0; j < FLAGS.length; j++) {
                if ((i & (1 << j)) != 0) {
                    value |= FLAGS[j].value;
                }
            }
            EpollIoEvent event = EpollIoOps.eventOf(value);
            assertThat(event.ops().value()).isEqualTo(value);
            assertThat(EpollIoOps.eventOf(value)).isSameAs(event);
            assertThat(EpollIoOps.valueOf(value)).isSameAs(event.ops());
        }
    }

    @Test
    public void testWithAndWithoutReturnCachedInstances() {
        EpollIoOps ops = EpollIoOps.EPOLLRDHUP.with(EpollIoOps.EPOLLIN);
        assertThat(ops).isSameAs(EpollIoOps.EPOLLIN.with(EpollIoOps.EPOLLRDHUP));
        assertThat(ops.with(EpollIoOps.EPOLLOUT)).isSameAs(ops.with(EpollIoOps.EPOLLOUT));
        assertThat(ops.with(EpollIoOps.EPOLLOUT).without(EpollIoOps.EPOLLOUT)).isSameAs(ops);
        assertThat(ops.without(EpollIoOps.EPOLLIN)).isSameAs(EpollIoOps.EPOLLRDHUP);
    }

    @Test
    public void testUncachedValuesStillWork() {
        int value = EpollIoOps.EPOLLIN.value | EpollIoOps.EPOLLET.value;
        EpollIoOps ops = EpollIoOps.valueOf(value);
        assertThat(ops.value()).isEqualTo(value);
        assertThat(ops).isEqualTo(EpollIoOps.valueOf(value));
        assertThat(ops.contains(EpollIoOps.EPOLLIN)).isTrue();
        assertThat(ops.contains(EpollIoOps.EPOLLET)).isTrue();
    }
}
