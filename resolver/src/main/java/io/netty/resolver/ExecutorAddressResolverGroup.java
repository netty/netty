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
package io.netty.resolver;

import io.netty.util.concurrent.EventExecutor;

import java.net.InetSocketAddress;
import java.util.concurrent.Executor;

import static io.netty.util.internal.ObjectUtil.checkNotNull;

/**
 * A {@link AddressResolverGroup} of {@link ExecutorNameResolver}s, which run the blocking lookups of the JDK on a
 * separate {@link Executor}. {@link #close() Close} this group before the event loop is shut down, so that connection
 * attempts that wait for a lookup fail. A closed group can't be used anymore.
 * <p>
 * {@link EventExecutor}s that can't be terminated, like the {@link io.netty.util.concurrent.GlobalEventExecutor}, are
 * not supported.
 */
public class ExecutorAddressResolverGroup extends AddressResolverGroup<InetSocketAddress> {

    private final Executor lookupExecutor;
    private volatile boolean closed;

    /**
     * @param lookupExecutor    the {@link Executor} which is used to run the blocking lookups. It is not shut down by
     *                          {@link #close()}.
     */
    public ExecutorAddressResolverGroup(Executor lookupExecutor) {
        this.lookupExecutor = checkNotNull(lookupExecutor, "lookupExecutor");
    }

    @Override
    protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) throws Exception {
        // This is called with the lock that super.close() needs, so a concurrent close() can't miss the new resolver.
        if (closed) {
            throw new IllegalStateException("The resolver group was closed");
        }
        if (executor.terminationFuture().cause() != null) {
            // The super class closes the resolver when this future is done, so it would be closed right away.
            throw new IllegalArgumentException("The executor can't be terminated: " + executor);
        }
        return new ExecutorNameResolver(executor, lookupExecutor).asAddressResolver();
    }

    @Override
    public void close() {
        closed = true;
        super.close();
    }
}
