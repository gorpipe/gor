package org.gorpipe.gornew;

import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.StringColumn;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ColumnVectorTest {

    @Test
    public void stringColumnTypedAccess() {
        StringColumn c = new StringColumn(new String[]{"42", "7"});
        assertEquals("42", c.getString(0));
        assertEquals(42, c.getInt(0));
        assertEquals(7.0, c.getDouble(1), 0);
    }

    @Test
    public void intColumnTypedAccess() {
        IntColumn c = new IntColumn(new int[]{1, 2, 3});
        assertEquals(3, c.size());
        assertEquals("2", c.getString(1));
        assertEquals(3.0, c.getDouble(2), 0);
    }

    @Test
    public void doubleColumnWithNulls() {
        NullBitmap nb = new NullBitmap(3);
        nb.setNull(1);
        DoubleColumn c = new DoubleColumn(new double[]{1.5, 0.0, 2.5}, nb);
        assertEquals(1.5, c.getDouble(0), 0);
        assertTrue(c.isNull(1));
        assertEquals(2.5, c.getDouble(2), 0);
    }
}
