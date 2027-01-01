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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedSelectorException;
import java.nio.channels.Pipe;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@EnabledForJreRange(min = JRE.JAVA_11)
class SelectedSelectionKeySetConsumerSelectorTest {

    private Selector delegate;
    private Pipe pipe;
    private SelectedSelectionKeySet keySet;
    private SelectedSelectionKeySetConsumerSelector selector;
    private SelectionKey key;

    @BeforeEach
    void setUp() throws IOException {
        assertThat(SelectedSelectionKeySetConsumerSelector.isSupported()).isTrue();
        delegate = Selector.open();
        pipe = Pipe.open();
        pipe.source().configureBlocking(false);
        key = pipe.source().register(delegate, SelectionKey.OP_READ);
        keySet = new SelectedSelectionKeySet();
        selector = new SelectedSelectionKeySetConsumerSelector(delegate, keySet);
    }

    @AfterEach
    void tearDown() throws IOException {
        pipe.sink().close();
        pipe.source().close();
        delegate.close();
    }

    @Test
    void testSelectNowCollectsKeysWithoutJdkSelectedKeySet() throws IOException {
        assertThat(selector.selectNow()).isZero();
        assertThat(keySet).isEmpty();

        writeToPipe();

        assertThat(selector.selectNow()).isOne();
        assertSelectedKeySetContainsOnlyKey();

        // The key is still ready, the set must be reset before each select and not grow.
        assertThat(selector.selectNow()).isOne();
        assertSelectedKeySetContainsOnlyKey();

        drainPipe();
        assertThat(selector.selectNow()).isZero();
        assertThat(keySet).isEmpty();
        assertThat(keySet.keys[0]).isNull();
    }

    @Test
    void testSelectWithTimeoutCollectsKeys() throws IOException {
        writeToPipe();

        assertThat(selector.select(10_000)).isOne();
        assertSelectedKeySetContainsOnlyKey();

        assertThat(selector.select()).isOne();
        assertSelectedKeySetContainsOnlyKey();
    }

    @Test
    void testSelectReturnsAfterWakeup() throws IOException {
        selector.wakeup();
        assertThat(selector.select()).isZero();
        assertThat(keySet).isEmpty();
    }

    @Test
    void testExceptionIsNotWrapped() throws IOException {
        selector.close();
        assertThat(delegate.isOpen()).isFalse();
        assertThatThrownBy(selector::selectNow).isExactlyInstanceOf(ClosedSelectorException.class);
        assertThatThrownBy(() -> selector.select(1)).isExactlyInstanceOf(ClosedSelectorException.class);
    }

    private void assertSelectedKeySetContainsOnlyKey() {
        assertThat(keySet.size).isOne();
        assertThat(keySet.keys[0]).isSameAs(key);
        assertThat(key.isReadable()).isTrue();
        // The JDK selected-key set is not used at all.
        assertThat(delegate.selectedKeys()).isEmpty();
    }

    private void writeToPipe() throws IOException {
        assertThat(pipe.sink().write(ByteBuffer.wrap(new byte[] { 1 }))).isOne();
    }

    private void drainPipe() throws IOException {
        assertThat(pipe.source().read(ByteBuffer.allocate(16))).isOne();
    }
}
