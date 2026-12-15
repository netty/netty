/*
 * Copyright 2021 The Netty Project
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

package io.netty.handler.codec.http3;


import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class QpackDecoderDynamicTableTest {

    private final QpackHeaderField fooBar = new QpackHeaderField("foo", "bar");

    @Test
    public void length() throws Exception {
        QpackDecoderDynamicTable table = newTable(100);
        assertEquals(0, table.length());
        table.add(fooBar);
        assertEquals(1, table.length());
        table.clear();
        assertEquals(0, table.length());
    }

    @Test
    public void size() throws Exception {
        QpackDecoderDynamicTable table = newTable(100);
        assertEquals(0, table.size());
        QpackHeaderField entry = new QpackHeaderField("foo", "bar");
        table.add(entry);
        assertEquals(entry.size(), table.size());
        table.clear();
        assertEquals(0, table.size());
    }

    @Test
    public void getEntry() throws Exception {
        QpackDecoderDynamicTable table = newTable(100);
        QpackHeaderField entry = new QpackHeaderField("foo", "bar");
        table.add(entry);
        assertEquals(entry, table.getEntry(0));
        table.clear();

        assertThrows(QpackException.class, () -> table.getEntry(0));
    }

    @Test
    public void getEntryExceptionally() throws Exception {
        QpackDecoderDynamicTable table = newTable(1);

        assertThrows(QpackException.class, () -> table.getEntry(0));
    }

    @Test
    public void setCapacity() throws Exception {
        QpackHeaderField entry1 = new QpackHeaderField("foo", "bar");
        QpackHeaderField entry2 = new QpackHeaderField("hello", "world");
        final long size1 = entry1.size();
        final long size2 = entry2.size();
        QpackDecoderDynamicTable table = newTable(size1 + size2);
        table.add(entry1);
        table.add(entry2);
        assertEquals(2, table.length());
        assertEquals(size1 + size2, table.size());
        assertEquals(entry1, table.getEntryRelativeEncodedField(0));
        assertEquals(entry2, table.getEntryRelativeEncodedField(1));

        table.setCapacity((size1 + size2) * 2); //larger capacity
        assertEquals(2, table.length());
        assertEquals(size1 + size2, table.size());
        assertEquals(entry1, table.getEntryRelativeEncodedField(0));
        assertEquals(entry2, table.getEntryRelativeEncodedField(1));

        table.setCapacity(size2); //smaller capacity
        //entry1 will be removed
        assertEquals(1, table.length());
        assertEquals(size2, table.size());
        assertEquals(entry2, table.getEntryRelativeEncodedField(1));
        assertThrows(QpackException.class, () -> table.getEntryRelativeEncodedField(0));
        table.setCapacity(0); //clear all
        assertEquals(0, table.length());
        assertEquals(0, table.size());
    }

    @Test
    public void add() throws Exception {
        QpackDecoderDynamicTable table = newTable(100);
        assertEquals(0, table.size());
        QpackHeaderField entry1 = new QpackHeaderField("foo", "bar"); //size:3+3+32=38
        QpackHeaderField entry2 = new QpackHeaderField("hello", "world");
        table.add(entry1); //success
        assertEquals(entry1.size(), table.size());
        assertEquals(entry1, table.getEntryRelativeEncodedField(0));
        table.setCapacity(32); //entry1 is removed from table
        assertEquals(0, table.size());
        assertEquals(0, table.length());

        table.setCapacity(64);
        table.add(entry1); //success
        assertEquals(entry1.size(), table.size());
        assertEquals(1, table.length());
        assertEquals(entry1, table.getEntryRelativeEncodedField(1));
        table.add(entry2); //entry2 is added, but entry1 is removed from table
        assertEquals(entry2.size(), table.size());
        assertEquals(1, table.length());
        assertEquals(entry2, table.getEntryRelativeEncodedField(2));

        table.setCapacity(128);
        table.add(entry1); //success
        assertEquals(entry2, table.getEntryRelativeEncodedField(2));
        assertEquals(entry1, table.getEntryRelativeEncodedField(3));
    }

    @Test
    public void capacityResetKeepsAbsoluteIndices() throws Exception {
        QpackHeaderField entry1 = new QpackHeaderField("foo", "bar");
        QpackHeaderField entry2 = new QpackHeaderField("hello", "world");
        QpackDecoderDynamicTable table = newTable(64);
        table.add(entry1);
        table.setCapacity(0);
        table.setCapacity(64);
        table.add(entry2);
        assertEquals(2, table.insertCount());
        assertEquals(1, table.length());

        // Duplicate 0 and field line references must both resolve to the entry inserted last.
        assertEquals(entry2, table.getEntryRelativeEncoderInstructions(0));
        assertEquals(entry2, table.getEntryRelativeEncodedField(1));
        assertThrows(QpackException.class, () -> table.getEntryRelativeEncoderInstructions(1));
        assertThrows(QpackException.class, () -> table.getEntryRelativeEncodedField(0));
    }

    @Test
    public void reallocationKeepsAbsoluteIndices() throws Exception {
        // 6 slots, at most 2 entries of this size.
        QpackDecoderDynamicTable table = newTable(100);
        QpackHeaderField[] entries = new QpackHeaderField[9];
        for (int i = 0; i < entries.length; i++) {
            entries[i] = new QpackHeaderField("foo" + i, "bar");
            table.add(entries[i]);
        }
        // The last entries wrapped around the end of the array.
        assertEquals(2, table.length());
        verifyLastEntries(table, entries, 2);

        // Grow the array.
        table.setCapacity(1000);
        verifyLastEntries(table, entries, 2);
        QpackHeaderField added = new QpackHeaderField("foo9", "bar");
        table.add(added);
        assertEquals(added, table.getEntryRelativeEncoderInstructions(0));
        assertEquals(added, table.getEntryRelativeEncodedField(9));
        assertEquals(entries[8], table.getEntryRelativeEncoderInstructions(1));

        // Shrink the array.
        table.setCapacity(70);
        assertEquals(1, table.length());
        assertEquals(added, table.getEntryRelativeEncoderInstructions(0));
        assertEquals(added, table.getEntryRelativeEncodedField(9));
        assertThrows(QpackException.class, () -> table.getEntryRelativeEncodedField(8));
    }

    @Test
    public void getEntryRelativeEncodedFieldOutOfRange() throws Exception {
        QpackDecoderDynamicTable table = newTable(64);
        assertThrows(QpackException.class, () -> table.getEntryRelativeEncodedField(0));
        table.add(fooBar);
        assertEquals(fooBar, table.getEntryRelativeEncodedField(0));
        assertThrows(QpackException.class, () -> table.getEntryRelativeEncodedField(-1));
        assertThrows(QpackException.class, () -> table.getEntryRelativeEncodedField(1));
        // Evicted entries can not be referenced anymore.
        QpackHeaderField other = new QpackHeaderField("hello", "world");
        table.add(other);
        assertThrows(QpackException.class, () -> table.getEntryRelativeEncodedField(0));
        assertEquals(other, table.getEntryRelativeEncodedField(1));
    }

    private static void verifyLastEntries(QpackDecoderDynamicTable table, QpackHeaderField[] entries, int count)
            throws QpackException {
        for (int i = 0; i < count; i++) {
            int absoluteIndex = entries.length - 1 - i;
            assertEquals(entries[absoluteIndex], table.getEntryRelativeEncoderInstructions(i));
            assertEquals(entries[absoluteIndex], table.getEntryRelativeEncodedField(absoluteIndex));
        }
    }

    private static QpackDecoderDynamicTable newTable(long capacity) throws QpackException {
        QpackDecoderDynamicTable table = new QpackDecoderDynamicTable();
        table.setCapacity(capacity);
        return table;
    }
}
