package org.gorpipe.gornew;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.arrow.ArrowRowModel;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The allocation-free accessors have to agree with the String-based ones they exist to avoid.
 *
 * {@code appendTo} and {@code compareString} let a byte-backed column render and order values
 * without materializing Strings; if they disagreed with {@code getString} the saving would be
 * bought with wrong output.
 */
public class ColumnAccessorTest {

    private static final Schema SCHEMA = Schema.of(List.of(
            new Field("S", DataType.STRING),
            new Field("I", DataType.INT),
            new Field("L", DataType.LONG),
            new Field("D", DataType.DOUBLE),
            new Field("B", DataType.BOOLEAN)));

    /** Plain ASCII, text needing the UTF-8 decoder, an empty string, and a null. */
    private static final String[] STRINGS = {"chr1", "naïve—ünïcode", "", null};

    @Test
    public void appendToMatchesGetStringOnHeap() {
        assertAppendMatches(RowModels.defaultModel());
    }

    @Test
    public void appendToMatchesGetStringOnArrow() {
        ArrowRowModel model = new ArrowRowModel();
        try {
            assertAppendMatches(model);
        } finally {
            model.close();
        }
    }

    @Test
    public void compareStringMatchesGetStringOnHeap() {
        assertCompareMatches(RowModels.defaultModel());
    }

    @Test
    public void compareStringMatchesGetStringOnArrow() {
        ArrowRowModel model = new ArrowRowModel();
        try {
            assertCompareMatches(model);
        } finally {
            model.close();
        }
    }

    @Test
    public void arrowRendersWithoutGoingThroughGetString() {
        // Sanity check that the Arrow view is actually the one under test.
        ArrowRowModel model = new ArrowRowModel();
        try (RecordBatch b = build(model)) {
            assertTrue(b.column(0).getClass().getName().contains("Arrow"));
            StringBuilder sb = new StringBuilder();
            b.column(0).appendTo(sb, 0);
            assertEquals("chr1", sb.toString());
        } finally {
            model.close();
        }
    }

    // --- helpers ---

    private void assertAppendMatches(RowModel model) {
        try (RecordBatch b = build(model)) {
            for (int c = 0; c < SCHEMA.size(); c++) {
                ColumnVector v = b.column(c);
                for (int r = 0; r < STRINGS.length; r++) {
                    StringBuilder sb = new StringBuilder("prefix:");
                    v.appendTo(sb, r);
                    String viaAppend = sb.substring("prefix:".length());
                    String expected = v.isNull(r) ? "" : v.getString(r);
                    assertEquals("column " + c + " row " + r + " under " + model.name(),
                            expected, viaAppend);
                }
            }
        }
    }

    private void assertCompareMatches(RowModel model) {
        try (RecordBatch b = build(model)) {
            ColumnVector v = b.column(0);
            for (int i = 0; i < STRINGS.length; i++) {
                for (int j = 0; j < STRINGS.length; j++) {
                    if (v.isNull(i) || v.isNull(j)) continue;
                    int viaCompare = v.compareString(i, v, j);
                    int expected = v.getString(i).compareTo(v.getString(j));
                    assertEquals("rows " + i + " vs " + j + " under " + model.name(),
                            Integer.signum(expected), Integer.signum(viaCompare));
                }
            }
        }
    }

    private RecordBatch build(RowModel model) {
        try (RowModel.BatchBuilder b = model.newBuilder(SCHEMA, STRINGS.length)) {
            for (int r = 0; r < STRINGS.length; r++) {
                if (STRINGS[r] == null) b.setNull(0, r);
                else b.setString(0, r, STRINGS[r]);
                b.setInt(1, r, r - 1);
                b.setLong(2, r, 9_000_000_000L + r);
                b.setDouble(3, r, r + 0.5);
                b.setBoolean(4, r, r % 2 == 0);
            }
            return b.build(STRINGS.length);
        }
    }
}
