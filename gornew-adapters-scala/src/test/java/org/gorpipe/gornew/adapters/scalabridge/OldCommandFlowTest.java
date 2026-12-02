package org.gorpipe.gornew.adapters.scalabridge;

import org.gorpipe.gor.session.GorContext;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.flow.ColumnFlowAnalyzer;
import org.gorpipe.gornew.logical.LogicalPlan;
import org.gorpipe.gornew.logical.Scan;
import org.gorpipe.gornew.parser.QueryParser;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * What the adapters for old gorpipe commands say about columns: what each reads, and so what the
 * source has to deliver, and which columns a later step's types are traced back through.
 */
public class OldCommandFlowTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @BeforeClass
    public static void oldEngine() {
        OldEngineTestSupport.ensureOldEngineReady();
    }

    @Test
    public void sourcesDeliverOnlyWhatAnOldCommandAndWhatFollowsItRead() throws IOException {
        Path root = fixture();
        String[][] cases = {
                {"hide Word | select Chrom,Pos,Num", "Chrom,Pos,Num"},
                {"tryhide Word,Nope | select Chrom,Pos,Num", "Chrom,Pos,Num"},
                // REPLACE reads the column it replaces, wanted after it or not.
                {"replace Word upper(Word) | select Chrom,Pos,Num", "Chrom,Pos,Num,Word"},
                {"replace Word upper(Frac) | select Chrom,Pos,Word", "Chrom,Pos,Frac,Word"},
                {"calcifmissing Extra Num+1 | select Chrom,Pos,Extra", "Chrom,Pos,Num"},
                // A column that is there already is not computed: CALCIFMISSING only renames.
                {"calcifmissing Num Frac+1 | select Chrom,Pos,Num", "Chrom,Pos,Num"},
                // Columns reached by number, or the whole row, are not named: everything is read.
                {"calcifmissing Extra #3 | select Chrom,Pos,Extra", "Chrom,Pos,Num,Frac,Word"},
                {"replace Word #rc | select Chrom,Pos,Word", "Chrom,Pos,Num,Frac,Word"},
                // A command with no adapter of its own reads everything.
                {"distinct | select Chrom,Pos,Num", "Chrom,Pos,Num,Frac,Word"}};
        try (SimpleContext ctx = new SimpleContext(root, 1, "oldflow")) {
            for (String[] c : cases) {
                LogicalPlan plan = parse(ctx, root, "gor in.gor | " + c[0]);
                List<String> needed = ColumnFlowAnalyzer.analyze(plan).neededFromSources()
                        .values().iterator().next();
                assertEquals(c[0], c[1], String.join(",", needed));
            }
        }
    }

    @Test
    public void aColumnReadAsANumberAfterAnOldCommandIsTypedAtItsSource() throws IOException {
        Path root = fixture();
        try (SimpleContext ctx = new SimpleContext(root, 1, "oldflow")) {
            for (String step : List.of("hide Word | where Num > 2",
                    "replace Word upper(Word) | where Num > 2",
                    "calcifmissing Extra 1 | where Num > 2")) {
                LogicalPlan plan = parse(ctx, root, "gor in.gor | " + step);
                Scan scan = scan(plan);
                assertTrue(step, scan.source().declaresTypes());
                assertEquals(step, DataType.INT, scan.schema().field(2).type());
            }
        }
    }

    @Test
    public void anOldCommandStaysDescribedOnceColumnsBeforeItAreDropped() throws IOException {
        Path root = fixture();
        try (SimpleContext ctx = new SimpleContext(root, 1, "oldflow")) {
            for (String step : List.of("replace Word upper(Word) | select Chrom,Pos,Word",
                    "hide Word | select Chrom,Pos,Num",
                    "calcifmissing Extra Num+1 | select Chrom,Pos,Extra")) {
                LogicalPlan optimized = org.gorpipe.gornew.optimizer.Optimizer.defaults()
                        .optimize(parse(ctx, root, "gor in.gor | " + step));
                LogicalPlan old = optimized.children().get(0);
                assertTrue(step, scan(optimized).schema().size() < 5);
                assertEquals(step, org.gorpipe.gornew.flow.RowEffect.PRESERVED,
                        ColumnFlowAnalyzer.analyze(optimized).of(old).rows());
            }
        }
    }

    private static LogicalPlan parse(SimpleContext ctx, Path root, String q) {
        GorContext gc = CommandRegistryAdapter.defaultContext(root.toString(),
                root.resolve("cache").toString());
        return new QueryParser(ctx, new OldCommandHeaderResolver(gc)).parse(q);
    }

    private static Scan scan(LogicalPlan plan) {
        while (!(plan instanceof Scan)) plan = plan.children().get(0);
        return (Scan) plan;
    }

    private Path fixture() throws IOException {
        Path root = tmp.getRoot().toPath();
        StringBuilder sb = new StringBuilder("#Chrom\tPos\tNum\tFrac\tWord\n");
        for (int i = 0; i < 50; i++) {
            sb.append("chr1\t").append(100 + i).append('\t').append(i % 7).append('\t')
              .append(i % 3).append(".5\tw").append(i % 4).append('\n');
        }
        Files.writeString(root.resolve("in.gor"), sb.toString());
        return root;
    }
}
