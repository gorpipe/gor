package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.RecordBatch;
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

public class JoinTest {

    static Schema schema(String... extraCols) {
        List<Field> f = new ArrayList<>();
        f.add(new Field("Chrom", DataType.STRING));
        f.add(new Field("Pos", DataType.INT));
        for (String c : extraCols) f.add(new Field(c, DataType.STRING));
        return Schema.ordered(f);
    }

    static MemoryDataSource src(Schema s, String[][] rows) {
        int nc = s.size();
        int nr = rows.length;
        String[] chroms = new String[nr];
        int[] poses = new int[nr];
        String[][] extraCols = new String[nc - 2][nr];
        for (int r = 0; r < nr; r++) {
            chroms[r] = rows[r][0];
            poses[r] = Integer.parseInt(rows[r][1]);
            for (int c = 2; c < nc; c++) extraCols[c - 2][r] = rows[r][c];
        }
        List<ColumnVector> cvs = new ArrayList<>();
        cvs.add(new StringColumn(chroms));
        cvs.add(new IntColumn(poses));
        for (int c = 0; c < nc - 2; c++) cvs.add(new StringColumn(extraCols[c]));
        return new MemoryDataSource(s, List.of(RecordBatch.of(s, cvs, nr)));
    }

    static List<String> run(ExecutionContext ctx, String query) {
        var logical  = new QueryParser(ctx).parse(query);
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

    @Test
    public void innerJoinMatchingRows() {
        Schema ls = schema("Val");
        Schema rs = schema("Score");
        MemoryDataSource left = src(ls, new String[][]{
            {"chr1", "100", "A"}, {"chr1", "200", "B"}, {"chr1", "300", "C"}
        });
        MemoryDataSource right = src(rs, new String[][]{
            {"chr1", "100", "10"}, {"chr1", "300", "30"}
        });
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return path.equals("L") ? left : right; }
        };
        List<String> rows = run(ctx, "gor L | join -snpsnp R");
        assertEquals(2, rows.size());
        assertEquals("chr1\t100\tA\t10", rows.get(0));
        assertEquals("chr1\t300\tC\t30", rows.get(1));
    }

    @Test
    public void leftJoinKeepsUnmatched() {
        Schema ls = schema("Val");
        Schema rs = schema("Score");
        MemoryDataSource left = src(ls, new String[][]{
            {"chr1", "100", "A"}, {"chr1", "200", "B"}
        });
        MemoryDataSource right = src(rs, new String[][]{
            {"chr1", "100", "10"}
        });
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return path.equals("L") ? left : right; }
        };
        List<String> rows = run(ctx, "gor L | leftjoin -snpsnp R");
        assertEquals(2, rows.size());
        assertEquals("chr1\t100\tA\t10", rows.get(0));
        assertEquals("chr1\t200\tB\t", rows.get(1));
    }

    @Test
    public void innerJoinCrossProduct() {
        Schema ls = schema("Val");
        Schema rs = schema("Score");
        MemoryDataSource left = src(ls, new String[][]{
            {"chr1", "100", "A"}, {"chr1", "100", "B"}
        });
        MemoryDataSource right = src(rs, new String[][]{
            {"chr1", "100", "X"}, {"chr1", "100", "Y"}
        });
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return path.equals("L") ? left : right; }
        };
        List<String> rows = run(ctx, "gor L | join -snpsnp R");
        assertEquals(4, rows.size()); // 2x2 cross-product
    }

    @Test
    public void innerJoinSamePosition() {
        // JoinExec buffers all right rows at a key and cross-products them with each
        // left row at the same key. Two right rows at chr1:100 matched against one
        // left row at chr1:100 should yield 2 output rows.
        Schema ls = schema("Val");
        Schema rs = schema("Score");
        MemoryDataSource left = src(ls, new String[][]{
            {"chr1", "100", "A"}
        });
        MemoryDataSource right = src(rs, new String[][]{
            {"chr1", "100", "X"}, {"chr1", "100", "Y"}
        });
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return path.equals("L") ? left : right; }
        };
        List<String> rows = run(ctx, "gor L | join -snpsnp R");
        assertEquals(2, rows.size());
        assertEquals("chr1\t100\tA\tX", rows.get(0));
        assertEquals("chr1\t100\tA\tY", rows.get(1));
    }

    /**
     * A JOIN gornew does not run natively is left to old gorpipe, which is not here, so it is
     * refused rather than run some other way: read natively, its options were taken for the
     * right file's name, and a -snpseg, -ic or -f join answered as a plain -snpsnp one. The
     * options of segment joins gornew runs are in {@code SegJoinTest}.
     */
    @Test
    public void joinsGornewDoesNotRunAreLeftToOldGorpipe() {
        MemoryDataSource src = new MemoryDataSource(schema("A"), List.of());
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String path) { return src; }
        };
        for (String q : List.of("gor L | join R", "gor L | join -snpseg -ir R", "gor L | join -snpseg -t R",
                "gor L | join -snpseg -p chr1 R", "gor L | join -segvar R", "gor L | join -segseg -lstop 3 R",
                "gor L | join -snpseg -i -l R", "gor L | join -snpsnp -xl A R", "gor L | leftjoin R",
                "gor L | join -snpsnp R S")) {
            try {
                run(ctx, q);
                org.junit.Assert.fail(q + " ran natively");
            } catch (IllegalArgumentException expected) {
                org.junit.Assert.assertTrue(q + ": " + expected.getMessage(),
                        expected.getMessage().contains("implemented natively"));
            }
        }
    }
}
