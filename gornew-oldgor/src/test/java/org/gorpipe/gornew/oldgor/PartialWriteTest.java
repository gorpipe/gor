package org.gorpipe.gornew.oldgor;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.gorpipe.gornew.execution.StdoutSink;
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
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** A query that fails partway leaves no file WRITE was writing that reads as a whole one. */
public class PartialWriteTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final String FAILS_ON_CHR2 = " in.gor | throwif chrom = 'chr2' | write ";

    @Test
    public void aWriteOnOldGorpipeThatFailsLeavesNoFile() throws IOException {
        Path root = fixture();
        for (String q : List.of("pgor", "gor")) {
            for (String file : List.of("out.gor", "out.gorz", "sub/out.tsv")) {
                assertThrows(q + " " + file, RuntimeException.class, () -> run(root, q + FAILS_ON_CHR2 + file));
                assertFalse(q + " " + file, Files.exists(root.resolve(file)));
                assertFalse(q + " " + file, Files.exists(root.resolve(file + ".meta")));
            }
        }
        run(root, "pgor in.gor | write out.gorz");
        assertTrue(Files.exists(root.resolve("out.gorz")));
        assertTrue(Files.exists(root.resolve("out.gorz.meta")));
    }

    @Test
    public void aNativeWriteThatFailsLeavesTheFileThatWasThere() throws IOException {
        Path root = fixture();
        run(root, "gor in.gor | write out.arrow");
        byte[] before = Files.readAllBytes(root.resolve("out.arrow"));
        for (String q : List.of("pgor", "gor")) {
            assertThrows(q, RuntimeException.class, () -> run(root, q + FAILS_ON_CHR2 + "out.arrow"));
            assertTrue(q, java.util.Arrays.equals(before, Files.readAllBytes(root.resolve("out.arrow"))));
        }
        assertThrows(RuntimeException.class, () -> run(root, "gor" + FAILS_ON_CHR2 + "new.arrow"));
        assertFalse(Files.exists(root.resolve("new.arrow")));
        try (Stream<Path> files = Files.list(root)) {
            assertEquals(List.of(), files.filter(f -> f.toString().endsWith(".partial")).toList());
        }
    }

    /** PGOR's WRITE writes every partition's rows, once, rather than each partition the file anew. */
    @Test
    public void pgorWritesWhatEveryPartitionGave() throws IOException {
        Path root = fixture();
        List<String> expected = out(root, "gor in.gor");
        for (String file : List.of("p.arrow", "p.gor", "p.gorz", "p.tsv")) {
            run(root, "pgor in.gor | write " + file);
            assertEquals(file, expected, out(root, "gor " + file));
        }
    }

    /** A file the failing query never wrote to is not one it wrote partway, and is left. */
    @Test
    public void aFileTheQueryNeverWroteIsLeft() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("kept.gor"), "#Chrom\tPos\nchr1\t1\n");
        Files.writeString(root.resolve("kept.gor.meta"), "## SERIAL = 0\n");
        PhysicalPlan failing = new PhysicalPlan() {
            @Override public Schema schema() { return Schema.of(List.of()); }
            @Override public CloseableBatchIterator execute(ExecutionContext ctx) {
                throw new IllegalStateException("fails before writing");
            }
            @Override public List<PhysicalPlan> children() { return List.of(); }
            @Override public long rowsOut() { return 0; }
        };
        try (SimpleContext ctx = new SimpleContext(root, 1, "partial")) {
            PhysicalPlan write = new DiscardPartialWriteExec(failing, "kept.gor");
            assertThrows(IllegalStateException.class, () -> write.execute(ctx));
        }
        assertEquals("#Chrom\tPos\nchr1\t1\n", Files.readString(root.resolve("kept.gor")));
        assertTrue(Files.exists(root.resolve("kept.gor.meta")));
    }

    private Path fixture() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"),
                "#Chrom\tPos\tV\nchr1\t1\ta\nchr1\t2\tb\nchr2\t1\tc\nchr3\t1\td\n");
        return root;
    }

    private static List<String> out(Path root, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "partial")) {
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return List.of(bytes.toString(StandardCharsets.UTF_8).replaceFirst("^#", "").split("\n"));
    }

    private static void run(Path root, String q) {
        try (SimpleContext ctx = new SimpleContext(root, 1, "partial")) {
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(new ByteArrayOutputStream(), true,
                    StandardCharsets.UTF_8)));
        }
    }
}
