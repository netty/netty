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
package io.netty.testsuite.transport.local;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.testsuite.transport.TestsuitePermutation.BootstrapComboFactory;
import io.netty.testsuite.transport.socket.SocketConnectTest;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import java.net.SocketAddress;
import java.util.List;

public class LocalSocketConnectTest extends SocketConnectTest {
    @Override
    protected List<BootstrapComboFactory<ServerBootstrap, Bootstrap>> newFactories() {
        return LocalSocketTestPermutation.INSTANCE.socket();
    }

    @Override
    protected SocketAddress newSocketAddress() {
        return LocalSocketTestPermutation.newLocalAddress(getClass());
    }

    @Test
    @Disabled("Asserts on InetSocketAddress, which local does not use")
    @Override
    public void testLocalAddressAfterConnect(TestInfo testInfo) throws Throwable {
        // Disabled, see above.
    }

    @Test
    @Disabled("TCP fast open is not supported by local")
    @Override
    public void testWriteWithFastOpenBeforeConnect(TestInfo testInfo) throws Throwable {
        // Disabled, see above.
    }

    @Test
    @Disabled("TCP fast open is not supported by local")
    @Override
    public void testWriteWithFastOpenBeforeConnectDirectBufferReaderIndex(TestInfo testInfo) throws Throwable {
        // Disabled, see above.
    }

    @Test
    @Disabled("TCP fast open is not supported by local")
    @Override
    public void testWriteWithFastOpenBeforeConnectCompositeBuffer(TestInfo testInfo) throws Throwable {
        // Disabled, see above.
    }

    @Test
    @Disabled("TCP fast open is not supported by local")
    @Override
    public void testWriteWithFastOpenBeforeConnectCompositeBufferReaderIndex(TestInfo testInfo) throws Throwable {
        // Disabled, see above.
    }

    @Test
    @Disabled("TCP fast open is not supported by local")
    @Override
    public void testWriteWithFastOpenBeforeConnectLargerThanSendBuffer(TestInfo testInfo) throws Throwable {
        // Disabled, see above.
    }

    @Test
    @Disabled("TCP fast open is not supported by local")
    @Override
    public void testWriteFromFastOpenInitialDataListener(TestInfo testInfo) throws Throwable {
        // Disabled, see above.
    }

    @Test
    @Disabled("TCP fast open is not supported by local")
    @Override
    public void testShutdownOutputFromFastOpenConnectListener(TestInfo testInfo) throws Throwable {
        // Disabled, see above.
    }
}
