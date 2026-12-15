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
package io.netty.channel.uring;

import io.netty.channel.unix.Errors;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class IoUringServerChannelAcceptErrorTest {

    @BeforeAll
    public static void loadJNI() {
        assumeTrue(IoUring.isAvailable());
    }

    @Test
    public void connectionAbortedIsTransient() {
        // A connection that was aborted before we accepted it must not fail the server channel, as that would make
        // ServerBootstrapAcceptor stop accepting for everyone.
        assertThat(Native.ERRNO_ECONNABORTED_NEGATIVE).isNegative();
        assertThat(AbstractIoUringServerChannel.isTransientAcceptError(Native.ERRNO_ECONNABORTED_NEGATIVE)).isTrue();
    }

    @Test
    public void nothingToAcceptIsTransient() {
        assertThat(AbstractIoUringServerChannel.isTransientAcceptError(Errors.ERRNO_EAGAIN_NEGATIVE)).isTrue();
        assertThat(AbstractIoUringServerChannel.isTransientAcceptError(Errors.ERRNO_EWOULDBLOCK_NEGATIVE)).isTrue();
    }

    @Test
    public void otherErrorsAreNotTransient() {
        assertThat(AbstractIoUringServerChannel.isTransientAcceptError(Errors.ERRNO_EBADF_NEGATIVE)).isFalse();
        assertThat(AbstractIoUringServerChannel.isTransientAcceptError(Native.ERRNO_NOBUFS_NEGATIVE)).isFalse();
    }
}
