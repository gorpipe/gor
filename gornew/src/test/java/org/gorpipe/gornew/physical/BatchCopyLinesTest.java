package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.LinesBatch;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Rows a filter kept from a batch read as lines are copied on as the lines they are — through
 * the selection to the batch it selects from — and read back as they were.
 */
public class BatchCopyLinesTest {

    private static final Schema SCHEMA = Schema.of(List.of(new Field("Chrom", DataType.STRING),
            new Field("Pos", DataType.INT), new Field("Score", DataType.DOUBLE)));

    @Test
    public void rowsAFilterKeptAreCopiedAsLines() {
        for (String name : List.of("heap", "arrow")) {
            RowModel model = RowModels.require(name);
            try {
                RecordBatch src;
                try (RowModel.BatchBuilder b = model.newBuilder(SCHEMA, 4)) {
                    assertTrue(append(b, 0, "chr1\t1\t0.3010"));
                    assertTrue(append(b, 1, "chr1\t2\t"));
                    assertTrue(append(b, 2, "chr1\t3\t007"));
                    src = b.build(3);
                }
                // A selection keeping rows 2 and 0, in that order.
                try (RecordBatch kept = SelectionVectorBatch.of(src, new int[]{2, 0}, 2);
                     RowModel.BatchBuilder out = model.newBuilder(SCHEMA, 2)) {
                    BatchCopy.copyRun(out, BatchCopy.typesOf(SCHEMA), kept, 0, 2, 0, false, null);
                    try (RecordBatch copied = out.build(2)) {
                        assertTrue(name, copied instanceof LinesBatch l && l.hasLines());
                        assertEquals(name, 3, copied.column(1).getInt(0));
                        assertEquals(name, "007", copied.column(2).getString(0));
                        assertEquals(name, "0.3010", copied.column(2).getString(1));
                    }
                }
            } finally {
                model.close();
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
}
