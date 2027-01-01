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

import io.netty.channel.nio.NioIoHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
public class EventLoopErrorHandlerTest {

    // Thrown by the event loop, one for each iteration.
    private final Queue<Error> injected = new ConcurrentLinkedQueue<>();
    private final BlockingQueue<Error> handled = new LinkedBlockingQueue<>();
    private final EventLoopErrorHandler surviveOom = (eventLoop, error) -> {
        assertThat(eventLoop.inEventLoop()).isTrue();
        handled.add(error);
        return error instanceof OutOfMemoryError;
    };
    private final MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory()) {
        @Override
        protected IoEventLoop newChild(Executor executor, IoHandlerFactory ioHandlerFactory,
                                       Object... args) {
            return new SingleThreadIoEventLoop(this, executor, ioHandlerFactory) {
                @Override
                protected int runIo() {
                    Error error = injected.poll();
                    if (error != null) {
                        throw error;
                    }
                    return super.runIo();
                }
            };
        }
    };

    @AfterEach
    public void tearDown() {
        SingleThreadEventLoop.setDefaultErrorHandler(EventLoopErrorHandler.RETHROW);
        group.shutdownGracefully(0, 0, TimeUnit.SECONDS);
    }

    /** Throws the error from the next iteration, which the submitted task triggers. */
    private void inject(Error error) {
        injected.add(error);
        group.next().execute(() -> { });
    }

    private void assertTerminates() throws Exception {
        assertThat(group.next().awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }

    private void assertRuns() throws Exception {
        assertThat(group.next().submit(() -> "ok").get(10, TimeUnit.SECONDS)).isEqualTo("ok");
    }

    @Test
    public void testTerminatesByDefault() throws Exception {
        inject(new OutOfMemoryError("injected"));
        assertTerminates();
    }

    @Test
    public void testDefaultHandlerAppliesToExistingLoop() throws Exception {
        assertRuns();
        SingleThreadEventLoop.setDefaultErrorHandler(surviveOom);
        for (int i = 0; i < 3; i++) {
            Error error = new OutOfMemoryError("injected");
            inject(error);
            assertThat(handled.poll(10, TimeUnit.SECONDS)).isSameAs(error);
            assertRuns();
        }
    }

    @Test
    public void testHandlesErrorWhileLoggingFailedTask() throws Exception {
        group.setErrorHandler(surviveOom);
        Error error = new OutOfMemoryError("injected");
        group.next().execute(() -> {
            throw new IllegalStateException() {
                @Override
                public String getMessage() {
                    // Called when the event loop logs the exception.
                    throw error;
                }
            };
        });
        assertThat(handled.poll(10, TimeUnit.SECONDS)).isSameAs(error);
        assertRuns();
    }

    @Test
    public void testHandlerOfGroupTakesPrecedence() throws Exception {
        SingleThreadEventLoop.setDefaultErrorHandler(surviveOom);
        group.setErrorHandler(EventLoopErrorHandler.RETHROW);
        inject(new OutOfMemoryError("injected"));
        assertTerminates();
        assertThat(handled).isEmpty();
    }

    @Test
    public void testHandlerCanRethrow() throws Exception {
        group.setErrorHandler(surviveOom);
        Error error = new StackOverflowError("injected");
        inject(error);
        assertTerminates();
        assertThat(handled).containsExactly(error);
    }

    @Test
    public void testShutsDownAfterHandledError() throws Exception {
        group.setErrorHandler(surviveOom);
        inject(new OutOfMemoryError("injected"));
        assertThat(handled.poll(10, TimeUnit.SECONDS)).isInstanceOf(OutOfMemoryError.class);
        assertThat(group.shutdownGracefully(0, 5, TimeUnit.SECONDS).await(10, TimeUnit.SECONDS)).isTrue();
    }
}
