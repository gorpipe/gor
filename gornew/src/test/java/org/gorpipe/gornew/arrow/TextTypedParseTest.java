package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.VarCharVector;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * Text standing in for a numeric column reads as the numbers it spells, however often it is read,
 * and a cell that spells no number is an error only when that cell is read.
 */
public class TextTypedParseTest {

    @Test
    public void integersReadAsTheirValuesAndABadCellFailsOnlyWhenRead() {
        try (BufferAllocator allocator = new RootAllocator();
             VarCharVector v = vector(allocator, "12", "x", "-7", "3.0", null, "+5")) {
            ColumnVector c = ArrowColumns.text(DataType.LONG, v);
            for (int pass = 0; pass < 2; pass++) {
                assertEquals(12L, c.getLong(0));
                assertEquals(-7L, c.getLong(2));
                // A whole number in decimal form, as a value through a double column arrives.
                assertEquals(3L, c.getLong(3));
                assertTrue(c.isNull(4));
                assertEquals(5, c.getInt(5));
                assertThrows(NumberFormatException.class, () -> c.getLong(1));
            }
            assertEquals("3.0", c.getString(3));
        }
    }

    @Test
    public void decimalsReadAsTheirValuesAndKeepTheirSpelling() {
        try (BufferAllocator allocator = new RootAllocator();
             VarCharVector v = vector(allocator, "1.50", "abc", "-2e3", "7", null)) {
            ColumnVector c = ArrowColumns.text(DataType.DOUBLE, v);
            for (int pass = 0; pass < 2; pass++) {
                assertEquals(1.5, c.getDouble(0), 0);
                assertEquals(-2000.0, c.getDouble(2), 0);
                assertEquals(7.0, c.getDouble(3), 0);
                // An empty cell reads as NaN as a decimal, as old gorpipe reads it.
                assertTrue(Double.isNaN(c.getDouble(4)));
                assertThrows(NumberFormatException.class, () -> c.getDouble(1));
            }
            assertEquals("1.50", c.getString(0));
            // Read as an integer too: each kind is parsed on its own.
            assertEquals(7L, c.getLong(3));
        }
    }

    private static VarCharVector vector(BufferAllocator allocator, String... cells) {
        VarCharVector v = new VarCharVector("v", allocator);
        v.allocateNew();
        for (int i = 0; i < cells.length; i++) {
            if (cells[i] == null) v.setNull(i);
            else v.setSafe(i, cells[i].getBytes(StandardCharsets.UTF_8));
        }
        v.setValueCount(cells.length);
        return v;
    }
}
