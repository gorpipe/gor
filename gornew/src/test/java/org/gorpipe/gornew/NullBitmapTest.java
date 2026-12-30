package org.gorpipe.gornew;

import org.gorpipe.gornew.api.NullBitmap;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class NullBitmapTest {

    @Test
    public void setAndRead() {
        NullBitmap b = new NullBitmap(100);
        assertFalse(b.anyNull());
        b.setNull(0);
        b.setNull(63);
        b.setNull(64);
        b.setNull(99);
        assertTrue(b.isNull(0));
        assertTrue(b.isNull(63));
        assertTrue(b.isNull(64));
        assertTrue(b.isNull(99));
        assertFalse(b.isNull(1));
        assertFalse(b.isNull(50));
        assertTrue(b.anyNull());
    }

    @Test
    public void clearResets() {
        NullBitmap b = new NullBitmap(10);
        b.setNull(3);
        b.clear();
        assertFalse(b.anyNull());
    }
}
