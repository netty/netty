/*
 * Copyright 2025 The Netty Project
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
package io.netty.incubator.allocator;

import jdk.jfr.Description;
import jdk.jfr.Label;
import jdk.jfr.Name;

@SuppressWarnings("Since15")
@Name(AllocateChunkEvent.NAME)
@Label("Chunk Allocation")
@Description("Triggered when an allocator takes a memory chunk from the memory it is built on")
final class AllocateChunkEvent extends AbstractChunkEvent {
    static final String NAME = "io.netty.pagestore.AllocateChunk";
    private static final AllocateChunkEvent INSTANCE = new AllocateChunkEvent();

    public static boolean isEventEnabled() {
        return INSTANCE.isEnabled();
    }

    @Description("Is this chunk pooled, or is it a one-off allocation for a single buffer?")
    public boolean pooled;
    @Description("Did a thread-local heap ask for this memory? Other heaps can use what it leaves free.")
    public boolean threadLocal;
}
