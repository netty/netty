/*
 * Copyright 2015 The Netty Project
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
 * {@link DuplicatedByteBuf} implementation that can do optimizations because it knows the duplicated buffer
 * is of type {@link AbstractByteBuf}.
 */
class UnpooledDuplicatedByteBuf extends DuplicatedByteBuf {
    UnpooledDuplicatedByteBuf(AbstractByteBuf buffer) {
        super(buffer);
    }

    @Override
    public AbstractByteBuf unwrap() {
        return (AbstractByteBuf) super.unwrap();
    }

    // The unchecked accessors of the unwrapped buffer are used, and it may have been shrunk after this duplicate was
    // created. The readerIndex and writerIndex of this duplicate are not adjusted then, so reads must be checked
    // against the capacity of the unwrapped buffer. Writes are always checked against the capacity of this
    // duplicate, which is the capacity of the unwrapped buffer.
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

    @Override
    protected void _setByte(int index, int value) {
        unwrap()._setByte(index, value);
    }

    @Override
    protected void _setShort(int index, int value) {
        unwrap()._setShort(index, value);
    }

    @Override
    protected void _setShortLE(int index, int value) {
        unwrap()._setShortLE(index, value);
    }

    @Override
    protected void _setMedium(int index, int value) {
        unwrap()._setMedium(index, value);
    }

    @Override
    protected void _setMediumLE(int index, int value) {
        unwrap()._setMediumLE(index, value);
    }

    @Override
    protected void _setInt(int index, int value) {
        unwrap()._setInt(index, value);
    }

    @Override
    protected void _setIntLE(int index, int value) {
        unwrap()._setIntLE(index, value);
    }

    @Override
    protected void _setLong(int index, long value) {
        unwrap()._setLong(index, value);
    }

    @Override
    protected void _setLongLE(int index, long value) {
        unwrap()._setLongLE(index, value);
    }
}
