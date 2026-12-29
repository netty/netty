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
package io.netty.buffer;

/**
 * Specialized {@link ReadOnlyByteBuf} sub-type which allows fast access to parent
 * without extra bound-checks.
 */
final class ReadOnlyAbstractByteBuf extends ReadOnlyByteBuf {

    ReadOnlyAbstractByteBuf(AbstractByteBuf buffer) {
        super(buffer);
        assert buffer.unwrap() == null || buffer.unwrap() instanceof AbstractByteBuf;
    }

    @Override
    public AbstractByteBuf unwrap() {
        return (AbstractByteBuf) super.unwrap();
    }

    // The unchecked accessors of the unwrapped buffer are used, and it may have been shrunk after this buffer was
    // created. The readerIndex and writerIndex of this buffer are not adjusted then, so reads must be checked against
    // the capacity of the unwrapped buffer.
    @Override
    protected byte _getByte(int index) {
        return unwrap()._getByte(checkUnwrappedIndex(unwrap(), index, 1));
    }

    @Override
    protected short _getShort(int index) {
        return unwrap()._getShort(checkUnwrappedIndex(unwrap(), index, 2));
    }

    @Override
    protected short _getShortLE(int index) {
        return unwrap()._getShortLE(checkUnwrappedIndex(unwrap(), index, 2));
    }

    @Override
    protected int _getUnsignedMedium(int index) {
        return unwrap()._getUnsignedMedium(checkUnwrappedIndex(unwrap(), index, 3));
    }

    @Override
    protected int _getUnsignedMediumLE(int index) {
        return unwrap()._getUnsignedMediumLE(checkUnwrappedIndex(unwrap(), index, 3));
    }

    @Override
    protected int _getInt(int index) {
        return unwrap()._getInt(checkUnwrappedIndex(unwrap(), index, 4));
    }

    @Override
    protected int _getIntLE(int index) {
        return unwrap()._getIntLE(checkUnwrappedIndex(unwrap(), index, 4));
    }

    @Override
    protected long _getLong(int index) {
        return unwrap()._getLong(checkUnwrappedIndex(unwrap(), index, 8));
    }

    @Override
    protected long _getLongLE(int index) {
        return unwrap()._getLongLE(checkUnwrappedIndex(unwrap(), index, 8));
    }
}
