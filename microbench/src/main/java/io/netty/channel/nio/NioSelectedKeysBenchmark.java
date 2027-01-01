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

import io.netty.microbench.util.AbstractMicrobenchmark;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Compares processing the selected keys through the {@link java.util.HashSet} based selected-key set of the JDK
 * (what {@link NioIoHandler} did when it could not replace the selected-key set, for example on Java 25+ where
 * {@code Unsafe} is disabled by default) with {@link SelectedSelectionKeySetConsumerSelector}.
 * <p>
 * Run with {@code -prof gc} to see the allocations per operation.
 */
@State(Scope.Benchmark)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(2)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
public class NioSelectedKeysBenchmark extends AbstractMicrobenchmark {

    public enum SelectMode {
        JDK_SELECTED_KEYS,
        CONSUMER
    }

    @Param({ "1", "16", "128" })
    public int readyChannels;

    /**
     * Number of file descriptors to open (and keep open, unregistered) before the benchmarked channels. The JDK
     * selector looks up the key of a ready fd in a {@code HashMap<Integer, SelectionKeyImpl>}, so the fd is boxed.
     * {@link Integer#valueOf(int)} only avoids allocating for values up to 127, so with {@code 0} the boxing is
     * hidden and with a larger value (like in a server with many connections) it shows up with {@code -prof gc}.
     */
    @Param({ "0", "512" })
    public int padFds;

    @Param
    public SelectMode mode;

    private Pipe[] pipes;
    private Pipe[] padPipes;
    private Selector jdkSelector;
    private SelectedSelectionKeySet selectedKeys;
    private Selector selector;

    @Setup
    public void setup() throws IOException {
        // A pipe uses two file descriptors.
        padPipes = new Pipe[padFds / 2];
        for (int i = 0; i < padPipes.length; i++) {
            padPipes[i] = Pipe.open();
        }
        jdkSelector = Selector.open();
        pipes = new Pipe[readyChannels];
        for (int i = 0; i < readyChannels; i++) {
            Pipe pipe = Pipe.open();
            pipe.source().configureBlocking(false);
            pipe.source().register(jdkSelector, SelectionKey.OP_READ);
            // Never read, so the channel stays readable and is selected every time.
            pipe.sink().write(ByteBuffer.wrap(new byte[] { 1 }));
            pipes[i] = pipe;
        }
        if (mode == SelectMode.CONSUMER) {
            if (!SelectedSelectionKeySetConsumerSelector.isSupported()) {
                throw new IllegalStateException("Selector.select(Consumer, long) requires Java 11+");
            }
            selectedKeys = new SelectedSelectionKeySet();
            selector = new SelectedSelectionKeySetConsumerSelector(jdkSelector, selectedKeys);
        } else {
            selector = jdkSelector;
        }
    }

    @TearDown
    public void tearDown() throws IOException {
        for (Pipe pipe : pipes) {
            pipe.sink().close();
            pipe.source().close();
        }
        jdkSelector.close();
        for (Pipe pipe : padPipes) {
            pipe.sink().close();
            pipe.source().close();
        }
    }

    @Benchmark
    public int selectNowAndProcess(Blackhole bh) throws IOException {
        int selected = selector.selectNow();
        if (selectedKeys != null) {
            // Same as NioIoHandler.processSelectedKeysOptimized()
            SelectionKey[] keys = selectedKeys.keys;
            for (int i = 0; i < selectedKeys.size; i++) {
                SelectionKey k = keys[i];
                keys[i] = null;
                bh.consume(k.readyOps());
            }
        } else {
            // Same as NioIoHandler.processSelectedKeysPlain(...)
            Set<SelectionKey> keys = selector.selectedKeys();
            if (!keys.isEmpty()) {
                Iterator<SelectionKey> it = keys.iterator();
                while (it.hasNext()) {
                    SelectionKey k = it.next();
                    it.remove();
                    bh.consume(k.readyOps());
                }
            }
        }
        return selected;
    }
}
