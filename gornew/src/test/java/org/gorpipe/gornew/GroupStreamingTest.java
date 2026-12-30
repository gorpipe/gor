package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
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
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * GROUP hands on each bin's groups as the genomically ordered input moves past the bin, rather
 * than reading the whole input first.
 */
public class GroupStreamingTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void theFirstGroupsComeOutBeforeTheInputIsRead() throws IOException {
        Path root = fixture();
        for (String q : List.of("gor in.gor | group 100 -count",
                "gor in.gor | group 100 -gc Gene -count -sum -ic Count")) {
            AtomicInteger pulled = new AtomicInteger();
            AtomicInteger total = new AtomicInteger();
            try (SimpleContext ctx = new SimpleContext(root, 1, "stream")) {
                ctx.setBatchSize(7);
                PhysicalPlan plan = plan(ctx, q, pulled);
                // How many batches the whole input is.
                try (CloseableBatchIterator it = plan.children().get(0).execute(ctx)) {
                    while (it.hasNext()) {
                        it.next().close();
                        total.incrementAndGet();
                    }
                }
                pulled.set(0);
                try (CloseableBatchIterator it = plan.execute(ctx)) {
                    assertTrue(it.hasNext());
                    it.next().close();
                }
            }
            assertTrue(q + ": read " + pulled.get() + " of " + total.get() + " input batches",
                    pulled.get() < total.get() / 10);
        }
    }

    @Test
    public void stoppingEarlyGivesBackWhatWasRead() throws IOException {
        Path root = fixture();
        for (String model : List.of("arrow", "heap", "line")) {
            for (String q : List.of("gor in.gor | group 100 -count | top 1",
                    "gor in.gor | group 100 -gc Gene -med -ic Count | top 3",
                    "gor in.gor | group chrom -count | top 1")) {
                // Arrow refuses to close a context with a batch still open.
                assertEquals(q, 1 + (q.endsWith("top 3") ? 3 : 1), run(root, model, q).split("\n").length);
            }
        }
    }

    @Test
    public void groupsAreTheSameWhateverTheBatchSize() throws IOException {
        Path root = fixture();
        for (String q : List.of("gor in.gor | group 100 -count",
                "gor in.gor | group 1000 -gc Gene -count -avg -ic Count",
                "gor in.gor | group chrom -gc Gene -set -ic Count",
                "gor in.gor | group genome -count")) {
            String expected = run(root, "heap", q, 1024);
            for (int size : new int[]{1, 3, 50}) {
                assertEquals(q + " at " + size, expected, run(root, "heap", q, size));
            }
        }
    }

    private static PhysicalPlan plan(ExecutionContext ctx, String q, AtomicInteger pulled) {
        LogicalPlan logical = Optimizer.defaults().optimize(new QueryParser(ctx).parse(q));
        QueryPlanner counting = new QueryPlanner() {
            @Override
            public PhysicalPlan plan(LogicalPlan node) {
                PhysicalPlan p = super.plan(node);
                return node instanceof Scan ? new Counting(p, pulled) : p;
            }
        };
        return counting.plan(logical);
    }

    /** Counts the batches taken from its input. */
    private record Counting(PhysicalPlan input, AtomicInteger pulled) implements PhysicalPlan {
        @Override public Schema schema() { return input.schema(); }
        @Override public List<PhysicalPlan> children() { return List.of(input); }
        @Override public long rowsOut() { return input.rowsOut(); }

        @Override
        public CloseableBatchIterator execute(ExecutionContext ctx) {
            CloseableBatchIterator it = input.execute(ctx);
            return new CloseableBatchIterator() {
                @Override public boolean hasNext() { return it.hasNext(); }
                @Override public RecordBatch next() { pulled.incrementAndGet(); return it.next(); }
                @Override public void close() { it.close(); }
            };
        }
    }

    private static String run(Path root, String model, String q) {
        return run(root, model, q, 7);
    }

    private static String run(Path root, String model, String q, int size) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "stream")) {
            ctx.setRowModel(RowModels.require(model));
            ctx.setBatchSize(size);
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    /** 4000 rows over two chromosomes, every few positions, so a 100-base bin holds a handful. */
    private Path fixture() throws IOException {
        Path root = tmp.getRoot().toPath();
        StringBuilder sb = new StringBuilder("#Chrom\tPos\tGene\tCount\n");
        for (int i = 0; i < 4000; i++) {
            sb.append(i < 2000 ? "chr1" : "chr2").append('\t').append(1 + (i % 2000) * 13).append('\t')
              .append("G").append(i % 3).append('\t').append(i % 97).append('\n');
        }
        Files.writeString(root.resolve("in.gor"), sb.toString());
        return root;
    }
}
