package org.gorpipe.gornew;

import org.gorpipe.gornew.api.*;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

public class AtExtremaTest {

    @Test
    public void atmaxSelectsMaxPerBin() {
        Schema s = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Score", DataType.INT)));
        MemoryDataSource src = new MemoryDataSource(s, List.of(RecordBatch.of(s,
            List.of(new StringColumn(new String[]{"chr1","chr1","chr1","chr1"}),
                    new IntColumn(new int[]{100, 200, 1100, 1200}),
                    new IntColumn(new int[]{5, 9, 3, 7})),
            4)));
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String p) { return src; }
        };
        var logical  = new QueryParser(ctx).parse("gor x | atmax 1000 Score");
        var physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        List<String> rows = new ArrayList<>();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                RecordBatch b = it.next();
                for (int r = 0; r < b.rowCount(); r++) {
                    StringBuilder sb = new StringBuilder();
                    for (int c = 0; c < b.schema().size(); c++) {
                        if (c > 0) sb.append('\t');
                        if (!b.column(c).isNull(r)) sb.append(b.column(c).getString(r));
                    }
                    rows.add(sb.toString());
                }
            }
        }
        // bin 0 (pos 0-999): pos=200 has score=9 (max). bin 1 (pos 1000-1999): pos=1200 has score=7.
        assertEquals(2, rows.size());
        assertEquals("chr1\t200\t9",  rows.get(0));
        assertEquals("chr1\t1200\t7", rows.get(1));
    }

    /**
     * The options: -last takes a later row as good, -s compares text, -gc keeps one row a group
     * written in order of position and then the rest of the row, CHROM and GENOME bins.
     */
    @Test
    public void optionsChooseWhichRowsGoOn() {
        Schema s = Schema.ordered(List.of(new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT), new Field("G", DataType.STRING),
                new Field("Score", DataType.INT)));
        String[] chr = {"chr1", "chr1", "chr1", "chr1", "chr1", "chr2", "chr2"};
        int[] pos = {100, 100, 200, 1100, 1200, 50, 60};
        String[] g = {"b", "a", "b", "a", "a", "b", "a"};
        int[] score = {5, 9, 5, 3, 3, 4, 10};
        MemoryDataSource src = new MemoryDataSource(s, List.of(RecordBatch.of(s,
                List.of(new StringColumn(chr), new IntColumn(pos), new StringColumn(g),
                        new IntColumn(score)), chr.length)));
        assertEquals(List.of("chr1\t100\tb\t5", "chr1\t1100\ta\t3", "chr2\t50\tb\t4"),
                run(src, "atmin 1000 Score"));
        assertEquals(List.of("chr1\t200\tb\t5", "chr1\t1200\ta\t3", "chr2\t50\tb\t4"),
                run(src, "atmin 1000 Score -last"));
        // As text "a" < "b".
        assertEquals(List.of("chr1\t100\ta\t9", "chr2\t60\ta\t10"), run(src, "atmin chrom G -s"));
        assertEquals(List.of("chr2\t60\ta\t10"), run(src, "atmax genome Score"));
        // A bin's groups go out by position, then the rest of the row: "a\t9" before "b\t5".
        assertEquals(List.of("chr1\t100\ta\t9", "chr1\t100\tb\t5", "chr1\t1100\ta\t3",
                "chr2\t50\tb\t4", "chr2\t60\ta\t10"), run(src, "atmax 1000 Score -gc G"));
        assertEquals(List.of("chr1\t200\tb\t5", "chr2\t60\ta\t10"), run(src, "atmax genome Score -gc G -last"));
    }

    private static List<String> run(MemoryDataSource src, String step) {
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String p) { return src; }
            public int defaultBatchSize() { return 2; }
        };
        var physical = new QueryPlanner().plan(Optimizer.defaults().optimize(
                new QueryParser(ctx).parse("gor x | " + step)));
        List<String> rows = new ArrayList<>();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    for (int r = 0; r < b.rowCount(); r++) {
                        StringBuilder sb = new StringBuilder();
                        for (int c = 0; c < b.schema().size(); c++) {
                            if (c > 0) sb.append('\t');
                            if (!b.column(c).isNull(r)) sb.append(b.column(c).getString(r));
                        }
                        rows.add(sb.toString());
                    }
                }
            }
        }
        return rows;
    }
}
