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

import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.io.IOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.spi.SelectorProvider;
import java.util.Set;
import java.util.function.Consumer;

/**
 * A {@link Selector} that collects the selected keys into a {@link SelectedSelectionKeySet} by using
 * {@code Selector.select(Consumer, long)} and {@code Selector.selectNow(Consumer)}, which were added in Java 11.
 * <p>
 * Unlike {@link SelectedSelectionKeySetSelector} this does not need to replace the internal selected-key set of the
 * JDK {@link Selector}, so it also works when neither {@code sun.misc.Unsafe} nor reflective access to
 * {@code sun.nio.ch} is available (for example on Java 25+, where {@code Unsafe} is disabled by default).
 * The JDK does not add the keys to its own {@link java.util.HashSet} based selected-key set, so no garbage is
 * produced per selected key.
 */
final class SelectedSelectionKeySetConsumerSelector extends Selector {
    private static final InternalLogger logger =
            InternalLoggerFactory.getInstance(SelectedSelectionKeySetConsumerSelector.class);

    private static final MethodHandle SELECT;
    private static final MethodHandle SELECT_NOW;

    static {
        MethodHandle select = null;
        MethodHandle selectNow = null;
        if (PlatformDependent.javaVersion() >= 11) {
            try {
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                select = lookup.findVirtual(Selector.class, "select",
                        MethodType.methodType(int.class, Consumer.class, long.class));
                selectNow = lookup.findVirtual(Selector.class, "selectNow",
                        MethodType.methodType(int.class, Consumer.class));
            } catch (Throwable cause) {
                logger.debug("Selector.select(Consumer, long) is not available", cause);
                select = null;
                selectNow = null;
            }
        }
        SELECT = select;
        SELECT_NOW = selectNow;
    }

    private final SelectedSelectionKeySet selectionKeys;
    private final Selector delegate;

    SelectedSelectionKeySetConsumerSelector(Selector delegate, SelectedSelectionKeySet selectionKeys) {
        assert isSupported();
        this.delegate = delegate;
        this.selectionKeys = selectionKeys;
    }

    /**
     * Returns {@code true} if {@code Selector.select(Consumer, long)} and {@code Selector.selectNow(Consumer)} can
     * be used.
     */
    static boolean isSupported() {
        return SELECT != null;
    }

    @Override
    public boolean isOpen() {
        return delegate.isOpen();
    }

    @Override
    public SelectorProvider provider() {
        return delegate.provider();
    }

    @Override
    public Set<SelectionKey> keys() {
        return delegate.keys();
    }

    /**
     * Returns the selected-key set of the delegate, which stays empty as the selected keys are added to the
     * {@link SelectedSelectionKeySet} instead.
     */
    @Override
    public Set<SelectionKey> selectedKeys() {
        return delegate.selectedKeys();
    }

    @Override
    public int selectNow() throws IOException {
        selectionKeys.reset();
        try {
            return (int) SELECT_NOW.invokeExact(delegate, (Consumer<SelectionKey>) selectionKeys);
        } catch (Throwable cause) {
            throw rethrow(cause);
        }
    }

    @Override
    public int select(long timeout) throws IOException {
        selectionKeys.reset();
        try {
            return (int) SELECT.invokeExact(delegate, (Consumer<SelectionKey>) selectionKeys, timeout);
        } catch (Throwable cause) {
            throw rethrow(cause);
        }
    }

    @Override
    public int select() throws IOException {
        // A timeout of 0 blocks without a deadline, just like select().
        return select(0);
    }

    @Override
    public Selector wakeup() {
        return delegate.wakeup();
    }

    @Override
    public void close() throws IOException {
        delegate.close();
    }

    private static IOException rethrow(Throwable cause) throws IOException {
        if (cause instanceof IOException) {
            throw (IOException) cause;
        }
        PlatformDependent.throwException(cause);
        // Never reached.
        return new IOException(cause);
    }
}
