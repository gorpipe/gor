package org.gorpipe.gornew;

import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.arrow.ArrowTestAccess;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.optimizer.Optimizer;
import org.gorpipe.gornew.parser.QueryParser;
import org.gorpipe.gornew.physical.PhysicalPlan;
import org.gorpipe.gornew.planner.QueryPlanner;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Text outside ASCII, through the Arrow paths that no longer build a String for it.
 *
 * Java is the oracle: whatever {@code String.length}, {@code substring} and a UTF-8 round trip
 * produce, the hand-rolled conversion has to produce too. The interesting cases are the ones with
 * more than one byte per character and the ones with more than one character per code point — a
 * two-byte accent, a three-byte ideograph, a four-byte emoji that is a surrogate pair in Java, and
 * a value whose ASCII prefix runs out part way through.
 */
public class Utf8Test {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** Written with escapes so the source file stays ASCII. */
    private static final List<String> SAMPLES = List.of(
            "plain ascii",
            "naïve",
            "Grüße aus Köln",
            "変異体",
            "μετάλλαξη",
            "вариант",
            "🧬 marker",
            "🧬🧬🧬",
            "mixed ascii then 変異体 then more ascii",
            "� already a replacement",
            "a",
            "ÿ",
            "߿",
            "ࠀ",
            "￯");

    @Test
    public void everySampleSurvivesAWriteAndReadThroughArrow() throws Exception {
        Path root = tmp.getRoot().toPath();
        List<String> expected = new ArrayList<>();
        Files.writeString(root.resolve("in.gor"), sourceFile(expected, false),
                StandardCharsets.UTF_8);

        try (SimpleContext ctx = new SimpleContext(root, 1, "utf8")) {
            run(ctx, "gor in.gor | write out.arrow");
        }

        // Both models: the Arrow one decodes from the buffer, the heap one has the values copied
        // out of it.
        assertEquals(expected, read(root, "gor out.arrow", RowModels.require("arrow")));
        assertEquals(expected, read(root, "gor out.arrow", RowModels.require("heap")));
    }

    @Test
    public void lengthAndSubstringAgreeWithJavas() throws Exception {
        Path root = tmp.getRoot().toPath();
        List<String> ignored = new ArrayList<>();
        Files.writeString(root.resolve("in.gor"), sourceFile(ignored, false),
                StandardCharsets.UTF_8);

        try (SimpleContext ctx = new SimpleContext(root, 1, "utf8")) {
            run(ctx, "gor in.gor | write out.arrow");
        }

        String query = "gor out.arrow | calc L len(Note) | calc S substr(Note,0,3) | select L,S";

        // The two models differ on exactly one point, and both are right. Cutting at three
        // characters can leave half of an emoji's surrogate pair; the heap model keeps it, because
        // nothing encodes it, while the Arrow model has to write the value as UTF-8, where half a
        // pair is not representable and becomes '?' — which is what Java's own encoder does.
        assertEquals("heap", expectedLengthAndSubstring(false),
                read(root, query, RowModels.require("heap")));
        assertEquals("arrow", expectedLengthAndSubstring(true),
                read(root, query, RowModels.require("arrow")));
    }

    private static List<String> expectedLengthAndSubstring(boolean throughUtf8) {
        List<String> expected = new ArrayList<>();
        for (String sample : SAMPLES) {
            String cut = sample.substring(0, Math.min(3, sample.length()));
            expected.add(sample.length() + "\t" + (throughUtf8 ? roundTrip(cut) : cut));
        }
        return expected;
    }

    @Test
    public void caseFoldingHandlesNonAscii() throws Exception {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("in.gor"),
                "##types:S,I,S\n#Chrom\tPos\tNote\nchr1\t100\tnaïve\nchr1\t200\tGrüße\n",
                StandardCharsets.UTF_8);

