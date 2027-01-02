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
package io.netty.handler.codec.http.websocketx.extensions.compression;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import io.netty.util.concurrent.FastThreadLocal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class PayloadDeflaterTest {

    @BeforeEach
    @AfterEach
    public void removeSpare() {
        FastThreadLocal.removeAll();
    }

    @Test
    public void testSupportsOnlyTheParametersOfTheJdk() {
        assertTrue(PayloadDeflater.isSupported(15, 8));
        assertFalse(PayloadDeflater.isSupported(9, 8));
        assertFalse(PayloadDeflater.isSupported(15, 9));
    }

    @Test
    public void testReusesRecycledInstance() {
        PayloadDeflater deflater = PayloadDeflater.acquire(6);
        deflater.recycle();
        assertSame(deflater, PayloadDeflater.acquire(6));
        PayloadDeflater other = PayloadDeflater.acquire(6);
        assertNotSame(deflater, other);
        deflater.close();
        other.close();
    }

    @Test
    public void testDoesNotReuseInstanceOfOtherCompressionLevel() {
        PayloadDeflater deflater = PayloadDeflater.acquire(6);
        deflater.recycle();
        PayloadDeflater other = PayloadDeflater.acquire(1);
        assertNotSame(deflater, other);
        other.close();
        assertSame(deflater, PayloadDeflater.acquire(6));
        deflater.close();
    }

    @Test
    public void testKeepsOnlyOneInstance() {
        PayloadDeflater first = PayloadDeflater.acquire(6);
        PayloadDeflater second = PayloadDeflater.acquire(6);
        first.recycle();
        second.recycle();
        assertClosed(first);
        assertSame(second, PayloadDeflater.acquire(6));
        second.close();
    }

    @Test
    public void testClosesInstanceWhenThreadLocalsAreRemoved() {
        PayloadDeflater deflater = PayloadDeflater.acquire(6);
        deflater.recycle();
        FastThreadLocal.removeAll();
        assertClosed(deflater);
    }

    private static void assertClosed(PayloadDeflater deflater) {
        ByteBuf payload = Unpooled.wrappedBuffer(new byte[1]);
        assertThrows(RuntimeException.class, () -> deflater.deflate(UnpooledByteBufAllocator.DEFAULT, payload));
        payload.release();
    }
}
