package org.gorpipe.gornew;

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
import static org.junit.Assert.assertNotEquals;

/**
 * A relative path is a path in the project, whichever way the source is read.
 *
 * The project root here is a temporary folder, never the working directory, so a source that
 * resolves the path against the working directory fails to find the file.
 */
public class ProjectRootPathTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void pgorReadsARelativePathInTheProject() throws IOException {
        Path root = fixture();
        String expected = run(root, "gor in.gor | group chrom -count");
        assertNotEquals("", expected);
        assertEquals(expected, run(root, "pgor in.gor | group chrom -count"));
    }

    @Test
    public void aDictionaryWithTagsIsFoundInTheProject() throws IOException {
        Path root = fixture();
        Files.writeString(root.resolve("dict.gord"), "in.gor\tA\nin.gor\tB\n");
        String expected = run(root, "gor in.gor | group chrom -count");
        assertEquals(expected, run(root, "gor -f A dict.gord | group chrom -count"));
    }

    private Path fixture() throws IOException {
        Path root = tmp.newFolder("project").toPath();
        Files.writeString(root.resolve("in.gor"),
                "#Chrom\tPos\tGene\nchr1\t10\tA\nchr1\t20\tB\nchr2\t5\tC\n");
        return root;
    }

    private static String run(Path root, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 2, "root")) {
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
