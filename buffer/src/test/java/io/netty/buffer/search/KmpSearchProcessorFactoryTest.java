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
package io.netty.buffer.search;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class KmpSearchProcessorFactoryTest {

    @Test
    public void testRejectEmptyNeedle() {
        assertThrows(IllegalArgumentException.class, new Executable() {
            @Override
            public void execute() {
                AbstractSearchProcessorFactory.newKmpSearchProcessorFactory(new byte[0]);
            }
        });
    }

    @Test
    public void testAcceptSingleByteNeedle() {
        ByteBuf haystack = Unpooled.wrappedBuffer(new byte[] { 1, 2, 3 });
        try {
            KmpSearchProcessorFactory factory =
                    AbstractSearchProcessorFactory.newKmpSearchProcessorFactory(new byte[] { 3 });
            assertThat(haystack.forEachByte(factory.newSearchProcessor())).isEqualTo(2);
        } finally {
            haystack.release();
        }
    }
}
