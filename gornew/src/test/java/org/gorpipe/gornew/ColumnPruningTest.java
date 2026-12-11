package org.gorpipe.gornew;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Merge;
import org.gorpipe.gornew.logical.Projection;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Columns are pruned through SORT, MERGE and JOIN, as far as each of them allows.
 *
 * Every query here is also run without the optimizer and must answer identically: dropping a
 * column a step reads is the one mistake pruning can make, and it shows up as a different answer
 * rather than an error as often as not.
 */
public class ColumnPruningTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void pruningGoesThroughASortOnNamedColumns() throws Exception {
        try (SimpleContext ctx = ctx()) {
            String q = "gor in.gor | sort 1000 -c Gene | select Chrom,Pos,Gene";
            assertEquals(List.of(List.of("Chrom", "Pos", "Gene")), delivered(ctx, q));
            assertSameAnswer(ctx, q);
        }
    }

    @Test
    public void aSortWithoutColumnsKeepsTheWholeRow() throws Exception {
        // Ties on position are broken by comparing the rest of the row, as old gorpipe does, so
        // which rows come first depends on columns nobody asked for. None can be dropped.
        try (SimpleContext ctx = ctx()) {
            String q = "gor in.gor | sort genome | select Chrom,Pos,Gene";
            assertEquals(7, delivered(ctx, q).get(0).size());
            assertSameAnswer(ctx, q);
        }
    }

    @Test
    public void pruningGoesThroughAMerge() throws Exception {
        // MERGE puts rows level in position left first, so it reads only positions.
        try (SimpleContext ctx = ctx()) {
            String q = "gor in.gor | merge in.gor | select Chrom,Pos,Gene";
            List<String> wanted = List.of("Chrom", "Pos", "Gene");
            assertEquals(List.of(wanted, wanted), delivered(ctx, q));
            assertSameAnswer(ctx, q);
        }
    }

    @Test
    public void mergeDashCKeepsTheColumnsItOrdersTiesBy() throws Exception {
        try (SimpleContext ctx = ctx()) {
            String q = "gor in.gor | merge -c Count:n in.gor | select Chrom,Pos,Gene";
            List<String> read = List.of("Chrom", "Pos", "Gene", "Count");
            assertEquals(List.of(read, read), delivered(ctx, q));
            assertSameAnswer(ctx, q);
        }
    }

    @Test
    public void aMergeIsHandedOnlyWhatItNeeds() throws Exception {
        // The WHERE before the MERGE reads Count; the MERGE does not need it, so it is dropped
        // between them, and both inputs reach the MERGE in the same shape.
        try (SimpleContext ctx = ctx()) {
            String q = "gor in.gor | where Count > 500 | merge in.gor | select Chrom,Pos,Gene";
            assertEquals(List.of(List.of("Chrom", "Pos", "Gene", "Count"), List.of("Chrom", "Pos", "Gene")),
                    delivered(ctx, q));
            LogicalPlan optimized = optimize(ctx, q);
            Merge merge = find(optimized, Merge.class);
            assertTrue(merge.left() instanceof Projection);
            assertSameAnswer(ctx, q);
        }
    }

    @Test
    public void pruningGoesThroughStepsThatOnlyNowDescribeThemselves() throws Exception {
        // LEFTJOIN, VARJOIN and ATMAX used to count as reading every column; each now says what it
        // reads, so a source delivers less — and the answer must not change.
        try (SimpleContext ctx = ctx()) {
            String[][] cases = {
                    {"gor in.gor | leftjoin -snpsnp in.gor | select Chrom,Pos,Gene", "Chrom,Pos,Gene"},
                    // VARJOIN compares Ref and Alt, so they are read whatever goes out.
                    {"gor in.gor | varjoin in.gor | select Chrom,Pos,Gene", "Chrom,Pos,Ref,Alt,Gene"},
                    {"gor in.gor | varjoin -r in.gor | select Chrom,Pos,Genex", "Chrom,Pos,Ref,Alt,Gene"},
                    {"gor in.gor | atmax 1000 Count | select Chrom,Pos,Gene", "Chrom,Pos,Gene,Count"}};
            for (String[] c : cases) {
                assertEquals(c[0], List.of(c[1].split(",")), delivered(ctx, c[0]).get(0));
                assertSameAnswer(ctx, c[0]);
            }
        }
    }

    @Test
    public void pruningGoesThroughAJoinOnBothSides() throws Exception {
        try (SimpleContext ctx = ctx()) {
            String q = "gor in.gor | join -snpsnp in.gor | select Chrom,Pos,Gene";
            List<List<String>> sides = delivered(ctx, q);
            assertEquals(List.of("Chrom", "Pos", "Gene"), sides.get(0));
            assertTrue("right side narrowed: " + sides.get(1), sides.get(1).size() < 7);
            assertSameAnswer(ctx, q);
        }
    }

    @Test
    public void aJoinColumnRenamedForTheLeftsKeepsTheLeftOneAndPrunesTheRest() throws Exception {
        try (SimpleContext ctx = ctx()) {
            for (String join : List.of("join", "leftjoin")) {
                String q = "gor in.gor | " + join + " -snpsnp in.gor | select Chrom,Pos,Countx";
                List<List<String>> sides = delivered(ctx, q);
                assertEquals(q, List.of("Chrom", "Pos", "Count"), sides.get(0));
                assertEquals(q, List.of("Chrom", "Pos", "Count"), sides.get(1));
                assertSameAnswer(ctx, q);
            }
        }
    }

    @Test
    public void everyBenchmarkAndMixedQueryAnswersAsBefore() throws Exception {
        try (SimpleContext ctx = ctx()) {
            for (String q : List.of(
                    "gor in.gor",
                    "gor in.gor | select Chrom,Pos,Gene",
                    "gor in.gor | where Count > 500",
                    "gor in.gor | calc Score Pos * 2",
                    "gor in.gor | group 1000000 -gc Gene -count",
                    "gor in.gor | sort genome",
                    "gor in.gor | top 100",
                    "gor in.gor | where Gene >= 'GENE5'",
                    "gor in.gor | calc L len(Gene) | calc U upper(Gene) | calc S substr(Gene,0,4)",
                    "gor in.gor | select Chrom,Pos,Count | calc Twice Count * 2",
                    "gor in.gor | calc Twice Count * 2 | select Chrom,Pos,Twice",
                    "gor in.gor | group 1000000 -sum -avg -min -max -ic Count",
                    "gor in.gor | merge in.gor",
                    "gor in.gor | where Pos < 5000 | merge in.gor",
                    "gor in.gor | join -snpsnp in.gor",
                    "gor in.gor | calc Twice Count * 2 | sort 1000 -c Twice | select Chrom,Pos,Twice",
                    "gor in.gor | merge in.gor | group 1000000 -gc Gene -count",
                    "gor in.gor | join -snpsnp in.gor | where Count > 500 | select Chrom,Pos,Gene",
                    "gor in.gor | where Count > 500 | merge in.gor | sort 1000 -c Gene | top 50",
                    "gor in.gor | leftjoin -snpsnp in.gor | select Chrom,Pos,Gene")) {
                assertSameAnswer(ctx, q);
            }
        }
    }

    // --- helpers ---

    private SimpleContext ctx() throws IOException {
        Path root = tmp.getRoot().toPath();
        Path file = root.resolve("in.gor");
        if (!Files.exists(file)) {
            StringBuilder sb = new StringBuilder(
                    "##types:S,I,S,S,S,I,D\n#Chrom\tPos\tRef\tAlt\tGene\tCount\tVal\n");
            String[] bases = {"A", "C", "G", "T"};
            for (int chr = 1; chr <= 2; chr++) {
                for (int i = 0; i < 400; i++) {
                    // Every third position repeats, so ties on position exist for sorting to break.
                    int pos = 1000 + (i - i % 3) * 37;
                    sb.append("chr").append(chr).append('\t').append(pos).append('\t')
                      .append(bases[i % 4]).append('\t').append(bases[(i * 7) % 4]).append('\t')
                      .append("GENE").append((i * 5) % 9).append('\t').append((i * 53) % 1000)
                      .append('\t').append(String.format(java.util.Locale.ROOT, "%.3f", (i % 17) / 3.0))
                      .append('\n');
                }
            }
            Files.writeString(file, sb.toString());
        }
        return new SimpleContext(root, 1, "prune");
    }

    private static LogicalPlan optimize(SimpleContext ctx, String q) {
        return Optimizer.defaults().optimize(new QueryParser(ctx).parse(q));
    }

    /** The columns each source delivers after optimizing, sources in plan order. */
    private static List<List<String>> delivered(SimpleContext ctx, String q) {
        List<List<String>> out = new ArrayList<>();
        collectScans(optimize(ctx, q), out);
        return out;
    }

    private static void collectScans(LogicalPlan p, List<List<String>> out) {
        if (p instanceof Scan s) out.add(names(s.schema()));
        for (LogicalPlan c : p.children()) collectScans(c, out);
    }

    @SuppressWarnings("unchecked")
    private static <T> T find(LogicalPlan p, Class<T> type) {
        if (type.isInstance(p)) return (T) p;
        for (LogicalPlan c : p.children()) {
            T t = find(c, type);
            if (t != null) return t;
        }
        return null;
    }

    private static void assertSameAnswer(SimpleContext ctx, String q) {
        LogicalPlan parsed = new QueryParser(ctx).parse(q);
        LogicalPlan optimized = Optimizer.defaults().optimize(parsed);
        assertEquals(q, names(parsed.schema()), names(optimized.schema()));
        assertEquals(q, run(ctx, parsed), run(ctx, optimized));
    }

    private static List<String> run(SimpleContext ctx, LogicalPlan plan) {
        PhysicalPlan physical = new QueryPlanner().plan(plan);
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (CloseableBatchIterator it = physical.execute(ctx)) {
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

    private static List<String> names(Schema s) {
        List<String> n = new ArrayList<>();
        for (int i = 0; i < s.size(); i++) n.add(s.field(i).name());
        return n;
    }
}
