package org.gorpipe.gornew;

import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

/**
 * Old gorpipe syntax gornew takes as old gorpipe does: the made-up sources GORROWS and NORROWS,
 * SELECT by column number, range and wildcard, and numbers written with an exponent. Each
 * expected answer is what old gorpipe gives for the same query — a NOR result's header starting
 * with {@code #}, as old gorpipe writes it.
 */
public class OldSyntaxTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void gorrowsCountsPositionsUpToButNotIncludingTheStop() {
        same("gorrows -p chr1:1-4", "chrom\tpos\nchr1\t1\nchr1\t2\nchr1\t3\n");
        same("gorrows -p chr2:10-20 -step 4", "chrom\tpos\nchr2\t10\nchr2\t14\nchr2\t18\n");
    }

    @Test
    public void gorrowsWithASegmentGivesEachRowAStartAndAStop() {
        same("gorrows -p chr1:0-3 -segment 5", "chrom\tbpStart\tbpStop\nchr1\t0\t5\nchr1\t1\t6\nchr1\t2\t7\n");
    }

    @Test
    public void gorrowsNeedsAPositionRangeWithAStop() {
        assertThrows(IllegalArgumentException.class, () -> run("heap", "gorrows"));
        assertThrows(IllegalArgumentException.class, () -> run("heap", "gorrows -p chr1:5"));
    }

    @Test
    public void norrowsNumbersItsRows() {
        same("norrows 3", "#RowNum\n0\n1\n2\n");
        same("norrows 3 -offset 2 -step 5", "#RowNum\n2\n7\n12\n");
    }

    @Test
    public void aNorQuerysHeaderStartsWithAHashAndAGorQuerysDoesNot() throws Exception {
        java.nio.file.Path tsv = tmp.newFile("t.tsv").toPath();
        java.nio.file.Files.writeString(tsv, "#A\tB\n1\tx\n");
        same("nor t.tsv", "#A\tB\n1\tx\n");
        same("nor t.tsv | calc c 2", "#A\tB\tc\n1\tx\t2\n");
        same("gorrows -p chr1:1-2 | merge <(gorrows -p chr1:1-2)", "chrom\tpos\nchr1\t1\nchr1\t1\n");
    }

    @Test
    public void aCreatedTableMayBeNamedBetweenHashes() {
        same("create #r# = gorrows -p chr1:1-3; gor [#r#]", "chrom\tpos\nchr1\t1\nchr1\t2\n");
    }

    @Test
    public void aNumberMayHaveAnExponent() {
        same("gorrows -p chr1:1-3 | calc d 1e-10 | calc e 1E3 | calc f 2.5e2 | calc g 3e+2",
                "chrom\tpos\td\te\tf\tg\nchr1\t1\t1.0E-10\t1000.0\t250.0\t300.0\n"
                        + "chr1\t2\t1.0E-10\t1000.0\t250.0\t300.0\n");
        same("norrows 2 | calc x 1.5E-3*2", "#RowNum\tx\n0\t0.003\n1\t0.003\n");
    }

    @Test
    public void selectTakesColumnNumbersRangesAndWildcards() {
        String rows = "gorrows -p chr1:1-2 | calc a 1 | calc b 2 | select ";
        same(rows + "1,2,4", "chrom\tpos\tb\nchr1\t1\t2\n");
        same(rows + "1-3", "chrom\tpos\ta\nchr1\t1\t1\n");
        same(rows + "1,2,3-", "chrom\tpos\ta\tb\nchr1\t1\t1\t2\n");
        same("gorrows -p chr1:1-2 | calc a 1 | calc ab 2 | select 1,2,a*", "chrom\tpos\ta\tab\nchr1\t1\t1\t2\n");
        same("norrows 2 | calc a 1 | select 2,1", "#a\tRowNum\n1\t0\n1\t1\n");
    }

    private void same(String query, String expected) {
        for (String model : List.of("heap", "arrow", "line")) {
            assertEquals(model + ": " + query, expected, run(model, query));
        }
    }

    private String run(String model, String query) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(tmp.getRoot().toPath(), 1, "old-syntax")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(query, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
