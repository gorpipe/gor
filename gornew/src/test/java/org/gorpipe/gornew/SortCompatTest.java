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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * SORT parity with old gorpipe. Old takes a bin size — {@code sort <binSize|CHROM|GENOME>} — and
 * sorts within that window, erroring when the input is misordered by more than the window.
 * gornew only had a bare, global {@code sort}. The primary key is always (chrom, pos); {@code -c}
 * columns are tie-breakers applied at equal positions, with {@code :r} reverse and {@code :n}
 * numeric, and without {@code -c} ties break on the remaining columns as text.
 */
public class SortCompatTest {

    private static final Schema SCHEMA = new Schema(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Val", DataType.STRING)), false);

    @Test
    public void sortWithBinSizeOrdersWithinTheWindow() {
        // Misordered by 200bp, well inside a 1000bp window.
        List<String> rows = run(src(
                new String[]{"chr1", "chr1", "chr1", "chr1"},
                new int[]{300, 100, 200, 400},
                new String[]{"a", "b", "c", "d"}), "gor x | sort 1000");
        assertEquals(List.of("chr1\t100\tb", "chr1\t200\tc", "chr1\t300\ta", "chr1\t400\td"), rows);
    }

    @Test
    public void sortWithBinSizeSpansChromosomes() {
        // Each chromosome's rows are contiguous and locally misordered; a chromosome change
        // flushes whatever is still held.
        List<String> rows = run(src(
                new String[]{"chr1", "chr1", "chr2", "chr2"},
                new int[]{200, 100, 50, 20},
                new String[]{"a", "c", "b", "d"}), "gor x | sort 1000");
        assertEquals(List.of("chr1\t100\tc", "chr1\t200\ta", "chr2\t20\td", "chr2\t50\tb"), rows);
    }

    @Test
    public void interleavedChromosomesAreRejected() {
        // chr1 rows after chr2 rows: old gorpipe rejects this rather than silently reordering.
        try {
            run(src(
                    new String[]{"chr1", "chr2", "chr1"},
                    new int[]{200, 50, 100},
                    new String[]{"a", "b", "c"}), "gor x | sort 1000");
            fail("expected a chromosome-order error");
        } catch (Exception e) {
            assertTrue(String.valueOf(e.getMessage()).toLowerCase().contains("order"));
        }
    }

    /**
     * The window is only exceeded once a row arrives below a position already released. Holding
     * rows until they are more than {@code window} behind the newest position seen means a late
     * row that still lands ahead of everything emitted is simply sorted into place.
     */
    @Test
    public void sortErrorsWhenInputIsMisorderedBeyondTheWindow() {
        try {
            // By the time 20000 arrives, everything up to 19900 has been released, 6000
            // included — so the trailing 200 can no longer be placed.
            run(src(
                    new String[]{"chr1", "chr1", "chr1", "chr1"},
                    new int[]{100, 6000, 20000, 200},
                    new String[]{"a", "b", "c", "d"}), "gor x | sort 100");
            fail("expected an ordering error when the input exceeds the sort window");
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage()) + String.valueOf(e.getCause());
            assertTrue("expected an order-related error, got: " + msg,
                    msg.toLowerCase().contains("order"));
        }
    }

    /** A late row that is still ahead of everything released is sorted in, not rejected. */
    @Test
    public void lateRowWithinReachIsSortedRatherThanRejected() {
        List<String> rows = run(src(
                new String[]{"chr1", "chr1", "chr1"},
                new int[]{100, 6000, 1000},
                new String[]{"a", "b", "c"}), "gor x | sort 100");
        assertEquals(List.of("chr1\t100\ta", "chr1\t1000\tc", "chr1\t6000\tb"), rows);
    }

    @Test
    public void sortGenomeIsGlobal() {
        List<String> rows = run(src(
                new String[]{"chr2", "chr1", "chr2", "chr1"},
                new int[]{50, 300, 100, 100},
                new String[]{"a", "b", "c", "d"}), "gor x | sort genome");
        assertEquals(List.of("chr1\t100\td", "chr1\t300\tb", "chr2\t50\ta", "chr2\t100\tc"), rows);
    }

    @Test
    public void sortChromSortsWithinChromosome() {
        List<String> rows = run(src(
                new String[]{"chr1", "chr1", "chr1"},
                new int[]{9000000, 100, 400000},
                new String[]{"a", "b", "c"}), "gor x | sort chrom");
        assertEquals(List.of("chr1\t100\tb", "chr1\t400000\tc", "chr1\t9000000\ta"), rows);
    }

    @Test
    public void bareSortStillWorksAsGlobalSort() {
        List<String> rows = run(src(
                new String[]{"chr2", "chr1"},
                new int[]{50, 100},
                new String[]{"a", "b"}), "gor x | sort");
        assertEquals(List.of("chr1\t100\tb", "chr2\t50\ta"), rows);
    }

    @Test
    public void tiesBreakOnRemainingColumnsByDefault() {
        List<String> rows = run(src(
                new String[]{"chr1", "chr1", "chr1"},
                new int[]{100, 100, 100},
                new String[]{"c", "a", "b"}), "gor x | sort 1000");
        assertEquals(List.of("chr1\t100\ta", "chr1\t100\tb", "chr1\t100\tc"), rows);
    }

