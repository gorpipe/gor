package org.gorpipe.gornew.oldgor;

import org.gorpipe.gor.session.GorContext;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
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

/**
 * Old gorpipe commands that change the header, followed by steps that read the changed columns.
 *
 * gornew learns an old command's output header from old gorpipe while the query is parsed, so a
 * later step can name a renamed or added column, and a column carried through a header-only
 * command keeps its identity and type. Every query here is compared, header and rows, with what
 * old gorpipe answers, on files with and without declared types and with empty cells.
 */
public class OldCommandHeaderTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final List<String> MODELS = List.of("heap", "arrow", "line");

    private static final List<String> QUERIES = List.of(
            "rename Num N | where N > 2",
            "rename Num N | sort genome -c N:n",
            "rename Num N | calc M N + 1",
            "rename Num N | select Chrom,Pos,N",
            "rename Num N | select Chrom,Pos,N | where N > 2",
            "rename #3 N | where N > 2",
            "rename (N.*) X_#{1} | where X_Num > 2",
            // A swap: Num ends up holding the decimals, Frac the integers.
            "rename Num Tmp | rename Frac Num | rename Tmp Frac | where Num > 1 | where Frac > 2",
            "prefix Num X | where X_Num > 2",
            "calcifmissing Num 0 | where Num > 2",
            "calcifmissing Extra 7 | where Extra > 2 and Num > 2",
            "hide Word | where Num > 2",
            // Unfiltered, so decimals spelled 1.00 and empty cells reach the output.
            "hide Word", "hide Word | sort genome -c Num:n", "calcifmissing Extra 7",
            "calcifmissing Extra 7 | calc M Frac * 2",
            "rename Num N | group 1000 -sum -ic N",
            // Old commands the optimizer prunes through: columns nothing reads are dropped
            // before them, and they are fed empty cells in their place.
            "hide Word | select Chrom,Pos,Num | where Num > 2",
            "tryhide Word,Nope | select Chrom,Pos,Frac",
            "replace Word upper(Word) | select Chrom,Pos,Word",
            "replace Word upper(Word) | where Num > 2",
            "replace Frac if(Frac='','none',Frac) | select Chrom,Pos,Frac",
            "calcifmissing Extra Num+1 | select Chrom,Pos,Extra",
            "calcifmissing Extra Num+1 | where Extra > 2",
            "calcifmissing Extra #3 | select Chrom,Pos,Extra",
            // REPLACE can change a column's type; what follows reads the new values.
            "replace Num if(Num>2,'big','small') | where Num = 'big'",
            "replace Num if(Num>2,'big','small') | sort genome -c Num",
            "replace Word len(Word) | where Word > 3",
            "replace Num Num*2 | where Num > 4",
            // Column subsets and reorderings: copies of input columns, nothing read.
            "tryselect Chrom,Pos,Num,Word | select Chrom,Pos,Num",
            "tryselect Chrom,Pos,Num,Nope | where Num > 2",
            "columnreorder Chrom,Pos,Word,Num | select Chrom,Pos,Num",
            // In GOR mode the named columns go first, and Chrom and Pos are renamed behind them.
            "columnreorder Word | where Num > 2",
            "columnsort Chrom,Pos,Word,Frac | select Chrom,Pos,Frac",
            // Row filters on one expression: read what it names.
            "trywhere Frac > 1 | select Chrom,Pos,Num",
            "trywhere Nope > 1 | select Chrom,Pos,Num",
            "until Num > 5 | select Chrom,Pos,Word",
            "throwif Num > 100 | select Chrom,Pos,Word",
            "throwif Num > 100 -m 'too big' | where Frac > 1",
            // Rows counted or skipped: nothing read but a grouping column.
            "skip 7 | select Chrom,Pos,Num",
            "rownum | select Chrom,Pos,rownum",
            "rownum | where rownum > 50",
            "rownum -gc Word | select Chrom,Pos,rownum",
            // Commands that drop or count rows, followed by a filter or a limit on a column they
            // carry: the filter must stay after them, not move before.
            "skip 7 | where Num > 2", "rownum | where Num > 2", "until Num > 5 | where Frac > 1",
            "skip 7 | top 3", "trywhere Num > 2 | top 4 | select Chrom,Pos,Word",
            // Commands run on the cells they read, every column of the output kept: columns named
            // by number or by range must still mean what they meant in the full header.
            "replace #3 Num+1", "replace Num-Frac 'x'", "replace Word upper(Word)",
            "rownum -gc #5", "rownum", "calcifmissing Extra Num*2", "calcifmissing Extra #4",
            "trywhere Num > 2", "skip 5", "until Pos > 150", "throwif Num > 100",
            // After a filter, whose batches are selections over the rows read.
            "where Num > 2 | rownum", "trywhere Num > 2 | replace Word upper(Word)",
            "skip 5 | calcifmissing Extra Num*2 | where Extra > 4",
            // Picking and ordering columns: no old command needed at all.
            "tryselect Chrom,Pos,Frac,Num", "hide Frac | where Num > 2");

    /** The same commands over NOR input, whose first two columns are not a position. */
    private static final List<String> NOR_QUERIES = List.of(
            "nor in.tsv | rename Score S | where S > 2",
            "nor in.tsv | hide Word | where Score > 2",
            "nor in.tsv | replace Word upper(Word)",
            "nor in.tsv | replace Name upper(Name) | select Name,Score",
            "nor in.tsv | calcifmissing Extra Score+1 | select Extra",
            "nor in.tsv | distinct",
            "nor in.tsv | tryselect Name,Score | where Score > 2",
            "nor in.tsv | columnreorder Word | select Word,Score",
            "nor in.tsv | trywhere Score > 2 | select Name",
            "nor in.tsv | skip 3 | select Word",
            "nor in.tsv | rownum | select Name,rownum",
            "nor in.tsv | rownum -gc Word | select Name,rownum",
            "nor in.tsv | rownum | select rownum", "nor in.tsv | skip 4 | top 2");

    @BeforeClass
    public static void oldEngine() {
        OldEngineTestSupport.ensureOldEngineReady();
    }

    @Test
    public void untypedFileAnswersAsOldGorpipe() throws IOException {
        assertAllMatch(false);
    }

    @Test
    public void typedFileAnswersAsOldGorpipe() throws IOException {
        assertAllMatch(true);
    }

    @Test
    public void norInputAnswersAsOldGorpipe() throws IOException {
        assertAllMatch(false, NOR_QUERIES);
    }

    private void assertAllMatch(boolean typed) throws IOException {
        List<String> queries = new ArrayList<>();
        for (String step : QUERIES) queries.add("gor in.gor | " + step);
        assertAllMatch(typed, queries);
    }

    private void assertAllMatch(boolean typed, List<String> queries) throws IOException {
        Path root = tmp.newFolder().toPath();
        Files.writeString(root.resolve("in.gor"), fixture(typed));
        Files.writeString(root.resolve("in.tsv"), norFixture());
        List<String> mismatches = new ArrayList<>();
        for (String q : queries) {
            List<String> expected;
            try {
                expected = old(root, q);
            } catch (RuntimeException e) {
                throw new IllegalStateException("Old gorpipe fails on " + q, e);
            }
            for (String model : MODELS) {
                List<String> actual;
                try {
                    actual = gornew(root, q, model);
                } catch (RuntimeException e) {
                    mismatches.add(q + " [" + model + "]: " + e);
                    continue;
                }
                if (!expected.equals(actual)) {
                    mismatches.add(q + " [" + model + "]: " + firstDifference(expected, actual));
                }
            }
        }
        assertEquals((typed ? "declared" : "inferred") + " types:\n" + String.join("\n", mismatches),
                0, mismatches.size());
    }

    @Test
    public void scriptsFindOldGorpipeOnTheClasspath() throws IOException {
        // What the command line and the benchmark run: no planner or resolver handed in, so old
        // gorpipe is found through ServiceLoader.
        Path root = tmp.newFolder("script").toPath();
        Files.writeString(root.resolve("in.gor"), fixture(false));
        for (String step : List.of("rename Num N | where N > 2", "hide Word | where Num > 2",
                "replace Word upper(Word) | where Num > 2")) {
            String q = "gor in.gor | " + step;
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            try (SimpleContext ctx = new SimpleContext(root, 1, "script")) {
                new org.gorpipe.gornew.script.ScriptExecutor(ctx).run(q,
                        new org.gorpipe.gornew.execution.StdoutSink(
                                new java.io.PrintStream(bytes, true, java.nio.charset.StandardCharsets.UTF_8)));
            }
            List<String> lines = List.of(bytes.toString(java.nio.charset.StandardCharsets.UTF_8).split("\n"));
            assertEquals(q, old(root, q), lines);
        }
    }

    private static String firstDifference(List<String> expected, List<String> actual) {
        int n = Math.min(expected.size(), actual.size());
        for (int i = 0; i < n; i++) {
            if (!expected.get(i).equals(actual.get(i))) {
                return "line " + i + ": expected <" + expected.get(i) + "> got <" + actual.get(i) + ">";
            }
        }
        return "expected " + expected.size() + " lines, got " + actual.size();
    }

    private static String fixture(boolean typed) {
        StringBuilder sb = new StringBuilder();
        if (typed) sb.append("##types:S,I,I,D,S\n");
        sb.append("#Chrom\tPos\tNum\tFrac\tWord\n");
        String[] words = {"apple", "", "banana", "x", "cherry"};
        for (int i = 0; i < 60; i++) {
            sb.append("chr1\t").append(100 + (i / 3) * 10).append('\t')
              .append(i % 3 == 0 ? "" : String.valueOf((i * 7) % 11 - 2)).append('\t')
              .append(i % 4 == 0 ? "" : String.format(Locale.ROOT, "%.2f", (i % 9) / 3.0))
              .append('\t')
              .append(i % 5 == 0 ? "" : words[i % words.length]).append('\n');
        }
        return sb.toString();
    }

    /** Rows that do not start with a position: names, scores, words. */
    private static String norFixture() {
        StringBuilder sb = new StringBuilder("#Name\tScore\tWord\n");
        for (int i = 0; i < 30; i++) {
            sb.append("n").append(i).append('\t').append(i % 3 == 0 ? "" : String.valueOf(i % 7))
              .append('\t').append(i % 4 == 0 ? "" : "w" + (i % 5)).append('\n');
        }
        return sb.toString();
    }

    /**
     * Old gorpipe's answer, header first. For NOR it is run the way its test harness runs it,
     * which shows the two placeholder columns old gorpipe puts in front of NOR rows; they are not
     * part of the answer.
     */
    private static List<String> old(Path root, String q) {
        String out = gorsat.TestUtils.runGorPipe(q, root.toString(),
                oldCache(root), false, "", new String[]{"test", "user_data", "result_cache"});
        List<String> lines = new ArrayList<>(List.of(out.split("\n")));
        if (q.startsWith("nor ")) {
            lines.replaceAll(l -> l.split("\t", 3).length < 3 ? "" : l.split("\t", 3)[2]);
        }
        return lines;
    }

    /** gornew's answer, header first. */
    private static List<String> gornew(Path root, String q, String model) {
        GorContext gc = CommandRegistryAdapter.defaultContext(root.toString(),
                root.resolve("cache").toString());
        try (SimpleContext ctx = new SimpleContext(root, 1, "oldheader")) {
            ctx.setRowModel(RowModels.require(model));
            LogicalPlan logical = Optimizer.defaults().optimize(
                    new QueryParser(ctx, new OldCommandHeaderResolver(gc)).parse(q));
            PhysicalPlan plan = new BridgedQueryPlanner(gc).plan(logical);
            List<String> out = new ArrayList<>();
            Schema schema = plan.schema();
            StringBuilder sb = new StringBuilder();
            for (int c = 0; c < schema.size(); c++) {
                if (c > 0) sb.append('\t');
                sb.append(schema.field(c).name());
            }
            out.add(sb.toString());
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
