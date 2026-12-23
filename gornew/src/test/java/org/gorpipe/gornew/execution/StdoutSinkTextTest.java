package org.gorpipe.gornew.execution;

import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.Before;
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

import static org.junit.Assert.assertEquals;

/**
 * The text written for a query is the same whichever way the sink takes a batch — whole lines,
 * a column at a time, or a cell at a time — and whichever model holds it: every model, on text
 * and on a typed Arrow file, through filters and computed columns, with empty cells, non-ASCII
 * text, decimals and booleans.
 */
public class StdoutSinkTextTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private Path root;
    private String expectedAll;

    @Before
    public void writeFixture() throws IOException {
        root = tmp.getRoot().toPath();
        StringBuilder rows = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            String gene = i % 7 == 0 ? "" : i % 5 == 0 ? "Gén" + i + "ø" : "GENE" + (i % 11);
            String count = i % 9 == 0 ? "" : Integer.toString(i * 37 % 1000 - 300);
            String score = i % 13 == 0 ? "" : Double.toString(i / 8.0 - 50);
            String flag = i % 17 == 0 ? "" : Boolean.toString(i % 2 == 0);
            rows.append("chr").append(1 + i / 1000).append('\t').append(1000 + i % 1000 * 3)
                    .append('\t').append(gene).append('\t').append(count).append('\t').append(score)
                    .append('\t').append(flag).append('\n');
        }
        expectedAll = "Chrom\tPos\tGene\tCount\tScore\tFlag\n" + rows;
        Files.writeString(root.resolve("in.gor"),
                "##types:S,I,S,I,D,B\n#Chrom\tPos\tGene\tCount\tScore\tFlag\n" + rows);
        run("heap", "gor in.gor | write in.arrow");
    }

    @Test
    public void everyModelWritesTheRowsAsTheyWereRead() {
        for (String model : RowModels.names()) {
            for (String file : List.of("in.gor", "in.arrow")) {
                assertEquals(model + " on " + file, expectedAll, run(model, "gor " + file));
            }
        }
    }

    @Test
    public void everyModelWritesFilteredAndComputedRowsAlike() {
        for (String query : List.of(
                "gor %s | where Count > 100",
                "gor %s | calc Twice Count * 2",
                "gor %s | where Score < 0 | calc Half Score / 2 | select Chrom,Pos,Gene,Half,Flag",
                "gor %s | select Gene,Pos,Chrom")) {
            String reference = run("heap", String.format(query, "in.gor"));
            for (String model : RowModels.names()) {
                for (String file : List.of("in.gor", "in.arrow")) {
                    assertEquals(model + ": " + String.format(query, file), reference,
                            run(model, String.format(query, file)));
                }
            }
        }
    }

    private String run(String model, String query) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "sink-text")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(query,
                    new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
