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
package io.netty.channel.nio;

import org.junit.jupiter.api.Test;

import java.nio.channels.SelectionKey;

import static org.assertj.core.api.Assertions.assertThat;

class NioIoOpsTest {

    @Test
    void testValueOfReturnsCachedInstances() {
        assertThat(NioIoOps.valueOf(0)).isSameAs(NioIoOps.NONE);
        assertThat(NioIoOps.valueOf(SelectionKey.OP_ACCEPT)).isSameAs(NioIoOps.ACCEPT);
        assertThat(NioIoOps.valueOf(SelectionKey.OP_CONNECT)).isSameAs(NioIoOps.CONNECT);
        assertThat(NioIoOps.valueOf(SelectionKey.OP_WRITE)).isSameAs(NioIoOps.WRITE);
        assertThat(NioIoOps.valueOf(SelectionKey.OP_READ)).isSameAs(NioIoOps.READ);
        assertThat(NioIoOps.valueOf(SelectionKey.OP_READ | SelectionKey.OP_ACCEPT))
                .isSameAs(NioIoOps.READ_AND_ACCEPT);
        assertThat(NioIoOps.valueOf(SelectionKey.OP_READ | SelectionKey.OP_WRITE))
                .isSameAs(NioIoOps.READ_AND_WRITE);
    }

    @Test
    void testEventOfNoneIsCached() {
        // Interest ops drop to 0 for example when reading is suspended on a channel that is not interested in
        // writes, this must not allocate.
        NioIoEvent event = NioIoOps.eventOf(0);
        assertThat(event.ops()).isSameAs(NioIoOps.NONE);
        assertThat(NioIoOps.eventOf(0)).isSameAs(event);
        assertThat(NioIoOps.NONE.without(NioIoOps.READ)).isSameAs(NioIoOps.NONE);
        assertThat(NioIoOps.READ.without(NioIoOps.READ)).isSameAs(NioIoOps.NONE);
    }

    @Test
    void testUncachedValue() {
        int value = SelectionKey.OP_CONNECT | SelectionKey.OP_WRITE;
        NioIoOps ops = NioIoOps.valueOf(value);
        assertThat(ops.value).isEqualTo(value);
        assertThat(ops).isEqualTo(NioIoOps.valueOf(value));
    }
}
