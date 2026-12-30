package org.gorpipe.gornew.oldgor;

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
                // REPLACE, here of what only old gorpipe evaluates, reads the column it replaces, wanted
                // after it or not.
                {"replace Word reverse(Word) | select Chrom,Pos,Num", "Chrom,Pos,Num,Word"},
                {"replace Word upper(Frac) | select Chrom,Pos,Word", "Chrom,Pos,Frac,Word"},
                {"calcifmissing Extra Num+1 | select Chrom,Pos,Extra", "Chrom,Pos,Num"},
                // A column that is there already is not computed: CALCIFMISSING only renames.
                {"calcifmissing Num Frac+1 | select Chrom,Pos,Num", "Chrom,Pos,Num"},
                // Columns reached by number, or the whole row, are not named: everything is read.
                {"calcifmissing Extra #3 | select Chrom,Pos,Extra", "Chrom,Pos,Num,Frac,Word,1000G_AF,gnomAD.AF"},
                {"replace Word reverse(#rc) | select Chrom,Pos,Word", "Chrom,Pos,Num,Frac,Word,1000G_AF,gnomAD.AF"},
                // A name that is not a plain word is still found in the expression.
                {"calcifmissing Extra 1000G_AF+1 | select Chrom,Pos,Extra", "Chrom,Pos,1000G_AF"},
                {"replace Word gnomAD.AF | select Chrom,Pos,Word", "Chrom,Pos,Word,gnomAD.AF"},
                // Subsets and reorderings read nothing.
                {"tryselect Chrom,Pos,Num,Word | select Chrom,Pos,Num", "Chrom,Pos,Num"},
                {"columnreorder Chrom,Pos,Word,Num | select Chrom,Pos,Num", "Chrom,Pos,Num"},
                // Moving other columns in front of the position renames Chrom and Pos.
                {"columnreorder Word | select Chrom,Pos", "Chrom,Pos,Num,Frac,Word,1000G_AF,gnomAD.AF"},
                {"columnsort Chrom,Pos,Word | select Chrom,Pos,Num", "Chrom,Pos,Num"},
                // Filters read what their expression names.
                {"trywhere Frac > 1 | select Chrom,Pos,Num", "Chrom,Pos,Num,Frac"},
                {"until Num > 5 | select Chrom,Pos,Word", "Chrom,Pos,Num,Word"},
                {"throwif Num > 100 -m 'stop' | select Chrom,Pos,Word", "Chrom,Pos,Num,Word"},
                {"trywhere #3 > 1 | select Chrom,Pos,Num", "Chrom,Pos,Num,Frac,Word,1000G_AF,gnomAD.AF"},
                // Counting and skipping rows reads only what rows are grouped by.
                {"skip 3 | select Chrom,Pos,Num", "Chrom,Pos,Num"},
                {"rownum | select Chrom,Pos,rownum", "Chrom,Pos"},
                {"rownum -gc Word | select Chrom,Pos,rownum", "Chrom,Pos,Word"},
                // RANK and GRANNO read the column ranked or aggregated and those grouped by.
                {"rank 1000 Num | select Chrom,Pos,rank_Num", "Chrom,Pos,Num"},
                {"rank chrom Frac -gc Word -o asc | select Chrom,Pos,rank_Frac", "Chrom,Pos,Frac,Word"},
                {"rank genome #3 | select Chrom,Pos,rank_Num", "Chrom,Pos,Num"},
                {"granno 100 -count | select Chrom,Pos,allCount", "Chrom,Pos"},
                {"granno chrom -sum -ic Num -gc Word | select Chrom,Pos,Frac", "Chrom,Pos,Num,Frac,Word"},
                {"granno genome -max -fc Frac -ac 1000G_AF | select Chrom,Pos", "Chrom,Pos,Frac,1000G_AF"},
                {"first 3 | select Chrom,Pos", "Chrom,Pos"},
                {"colsplit Word 2 W | select Chrom,Pos,W_1", "Chrom,Pos,Word"},
                {"split Word | select Chrom,Pos,Num", "Chrom,Pos,Num,Word"},
                // A command with no adapter of its own reads everything.
                {"verifyorder | select Chrom,Pos,Num", "Chrom,Pos,Num,Frac,Word,1000G_AF,gnomAD.AF"},
                // DISTINCT compares whole rows, so it reads every column too.
                {"distinct | select Chrom,Pos,Num", "Chrom,Pos,Num,Frac,Word,1000G_AF,gnomAD.AF"}};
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
                    "replace Word reverse(Word) | where Num > 2",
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
            for (String step : List.of("replace Word reverse(Word) | select Chrom,Pos,Word",
                    "hide Word | select Chrom,Pos,Num",
                    "calcifmissing Extra Num+1 | select Chrom,Pos,Extra")) {
                LogicalPlan optimized = org.gorpipe.gornew.optimizer.Optimizer.defaults()
                        .optimize(parse(ctx, root, "gor in.gor | " + step));
                LogicalPlan old = optimized.children().get(0);
                assertTrue(step, scan(optimized).schema().size() < 5);
                var flow = ColumnFlowAnalyzer.analyze(optimized).of(old);
                // Described, not generic: it reads less than it is given, and carries something.
                assertTrue(step, flow.inputs().get(0).used().size() < flow.inputs().get(0).in().size()
                        || flow.out().stream().anyMatch(c ->
                                c.origin() == org.gorpipe.gornew.flow.OutColumn.Origin.CARRIED));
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
        StringBuilder sb = new StringBuilder("#Chrom\tPos\tNum\tFrac\tWord\t1000G_AF\tgnomAD.AF\n");
        for (int i = 0; i < 50; i++) {
            sb.append("chr1\t").append(100 + i).append('\t').append(i % 7).append('\t')
              .append(i % 3).append(".5\tw").append(i % 4).append("\t0.").append(i % 9)
              .append("\t0.0").append(i % 5).append('\n');
        }
        Files.writeString(root.resolve("in.gor"), sb.toString());
        return root;
    }
}
