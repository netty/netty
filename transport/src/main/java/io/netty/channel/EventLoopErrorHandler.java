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

/**
 * Decides what happens when an {@link Error} escapes into the run loop of an {@link EventLoop}, for example an
 * {@link OutOfMemoryError} thrown while it selects. An {@link Error} thrown by a task or a {@link ChannelHandler} does
 * not get there.
 *
 * @see SingleThreadEventLoop#setDefaultErrorHandler(EventLoopErrorHandler)
 */
@FunctionalInterface
public interface EventLoopErrorHandler {

    /**
     * Rethrows every {@link Error}, which terminates the {@link EventLoop}. This is the default.
     */
    EventLoopErrorHandler RETHROW = (eventLoop, error) -> false;

    /**
     * Called on the thread of the {@link EventLoop}. Whatever this method throws terminates the {@link EventLoop}.
     * <p>
     * An implementation that keeps the {@link EventLoop} running should pause for a moment, as the next iteration may
     * fail in the same way. IO events which the failed iteration did not process are reported again by level-triggered
     * transports like NIO, but may be lost by others.
     *
     * @param eventLoop the {@link EventLoop} that caught the {@link Error}.
     * @param error     the {@link Error}.
     * @return          {@code true} to keep the {@link EventLoop} running, {@code false} to rethrow the {@link Error}.
     */
    boolean handle(EventLoop eventLoop, Error error);
}
