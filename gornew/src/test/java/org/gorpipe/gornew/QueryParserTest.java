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
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.api.SupportsRangePushdown;
import org.gorpipe.gornew.logical.BinaryExpr;
import org.gorpipe.gornew.logical.BinaryOp;
import org.gorpipe.gornew.logical.Column;
import org.gorpipe.gornew.logical.Limit;
import org.gorpipe.gornew.logical.Literal;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.OldCommand;
import org.gorpipe.gornew.logical.Projection;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.logical.Selection;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.support.TestSources;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class QueryParserTest {

    private final ExecutionContext ctx = new ExecutionContext() {
        @Override
        public Path projectRoot() {
            return Paths.get(".");
        }

        @Override
        public int parallelism() {
            return 1;
        }

        @Override
        public String queryId() {
            return "test";
        }

        @Override
        public DataSource open(String path) {
            return TestSources.sampleGor();
        }
    };

    @Test
    public void parsesGorTop() {
        LogicalPlan plan = new QueryParser(ctx).parse("gor sample.gor | top 5");
        assertTrue(plan instanceof Limit);
        assertEquals(5L, ((Limit) plan).n());
    }

    @Test
    public void parsesWhereWithEquality() {
        LogicalPlan plan = new QueryParser(ctx).parse("gor sample.gor | where chrom = 'chr1'");
        assertTrue(plan instanceof Selection);
        Selection sel = (Selection) plan;
        BinaryExpr b = (BinaryExpr) sel.predicate();
        assertEquals(BinaryOp.EQ, b.op());
        assertEquals("chrom", ((Column) b.left()).name());
        assertEquals("chr1", ((Literal) b.right()).value());
    }

    @Test
    public void parsesWhereWithAnd() {
        LogicalPlan plan = new QueryParser(ctx).parse("gor sample.gor | where chrom = 'chr1' and pos > 100");
        assertTrue(plan instanceof Selection);
        Selection sel = (Selection) plan;
        BinaryExpr b = (BinaryExpr) sel.predicate();
        assertEquals(BinaryOp.AND, b.op());
    }

    @Test
    public void parsesSelect() {
        LogicalPlan plan = new QueryParser(ctx).parse("gor sample.gor | select Chrom,Pos,Ref");
        assertTrue(plan instanceof Projection);
        assertEquals(3, ((Projection) plan).columns().size());
    }

    @Test
    public void parsesPipeline() {
        LogicalPlan plan = new QueryParser(ctx)
                .parse("gor sample.gor | where pos > 100 | top 2 | select Chrom,Pos");
        assertTrue(plan instanceof Projection);
    }

    @Test
    public void parsesPOptionWithRange() {
        LogicalPlan plan = new QueryParser(ctx).parse("gor sample.gor -p chr1:100-200");
        assertTrue(plan instanceof Scan);
        assertEquals("sample.gor", ((Scan) plan).path());
    }

    @Test
    public void parsePRangeChromOnly() {
        var r = QueryParser.parseRange("chr1");
        assertEquals("chr1", r.chrom());
        assertEquals(0, r.start());
        assertEquals(Integer.MAX_VALUE, r.stop());
    }

    @Test
    public void parsePRangeChromStartOpen() {
        var r = QueryParser.parseRange("chr1:1000-");
        assertEquals("chr1", r.chrom());
        assertEquals(1000, r.start());
        assertEquals(Integer.MAX_VALUE, r.stop());
    }

    @Test
    public void parsePRangeChromStartStop() {
        var r = QueryParser.parseRange("chr1:1000-2000");
        assertEquals("chr1", r.chrom());
        assertEquals(1000, r.start());
        assertEquals(2000, r.stop());
    }

    @Test
    public void parsePRangeSinglePoint() {
        var r = QueryParser.parseRange("chr2:150");
        assertEquals("chr2", r.chrom());
        assertEquals(150, r.start());
        assertEquals(150, r.stop());
    }

    @Test
    public void parsePRangeMSuffix() {
        var r = QueryParser.parseRange("chr1:1m-2m");
        assertEquals(1_000_000, r.start());
        assertEquals(2_000_000, r.stop());
    }

    @Test
    public void parsePRangeRejectsBadFormat() {
        assertThrows(IllegalArgumentException.class, () -> QueryParser.parseRange("chr1:1-2-3-4"));
    }

    @Test
    public void parsePRangeRejectsStopBeforeStart() {
        assertThrows(IllegalArgumentException.class, () -> QueryParser.parseRange("chr1:2000-1000"));
    }

    @Test
    public void rejectsPWithoutValue() {
        assertThrows(IllegalArgumentException.class,
                () -> new QueryParser(ctx).parse("gor sample.gor -p"));
    }

    @Test
    public void executesGorWithPRangeFiltersRows() {
        ExecutionContext memCtx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "test"; }
            public DataSource open(String path) { return TestSources.sampleGor(); }
        };
        // sampleGor() rows: chr1@100, chr1@200, chr1@300, chr2@50, chr2@150
        List<String> rows = run(memCtx, "gor sample.gor -p chr1:100-200");
        assertEquals(2, rows.size());
        assertTrue(rows.get(0).startsWith("chr1\t100"));
        assertTrue(rows.get(1).startsWith("chr1\t200"));
    }

    @Test
    public void executesGorWithPSinglePosition() {
        ExecutionContext memCtx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "test"; }
            public DataSource open(String path) { return TestSources.sampleGor(); }
        };
        List<String> rows = run(memCtx, "gor sample.gor -p chr2:50");
        assertEquals(1, rows.size());
        assertTrue(rows.get(0).startsWith("chr2\t50"));
    }

    @Test
    public void pChromPushesRangeAndStopsAtChromosomeEnd() {
        // Source implements SupportsRangePushdown — like a seek-capable file. With -p chr1,
        // only the chr1 batch should ever be touched.
        AtomicInteger batchesRead = new AtomicInteger();
        AtomicInteger pushRangeCalls = new AtomicInteger();
        DataSource seekable = seekableMultiBatchSource(batchesRead, pushRangeCalls);
        ExecutionContext memCtx = new ExecutionContext() {
            public java.nio.file.Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "test"; }
            public DataSource open(String path) { return seekable; }
        };
        List<String> rows = run(memCtx, "gor sample.gor -p chr1");
        assertEquals(3, rows.size());
        assertTrue(rows.get(0).startsWith("chr1\t100"));
        assertTrue(rows.get(2).startsWith("chr1\t300"));
        assertEquals("range was pushed to source", 1, pushRangeCalls.get());
        assertEquals("only the chr1 batch was read", 1, batchesRead.get());
    }

    @Test
    public void pChromStopsAtChromosomeEndForNonSeekableSource() {
        // No range pushdown — early termination must still prevent chr2 rows from leaking through.
        ExecutionContext memCtx = new ExecutionContext() {
            public java.nio.file.Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "test"; }
            public DataSource open(String path) { return TestSources.sampleGor(); }
        };
        List<String> rows = run(memCtx, "gor sample.gor -p chr1");
        assertEquals(3, rows.size());
        for (String r : rows) assertTrue(r, r.startsWith("chr1\t"));
    }

    private static DataSource seekableMultiBatchSource(AtomicInteger batchesRead, AtomicInteger pushRangeCalls) {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT)));
        RecordBatch chr1 = RecordBatch.of(schema, List.of(
                (ColumnVector) new StringColumn(new String[]{"chr1", "chr1", "chr1"}),
                new IntColumn(new int[]{100, 200, 300})), 3);
        RecordBatch chr2 = RecordBatch.of(schema, List.of(
                (ColumnVector) new StringColumn(new String[]{"chr2", "chr2"}),
                new IntColumn(new int[]{50, 150})), 2);
        List<RecordBatch> all = List.of(chr1, chr2);
        return new SeekableSource(schema, all, batchesRead, pushRangeCalls);
    }

    private static final class SeekableSource implements DataSource, SupportsRangePushdown {
        private final Schema schema;
        private final List<RecordBatch> batches;
        private final AtomicInteger batchesRead;
        private final AtomicInteger pushRangeCalls;
        private String chrom;
        private int stop = Integer.MAX_VALUE;

        SeekableSource(Schema schema, List<RecordBatch> batches, AtomicInteger batchesRead, AtomicInteger pushRangeCalls) {
            this.schema = schema;
            this.batches = batches;
            this.batchesRead = batchesRead;
            this.pushRangeCalls = pushRangeCalls;
        }

        @Override public Schema schema() { return schema; }

        @Override
        public DataSource withRange(String c, int start, int sp) {
            pushRangeCalls.incrementAndGet();
            SeekableSource view = new SeekableSource(schema, batches, batchesRead, pushRangeCalls);
            view.chrom = c;
            view.stop = sp;
            return view;
        }

        @Override
        public List<Partition> partitions() {
            return List.of(new Partition() {
                public Schema schema() { return schema; }
                public CloseableBatchIterator scan(List<String> projection) {
                    return new CloseableBatchIterator() {
                        int i = filterStart();
                        public boolean hasNext() {
                            // Stop scanning once we hit a batch whose first row is past the target chrom.
                            if (i >= batches.size()) return false;
                            if (chrom == null) return true;
                            String first = batches.get(i).column(0).getString(0);
                            return chrom.equals(first);
                        }
                        public RecordBatch next() {
                            batchesRead.incrementAndGet();
                            return batches.get(i++);
                        }
                        public void close() {}
                    };
                }
            });
        }

        private int filterStart() {
            if (chrom == null) return 0;
            for (int i = 0; i < batches.size(); i++) {
                if (chrom.equals(batches.get(i).column(0).getString(0))) return i;
            }
            return batches.size();
        }
    }

    @Test
    public void executesGorWithPChromOnly() {
        ExecutionContext memCtx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "test"; }
            public DataSource open(String path) { return TestSources.sampleGor(); }
        };
        List<String> rows = run(memCtx, "gor sample.gor -p chr2");
        assertEquals(2, rows.size());
        assertTrue(rows.get(0).startsWith("chr2\t50"));
        assertTrue(rows.get(1).startsWith("chr2\t150"));
    }

    @Test
    public void unknownCommandProducesOldCommandNode() {
        ExecutionContext memCtx = new ExecutionContext() {
            public java.nio.file.Path projectRoot() { return java.nio.file.Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String p) {
                return new org.gorpipe.gornew.sources.MemoryDataSource(
                    Schema.ordered(java.util.List.of(
                        new Field("Chrom", DataType.STRING),
                        new Field("Pos", DataType.INT))),
                    java.util.List.of());
            }
        };
        var plan = new QueryParser(memCtx).parse("gor x | rename Chrom Chr");
        assertTrue(plan instanceof OldCommand);
        var oc = (OldCommand) plan;
        assertEquals("rename", oc.commandName());
    }

    private static List<String> run(ExecutionContext ctx, String query) {
        var logical = new QueryParser(ctx).parse(query);
        var optimized = Optimizer.defaults().optimize(logical);
        PhysicalPlan physical = new QueryPlanner().plan(optimized);
        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                RecordBatch b = it.next();
                for (int r = 0; r < b.rowCount(); r++) {
                    StringBuilder sb = new StringBuilder();
                    for (int c = 0; c < b.schema().size(); c++) {
                        if (c > 0) sb.append('\t');
                        if (!b.column(c).isNull(r)) sb.append(b.column(c).getString(r));
                    }
                    out.add(sb.toString());
                }
            }
        }
        return out;
    }

    /** SELECT's options are old gorpipe's, which is not here; read natively they were taken for columns. */
    @Test
    public void selectWithOptionsIsLeftToOldGorpipe() {
        assertTrue(new QueryParser(ctx).parse("gor sample.gor | select 1-2,Ref").explainTree().contains("Projection"));
        for (String q : List.of("gor sample.gor | select Chrom,Pos -s", "gor sample.gor | select Chrom,Pos,Ref -sort")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> new QueryParser(ctx).parse(q));
            assertTrue(q + ": " + e.getMessage(), e.getMessage().contains("implemented natively"));
        }
    }
}
