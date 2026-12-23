package org.gorpipe.gornew.oldgor;

import gorsat.Commands.Analysis;
import org.gorpipe.gor.model.Row;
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
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.logical.OldHeader;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.physical.ScanExec;
import org.gorpipe.gornew.physical.SelectionVectorBatch;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** Old commands run on the cells they read, their rows traced back to the input's. */
public class TracedOldCommandTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass
    public static void oldEngine() {
        OldEngineTestSupport.ensureOldEngineReady();
    }

    private static final Schema SCHEMA = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING), new Field("Pos", DataType.INT),
            new Field("A", DataType.STRING), new Field("B", DataType.STRING)));

    private static final OldHeader PRESERVED = new OldHeader(List.of("Chrom", "Pos", "A", "B"),
            List.of("Chrom", "Pos", "A", "B"), false, Arrays.asList("Chrom", "Pos", null, "B"),
            List.of("A"), OldHeader.Rows.PRESERVED);

    @Test
    public void aCommandSeesOnlyTheCellsItReadsAndCarriedColumnsAreTheInputs() {
        List<String> seen = new ArrayList<>();
        PhysicalPlan plan = traced(() -> new Analysis() {
            @Override
            public void process(Row r) {
                seen.add(r.getAllCols().toString());
                // Makes A anew; hands B on as the empty cell it was shown.
                nextProcessor().process(new org.gorpipe.gor.model.RowBase(
                        r.chr + "\t" + r.pos + "\tx" + r.colAsString(2) + "\t"));
            }
        }, PRESERVED);
        assertEquals(List.of("chr1\t1\txa\tb1", "chr1\t2\txb\tb2"), drain(plan));
        assertEquals(List.of("chr1\t1\ta\t", "chr1\t2\tb\t"), seen);
    }

    @Test
    public void aCommandGivingMoreRowsThanClaimedFailsTheQuery() {
        PhysicalPlan twice = traced(() -> new Analysis() {
            @Override
            public void process(Row r) {
                nextProcessor().process(r);
                nextProcessor().process(r);
            }
        }, PRESERVED);
        assertThrows(IllegalStateException.class, () -> drain(twice));

        PhysicalPlan none = traced(() -> new Analysis() {
            @Override
            public void process(Row r) {}
        }, PRESERVED);
        assertThrows(IllegalStateException.class, () -> drain(none));

        // More rows than went in, each where its input row is: caught by the count.
        PhysicalPlan extra = traced(() -> new Analysis() {
            @Override
            public void process(Row r) { nextProcessor().process(r); }
            @Override
            public void finish() {
                nextProcessor().process(new org.gorpipe.gor.model.RowBase("chr1\t2\ta\tb"));
            }
        }, PRESERVED);
        IllegalStateException more = assertThrows(IllegalStateException.class, () -> drain(extra));
        assertTrue(more.getMessage(), more.getMessage().contains("more than it was given"));

        PhysicalPlan atEnd = traced(() -> new Analysis() {
            private Row held;
            @Override
            public void process(Row r) { if (held != null) nextProcessor().process(held); held = r; }
            @Override
            public void finish() { if (held != null) nextProcessor().process(held); }
        }, new OldHeader(PRESERVED.in(), PRESERVED.out(), false, PRESERVED.in(), List.of(),
                OldHeader.Rows.FILTERED));
        assertThrows(IllegalStateException.class, () -> drain(atEnd));
    }

    /**
     * A command passing every row on may hand rows out later than it took them, as RANK and GRANNO
     * hand a bin's rows on when it closes: they are paired with the input rows in order.
     */
    @Test
    public void rowsHandedOutLaterArePairedWithTheInputRowsInOrder() {
        PhysicalPlan later = traced(() -> new Analysis() {
            private final List<Row> held = new ArrayList<>();
            @Override
            public void process(Row r) { held.add(r); }
            @Override
            public void finish() {
                for (Row r : held) {
                    nextProcessor().process(new org.gorpipe.gor.model.RowBase(
                            r.chr + "\t" + r.pos + "\ty" + r.colAsString(2) + "\t"));
                }
            }
        }, PRESERVED);
        assertEquals(List.of("chr1\t1\tya\tb1", "chr1\t2\tyb\tb2"), drain(later));

        PhysicalPlan reversed = traced(() -> new Analysis() {
            private final List<Row> held = new ArrayList<>();
            @Override
            public void process(Row r) { held.add(0, r); }
            @Override
            public void finish() { for (Row r : held) nextProcessor().process(r); }
        }, PRESERVED);
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> drain(reversed));
        assertTrue(e.getMessage(), e.getMessage().contains("keep the rows' order"));
    }

    /** A command with all the rows it wants is not fed the rest of the input. */
    @Test
    public void aCommandWantingNoMoreIsFedNoMore() {
        int[] fed = {0};
        PhysicalPlan first = traced(() -> new Analysis() {
            @Override
            public void process(Row r) {
                fed[0]++;
                nextProcessor().process(r);
                reportWantsNoMore();
            }
        }, new OldHeader(PRESERVED.in(), PRESERVED.in(), false, PRESERVED.in(), List.of(),
                OldHeader.Rows.FILTERED));
        assertEquals(List.of("chr1\t1\ta\tb1"), drain(first));
        assertEquals(1, fed[0]);
    }

    @Test
    public void eachCommandIsPlannedOnThePathItsDescriptionAllows() throws Exception {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"), "#Chrom\tPos\tNum\tWord\nchr1\t1\t3\tx\n");
        Files.writeString(root.resolve("w.tsv"), "#Word\tScore\nx\t1\n");
        // MAP and INSET read their file when parsed, through old gorpipe's iterator factory.
        gorsat.process.PipeInstance.initialize();
        String[][] cases = {
                {"replace Word reverse(Word)", "TracedOldCommandExec"},
                {"rownum", "RowNumberExec"},
                {"trywhere Num > 2", "TracedOldCommandExec"},
                {"skip 1", "TracedOldCommandExec"},
                {"rank 10 Num -gc Word", "TracedOldCommandExec"},
                {"granno chrom -sum -ic Num", "GrannoExec"},
                {"granno chrom -ordered -sum -ic Num", "TracedOldCommandExec"},
                {"rank 10 Num -rmax 1", "OldAnalysisAdapter"},
                {"first 2", "LimitExec"},
                {"colsplit Word 2 W", "TracedOldCommandExec"},
                {"split Word", "SplitExec"},
                {"split Word -s '('", "OldAnalysisAdapter"},
                {"map -c Word <(nor w.tsv) -m 0", "TracedOldCommandExec"},
                {"map -c Word <(nor w.tsv)", "OldAnalysisAdapter"},
                {"map -c Word w.tsv -m 0", "MapExec"},
                {"inset -c Word w.tsv", "InSetExec"},
                {"inset -c Word w.tsv -b", "InSetExec(-b)"},
                {"inset -c Word <(nor w.tsv)", "TracedOldCommandExec"},
                {"multimap -c Word w.tsv", "MapExec"},
                {"multimap -c Word <(nor w.tsv)", "OldAnalysisAdapter"},
                {"granno 10 -range -sum -ic Num", "OldAnalysisAdapter"},
                {"hide Word", "ProjectionExec"},
                {"tryselect Chrom,Pos,Word", "ProjectionExec"},
                {"rename Num N", "ProjectionExec"},
                {"distinct", "DistinctExec"}};
        try (SimpleContext ctx = new SimpleContext(root, 1, "traced")) {
            var gc = CommandRegistryAdapter.defaultContext(root.toString(), root.resolve("c").toString());
            for (String[] c : cases) {
                var logical = Optimizer.defaults().optimize(
                        new QueryParser(ctx, new OldCommandHeaderResolver(gc)).parse("gor in.gor | " + c[0]));
                String explained = new BridgedQueryPlanner(gc).plan(logical).explainTree();
                assertTrue(c[0] + ":\n" + explained, explained.startsWith(c[1]));
            }
        }
    }

    private static final OldHeader FILTERED = new OldHeader(List.of("Chrom", "Pos", "A", "B"),
            List.of("Chrom", "Pos", "A", "B"), false, List.of("Chrom", "Pos", "A", "B"),
            List.of("A"), OldHeader.Rows.FILTERED);

    @Test
    public void aCommandKeepingEveryColumnHandsOnTheInputItself() {
        RecordBatch input = input();
        List<RecordBatch> out = batches(traced(() -> new Analysis() {
            @Override
            public void process(Row r) { nextProcessor().process(r); }
        }, FILTERED, input));
        assertEquals(1, out.size());
        assertSame(input, out.get(0));

        RecordBatch input2 = input();
        List<RecordBatch> some = batches(traced(() -> new Analysis() {
            @Override
            public void process(Row r) { if (r.pos == 2) nextProcessor().process(r); }
        }, FILTERED, input2));
        assertEquals(1, some.size());
        assertTrue(some.get(0) instanceof SelectionVectorBatch);
        assertEquals(1, some.get(0).rowCount());
        assertEquals("b", some.get(0).column(2).getString(0));
    }

    private static List<RecordBatch> batches(PhysicalPlan plan) {
        List<RecordBatch> out = new ArrayList<>();
        try (SimpleContext ctx = new SimpleContext(Path.of("."), 1, "traced");
             CloseableBatchIterator it = plan.execute(ctx)) {
            while (it.hasNext()) out.add(it.next());
        }
        return out;
    }

    private static RecordBatch input() {
        return RecordBatch.of(SCHEMA, List.of((ColumnVector)
                        new StringColumn(new String[]{"chr1", "chr1"}), new IntColumn(new int[]{1, 2}),
                new StringColumn(new String[]{"a", "b"}), new StringColumn(new String[]{"b1", "b2"})), 2);
    }

    private static PhysicalPlan traced(java.util.function.Supplier<Analysis> analysis, OldHeader header,
                                       RecordBatch batch) {
        DataSource src = new MemoryDataSource(SCHEMA, List.of(batch));
        PhysicalPlan scan = new ScanExec(src, List.of(), SCHEMA);
        return new TracedOldCommandExec(scan, analysis::get, header.schema(SCHEMA), header,
                new int[]{0, 1, 2, 3}, "test");
    }

    private static PhysicalPlan traced(java.util.function.Supplier<Analysis> analysis, OldHeader header) {
        RecordBatch batch = RecordBatch.of(SCHEMA, List.of((ColumnVector)
                        new StringColumn(new String[]{"chr1", "chr1"}), new IntColumn(new int[]{1, 2}),
                new StringColumn(new String[]{"a", "b"}), new StringColumn(new String[]{"b1", "b2"})), 2);
        DataSource src = new MemoryDataSource(SCHEMA, List.of(batch));
        PhysicalPlan scan = new ScanExec(src, List.of(), SCHEMA);
        return new TracedOldCommandExec(scan, analysis::get, header.schema(SCHEMA), header,
                new int[]{0, 1, 2, 3}, "test");
    }

    private static List<String> drain(PhysicalPlan plan) {
        List<String> out = new ArrayList<>();
        try (SimpleContext ctx = new SimpleContext(Path.of("."), 1, "traced");
             CloseableBatchIterator it = plan.execute(ctx)) {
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
