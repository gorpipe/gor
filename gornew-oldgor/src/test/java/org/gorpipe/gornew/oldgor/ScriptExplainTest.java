package org.gorpipe.gornew.oldgor;

import org.gorpipe.gornew.execution.SimpleContext;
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

import static org.junit.Assert.assertTrue;

/**
 * Explaining a script plans it without running it, and an old command given a CREATE — written
 * {@code <(...)} or {@code [name]} — reads the header of the file the CREATE was written to.
 * CSVSEL is run on old gorpipe ({@code --as-old}), which reads both its files while it is planned.
 */
public class ScriptExplainTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void anOldCommandGivenANestedQueryIsExplained() throws IOException {
        Path root = fixtures();
        String explained = explain(root,
                "gor hor.gor | csvsel -gc Ref,Alt -vs 1 -u 3 buckets.tsv <(nor select.tsv)");
        assertTrue(explained, explained.contains("-- CREATE __anon0__ --"));
        assertTrue(explained, explained.contains("-- MAIN --"));
        assertTrue(explained, explained.contains("csvsel"));
    }

    @Test
    public void aStatementThatNeedsACreatesRowsToBePlannedIsReportedNotPlanned() throws IOException {
        Path root = fixtures();
        String explained = explain(root,
                "create #b# = nor buckets.tsv; "
                        + "create #c# = gor hor.gor | csvsel -vs 1 [#b#] select.tsv; "
                        + "gor [#c#] | top 1");
        assertTrue(explained, explained.contains("-- CREATE #b# --\n"));
        assertTrue(explained, explained.contains("and --explain does not run it"));
        assertTrue(explained, explained.contains("-- not planned: it reads #c#, which was not planned --"));
    }

    @Test
    public void anOldCommandGivenANamedCreateIsExplained() throws IOException {
        Path root = fixtures();
        String explained = explain(root,
                "create #sel# = nor select.tsv | where PN != 'T9'; "
                        + "gor hor.gor | csvsel -gc Ref,Alt -vs 1 -u 3 buckets.tsv [#sel#]");
        assertTrue(explained, explained.contains("-- CREATE #sel# --"));
        assertTrue(explained, explained.contains("csvsel"));
    }

    private static String explain(Path root, String script) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "explain");
             PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            ctx.setAsOld(java.util.Set.of("csvsel"));
            new ScriptExecutor(ctx).explain(script, out);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    /** Horizontal values in two buckets of four tags, and a selection of tags. */
    private Path fixtures() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("hor.gor"), "#Chrom\tPos\tRef\tAlt\tbucket\tvalues\n"
                + "chr1\t100\tA\tC\tb0\t0123\n"
                + "chr1\t100\tA\tC\tb1\t3210\n"
                + "chr1\t200\tG\tT\tb0\t1111\n");
        Files.writeString(root.resolve("buckets.tsv"), "#PN\tbucket\n"
                + "T0\tb0\nT1\tb0\nT2\tb0\nT3\tb0\nT4\tb1\nT5\tb1\nT6\tb1\nT7\tb1\n");
        Files.writeString(root.resolve("select.tsv"), "#PN\nT1\nT5\nT9\n");
        return root;
    }
}
