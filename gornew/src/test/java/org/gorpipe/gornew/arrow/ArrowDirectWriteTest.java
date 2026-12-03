package org.gorpipe.gornew.arrow;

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
import static org.junit.Assert.assertTrue;

/**
 * Under the Arrow row model an Arrow file is read into memory as it is and written from memory as
 * it is: a batch whose vectors are the file's own types goes to the writer without a value being
 * copied. Whatever is written reads back the same.
 */
public class ArrowDirectWriteTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void anArrowFileIsWrittenFromTheVectorsItWasReadInto() throws IOException {
        Path root = fixture();
        long before = ArrowFileSink.directWrites();
        run(root, "arrow", "gor in.arrow | write copy.arrow");
        assertTrue("batches written straight from memory", ArrowFileSink.directWrites() > before);
        assertEquals(run(root, "heap", "gor in.arrow"), run(root, "heap", "gor copy.arrow"));
    }

    @Test
    public void aBatchThatIsAViewIsCopiedAndReadsBackTheSame() throws IOException {
        Path root = fixture();
        run(root, "arrow", "gor in.arrow | where Count > 2 | write some.arrow");
        assertEquals(run(root, "heap", "gor in.arrow | where Count > 2"), run(root, "heap", "gor some.arrow"));
    }

    @Test
    public void textReadUnderArrowIsWrittenAndReadsBackTheSame() throws IOException {
        Path root = fixture();
        run(root, "arrow", "gor in.gor | write fromtext.arrow");
        assertEquals(run(root, "heap", "gor in.arrow"), run(root, "heap", "gor fromtext.arrow"));
    }

    @Test
    public void mergingArrowFilesUnderArrowAnswersAsTheHeapModelDoes() throws IOException {
        Path root = fixture();
        run(root, "heap", "gor in.gor | where Count > 3 | write other.arrow");
        for (String q : java.util.List.of("gor in.arrow | merge in.arrow",
                "gor in.arrow | merge other.arrow", "gor other.arrow | merge in.arrow",
                "gor in.arrow | merge in.arrow | write merged.arrow")) {
            assertEquals(q, run(root, "heap", q), run(root, "arrow", q));
        }
        assertEquals(run(root, "heap", "gor in.arrow | merge in.arrow"), run(root, "heap", "gor merged.arrow"));
    }

    private Path fixture() throws IOException {
        Path root = tmp.getRoot().toPath();
        StringBuilder sb = new StringBuilder("##types:S,I,S,I\n#Chrom\tPos\tGene\tCount\n");
        for (int i = 0; i < 3000; i++) {
            sb.append(i < 1500 ? "chr1" : "chr2").append('\t').append(1 + i % 1500).append('\t')
              .append("G").append(i % 7).append('\t').append(i % 5 == 0 ? "" : String.valueOf(i % 9)).append('\n');
        }
        Files.writeString(root.resolve("in.gor"), sb.toString());
        run(root, "heap", "gor in.gor | write in.arrow");
        return root;
    }

    private static String run(Path root, String model, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "arrow-direct")) {
            ctx.setRowModel(RowModels.require(model));
            ctx.setBatchSize(700);
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
