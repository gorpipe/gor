package org.gorpipe.gornew;

import org.gorpipe.gornew.api.*;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.gorpipe.gornew.sources.MemoryDataSource;
import org.junit.Test;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.*;

import static org.junit.Assert.assertEquals;

public class VarJoinTest {

    static MemoryDataSource leftSrc() {
        Schema s = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Val", DataType.STRING)));
        return new MemoryDataSource(s, List.of(new RecordBatch(s,
            List.of(new StringColumn(new String[]{"chr1", "chr1", "chr1"}),
                    new IntColumn(new int[]{100, 102, 200}),
                    new StringColumn(new String[]{"A", "B", "C"})),
            3)));
    }

    static MemoryDataSource rightSrc() {
        // Right has Chrom, Pos, Ref, Alt where interval is [Pos, Pos+len(Alt))
        Schema s = Schema.ordered(List.of(
            new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT),
            new Field("Ref", DataType.STRING),
            new Field("Alt", DataType.STRING)));
        return new MemoryDataSource(s, List.of(new RecordBatch(s,
            List.of(new StringColumn(new String[]{"chr1", "chr1"}),
                    new IntColumn(new int[]{100, 200}),
                    new StringColumn(new String[]{"T", "G"}),
                    new StringColumn(new String[]{"TCA", "G"})),  // intervals: [100,103), [200,201)
            2)));
    }

    @Test
    public void varjoinMatchesInterval() {
        MemoryDataSource left = leftSrc();
        MemoryDataSource right = rightSrc();
        ExecutionContext ctx = new ExecutionContext() {
            public Path projectRoot() { return Paths.get("."); }
            public int parallelism() { return 1; }
            public String queryId() { return "t"; }
            public DataSource open(String p) { return p.equals("L") ? left : right; }
        };
        var logical  = new QueryParser(ctx).parse("gor L | varjoin R");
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
        // Pos=100 matches right[0] interval [100,103). Pos=102 also matches [100,103). Pos=200 matches [200,201).
        assertEquals(3, rows.size());
        assertEquals("chr1\t100\tA\tT\tTCA", rows.get(0));
        assertEquals("chr1\t102\tB\tT\tTCA", rows.get(1));
        assertEquals("chr1\t200\tC\tG\tG",   rows.get(2));
    }
}
