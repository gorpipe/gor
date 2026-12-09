package org.gorpipe.gornew;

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

import static org.junit.Assert.assertEquals;

/**
 * MAP of a text file, answered by gornew as old gorpipe's MapLookup answers it, in every row
 * model: a key on several lines has its values joined by commas, a line too short for the key and
 * every value is passed over, an empty key is a key, and a row whose key is not there gets -m's
 * value or is dropped.
 */
public class MapLookupTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void lookupsAnswerAsOldGorpipeInEveryModel() throws IOException {
        Path root = tmp.newFolder("project").toPath();
        Files.writeString(root.resolve("in.gor"), "#Chrom\tPos\tWord\tN\n"
                + "chr1\t1\tapple\t1\n" + "chr1\t2\t\t2\n" + "chr1\t3\tBanana\t3\n" + "chr2\t4\tx\t4\n");
        Files.writeString(root.resolve("lookup.tsv"), "#Word\tA\tB\n"
                + "apple\t1\ta\n" + "apple\t2\n" + "\t9\tempty\n" + "banana\t5\tb\n"
                + "apple\t3\tc\n" + "x\t\t\n");
        Files.writeString(root.resolve("pair.tsv"), "#Chrom\tWord\tV\nchr1\tapple\t1\nchr2\tapple\t2\n");
        Files.writeString(root.resolve("nohead.txt"), "apple\tq\nx\tr\n");
        String head = "Chrom\tPos\tWord\tN";
        String[][] cases = {
                {"gor in.gor | map -c Word -m NA lookup.tsv",
                        head + "\tA\tB\nchr1\t1\tapple\t1\t1,3\ta,c\nchr1\t2\t\t2\t9\tempty\n"
                                + "chr1\t3\tBanana\t3\tNA\tNA\nchr2\t4\tx\t4\t\t\n"},
                {"gor in.gor | map -c Word lookup.tsv",
                        head + "\tA\tB\nchr1\t1\tapple\t1\t1,3\ta,c\nchr1\t2\t\t2\t9\tempty\nchr2\t4\tx\t4\t\t\n"},
                // apple's second line has no B: old gorpipe fails on it, gornew reads it as empty.
                {"gor in.gor | map -c Word -cis -n B lookup.tsv",
                        head + "\tB\nchr1\t1\tapple\t1\ta,,c\nchr1\t2\t\t2\tempty\n"
                                + "chr1\t3\tBanana\t3\tb\nchr2\t4\tx\t4\t\n"},
                {"gor in.gor | map -c Word -n A lookup.tsv",
                        head + "\tA\nchr1\t1\tapple\t1\t1,2,3\nchr1\t2\t\t2\t9\nchr2\t4\tx\t4\t\n"},
                {"gor in.gor | map -c Chrom,Word -m - pair.tsv",
                        head + "\tV\nchr1\t1\tapple\t1\t1\nchr1\t2\t\t2\t-\nchr1\t3\tBanana\t3\t-\nchr2\t4\tx\t4\t-\n"},
                {"gor in.gor | map -c Word -m 0 nohead.txt | select Chrom,Pos,col2",
                        "Chrom\tPos\tcol2\nchr1\t1\tq\nchr1\t2\t0\nchr1\t3\t0\nchr2\t4\tr\n"},
                {"gor in.gor | map -c Word -m NA lookup.tsv | map -c Word -n A -m NA lookup.tsv | select Chrom,Pos,Ax",
                        "Chrom\tPos\tAx\nchr1\t1\t1,2,3\nchr1\t2\t9\nchr1\t3\tNA\nchr2\t4\t\n"},
        };
        for (String model : new String[]{"heap", "arrow", "line"}) {
            for (String[] c : cases) assertEquals(c[0] + " under " + model, c[1], run(root, model, c[0]));
        }
    }

    /** The file is read when the query runs, not when it is planned or explained. */
    @Test
    public void planningAndExplainingDoNotReadTheFile() throws IOException {
        Path root = tmp.newFolder("project").toPath();
        Files.writeString(root.resolve("in.gor"), "#Chrom\tPos\tWord\nchr1\t1\tapple\n");
        Path lookup = root.resolve("lookup.tsv");
        Files.writeString(lookup, "#Word\tA\napple\t1\n");
        try (SimpleContext ctx = new SimpleContext(root, 1, "map")) {
            var logical = new org.gorpipe.gornew.parser.QueryParser(ctx).parse("gor in.gor | map -c Word lookup.tsv");
            var physical = new org.gorpipe.gornew.planner.QueryPlanner().plan(
                    org.gorpipe.gornew.optimizer.Optimizer.defaults().optimize(logical));
            Files.writeString(lookup, "#Word\tA\napple\t2\n");
            physical.explainTree();
            StringBuilder seen = new StringBuilder();
            try (var it = physical.execute(ctx)) {
                while (it.hasNext()) {
                    try (var b = it.next()) {
                        for (int r = 0; r < b.rowCount(); r++) seen.append(b.column(3).getString(r));
                    }
                }
            }
            assertEquals("2", seen.toString());
        }
    }

    private static String run(Path root, String model, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "map")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
