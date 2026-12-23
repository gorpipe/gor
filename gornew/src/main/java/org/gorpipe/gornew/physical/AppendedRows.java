package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.kernels.CopyKernel;

import java.util.Arrays;

/**
 * Writes an input row with cells added after its own: where the input keeps its rows as lines,
 * as one line — the row as read, then each added cell after a tab — handed to the builder whole;
 * otherwise a cell at a time. The row's cells are then never parsed or rendered again, which is
 * most of what an operator that only adds columns would otherwise spend.
 *
 * The added cells come as text: {@code cells} holds them one after another, each but the last
 * followed by a tab, and {@code ends[k]} is where cell {@code k} ends.
 */
final class AppendedRows {
    private final int inCols;
    private final DataType[] inTypes;
    private final CopyKernel copy;
    private final int[] lineEnds;
    private byte[] line = new byte[256];

    AppendedRows(Schema in, int added, CopyKernel copy) {
        this.inCols = in.size();
        this.inTypes = BatchCopy.typesOf(in);
        this.copy = copy;
        this.lineEnds = new int[inCols + added];
    }

    /** Writes row {@code r} of {@code b} as row {@code n}, then {@code count} cells of {@code cells}. */
    void write(RowModel.BatchBuilder builder, RecordBatch b, int r, int n, byte[] cells, int[] ends, int count) {
        if (LineRows.has(b) && asLine(builder, b, r, n, cells, ends, count)) return;
        for (int c = 0; c < inCols; c++) {
            BatchCopy.copyCell(builder, c, n, b.column(c), r, inTypes[c], copy);
        }
        int from = 0;
        for (int k = 0; k < count; k++) {
            builder.setFromText(inCols + k, n, cells, from, ends[k]);
            from = ends[k] + 1;
        }
    }

    private boolean asLine(RowModel.BatchBuilder builder, RecordBatch b, int r, int n,
                           byte[] cells, int[] ends, int count) {
        byte[] src = LineRows.block(b);
        int from = LineRows.rowStart(b, r);
        int len = LineRows.cellEnd(b, inCols - 1, r) - from;
        int added = count == 0 ? 0 : ends[count - 1];
        int need = len + 1 + added;
        if (need > line.length) line = Arrays.copyOf(line, Math.max(line.length * 2, need));
        System.arraycopy(src, from, line, 0, len);
        for (int c = 0; c < inCols; c++) lineEnds[c] = LineRows.cellEnd(b, c, r) - from;
        line[len] = '\t';
        System.arraycopy(cells, 0, line, len + 1, added);
        for (int k = 0; k < count; k++) lineEnds[inCols + k] = len + 1 + ends[k];
        return builder.appendLine(n, line, 0, lineEnds, 0);
    }
}
