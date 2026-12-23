package org.gorpipe.gornew;

import org.gorpipe.gor.model.GenomicIteratorBase;
import org.gorpipe.gor.model.Row;
import org.gorpipe.gor.model.RowBase;
import org.gorpipe.gornew.adapters.OldGenomicIteratorDataSource;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.junit.Test;

import java.util.Iterator;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Regression test for OldGenomicIteratorDataSource. It parsed every declared numeric cell with
 * Double.parseDouble and never set a null bit, so an empty cell in a D-typed column threw
 * NumberFormatException mid-scan — while the native TsvFileDataSource reads the same input as
 * null. The two readers have to agree.
 */
public class OldGenomicIteratorAdapterTest {

    @Test
    public void emptyNumericCellReadsAsNull() {
        var src = new OldGenomicIteratorDataSource("test", new StubIterator(
                "Chrom\tPos\tScore",
                new String[]{"S", "I", "D"},
                List.of("chr1\t100\t1.5", "chr1\t200\t", "chr1\t300\t2.5")));

        assertEquals(DataType.DOUBLE, src.schema().field(2).type());

        RecordBatch b = single(src);
        assertEquals(3, b.rowCount());
        assertFalse(b.column(2).isNull(0));
        assertEquals(1.5, b.column(2).getDouble(0), 1e-9);
        assertTrue("empty Score cell must read as null", b.column(2).isNull(1));
        assertFalse(b.column(2).isNull(2));
        assertEquals(2.5, b.column(2).getDouble(2), 1e-9);
    }

    @Test
    public void emptyIntCellReadsAsNull() {
        var src = new OldGenomicIteratorDataSource("test", new StubIterator(
                "Chrom\tPos\tDepth",
                new String[]{"S", "I", "I"},
                List.of("chr1\t100\t7", "chr1\t200\t")));

        RecordBatch b = single(src);
        assertEquals(2, b.rowCount());
        assertEquals(7, b.column(2).getInt(0));
        assertTrue("empty Depth cell must read as null", b.column(2).isNull(1));
    }

    @Test
    public void emptyStringCellReadsAsNull() {
        var src = new OldGenomicIteratorDataSource("test", new StubIterator(
                "Chrom\tPos\tName",
                new String[]{"S", "I", "S"},
                List.of("chr1\t100\tabc", "chr1\t200\t")));

        RecordBatch b = single(src);
        assertEquals(2, b.rowCount());
        assertEquals("abc", b.column(2).getString(0));
        assertTrue(b.column(2).isNull(1));
    }

    private static RecordBatch single(OldGenomicIteratorDataSource src) {
        try (CloseableBatchIterator it = src.partitions().get(0).scan(List.of())) {
            assertTrue(it.hasNext());
            return it.next();
        }
    }

    /** Minimal GenomicIterator over a fixed list of tab-separated lines. */
    private static final class StubIterator extends GenomicIteratorBase {
        private final Iterator<String> lines;

        StubIterator(String header, String[] types, List<String> rows) {
            setHeader(header);
            setTypes(types);
            this.lines = rows.iterator();
        }

        @Override
        public boolean hasNext() {
            return lines.hasNext();
        }

        @Override
        public Row next() {
            return new RowBase(lines.next());
        }

        @Override
        public boolean seek(String chr, int pos) {
            return false;
        }

        @Override
        public void close() {
        }
    }
}
