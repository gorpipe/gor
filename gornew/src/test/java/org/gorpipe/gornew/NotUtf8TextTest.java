package org.gorpipe.gornew;

import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.gorpipe.gornew.sources.BlockText;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/**
 * Text that is not UTF-8 is read as old gorpipe reads it — each malformed sequence U+FFFD —
 * rather than failing the query or passing the bytes through, from a .gor, a .gorz and a NOR
 * file alike.
 */
public class NotUtf8TextTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void malformedBytesAreReadAsReplacementCharacters() throws IOException {
        Path root = tmp.newFolder("project").toPath();
        Files.write(root.resolve("bad.gor"), bytes("#Chrom\tPos\tW\r\nchr1\t1\ta", 0xFF, 0xFE, "b\r\nchr1\t2\tc", 0xC3, "\r\n"));
        Files.write(root.resolve("bad.tsv"), bytes("W\tN\nx", 0xE2, 0x82, "\t1\n"));
        String rows = "chr1\t1\ta��b\n" + "chr1\t2\tc�\n";
        for (String model : new String[]{"heap", "arrow", "line"}) {
            assertEquals(model, "Chrom\tPos\tW\n" + rows, run(root, model, "gor bad.gor"));
            run(root, model, "gor bad.gor | write bad_" + model + ".gorz");
            assertEquals(model, "Chrom\tPos\tW\n" + rows, run(root, model, "gor bad_" + model + ".gorz"));
            assertEquals(model, "#col1\tcol2\nW\tN\nx�\t1\n", run(root, model, "nor bad.tsv"));
        }
    }

    @Test
    public void wellFormedIsWhatTheJdkDecoderAccepts() {
        Random rnd = new Random(42);
        int[] interesting = {0x00, 0x41, 0x7F, 0x80, 0xBF, 0xC0, 0xC1, 0xC2, 0xDF, 0xE0, 0xED, 0xEF, 0xF0, 0xF4,
                0xF5, 0xFF, 0x9F, 0xA0, 0x8F, 0x90};
        for (int n = 0; n < 20000; n++) {
            byte[] b = new byte[1 + rnd.nextInt(6)];
            for (int i = 0; i < b.length; i++) b[i] = (byte) interesting[rnd.nextInt(interesting.length)];
            boolean jdk;
            try {
                StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b));
                jdk = true;
            } catch (CharacterCodingException e) {
                jdk = false;
            }
            assertEquals(java.util.Arrays.toString(b), jdk, BlockText.wellFormedUtf8(b, 0, b.length));
            byte[] repaired = BlockText.wellFormedBlock(b, b.length);
            assertArrayEquals(new String(b, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8), repaired);
        }
    }

    private static byte[] bytes(Object... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (Object p : parts) {
            if (p instanceof String s) out.writeBytes(s.getBytes(StandardCharsets.UTF_8));
            else out.write((Integer) p);
        }
        return out.toByteArray();
    }

    private static String run(Path root, String model, String q) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "utf8")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(q, new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