    @Test
    public void sortColumnBreaksTiesAtEqualPositions() {
        List<String> rows = run(src(
                new String[]{"chr1", "chr1", "chr1"},
                new int[]{100, 100, 100},
                new String[]{"c", "a", "b"}), "gor x | sort 1000 -c Val");
        assertEquals(List.of("chr1\t100\ta", "chr1\t100\tb", "chr1\t100\tc"), rows);
    }

    @Test
    public void sortColumnReverseSuffix() {
        List<String> rows = run(src(
                new String[]{"chr1", "chr1", "chr1"},
                new int[]{100, 100, 100},
                new String[]{"c", "a", "b"}), "gor x | sort 1000 -c Val:r");
        assertEquals(List.of("chr1\t100\tc", "chr1\t100\tb", "chr1\t100\ta"), rows);
    }

    @Test
    public void sortColumnNumericSuffix() {
        // Lexicographically "10" < "9"; numerically it is the other way round.
        List<String> rows = run(src(
                new String[]{"chr1", "chr1", "chr1"},
                new int[]{100, 100, 100},
                new String[]{"10", "9", "2"}), "gor x | sort 1000 -c Val:n");
        assertEquals(List.of("chr1\t100\t2", "chr1\t100\t9", "chr1\t100\t10"), rows);
    }

    @Test
    public void sortColumnNumericReverseSuffix() {
        List<String> rows = run(src(
                new String[]{"chr1", "chr1", "chr1"},
                new int[]{100, 100, 100},
                new String[]{"10", "9", "2"}), "gor x | sort 1000 -c Val:rn");
        assertEquals(List.of("chr1\t100\t10", "chr1\t100\t9", "chr1\t100\t2"), rows);
    }

    @Test
    public void sortColumnsDoNotOverridePositionOrder() {
        // -c only applies at equal (chrom, pos) — it must not reorder distinct positions.
        List<String> rows = run(src(
                new String[]{"chr1", "chr1"},
                new int[]{200, 100},
                new String[]{"a", "z"}), "gor x | sort 1000 -c Val");
        assertEquals(List.of("chr1\t100\tz", "chr1\t200\ta"), rows);
    }

    @Test
    public void multipleSortColumns() {
        Schema schema = new Schema(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("A", DataType.STRING),
                new Field("B", DataType.STRING)), false);
        RecordBatch b = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(new String[]{"chr1", "chr1", "chr1"}),
                        new IntColumn(new int[]{100, 100, 100}),
                        new StringColumn(new String[]{"x", "x", "w"}),
                        new StringColumn(new String[]{"2", "1", "9"})),
                3);
        List<String> rows = run(new MemoryDataSource(schema, List.of(b)), "gor x | sort 1000 -c A,B");
        assertEquals(List.of("chr1\t100\tw\t9", "chr1\t100\tx\t1", "chr1\t100\tx\t2"), rows);
    }

    /**
     * The global and windowed paths keep rows in different shapes — column arrays with an index
     * permutation, and row objects — so they carry separate comparators. They must agree.
     */
    @Test
    public void windowedAndGlobalSortAgree() {
        Schema schema = new Schema(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("A", DataType.STRING),
                new Field("B", DataType.INT)), false);
        int n = 4000;
        String[] chrom = new String[n];
        int[] pos = new int[n];
        String[] a = new String[n];
        int[] b = new int[n];
        java.util.Random rnd = new java.util.Random(5);
        for (int i = 0; i < n; i++) {
            // Contiguous chromosomes, positions locally shuffled, and heavy duplication so ties
            // and the tie-break rules are exercised on both paths.
            chrom[i] = i < n / 2 ? "chr1" : "chr2";
            pos[i] = ((i % (n / 2)) / 4) * 10;
            a[i] = String.valueOf((char) ('a' + rnd.nextInt(3)));
            b[i] = rnd.nextInt(4);
        }
        RecordBatch batch = RecordBatch.of(schema,
                List.of((ColumnVector) new StringColumn(chrom), new IntColumn(pos),
                        new StringColumn(a), new IntColumn(b)),
                n);
        MemoryDataSource src = new MemoryDataSource(schema, List.of(batch));

        assertEquals(run(src, "gor x | sort genome"), run(src, "gor x | sort 1000000"));
        assertEquals(run(src, "gor x | sort genome -c A,B:n"),
                run(src, "gor x | sort 1000000 -c A,B:n"));
        assertEquals(run(src, "gor x | sort genome -c B:rn"),
                run(src, "gor x | sort 1000000 -c B:rn"));
    }

    // --- helpers ---

    private static MemoryDataSource src(String[] chrom, int[] pos, String[] val) {
        RecordBatch b = RecordBatch.of(SCHEMA,
                List.of((ColumnVector) new StringColumn(chrom), new IntColumn(pos), new StringColumn(val)),
                chrom.length);
        return new MemoryDataSource(SCHEMA, List.of(b));
    }

    private static List<String> run(DataSource source, String query) {
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "sort-compat"; }
            public DataSource open(String path) { return source; }
        };
        var logical = new QueryParser(ctx).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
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
}
