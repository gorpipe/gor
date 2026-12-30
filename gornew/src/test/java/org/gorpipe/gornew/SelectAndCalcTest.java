package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * SELECT narrowing the columns and CALC widening them, in both orders.
 *
 * The two interact through projection pushdown, which decides what the scan actually reads. The
 * rule used to stop at a calc, so {@code calc ... | select ...} read every column of the file no
 * matter how few the query kept — correct, but the pruning that makes a wide file cheap did not
 * happen. These pin both the values and what reaches the scan.
 */
public class SelectAndCalcTest {

    private static final Schema SCHEMA = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Ref", DataType.STRING),
            new Field("Gene", DataType.STRING),
            new Field("Count", DataType.INT)));

    @Test
    public void selectThenCalc() {
        assertEquals(List.of("chr1\t10\t5\t10", "chr1\t20\t7\t14"),
                run("gor x | select Chrom,Pos,Count | calc Twice Count * 2"));
    }

    @Test
    public void calcThenSelect() {
        assertEquals(List.of("chr1\t10\t10", "chr1\t20\t14"),
                run("gor x | calc Twice Count * 2 | select Chrom,Pos,Twice"));
    }

    @Test
    public void calcThenSelectDroppingTheCalculatedColumn() {
        // The calc still has to run — its input column is read — but its output is not kept.
        assertEquals(List.of("chr1\t10\tBRCA1", "chr1\t20\tBRCA2"),
                run("gor x | calc Twice Count * 2 | select Chrom,Pos,Gene"));
    }

    @Test
    public void severalCalcsThenSelect() {
        assertEquals(List.of("chr1\t10\t10\t15", "chr1\t20\t14\t21"),
                run("gor x | calc Twice Count * 2 | calc Thrice Count * 3"
                        + " | select Chrom,Pos,Twice,Thrice"));
    }

    @Test
    public void selectThenCalcOverATextColumn() {
        // Coerced arithmetic: Ref is text, so the result is a double.
        assertEquals(List.of("chr1\t10\tA\t", "chr1\t20\tC\t"),
                run("gor x | select Chrom,Pos,Ref | calc Score Pos * 0 | select Chrom,Pos,Ref,Score")
                        .stream().map(r -> r.substring(0, r.lastIndexOf('\t') + 1)).toList());
    }

    @Test
    public void aSelectAboveACalcPrunesWhatTheScanReads() {
        RecordingSource source = new RecordingSource();

        run(source, "gor x | calc Twice Count * 2 | select Chrom,Pos,Twice");

        // Gene and Ref are read by nothing, so the scan must not be asked for them.
        assertEquals(List.of("Chrom", "Pos", "Count"), source.projection);
    }

    @Test
    public void theCalcsOwnInputSurvivesPruning() {
        RecordingSource source = new RecordingSource();

        // Count appears nowhere in the select, but the calc reads it.
        run(source, "gor x | calc Twice Count * 2 | select Chrom,Twice");

        assertTrue("the calc's input column was pruned away: " + source.projection,
                source.projection.contains("Count"));
    }

    // --- helpers ---

    private static List<String> run(String query) {
        return run(new RecordingSource(), query);
    }

    private static List<String> run(DataSource source, String query) {
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "select-calc"; }
            public DataSource open(String p) { return source; }
        };
        var logical = new QueryParser(ctx).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    for (int r = 0; r < b.rowCount(); r++) {
                        sb.setLength(0);
                        for (int c = 0; c < b.schema().size(); c++) {
                            if (c > 0) sb.append('\t');
                            b.column(c).appendTo(sb, r);
                        }
                        out.add(sb.toString());
                    }
                }
            }
        }
        return out;
    }

    /** A source that remembers which columns the scan asked for. */
    private static final class RecordingSource implements DataSource {

        private final MemoryDataSource delegate = table();
        private List<String> projection = List.of();

        @Override
        public Schema schema() {
            return SCHEMA;
        }

        @Override
        public List<Partition> partitions() {
            Partition inner = delegate.partitions().get(0);
            return List.of(new Partition() {
                @Override
                public Schema schema() {
                    return inner.schema();
                }

                @Override
                public CloseableBatchIterator scan(List<String> cols) {
                    projection = List.copyOf(cols);
                    return inner.scan(cols);
                }

                @Override
                public CloseableBatchIterator scan(List<String> cols, RowModel model) {
                    projection = List.copyOf(cols);
                    return inner.scan(cols, model);
                }
            });
        }
    }

    private static MemoryDataSource table() {
        RecordBatch batch = RecordBatch.of(SCHEMA,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1", "chr1"}),
                        new IntColumn(new int[]{10, 20}),
                        new StringColumn(new String[]{"A", "C"}),
                        new StringColumn(new String[]{"BRCA1", "BRCA2"}),
                        new IntColumn(new int[]{5, 7})),
                2);
        return new MemoryDataSource(SCHEMA, List.of(batch));
    }
}
