package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.logical.BinMode;
import org.gorpipe.gornew.logical.SortCol;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.physical.SortExec;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

/**
 * SORT on input already in order hands the input on as it came, as old gorpipe does; any input
 * not in order is sorted as ever. Whether it was in order must be decided exactly as the sort
 * itself orders rows, ties on position included.
 */
public class SortInOrderTest {

    private final ExecutionContext ctx = new ExecutionContext() {
        public Path projectRoot() { return Paths.get("."); }
        public int parallelism() { return 1; }
        public String queryId() { return "sort-in-order"; }
        public DataSource open(String path) { return null; }
    };

    private static final Schema SCHEMA = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING), new Field("Pos", DataType.INT),
            new Field("Val", DataType.STRING)));

    @Test
    public void inputInOrderComesBackAsTheSameBatches() {
        List<RecordBatch> in = List.of(
                batch(new String[]{"chr1", "chr1"}, new int[]{10, 20}, new String[]{"a", "b"}),
                batch(new String[]{"chr1", "chr2"}, new int[]{30, 5}, new String[]{"c", "d"}));
        List<RecordBatch> out = new ArrayList<>();
        try (CloseableBatchIterator it = new SortExec(plan(in), SCHEMA).execute(ctx)) {
            while (it.hasNext()) out.add(it.next());
        }
        assertEquals(2, out.size());
        assertSame(in.get(0), out.get(0));
        assertSame(in.get(1), out.get(1));
    }

    @Test
    public void answersAreThoseOfTheFullSort() {
        List<List<RecordBatch>> inputs = List.of(
                // in order, across batches
                List.of(batch(new String[]{"chr1", "chr1"}, new int[]{10, 20}, new String[]{"a", "b"}),
                        batch(new String[]{"chr1", "chr2"}, new int[]{30, 5}, new String[]{"c", "d"})),
                // ties on position already in text order
                List.of(batch(new String[]{"chr1", "chr1", "chr1"}, new int[]{10, 10, 10}, new String[]{"a", "b", "b"})),
                // ties on position in the wrong text order
                List.of(batch(new String[]{"chr1", "chr1", "chr1"}, new int[]{10, 10, 20}, new String[]{"b", "a", "c"})),
                // a tie across a batch boundary in the wrong order
                List.of(batch(new String[]{"chr1", "chr1"}, new int[]{5, 10}, new String[]{"a", "z"}),
                        batch(new String[]{"chr1"}, new int[]{10}, new String[]{"m"})),
                // a row out of order near the end
                List.of(batch(new String[]{"chr1", "chr1"}, new int[]{10, 20}, new String[]{"a", "b"}),
                        batch(new String[]{"chr1", "chr1"}, new int[]{30, 15}, new String[]{"c", "d"})),
                // chromosomes out of order
                List.of(batch(new String[]{"chr2", "chr1"}, new int[]{1, 1}, new String[]{"a", "b"})));
        for (List<RecordBatch> in : inputs) {
            for (List<SortCol> cols : List.of(List.<SortCol>of(),
                    List.of(new SortCol("Val", true, false)))) {
                String expected = drain(new SortExec(plan(copy(in)), SCHEMA, 1, 0, cols));
                assertEquals(in + " " + cols, expected, drain(new SortExec(plan(copy(in)), SCHEMA,
                        Integer.MAX_VALUE, 0, cols)));
            }
        }
    }

    @Test
    public void emptyValuesAndAnEmptyPositionAreOrderedAsTheSortOrdersThem() {
        NullBitmap nullPos = new NullBitmap(3);
        nullPos.setNull(1);
        NullBitmap emptyVal = new NullBitmap(3);
        emptyVal.setNull(1);
        RecordBatch b = RecordBatch.of(SCHEMA, List.of((ColumnVector)
                new StringColumn(new String[]{"chr1", "chr1", "chr1"}),
                new IntColumn(new int[]{10, 0, 20}, nullPos),
                new StringColumn(new String[]{"a", "", "b"}, emptyVal)), 3);
        String expected = drain(new SortExec(plan(List.of(b)), SCHEMA, 1));
        assertEquals(expected, drain(new SortExec(plan(List.of(b)), SCHEMA)));
    }

    private static RecordBatch batch(String[] chr, int[] pos, String[] val) {
        return RecordBatch.of(SCHEMA, List.of((ColumnVector) new StringColumn(chr),
                new IntColumn(pos), new StringColumn(val)), chr.length);
    }

    /** Heap batches are read-only and closing them frees nothing, so a run can share them. */
    private static List<RecordBatch> copy(List<RecordBatch> in) {
        return in;
    }

    private static PhysicalPlan plan(List<RecordBatch> batches) {
        return new PhysicalPlan() {
            public Schema schema() { return SCHEMA; }
            public List<PhysicalPlan> children() { return List.of(); }
            public long rowsOut() { return 0; }
            public CloseableBatchIterator execute(ExecutionContext ctx) {
                Iterator<RecordBatch> it = batches.iterator();
                return new CloseableBatchIterator() {
                    public boolean hasNext() { return it.hasNext(); }
                    public RecordBatch next() { return it.next(); }
                    public void close() {}
                };
            }
        };
    }

    private String drain(PhysicalPlan plan) {
        StringBuilder sb = new StringBuilder();
        try (CloseableBatchIterator it = plan.execute(ctx)) {
            while (it.hasNext()) {
                RecordBatch b = it.next();
                for (int r = 0; r < b.rowCount(); r++) {
                    for (int c = 0; c < b.schema().size(); c++) {
                        if (c > 0) sb.append('\t');
                        if (!b.column(c).isNull(r)) sb.append(b.column(c).getString(r));
                    }
                    sb.append('\n');
                }
            }
        }
        return sb.toString();
    }
}
