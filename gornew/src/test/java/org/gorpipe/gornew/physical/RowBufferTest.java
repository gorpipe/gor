package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A buffer emptied with {@link RowBuffer#clear()} and filled again must not show the nulls of the
 * rows it held before — whether the next fill is shorter or longer than the last, and however far
 * the buffer grew in between.
 */
public class RowBufferTest {

    private static final Schema SCHEMA = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING), new Field("Pos", DataType.INT),
            new Field("N", DataType.INT)));

    @Test
    public void rowsWrittenAfterAClearAreNotNullBecauseEarlierRowsWere() {
        RowBuffer buf = new RowBuffer(SCHEMA, 1);
        fill(buf, 5000, true);
        buf.clear();
        assertEquals(0, buf.size());
        fill(buf, 3, false);
        for (int r = 0; r < 3; r++) {
            assertFalse("row " + r, buf.isNull(2, r));
            assertEquals(r, buf.getInt(2, r));
        }
    }

    @Test
    public void aLongerFillAfterAShortOneSeesNoStaleNulls() {
        RowBuffer buf = new RowBuffer(SCHEMA, 1);
        for (int round = 0; round < 50; round++) {
            fill(buf, 1 + round % 3, true);
            buf.clear();
        }
        fill(buf, 3000, false);
        for (int r = 0; r < 3000; r++) assertFalse("row " + r, buf.isNull(2, r));
    }

    @Test
    public void nullsWrittenAfterAClearAreStillNulls() {
        RowBuffer buf = new RowBuffer(SCHEMA, 1);
        fill(buf, 100, false);
        buf.clear();
        fill(buf, 100, true);
        for (int r = 0; r < 100; r++) assertTrue("row " + r, buf.isNull(2, r));
    }

    private static void fill(RowBuffer buf, int rows, boolean nulls) {
        for (int i = 0; i < rows; i++) {
            int r = buf.addRow();
            buf.setString(0, r, "chr1");
            buf.setInt(1, r, i);
            if (nulls) buf.setNull(2, r);
            else buf.setInt(2, r, i);
        }
    }
}
