package org.gorpipe.gornew;

import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.logical.LogicalPlanRewriter;
import org.gorpipe.gornew.planner.OldEngine;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.gorpipe.gornew.sources.GorFileDataSource;
import org.gorpipe.gornew.sources.NorFileDataSource;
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
import static org.junit.Assert.assertTrue;

/**
 * A NOR source of a local text file is read by gornew's own reader, its header read as old
 * gorpipe reads it: with -h the first line after any ## lines, # or not; without, a first line
 * with no # is a row, and the columns are col1, col2 and on.
 */
public class NorSourcesTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void headersAreReadAsOldGorpipeReadsThem() throws IOException {
        Path root = tmp.newFolder("project").toPath();
        Files.writeString(root.resolve("plain.tsv"), "a\tb\n1\t2\n");
        Files.writeString(root.resolve("meta.txt"), "##x=1\n#a\tb\n1\t2\n");
        Files.writeString(root.resolve("plain.nor"), "a\tb\n1\t2\n");

        assertEquals("#col1\tcol2\na\tb\n1\t2\n", run(root, "nor plain.tsv"));
        assertEquals("#a\tb\n1\t2\n", run(root, "nor -h plain.tsv"));
        assertEquals("#a\tb\n1\t2\n", run(root, "nor meta.txt"));
        assertEquals("#a\tb\n1\t2\n", run(root, "nor -h meta.txt"));
        assertEquals("#col1\tcol2\na\tb\n1\t2\n", run(root, "nor plain.nor"));
        assertEquals("#a\tb\n1\t2\n", run(root, "nor -h plain.nor | where b > 1"));

        for (String q : new String[]{"nor plain.tsv", "nor -h plain.tsv", "nor meta.txt", "nor -h plain.nor"}) {
            try (SimpleContext ctx = new SimpleContext(root, 1, "nor");
                 OldEngine.Session old = OldEngine.sessionFor(ctx)) {
                var scan = LogicalPlanRewriter.findFirstScan(OldEngine.parser(ctx, old).parse(q));
                assertTrue(q, scan.source() instanceof NorFileDataSource n
                        && n.delegate() instanceof GorFileDataSource);
            }
        }
    }

    /** A carriage return before a line's end is not part of its last cell, as old gorpipe reads it. */
    @Test
    public void crlfLineEndsAreReadAsOldGorpipeReadsThem() throws IOException {
        Path root = tmp.newFolder("project").toPath();
        Files.writeString(root.resolve("crlf.nor"), "#a\tb\r\n1\t2\r\n3\t4");
        Files.writeString(root.resolve("crlf.gor"), "#Chrom\tPos\tA\r\nchr1\t1\tx\r\n");
        assertEquals("#a\tb\n1\t2\n3\t4\n", run(root, "nor crlf.nor"));
        assertEquals("Chrom\tPos\tA\nchr1\t1\tx\n", run(root, "gor crlf.gor"));
    }

    /** NOR rows are grouped whole, with no bin, as old gorpipe groups them. */
    @Test
    public void groupOnNorRowsTakesNoBin() throws IOException {
        Path root = tmp.newFolder("project").toPath();
        Files.writeString(root.resolve("k.tsv"), "#k\tv\nx\t1\ny\t2\nx\t3\n");
        assertEquals("#k\tallCount\nx\t2\ny\t1\n", run(root, "nor k.tsv | group -gc k -count"));
    }

    private static String run(Path root, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "nor")) {
            ctx.setRowModel(RowModels.require("heap"));
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
