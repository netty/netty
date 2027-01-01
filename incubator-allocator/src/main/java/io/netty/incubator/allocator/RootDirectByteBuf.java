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
package io.netty.incubator.allocator;

import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.UnpooledDirectByteBuf;
import io.netty.util.internal.CleanableDirectBuffer;

import java.nio.ByteBuffer;

/** See {@link RootAccess}. */
final class RootDirectByteBuf extends UnpooledDirectByteBuf implements RootAccess {

    private CleanableDirectBuffer memory;
    private final long address;
    private ByteBuffer absoluteBuffer;

    /**
     * Over {@code memory}, which is cleaned once, when this buffer is released. {@code maxCapacity} is what
     * {@code copy()} sees, as for {@code Unpooled}. Nothing in this module calls {@code capacity(int)} on a root.
     */
    RootDirectByteBuf(ByteBufAllocator alloc, CleanableDirectBuffer memory, int maxCapacity) {
        super(alloc, memory.buffer(), maxCapacity);
        this.memory = memory;
        absoluteBuffer = memory.buffer();
        address = PageStoreBufUtil.addressOf(memory);
        // the wrapping constructor leaves the writer index at the capacity
        clear();
    }

    @Override
    public byte _getByte(int index) {
        return super._getByte(index);
    }

    @Override
    public short _getShort(int index) {
        return super._getShort(index);
    }

    @Override
    public short _getShortLE(int index) {
        return super._getShortLE(index);
    }

    @Override
    public int _getUnsignedMedium(int index) {
        return super._getUnsignedMedium(index);
    }

    @Override
    public int _getUnsignedMediumLE(int index) {
        return super._getUnsignedMediumLE(index);
    }

    @Override
    public int _getInt(int index) {
        return super._getInt(index);
    }

    @Override
    public int _getIntLE(int index) {
        return super._getIntLE(index);
    }

    @Override
    public long _getLong(int index) {
        return super._getLong(index);
    }

    @Override
    public long _getLongLE(int index) {
        return super._getLongLE(index);
    }

    @Override
    public void _setByte(int index, int value) {
        super._setByte(index, value);
    }

    @Override
    public void _setShort(int index, int value) {
        super._setShort(index, value);
    }

    @Override
    public void _setShortLE(int index, int value) {
        super._setShortLE(index, value);
    }

    @Override
    public void _setMedium(int index, int value) {
        super._setMedium(index, value);
    }

    @Override
    public void _setMediumLE(int index, int value) {
        super._setMediumLE(index, value);
    }

    @Override
    public void _setInt(int index, int value) {
        super._setInt(index, value);
    }

    @Override
    public void _setIntLE(int index, int value) {
        super._setIntLE(index, value);
    }

    @Override
    public void _setLong(int index, long value) {
        super._setLong(index, value);
    }

    @Override
    public void _setLongLE(int index, long value) {
        super._setLongLE(index, value);
    }

    @Override
    public ByteBuffer absoluteBuffer() {
        return absoluteBuffer;
    }

    @Override
    public long address() {
        return address;
    }

    @Override
    public boolean hasMemoryAddress() {
        return address != 0;
    }

    @Override
    public long memoryAddress() {
        ensureAccessible();
        if (address == 0) {
            throw new UnsupportedOperationException();
        }
        return address;
    }

    @Override
    protected void deallocate() {
        CleanableDirectBuffer memory = this.memory;
        this.memory = null;
        absoluteBuffer = null;
        try {
            super.deallocate();
        } finally {
            memory.clean();
        }
    }
}
