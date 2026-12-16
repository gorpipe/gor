package org.gorpipe.gornew.oldgor;

import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.logical.OldHeader;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.gorpipe.gornew.execution.StdoutSink;
import org.junit.BeforeClass;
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
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Adjacent steps on old gorpipe run as one old pipeline. They answer as old gorpipe does, and as
 * the same steps run one at a time do; a run whose steps all make the same claim about rows is
 * traced as one command.
 */
public class FusedOldStepsTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass
    public static void oldEngine() {
        OldEngineTestSupport.ensureOldEngineReady();
    }

    private static final List<String> MODELS = List.of("heap", "arrow", "line");

    /** Chains of old steps: traced alike, traced differently, untraced, NOR, and steps needing types. */
    private static final String[] QUERIES = {
            "gor in.gor | replace Word upper(Word) | replace Word lower(Word)",
            "gor in.gor | colsplit Word 2 W | replace W_1 upper(W_1)",
            "gor in.gor | rank 10 Num -gc Word | calc Y Num+1",
            "gor in.gor | trywhere Num > 2 | skip 1",
            "gor in.gor | calc X Num+0 | where X > 2",
            "gor in.gor | calc X Num*2 | where X > 2 | top 30",
            "gor in.gor | split Word -s ',' | distinct",
            "gor in.gor | replace Word upper(Word) | split Word -s ',' | calc L len(Word)",
            "nor words.tsv | calc S Score*2 | where S > 1",
    };

    @Test
    public void aFusedRunAnswersAsOldGorpipeAndAsItsStepsOneAtATime() throws IOException {
        Path root = fixture();
        for (String q : QUERIES) {
            List<String> old = old(root, q);
            for (String model : MODELS) {
                assertEquals(q + " [" + model + "] fused", old, gornew(root, q, model, true));
                assertEquals(q + " [" + model + "] one at a time", old, gornew(root, q, model, false));
            }
        }
    }

    @Test
    public void adjacentOldStepsArePlannedAsOneWhenFused() throws IOException {
        Path root = fixture();
        gorsat.process.PipeInstance.initialize();
        String[][] cases = {
                // query, fused, one at a time
                {"replace Word upper(Word) | replace Word lower(Word)",
                        "TracedOldCommandExec:1", "TracedOldCommandExec:2"},
                {"split Word -s ',' | split Word -s ';'", "OldAnalysisAdapter:1", "OldAnalysisAdapter:2"},
                // A run of traced and untraced steps is run whole, untraced.
                {"replace Word upper(Word) | split Word -s ','", "OldAnalysisAdapter:1", "OldAnalysisAdapter:1"},
                // A native step between old ones ends a run.
                {"split Word -s ',' | where Num > 1 | split Word -s ';'",
                        "OldAnalysisAdapter:2", "OldAnalysisAdapter:2"},
        };
        try (SimpleContext ctx = new SimpleContext(root, 1, "fused")) {
            // REPLACE and SPLIT on old gorpipe; WHERE stays native.
            ctx.setAsOld(Set.of("replace", "split"));
            var gc = CommandRegistryAdapter.defaultContext(root.toString(), root.resolve("c").toString());
            for (String[] c : cases) {
                var logical = Optimizer.defaults().optimize(
                        new QueryParser(ctx, new OldCommandHeaderResolver(gc)).parse("gor in.gor | " + c[0]));
                assertPlanned(c[0] + " fused", c[1], new BridgedQueryPlanner(() -> gc, true).plan(logical).explainTree());
                assertPlanned(c[0] + " one at a time", c[2],
                        new BridgedQueryPlanner(() -> gc, false).plan(logical).explainTree());
            }
        }
    }

    private static void assertPlanned(String what, String expected, String explained) {
        String node = expected.substring(0, expected.indexOf(':'));
        int count = Integer.parseInt(expected.substring(expected.indexOf(':') + 1));
        int found = explained.split(node, -1).length - 1;
        assertEquals(what + ":\n" + explained, count, found);
    }

    @Test
    public void stepsKeepingEveryRowComposeIntoOneSuchCommand() {
        // A makes X from B; the second step reads X and A, and makes Y.
        OldHeader first = new OldHeader(List.of("Chrom", "Pos", "A", "B"), List.of("Chrom", "Pos", "A", "B", "X"),
                false, Arrays.asList("Chrom", "Pos", "A", "B", null), List.of("B"), OldHeader.Rows.PRESERVED);
        OldHeader second = new OldHeader(List.of("Chrom", "Pos", "A", "B", "X"), List.of("Chrom", "Pos", "A", "X", "Y"),
                false, Arrays.asList("Chrom", "Pos", "A", "X", null), List.of("A", "X"), OldHeader.Rows.PRESERVED);
        OldHeader both = BridgedQueryPlanner.compose(List.of(first, second));
        assertNotNull(both);
        assertEquals(List.of("Chrom", "Pos", "A", "B"), both.in());
        assertEquals(List.of("Chrom", "Pos", "A", "X", "Y"), both.out());
        assertEquals(Arrays.asList("Chrom", "Pos", "A", null, null), both.from());
        // X is made within the run, so only A and B are read from the input.
        assertEquals(List.of("A", "B"), both.reads());
        assertEquals(OldHeader.Rows.PRESERVED, both.rows());
    }

    @Test
    public void stepsThatCannotBeTracedAsOneDoNotCompose() {
        List<String> in = List.of("Chrom", "Pos", "A");
        List<String> all = Arrays.asList("Chrom", "Pos", "A");
        OldHeader keeps = new OldHeader(in, in, false, all, List.of("A"), OldHeader.Rows.PRESERVED);
        OldHeader filters = new OldHeader(in, in, false, all, List.of("A"), OldHeader.Rows.FILTERED);
        OldHeader readsAny = new OldHeader(in, in, false, all, null, OldHeader.Rows.FILTERED);
        // Different claims about rows.
        assertNull(BridgedQueryPlanner.compose(List.of(keeps, filters)));
        // A step not given what the one before it gives.
        OldHeader other = new OldHeader(List.of("Chrom", "Pos", "B"), List.of("Chrom", "Pos", "B"), false,
                Arrays.asList("Chrom", "Pos", "B"), List.of("B"), OldHeader.Rows.PRESERVED);
        assertNull(BridgedQueryPlanner.compose(List.of(keeps, other)));
        // A column named twice.
        List<String> twice = List.of("Chrom", "Pos", "A", "A");
        OldHeader dup = new OldHeader(twice, twice, false, Arrays.asList("Chrom", "Pos", "A", "A"), List.of("A"),
                OldHeader.Rows.PRESERVED);
        assertNull(BridgedQueryPlanner.compose(List.of(dup, dup)));
        // A step that may read anything makes the run read anything.
        OldHeader both = BridgedQueryPlanner.compose(List.of(filters, readsAny));
        assertNotNull(both);
        assertNull(both.reads());
        assertEquals(OldHeader.Rows.FILTERED, both.rows());
    }

    @Test
    public void fusingIsTheProcessDefaultAndCanBeTurnedOff() {
        try (SimpleContext ctx = new SimpleContext(tmp.getRoot().toPath(), 1, "fused")) {
            assertTrue(ctx.fuseOld());
            ctx.setFuseOld(false);
            assertEquals(false, ctx.fuseOld());
        }
    }

    private static List<String> gornew(Path root, String q, String model, boolean fuse) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "fused")) {
            ctx.setRowModel(RowModels.require(model));
            ctx.setAsOld(Set.of("all"));
            ctx.setFuseOld(fuse);
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return lines(bytes.toString(StandardCharsets.UTF_8));
    }

    /** Old gorpipe's answer, without the ChromNOR and PosNOR its NOR rows lead with. */
    private static List<String> old(Path root, String q) throws IOException {
        Path cache = Files.createDirectories(root.resolve(".old-cache"));
        List<String> out = lines(gorsat.TestUtils.runGorPipe(q, root.toString(), cache.toString(), false, "",
                new String[]{"test", "user_data", "result_cache"}));
        if (out.isEmpty() || !out.get(0).startsWith("ChromNOR\tPosNOR\t")) return out;
        List<String> nor = new ArrayList<>(out.size());
        for (String line : out) nor.add(line.split("\t", 3)[2]);
        return nor;
    }

    private static List<String> lines(String text) {
        List<String> out = new ArrayList<>(List.of(text.split("\n")));
        if (!out.isEmpty()) out.set(0, out.get(0).replaceFirst("^#", ""));
        return out;
    }

    private Path fixture() throws IOException {
        Path root = tmp.newFolder().toPath();
        StringBuilder sb = new StringBuilder("#Chrom\tPos\tNum\tFrac\tWord\n");
        String[] words = {"ap,ple", "", "ban;ana", "x", "ch,er;r,y"};
        for (int i = 0; i < 60; i++) {
            sb.append(i < 40 ? "chr1" : "chr2").append('\t').append(100 + (i % 40 / 3) * 10).append('\t')
              .append(i % 3 == 0 ? "" : String.valueOf((i * 7) % 11 - 2)).append('\t')
              .append(i % 4 == 0 ? "" : String.format(Locale.ROOT, "%.2f", (i % 9) / 3.0)).append('\t')
              .append(i % 5 == 0 ? "" : words[i % words.length]).append('\n');
        }
        Files.writeString(root.resolve("in.gor"), sb.toString());
        Files.writeString(root.resolve("words.tsv"), "#Word\tScore\napple\t1\nbanana\t2\nx\t0\ncherry\t\n");
        return root;
    }
}
