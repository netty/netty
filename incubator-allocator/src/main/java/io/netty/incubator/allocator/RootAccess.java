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

import java.nio.ByteBuffer;

/** The root buffer's protected accessors, reachable from this package. No bounds or accessibility check. */
interface RootAccess {
    byte _getByte(int index);
    short _getShort(int index);
    short _getShortLE(int index);
    int _getUnsignedMedium(int index);
    int _getUnsignedMediumLE(int index);
    int _getInt(int index);
    int _getIntLE(int index);
    long _getLong(int index);
    long _getLongLE(int index);
    void _setByte(int index, int value);
    void _setShort(int index, int value);
    void _setShortLE(int index, int value);
    void _setMedium(int index, int value);
    void _setMediumLE(int index, int value);
    void _setInt(int index, int value);
    void _setIntLE(int index, int value);
    void _setLong(int index, long value);
    void _setLongLE(int index, long value);

    /**
     * The root's memory, index 0 to capacity; {@code null} once released. All buffers of the root share this object:
     * absolute get and put only, never change its position, limit or mark. It is made once, so a root is never resized.
     */
    ByteBuffer absoluteBuffer();

    /** Address of the root's first byte, fixed when the root is made; 0 for a heap root. */
    long address();
}
