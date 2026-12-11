package org.gorpipe.gornew.arrow;

import org.gorpipe.gornew.api.Batches;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.execution.SimpleContext;
import org.gorpipe.gornew.execution.StdoutSink;
import org.gorpipe.gornew.script.ScriptExecutor;
import org.junit.After;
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
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A reader's whole lines, held by the Arrow builder and laid out a column at a time when the
 * batch is built, read back as the same values a cell-at-a-time write gives — including when
 * the two are mixed in one batch, when a column is empty for a whole batch, and for text that
 * stands in for a numeric column.
 */
public class ArrowLineIngestTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final int defaultRows = Batches.rows();

    @After
    public void restoreBatchSize() {
        Batches.setRows(defaultRows);
    }

    @Test
    public void linesThenCellsThenLinesReadBackAsWritten() {
        Schema schema = Schema.of(List.of(new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT), new Field("Name", DataType.STRING),
                new Field("Score", DataType.DOUBLE)));
        ArrowRowModel model = new ArrowRowModel();
        try (RowModel.BatchBuilder b = model.newBuilder(schema, 8)) {
            assertTrue(append(b, 0, "chr1\t10\tGén\t1.50"));
            assertTrue(append(b, 1, "chr1\t20\t\t"));
            // A row written a cell at a time, as a reader does for a ragged line.
            byte[] cells = "chr2\t30".getBytes(StandardCharsets.UTF_8);
            b.setFromText(0, 2, cells, 0, 4);
            b.setFromText(1, 2, cells, 5, 7);
            b.setNull(2, 2);
            b.setNull(3, 2);
            // After that, whole lines are declined and the caller writes cells.
            assertFalse(append(b, 3, "chr2\t40\tX\t2.0"));
            byte[] row3 = "chr2\t40\tX\t2.0".getBytes(StandardCharsets.UTF_8);
            b.setFromText(0, 3, row3, 0, 4);
            b.setFromText(1, 3, row3, 5, 7);
            b.setFromText(2, 3, row3, 8, 9);
            b.setFromText(3, 3, row3, 10, 13);
            try (RecordBatch batch = b.build(4)) {
                assertEquals(List.of("chr1", "chr1", "chr2", "chr2"), strings(batch, 0));
                assertEquals(10, batch.column(1).getInt(0));
                assertEquals(40L, batch.column(1).getLong(3));
                assertTrue(batch.column(1).holdsText());
                assertEquals(DataType.INT, batch.column(1).type());
                assertEquals("Gén", batch.column(2).getString(0));
                assertTrue(batch.column(2).isNull(1));
                assertTrue(batch.column(2).isNull(2));
                assertEquals("X", batch.column(2).getString(3));
                // The spelling the file had, not the number's.
                assertEquals("1.50", batch.column(3).getString(0));
                assertEquals(1.5, batch.column(3).getDouble(0), 0);
                assertTrue(batch.column(3).isNull(1));
                assertTrue(batch.column(3).isNull(2));
                assertEquals(2.0, batch.column(3).getDouble(3), 0);
            }
        }
        assertEquals("every buffer released", 0, model.allocatedBytes());
        model.close();
    }

    @Test
    public void aColumnEmptyOnEveryLineIsNullAndKeepsItsDeclaredType() {
        Schema schema = Schema.of(List.of(new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT), new Field("Depth", DataType.LONG)));
        ArrowRowModel model = new ArrowRowModel();
        try (RowModel.BatchBuilder b = model.newBuilder(schema, 4)) {
            assertTrue(append(b, 0, "chr1\t1\t"));
            assertTrue(append(b, 1, "chr1\t2\t"));
            try (RecordBatch batch = b.build(2)) {
                assertTrue(batch.column(2).isNull(0));
                assertTrue(batch.column(2).isNull(1));
                assertEquals(DataType.LONG, batch.column(2).type());
                assertEquals(2, batch.column(1).getInt(1));
            }
        }
        assertEquals("every buffer released", 0, model.allocatedBytes());
        model.close();
    }

    @Test
    public void cellsOfEveryLengthAroundAWordAreLaidOutWhole() {
        // Lengths either side of the eight bytes a cell is copied in, over a row count that is not
        // a whole number of null-bit bytes.
        int[] lengths = {0, 1, 7, 8, 9, 17, 16, 15, 0, 3, 24};
        Schema schema = Schema.of(List.of(new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT), new Field("A", DataType.STRING),
                new Field("B", DataType.STRING)));
        ArrowRowModel model = new ArrowRowModel();
        List<String> a = new java.util.ArrayList<>();
        List<String> bs = new java.util.ArrayList<>();
        try (RowModel.BatchBuilder b = model.newBuilder(schema, 16)) {
            for (int r = 0; r < lengths.length; r++) {
                String av = "abcdefghijklmnopqrstuvwxyz".substring(0, lengths[r]);
                String bv = "0123456789ABCDEFGHIJKLMNOP".substring(0, lengths[lengths.length - 1 - r]);
                a.add(av.isEmpty() ? null : av);
                bs.add(bv.isEmpty() ? null : bv);
                assertTrue(append(b, r, "chr1\t" + (r + 1) + "\t" + av + "\t" + bv));
            }
            try (RecordBatch batch = b.build(lengths.length)) {
                assertEquals(a, strings(batch, 2));
                assertEquals(bs, strings(batch, 3));
                for (int r = 0; r < lengths.length; r++) {
                    assertEquals(lengths[r] == 0, batch.column(2).isNull(r));
                    assertEquals(r + 1, batch.column(1).getInt(r));
                }
            }
        }
        assertEquals("every buffer released", 0, model.allocatedBytes());
        model.close();
    }

    @Test
    public void aCellEndingNearTheEndOfItsLinesIsCopiedWithoutReadingPastThem() {
        byte[] src = "0123456789abcdefXYZ".getBytes(StandardCharsets.US_ASCII);
        try (org.apache.arrow.memory.BufferAllocator alloc = ArrowMemory.newRoot();
             org.apache.arrow.memory.ArrowBuf buf = alloc.buffer(64)) {
            buf.setZero(0, 64);
            // The last 11 bytes: one word, then three bytes too few for another.
            LineLayout.copyCell(src, 8, 11, buf.memoryAddress());
            byte[] out = new byte[11];
            buf.getBytes(0, out);
            assertEquals("89abcdefXYZ", new String(out, StandardCharsets.US_ASCII));
            assertEquals("nothing written past the cell", 0, buf.getByte(11));
        }
    }

    @Test
    public void aBatchKeptAsLinesLaysOutOnlyTheColumnsReadAsArrow() {
        Schema schema = Schema.of(List.of(new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT), new Field("Gene", DataType.STRING),
                new Field("Depth", DataType.LONG)));
        ArrowRowModel model = new ArrowRowModel();
        try (RowModel.BatchBuilder b = model.newBuilder(schema, 4)) {
            assertTrue(append(b, 0, "chr1\t1\tA\t5"));
            assertTrue(append(b, 1, "chr1\t2\t\t"));
            assertTrue(append(b, 2, "chr1\t3\tC\t"));
            try (RecordBatch batch = b.build(3)) {
                assertTrue(((ArrowRecordBatch) batch).hasLines());
                // Read a cell at a time, where the cells lie: nothing laid out.
                assertEquals("A", batch.column(2).getString(0));
                assertTrue(batch.column(2).isNull(1));
                assertEquals(5L, batch.column(3).getLong(0));
                assertEquals(0, model.allocatedBytes());
                // Read as Arrow: that column, and only it, is laid out.
                org.apache.arrow.vector.FieldVector gene = ArrowColumns.vectorOf(batch.column(2));
                assertTrue(gene instanceof org.apache.arrow.vector.VarCharVector);
                assertEquals("C", gene.getObject(2).toString());
                assertTrue(gene.isNull(1));
                long one = model.allocatedBytes();
                assertTrue(one > 0);
                assertTrue(ArrowColumns.vectorOf(batch.column(2)) == gene);
                assertEquals(one, model.allocatedBytes());
                // A column empty on some rows but not all is text; its declared type stays.
                org.apache.arrow.vector.FieldVector depth = ArrowColumns.vectorOf(batch.column(3));
                assertTrue(depth instanceof org.apache.arrow.vector.VarCharVector);
                assertEquals(DataType.LONG, batch.column(3).type());
            }
        }
        assertEquals("every buffer released", 0, model.allocatedBytes());
        model.close();
    }

    @Test
    public void aRowOfABatchKeptAsLinesIsCopiedAsTheLineItIs() {
        Schema schema = Schema.of(List.of(new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT), new Field("Score", DataType.DOUBLE)));
        ArrowRowModel model = new ArrowRowModel();
        try (RowModel.BatchBuilder b = model.newBuilder(schema, 4)) {
            assertTrue(append(b, 0, "chr1\t1\t0.3010"));
            assertTrue(append(b, 1, "chr1\t2\t"));
            try (RecordBatch src = b.build(2);
                 RowModel.BatchBuilder copy = model.newBuilder(schema, 4)) {
                assertTrue(copy.copyRow(src, 1, 0));
                assertTrue(copy.copyRow(src, 0, 1));
                try (RecordBatch out = copy.build(2)) {
                    assertTrue(((ArrowRecordBatch) out).hasLines());
                    assertEquals(2, out.column(1).getInt(0));
                    assertTrue(out.column(2).isNull(0));
                    // The spelling the file had.
                    assertEquals("0.3010", out.column(2).getString(1));
                }
            }
        }
        assertEquals("every buffer released", 0, model.allocatedBytes());
        model.close();
    }

    @Test
    public void textWrittenAsAnArrowFileUnderArrowReadsBackTheSame() throws IOException {
        Path root = tmp.getRoot().toPath();
        Files.writeString(root.resolve("t.gor"), "#Chrom\tPos\tGene\tScore\n"
                + "chr1\t1\tA\t0.5\nchr1\t2\t\t\nchr2\t3\tGén\t1.25\n");
        String reference = run(root, "heap", "gor t.gor");
        run(root, "arrow", "gor t.gor | write t.arrow");
        assertEquals(reference, run(root, "arrow", "gor t.arrow"));
        assertEquals(reference, run(root, "heap", "gor t.arrow"));
    }

    @Test
    public void textFilesReadTheSameUnderEveryModelAndBatchSize() throws IOException {
        Path root = tmp.getRoot().toPath();
        StringBuilder rows = new StringBuilder("##types:S,I,S,I,D\n#Chrom\tPos\tGene\tDepth\tScore\n");
        for (int i = 0; i < 700; i++) {
            rows.append("chr1\t").append(100 + i).append('\t')
                    .append(i % 5 == 0 ? "" : i % 7 == 0 ? "Gén" + i : "G" + i).append('\t')
                    // Empty for a long stretch, so whole batches have nothing in the column.
                    .append(i < 300 ? "" : Integer.toString(i * 3)).append('\t')
                    .append(i % 11 == 0 ? "" : (i / 4.0) + (i % 3 == 0 ? "0" : ""));
            // Some lines short a column, which the reader writes a cell at a time.
            if (i % 97 == 50) rows.setLength(rows.lastIndexOf("\t"));
            rows.append('\n');
        }
        Files.writeString(root.resolve("in.gor"), rows.toString());
        for (String query : List.of("gor in.gor", "gor in.gor | where Depth > 1000",
                "gor in.gor | where Score <= 0.5",
                "gor in.gor | calc S Score * 2 | select Chrom,Pos,Gene,S",
                // A column compared as text, then a computed one, over the kept rows.
                "gor in.gor | where Gene = 'G3' or Gene > 'G6' | calc S Depth + 1",
                "gor in.gor | merge in.gor", "gor in.gor | sort genome",
                "gor in.gor | where Depth > 1000 | merge <(gor in.gor | where Score > 50)",
                "gor in.gor | group chrom -gc Gene -count")) {
            Batches.setRows(1024);
            String reference = run(root, "heap", query);
            for (int batch : List.of(1, 3, 64, 1024)) {
                Batches.setRows(batch);
                for (String model : RowModels.names()) {
                    assertEquals(model + ", " + batch + " rows a batch: " + query, reference,
                            run(root, model, query));
                }
            }
        }
    }

    private static boolean append(RowModel.BatchBuilder b, int row, String line) {
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        int[] ends = new int[line.split("\t", -1).length];
        int c = 0;
        for (int i = 0; i < bytes.length; i++) if (bytes[i] == '\t') ends[c++] = i;
        ends[c] = bytes.length;
        return b.appendLine(row, bytes, 0, ends, 0);
    }

    private static List<String> strings(RecordBatch batch, int col) {
        List<String> out = new java.util.ArrayList<>();
        for (int r = 0; r < batch.rowCount(); r++) out.add(batch.column(col).getString(r));
        return out;
    }

    private static String run(Path root, String model, String query) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (SimpleContext ctx = new SimpleContext(root, 1, "arrow-lines")) {
            ctx.setRowModel(RowModels.require(model));
            new ScriptExecutor(ctx).run(query,
                    new StdoutSink(new PrintStream(bytes, true, StandardCharsets.UTF_8)));
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}
