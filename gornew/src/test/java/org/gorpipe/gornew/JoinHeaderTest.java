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
 * A join names its output as old gorpipe does: a right column whose name the output already has,
 * ignoring case, gets an {@code x} added until it does not.
 */
public class JoinHeaderTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void aSelfJoinsRightColumnsGetAnX() throws IOException {
        Path root = fixture();
        for (String model : new String[]{"heap", "arrow", "line"}) {
            assertEquals(model, "Chrom\tPos\tRef\tgene\tCount\tRefx\tgenex\tCountx",
                    header(root, model, "gor a.gor | join -snpsnp a.gor"));
            assertEquals(model, "Chrom\tPos\tRef\tgene\tCount\tRefx\tgenex\tCountx",
                    header(root, model, "gor a.gor | leftjoin -snpsnp a.gor"));
        }
    }

    @Test
    public void namesAreComparedIgnoringCaseAndTakeAsManyXsAsItNeeds() throws IOException {
        Path root = fixture();
        assertEquals("Chrom\tPos\tRef\tgene\tCount\tGENEx\tVal",
                header(root, "heap", "gor a.gor | join -snpsnp b.gor"));
        assertEquals("Chrom\tPos\tRef\tgene\tCount\tRefx\tgenex\tCountx\tRefxx\tgenexx\tCountxx",
                header(root, "heap", "gor a.gor | join -snpsnp a.gor | join -snpsnp a.gor"));
    }

    @Test
    public void aRenamedColumnIsReadByItsNewName() throws IOException {
        Path root = fixture();
        assertEquals("Chrom\tPos\tCountx\nchr1\t1\t3\nchr1\t2\t5\n",
                run(root, "heap", "gor a.gor | join -snpsnp a.gor | select Chrom,Pos,Countx"));
    }

    private Path fixture() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("a.gor"), "#Chrom\tPos\tRef\tgene\tCount\nchr1\t1\tA\tG1\t3\nchr1\t2\tC\tG2\t5\n");
        Files.writeString(root.resolve("b.gor"), "#Chrom\tPos\tGENE\tVal\nchr1\t1\tX\t0.5\n");
        return root;
    }

    private static String header(Path root, String model, String q) {
        return run(root, model, q).split("\n")[0];
    }

    private static String run(Path root, String model, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "join-header")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
