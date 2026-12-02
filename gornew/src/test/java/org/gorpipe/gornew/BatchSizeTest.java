package org.gorpipe.gornew;

import org.gorpipe.gornew.api.Batches;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;

/**
 * A query answers the same whatever size its batches are.
 *
 * The batch size is one setting every reader and operator builds to. Answers must not depend on
 * it: a step that mishandles a row carried over a batch boundary, a batch of one row, or a group
 * or a join match split across batches shows up here as a difference from the default.
 */
public class BatchSizeTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final List<String> MODELS = List.of("heap", "arrow", "line");
    private static final int[] SIZES = {1, 7, 100};

    private static final List<String> QUERIES = List.of(
            "gor in.gor", "gor in.gorz", "gor -p chr2 in.gorz",
            "gor in.gor | where Count > 500",
            "gor in.gor | calc X Count * 2 | where X > 100",
            "gor in.gor | select Chrom,Pos,Gene",
            "gor in.gor | sort genome", "gor in.gor | sort genome -c Gene,Count:n",
            "gor in.gor | group 1000 -gc Gene -count", "gor in.gor | group 1000 -sum -ic Count",
            "gor in.gor | merge in.gorz", "gor in.gor | join -snpsnp in.gorz | top 500",
            "gor in.gor | top 1500", "gor in.gor | atmax 1000 Count",
            "pgor in.gor | group chrom -count",
            // Old gorpipe commands, a header-only one and one it runs over the rows.
            "gor in.gor | rename Count N | where N > 500", "gor in.gor | hide Gene | where Count > 500");

    @Test
    public void answersDoNotDependOnTheBatchSize() throws IOException {
        Path root = fixture();
        List<String> mismatches = new ArrayList<>();
        for (String model : MODELS) {
            for (String q : QUERIES) {
                String expected = run(root, model, q, Batches.DEFAULT_ROWS);
                for (int size : SIZES) {
                    String actual = run(root, model, q, size);
                    if (!expected.equals(actual)) {
                        mismatches.add(q + " [" + model + ", " + size + " rows]");
                    }
                }
            }
        }
        assertEquals(String.join("\n", mismatches), 0, mismatches.size());
    }

    @Test
    public void readersAndOperatorsFillBatchesToTheSetting() throws IOException {
        Path root = fixture();
        List<String> over = new ArrayList<>();
        for (String model : MODELS) {
            for (String q : QUERIES) {
                try (SimpleContext ctx = new SimpleContext(root, 2, "batch");
                     var old = org.gorpipe.gornew.planner.OldEngine.sessionFor(ctx)) {
                    ctx.setRowModel(RowModels.require(model));
                    ctx.setBatchSize(7);
                    var logical = org.gorpipe.gornew.optimizer.Optimizer.defaults().optimize(
                            org.gorpipe.gornew.planner.OldEngine.parser(ctx, old)
                                    .parse(q));
                    var plan = org.gorpipe.gornew.script.PgorExpansion.plan(logical,
                            org.gorpipe.gornew.planner.OldEngine.planner(old));
                    int max = 0;
                    try (var it = plan.execute(ctx)) {
                        while (it.hasNext()) {
                            try (var b = it.next()) {
                                max = Math.max(max, b.rowCount());
                            }
                        }
                    }
                    if (max > 7) over.add(q + " [" + model + "]: " + max + " rows");
                }
            }
        }
        assertEquals(String.join("\n", over), 0, over.size());
        assertEquals("the process default is untouched", Batches.DEFAULT_ROWS, Batches.rows());
    }

    /**
     * Two queries in one process, each with its own batch size, running at the same time: each
     * builds its batches to its own size.
     */
    @Test
    public void eachQueryHasItsOwnBatchSize() throws Exception {
        Path root = fixture();
        String q = "gor in.gor | where Count > 100 | merge in.gorz | sort genome";
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var small = pool.submit(() -> maxBatchRows(root, q, 7));
            var large = pool.submit(() -> maxBatchRows(root, q, 100));
            assertEquals(7, (int) small.get());
            assertEquals(100, (int) large.get());
        } finally {
            pool.shutdownNow();
        }
    }

    private static int maxBatchRows(Path root, String q, int size) {
        try (SimpleContext ctx = new SimpleContext(root, 2, "batch-" + size);
             var old = org.gorpipe.gornew.planner.OldEngine.sessionFor(ctx)) {
            ctx.setBatchSize(size);
            var logical = org.gorpipe.gornew.optimizer.Optimizer.defaults().optimize(
                    org.gorpipe.gornew.planner.OldEngine.parser(ctx, old).parse(q));
            var plan = org.gorpipe.gornew.script.PgorExpansion.plan(logical,
                    org.gorpipe.gornew.planner.OldEngine.planner(old));
            int max = 0;
            for (int round = 0; round < 3; round++) {
                try (var it = plan.execute(ctx)) {
                    while (it.hasNext()) {
                        try (var b = it.next()) {
                            max = Math.max(max, b.rowCount());
                        }
                    }
                }
            }
            return max;
        }
    }

    private static String run(Path root, String model, String q, int size) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 2, "batch")) {
            ctx.setRowModel(RowModels.require(model));
            ctx.setBatchSize(size);
            new ScriptExecutor(ctx).run(q,
                    new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    /** Rows on two chromosomes with repeated positions, empty cells, and a .gorz copy. */
    private Path fixture() throws IOException {
        Path root = tmp.getRoot().toPath();
        StringBuilder sb = new StringBuilder("#Chrom\tPos\tRef\tGene\tCount\tVal\n");
        String[] bases = {"A", "C", "G", "T"};
        for (int i = 0; i < 3000; i++) {
            int chr = i < 1500 ? 1 : 2;
            int k = i % 1500;
            sb.append("chr").append(chr).append('\t').append(1000 + (k - k % 3) * 7).append('\t')
              .append(bases[i % 4]).append('\t').append("GENE").append((i * 5) % 9).append('\t')
              .append(i % 11 == 0 ? "" : String.valueOf((i * 53) % 1000)).append('\t')
              .append(String.format(Locale.ROOT, "%.2f", (i % 17) / 4.0)).append('\n');
        }
        Files.writeString(root.resolve("in.gor"), sb.toString());
        run(root, "heap", "gor in.gor | write in.gorz", Batches.DEFAULT_ROWS);
        return root;
    }
}
