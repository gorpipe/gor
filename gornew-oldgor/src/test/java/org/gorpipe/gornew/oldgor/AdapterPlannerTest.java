package org.gorpipe.gornew.oldgor;

import org.gorpipe.gor.session.GorContext;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.physical.RowViewExec;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.TsvFileDataSource;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * WHERE, TOP and SORT -c run as old gorpipe commands over row views of batches that stay columnar.
 *
 * The reference is old gorpipe itself, run end to end on the same file: the adapter has to give
 * its answer under every row model, since it reads values through each model's own columns. The
 * reference is not gornew's columnar versions of these commands — on empty numeric cells those
 * answer differently from old gorpipe, which is a gap in them rather than in the adapter.
 */
public class AdapterPlannerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final List<String> MODELS = List.of("heap", "arrow", "line");

    @BeforeClass
    public static void oldEngine() {
        OldEngineTestSupport.ensureOldEngineReady();
    }

    @Test
    public void whereSeesOnlyTheColumnsItReads() throws Exception {
        Path root = write("in.gor", 3000, true);
        String q = "gor in.gor | where Count > 500";
        RowViewExec exec = adapterStep(root, q);
        assertNotNull("expected the old WHERE", exec);
        assertEquals("Chrom\tPos\tCount\t__rowid", exec.viewHeader());
        assertMatchesOldGorpipe(root, q);
    }

    @Test
    public void whereKeepsItsResultAsASelectionOverTheBatch() throws Exception {
        Path root = write("in.gor", 3000, true);
        try (SimpleContext ctx = ctx(root, "heap")) {
            PhysicalPlan plan = new AdapterPlanner(gorContext(root)).plan(
                    Optimizer.defaults().optimize(new QueryParser(ctx).parse("gor in.gor | where Count > 500")));
            try (CloseableBatchIterator it = plan.execute(ctx)) {
                try (RecordBatch b = it.next()) {
                    assertEquals("SelectionVectorBatch", b.getClass().getSimpleName());
                }
            }
        }
    }

    @Test
    public void whereOnTextAndOnEmptyCellsAgrees() throws Exception {
        Path root = write("in.gor", 3000, true);
        for (String q : List.of(
                "gor in.gor | where Gene >= 'GENE5'",
                "gor in.gor | where Count < 500",
                "gor in.gor | where Count > 200 and Val < 3.0",
                "gor in.gor | where Count > 200 or Gene = 'GENE1'")) {
            assertNotNull(q, adapterStep(root, q));
            assertMatchesOldGorpipe(root, q);
        }
    }

    @Test
    public void topStopsReadingOnceItHasItsRows() throws Exception {
        Path root = write("in.gor", 20000, true);
        String q = "gor in.gor | top 10";
        assertNotNull(adapterStep(root, q));
        TsvFileDataSource.resetLinesRead();
        try (SimpleContext ctx = ctx(root, "heap")) {
            assertEquals(10, runAdapter(ctx, root, q).size());
        }
        assertTrue("read " + TsvFileDataSource.linesRead() + " lines for top 10",
                TsvFileDataSource.linesRead() < 8000);
        assertMatchesOldGorpipe(root, q);
    }

    @Test
    public void sortsWithColumnsAgree() throws Exception {
        Path root = write("in.gor", 3000, true);
        for (String q : List.of(
                "gor in.gor | sort genome -c Gene",
                "gor in.gor | sort genome -c Count:rn",
                "gor in.gor | sort 1000 -c Gene:r,Count:n",
                "gor in.gor | sort chrom -c Alt,Ref")) {
            RowViewExec exec = adapterStep(root, q);
            assertNotNull(q, exec);
            assertMatchesOldGorpipe(root, q);
        }
    }

    @Test
    public void aSortThatSpillsToDiskStillFindsItsRows() throws Exception {
        // Spilled rows come back as text; only the id they carry says which row each one was.
        Path root = write("in.gor", 3000, true);
        String previous = System.getProperty("gor.sort.batchSize");
        System.setProperty("gor.sort.batchSize", "200");
        try {
            assertMatchesOldGorpipe(root, "gor in.gor | sort genome -c Gene");
        } finally {
            if (previous == null) System.clearProperty("gor.sort.batchSize");
            else System.setProperty("gor.sort.batchSize", previous);
        }
    }

    @Test
    public void aSortLargeEnoughToCompareInParallelAgrees() throws Exception {
        // The old SORT compares with Arrays.parallelSort, which goes parallel past 8192 rows: the
        // view is read from several threads at once.
        Path root = write("in.gor", 12000, true);
        assertMatchesOldGorpipe(root, "gor in.gor | sort genome -c Count:n");
    }

    @Test
    public void aPredicateTheOldWhereCannotTakeRunsNatively() throws Exception {
        Path root = write("in.gor", 500, true);
        String q = "gor in.gor | where len(Gene) = 5";
        assertNull(adapterStep(root, q));
        assertMatchesOldGorpipe(root, q);
    }

    @Test
    public void anInputWithoutChromAndPosRunsNatively() throws Exception {
        // Pruning leaves this WHERE only Gene and Count; an old row needs Chrom and Pos first.
        // Old gorpipe cannot run this query at all — a GOR query has to keep Chrom and Pos — so
        // the native plan the adapter declined to is the reference.
        Path root = write("in.gor", 500, true);
        String q = "gor in.gor | where Count > 500 | select Gene";
        assertNull(adapterStep(root, q));
        for (String model : MODELS) {
            try (SimpleContext ctx = ctx(root, model)) {
                assertEquals(q + " under " + model, runNative(ctx, q), runAdapter(ctx, root, q));
            }
        }
    }

    @Test
    public void aSortWithoutColumnsRunsNatively() throws Exception {
        Path root = write("in.gor", 500, true);
        assertNull(adapterStep(root, "gor in.gor | sort genome"));
    }

    @Test
    public void aFileWithoutTypesGetsTheTypesOldGorpipeWouldInfer() throws Exception {
        // Count is text in the schema because nothing declared it; the old WHERE has to compare
        // it as the number old gorpipe would find it to be.
        Path root = write("plain.gor", 3000, false);
        for (String q : List.of("gor plain.gor | where Count > 500",
                "gor plain.gor | where Count < 500", "gor plain.gor | where Gene >= 'GENE5'",
                "gor plain.gor | sort genome -c Count:n")) {
            assertNotNull(q, adapterStep(root, q));
            assertMatchesOldGorpipe(root, q);
        }
    }

    @Test
    public void aTypesLineOnlyHintsSoTheColumnsReadAreWorkedOutAsOldGorpipeDoes() throws Exception {
        // Old gorpipe works out the type of every column a step reads from the first rows, whatever
        // the ##types line says, and the old command is built against the types so worked out.
        Path root = write("in.gor", 20000, true);
        for (String q : List.of("gor in.gor | where Count > 500 | top 3",
                "gor in.gor | where Count < 500")) {
            assertNotNull(q, adapterStep(root, q));
            assertMatchesOldGorpipe(root, q);
        }
    }

    private static List<String> oldEngine(Path root, String q) {
        String out = gorsat.TestUtils.runGorPipe(q, root.toString(),
                oldCache(root), false, "", new String[]{"test", "user_data", "result_cache"});
        List<String> rows = new ArrayList<>(List.of(out.split("\n")));
        rows.remove(0); // header
        return rows;
    }

    // --- helpers ---

    private void assertMatchesOldGorpipe(Path root, String q) throws IOException {
        List<String> expected = oldEngine(root, q);
        for (String model : MODELS) {
            try (SimpleContext ctx = ctx(root, model)) {
                assertEquals(q + " under " + model, expected, runAdapter(ctx, root, q));
            }
        }
    }

    private RowViewExec adapterStep(Path root, String q) throws IOException {
        try (SimpleContext ctx = ctx(root, "heap")) {
            LogicalPlan logical = Optimizer.defaults().optimize(new QueryParser(ctx).parse(q));
            return find(new AdapterPlanner(gorContext(root)).plan(logical));
        }
    }

    private static RowViewExec find(PhysicalPlan p) {
        if (p instanceof RowViewExec r) return r;
        for (PhysicalPlan c : p.children()) {
            RowViewExec r = find(c);
            if (r != null) return r;
        }
        return null;
    }

    private static SimpleContext ctx(Path root, String model) {
        SimpleContext ctx = new SimpleContext(root, 1, "adapter");
        ctx.setRowModel(RowModels.require(model));
        return ctx;
    }

    private static GorContext gorContext(Path root) {
        return CommandRegistryAdapter.defaultContext(root.toString(),
                root.resolve("cache").toString());
    }

    private static List<String> runNative(SimpleContext ctx, String q) {
        LogicalPlan logical = Optimizer.defaults().optimize(new QueryParser(ctx).parse(q));
        return drain(ctx, new QueryPlanner().plan(logical));
    }

    private static List<String> runAdapter(SimpleContext ctx, Path root, String q) {
        LogicalPlan logical = Optimizer.defaults().optimize(new QueryParser(ctx).parse(q));
        return drain(ctx, new AdapterPlanner(gorContext(root)).plan(logical));
    }

    private static List<String> drain(SimpleContext ctx, PhysicalPlan plan) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (CloseableBatchIterator it = plan.execute(ctx)) {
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

    /**
     * Rows on two chromosomes, with positions repeating so sorts have ties to break, and Count
     * left empty on every eleventh row. {@code typed} writes a ##types pragma; without it every
     * column but Pos arrives as text, as GORZ and old files do.
     */
    private Path write(String name, int rows, boolean typed) throws IOException {
        Path root = tmp.getRoot().toPath();
        StringBuilder sb = new StringBuilder();
        if (typed) sb.append("##types:S,I,S,S,S,I,D\n");
        sb.append("#Chrom\tPos\tRef\tAlt\tGene\tCount\tVal\n");
        String[] bases = {"A", "C", "G", "T"};
        int half = rows / 2;
        for (int i = 0; i < rows; i++) {
            int chr = i < half ? 1 : 2;
            int k = i < half ? i : i - half;
            sb.append("chr").append(chr).append('\t').append(1000 + (k - k % 3) * 7).append('\t')
              .append(bases[i % 4]).append('\t').append(bases[(i * 7) % 4]).append('\t')
              .append("GENE").append((i * 5) % 9).append('\t')
              .append(i % 11 == 0 ? "" : String.valueOf((i * 53) % 1000)).append('\t')
              .append(String.format(Locale.ROOT, "%.3f", (i % 17) / 3.0)).append('\n');
        }
        Files.writeString(root.resolve(name), sb.toString());
        return root;
    }

    /** A cache folder for old gorpipe in the test's own folder, so it leaves nothing in the temp directory. */
    private static String oldCache(java.nio.file.Path root) {
        java.nio.file.Path dir = root.resolve(".old-cache");
        try {
            java.nio.file.Files.createDirectories(dir);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return dir.toString();
    }
}
