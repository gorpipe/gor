package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.arrow.ArrowRowModel;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.GorFileDataSource;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The Arrow row model has to produce exactly what the heap model produces — that is the whole point
 * of making the model pluggable — and it has to release its buffers, which Arrow's allocator
 * checks independently of the ownership bookkeeping in {@code BatchOwnershipTest}.
 */
public class ArrowRowModelTest {

    private Path gor;

    @Before
    public void setUp() throws Exception {
        gor = Files.createTempFile("arrow-", ".gor");
        StringBuilder sb = new StringBuilder("#Chrom\tPos\tCat\tNum\tVal\n##types:S,I,S,I,D\n");
        for (int i = 1; i <= 2500; i++) {
            // Contiguous chromosomes: a windowed sort rejects interleaved ones.
            sb.append("chr").append(i <= 1250 ? 1 : 2).append('\t')
              .append(i * 10).append('\t')
              .append((char) ('a' + (i % 3))).append('\t')
              .append(i % 50).append('\t')
              .append(i / 4.0).append('\n');
        }
        // A row with empty cells, so null handling is compared too.
        sb.append("chr2\t99999\t\t\t\n");
        Files.writeString(gor, sb.toString());
    }

    @After
    public void tearDown() throws Exception {
        if (gor != null) Files.deleteIfExists(gor);
    }

    @Test
    public void arrowIsRegisteredAndSelectable() {
        assertTrue("arrow should be offered by this build", RowModels.has("arrow"));
        assertTrue(RowModels.names().contains("arrow"));
        RowModel m = RowModels.require("arrow");
        assertEquals("arrow", m.name());
        m.close();
    }

    @Test
    public void eachRequireGivesAFreshInstance() {
        RowModel a = RowModels.require("arrow");
        RowModel b = RowModels.require("arrow");
        assertTrue("arrow needs its own allocator per query", a != b);
        a.close();
        b.close();
    }

    @Test
    public void builderRoundTripsEveryType() {
        Schema schema = Schema.of(List.of(
                new org.gorpipe.gornew.api.Field("S", DataType.STRING),
                new org.gorpipe.gornew.api.Field("I", DataType.INT),
                new org.gorpipe.gornew.api.Field("L", DataType.LONG),
                new org.gorpipe.gornew.api.Field("D", DataType.DOUBLE),
                new org.gorpipe.gornew.api.Field("B", DataType.BOOLEAN)));
        ArrowRowModel model = new ArrowRowModel();
        try {
            try (RowModel.BatchBuilder b = model.newBuilder(schema, 2)) {
                b.setString(0, 0, "hello");
                b.setInt(1, 0, 42);
                b.setLong(2, 0, 9_000_000_000L);
                b.setDouble(3, 0, 1.5);
                b.setBoolean(4, 0, true);
                for (int c = 0; c < 5; c++) b.setNull(c, 1);

                try (RecordBatch batch = b.build(2)) {
                    assertEquals(2, batch.rowCount());
                    assertEquals("hello", batch.column(0).getString(0));
                    assertEquals(42, batch.column(1).getInt(0));
                    assertEquals(9_000_000_000L, batch.column(2).getLong(0));
                    assertEquals(1.5, batch.column(3).getDouble(0), 1e-9);
                    assertTrue(batch.column(4).getBoolean(0));
                    for (int c = 0; c < 5; c++) {
                        assertTrue("column " + c + " row 1 should be null", batch.column(c).isNull(1));
                    }
                }
            }
            assertEquals("every buffer should be released", 0, model.allocatedBytes());
        } finally {
            model.close();
        }
    }

    @Test
    public void longColumnsRenderIntegrally() {
        // The heap model gained LongColumn for this; Arrow must agree.
        Schema schema = Schema.of(List.of(new org.gorpipe.gornew.api.Field("L", DataType.LONG)));
        ArrowRowModel model = new ArrowRowModel();
        try (RowModel.BatchBuilder b = model.newBuilder(schema, 1)) {
            b.setLong(0, 0, 25);
            try (RecordBatch batch = b.build(1)) {
                assertEquals("25", batch.column(0).getString(0));
            }
        } finally {
            model.close();
        }
    }

    // --- heap vs arrow, end to end ---

    @Test
    public void scanMatchesHeap() {
        assertSameAsHeap("gor x.gor");
    }

    @Test
    public void whereMatchesHeap() {
        assertSameAsHeap("gor x.gor | where Num > 10");
    }

    @Test
    public void selectMatchesHeap() {
        assertSameAsHeap("gor x.gor | select Chrom,Pos,Val");
    }

    @Test
    public void calcMatchesHeap() {
        assertSameAsHeap("gor x.gor | calc Twice Num * 2");
    }

    @Test
    public void topMatchesHeap() {
        assertSameAsHeap("gor x.gor | top 1500");
    }

    @Test
    public void groupMatchesHeap() {
        assertSameAsHeap("gor x.gor | group 1000 -gc Cat -ic Num -sum -max -min");
    }

    @Test
    public void sortMatchesHeap() {
        assertSameAsHeap("gor x.gor | sort genome");
    }

    @Test
    public void windowedSortMatchesHeap() {
        assertSameAsHeap("gor x.gor | sort 100000");
    }

    @Test
    public void nullsMatchHeap() {
        assertSameAsHeap("gor x.gor | where Pos > 99000");
    }

    @Test
    public void pipelineMatchesHeap() {
        assertSameAsHeap("gor x.gor | where Num > 5 | calc Twice Num * 2 "
                + "| select Chrom,Pos,Twice | sort genome | top 200");
    }

    // --- helpers ---

    private void assertSameAsHeap(String query) {
        List<String> heap = run(query, RowModels.defaultModel());
        ArrowRowModel arrow = new ArrowRowModel();
        List<String> viaArrow;
        try {
            viaArrow = run(query, arrow);
            assertEquals("arrow left buffers allocated after '" + query + "'",
                    0, arrow.allocatedBytes());
        } finally {
            // Throws if a batch was never released, so this is a leak check in its own right.
            arrow.close();
        }
        assertEquals("arrow and heap disagree on '" + query + "'", heap, viaArrow);
    }

    private List<String> run(String query, RowModel model) {
        DataSource source = new GorFileDataSource(gor);
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return gor.getParent(); }
            public int parallelism() { return 1; }
            public String queryId() { return "arrow-cmp"; }
            public DataSource open(String path) { return source; }
            @Override public RowModel rowModel() { return model; }
        };
        var logical = new QueryParser(ctx).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));

        List<String> out = new ArrayList<>();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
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
        }
        return out;
    }
}