        try (SimpleContext ctx = new SimpleContext(root, 1, "utf8")) {
            run(ctx, "gor in.gor | write out.arrow");
        }

        // Per character, as the engine folds: the sharp s is left alone rather than becoming SS.
        assertEquals(List.of("NAÏVE", "GRÜßE"),
                read(root, "gor out.arrow | calc U upper(Note) | select U",
                        RowModels.require("arrow")));
    }

    @Test
    public void malformedBytesBecomeReplacementCharactersRatherThanFailing() {
        // Nothing gornew writes is malformed, but a file from elsewhere might be. Truncated,
        // stray-continuation and overlong sequences must decode to something and not throw.
        byte[][] malformed = {
                {(byte) 0xc3},                              // truncated two-byte
                {(byte) 0xe4, (byte) 0xb8},                 // truncated three-byte
                {(byte) 0x80},                              // continuation with nothing before it
                {(byte) 0xc0, (byte) 0xaf},                 // overlong slash
                {(byte) 0xed, (byte) 0xa0, (byte) 0x80},    // a surrogate, which UTF-8 forbids
        };
        try (BufferAllocator allocator = new RootAllocator(Long.MAX_VALUE)) {
            for (byte[] bytes : malformed) {
                try (ArrowBuf buf = allocator.buffer(bytes.length)) {
                    buf.setBytes(0, bytes);
                    StringBuilder sb = new StringBuilder();
                    ArrowTestAccess.append(buf, 0, bytes.length, sb);
                    String decoded = sb.toString();
                    assertTrue("expected a replacement character in " + decoded,
                            decoded.indexOf('�') >= 0);
                    assertEquals("the character count has to match what decoding produced",
                            decoded.length(), ArrowTestAccess.charLength(buf, 0, bytes.length));
                }
            }
            // The bytes around a bad one still decode.
            try (ArrowBuf buf = allocator.buffer(3)) {
                buf.setBytes(0, new byte[]{(byte) 0x41, (byte) 0xff, (byte) 0x42});
                StringBuilder sb = new StringBuilder();
                ArrowTestAccess.append(buf, 0, 3, sb);
                assertEquals("A�B", sb.toString());
            }
        }
    }

    // --- helpers ---

    /** A .gor file of the samples, filling {@code expected} with the rows it should read back as. */
    private static String sourceFile(List<String> expected, boolean unused) {
        StringBuilder gor = new StringBuilder("##types:S,I,S\n#Chrom\tPos\tNote\n");
        int pos = 100;
        for (String sample : SAMPLES) {
            gor.append("chr1\t").append(pos).append('\t').append(sample).append('\n');
            expected.add("chr1\t" + pos + "\t" + sample);
            pos += 10;
        }
        return gor.toString();
    }

    /** What a value becomes when it is written as UTF-8 and read back. */
    private static String roundTrip(String s) {
        return new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    private static void run(SimpleContext ctx, String query) {
        var logical = new QueryParser(ctx).parse(query);
        PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
        try (CloseableBatchIterator it = physical.execute(ctx)) {
            while (it.hasNext()) it.next().close();
        }
    }

    private static List<String> read(Path root, String query, RowModel model) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        try (SimpleContext ctx = new SimpleContext(root, 1, "utf8")) {
            ctx.setRowModel(model);
            var logical = new QueryParser(ctx).parse(query);
            PhysicalPlan physical = new QueryPlanner().plan(Optimizer.defaults().optimize(logical));
            try (CloseableBatchIterator it = physical.execute(ctx)) {
                while (it.hasNext()) {
                    try (RecordBatch b = it.next()) {
                        for (int r = 0; r < b.rowCount(); r++) {
                            sb.setLength(0);
                            for (int c = 0; c < b.schema().size(); c++) {
                                if (c > 0) sb.append('\t');
                                b.column(c).appendTo(sb, r);
                            }
                            out.add(sb.toString());
                        }
                    }
                }
            }
        }
        return out;
    }
}
