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
package io.netty.testsuite.transport;

import io.netty.buffer.AdaptiveByteBufAllocator;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocator;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class TestsuitePermutationTest {

    @Test
    public void thePageStoreAllocatorRunsTheTestsuiteAloneWhenSelected() {
        assumeTrue("pagestore".equals(System.getProperty("io.netty.allocator.type")));
        assertEquals(Collections.singletonList("io.netty.incubator.allocator.AdaptiveByteBufAllocator"),
                allocatorClasses());
    }

    @Test
    public void thePooledAndTheAdaptiveAllocatorRunTheTestsuiteByDefault() {
        assumeTrue(System.getProperty("io.netty.allocator.type") == null);
        assertEquals(Arrays.asList(PooledByteBufAllocator.class.getName(), AdaptiveByteBufAllocator.class.getName()),
                allocatorClasses());
    }

    private static List<String> allocatorClasses() {
        List<String> classes = new ArrayList<String>();
        for (ByteBufAllocator allocator : TestsuitePermutation.allocator()) {
            classes.add(allocator.getClass().getName());
        }
        return classes;
    }
}
