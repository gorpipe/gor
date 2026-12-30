package org.gorpipe.gornew.line;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.kernels.CompareOp;
import org.gorpipe.gornew.api.kernels.CopyKernel;
import org.gorpipe.gornew.api.kernels.FilterKernel;
import org.gorpipe.gornew.api.kernels.KeyKernel;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.api.kernels.PositionKernel;
import org.gorpipe.gornew.api.kernels.RenderKernel;
import org.gorpipe.gornew.api.kernels.RunKernel;

import java.util.Optional;

/**
 * What this model can do over its own storage.
 *
 * Every value is bytes here, which makes rendering a copy, comparing a byte loop and hashing a
 * walk over the stored bytes — none of which needs a String. What it cannot do better than the
 * generic code is arithmetic: a number has to be parsed out of its text first, so those kernels
 * are left alone rather than wrapped in a worse implementation.
 */
final class LineKernels
        implements RenderKernel, RunKernel, PositionKernel, KeyKernel, FilterKernel, CopyKernel {

    static final LineKernels INSTANCE = new LineKernels();

    private LineKernels() {}

    @SuppressWarnings("unchecked")
    static <K> Optional<K> of(Class<K> type) {
        if (type == RenderKernel.class || type == RunKernel.class || type == PositionKernel.class
                || type == KeyKernel.class || type == FilterKernel.class
                || type == CopyKernel.class) {
            return Optional.of((K) INSTANCE);
        }
        return Optional.empty();
    }

    // --- RenderKernel: the value is already the bytes an output stream wants ---

    @Override
    public int render(ColumnVector column, int row, byte[] dst, int at) {
        if (column instanceof LineColumn c) {
            return c.isNull(row) ? 0 : c.copyBytes(row, dst, at);
        }
        return RenderKernel.DECLINED;
    }

    @Override
    public int upperBound(ColumnVector column, int row) {
        return column instanceof LineColumn c ? c.byteLength(row) : 0;
    }

    // --- CopyKernel: a value moves as the bytes it already is ---

    @Override
    public boolean copyCell(ColumnVector src, int srcRow, org.gorpipe.gornew.api.RowModel.BatchBuilder dst,
                            int dstCol, int dstRow) {
        if (!(src instanceof LineColumn c)) return false;
        if (c.isNull(srcRow)) {
            dst.setNull(dstCol, dstRow);
            return true;
        }
        dst.setFromText(dstCol, dstRow, c.block, c.start(srcRow), c.end(srcRow));
        return true;
    }

    // --- RunKernel: a sorted column is long stretches of one value, compared as bytes ---

    @Override
    public int runEnd(ColumnVector column, int from, int to) {
        if (column instanceof LineColumn c && !c.isNull(from)) {
            int i = from + 1;
            for (; i < to; i++) {
                if (c.isNull(i) || c.compareString(i, c, from) != 0) break;
            }
            return i;
        }
        return Kernels.genericRun().runEnd(column, from, to);
    }

    // --- PositionKernel: positions parsed out of their digits ---

    @Override
    public boolean positions(ColumnVector column, int from, int to, long[] dst) {
        // A position is a whole number, and a column of anything else is declined rather than
        // parsed — the same rule the generic kernel keeps, and the reason a value like 1.5 does
        // not end a query that merely asked the wrong column.
        if (column instanceof LineColumn c
                && (c.type() == DataType.INT || c.type() == DataType.LONG)) {
            for (int i = from; i < to; i++) {
                dst[i - from] = c.isNull(i) ? PositionKernel.NULL_POSITION : c.getLong(i);
            }
            return true;
        }
        return Kernels.genericPositions().positions(column, from, to, dst);
    }

    // --- KeyKernel: hashed and compared where the bytes lie ---

    @Override
    public int hashRow(RecordBatch batch, int row, int[] cols) {
        int result = 1;
        for (int col : cols) {
            ColumnVector column = batch.column(col);
            if (!(column instanceof LineColumn c)) return Kernels.genericKeys().hashRow(batch, row, cols);
            result = 31 * result + c.textHashCode(row);
        }
        return result;
    }

    @Override
    public boolean rowMatches(RecordBatch batch, int row, int[] cols, String[] values) {
        for (int i = 0; i < cols.length; i++) {
            ColumnVector column = batch.column(cols[i]);
            if (!(column instanceof LineColumn c)) {
                return Kernels.genericKeys().rowMatches(batch, row, cols, values);
            }
            String expected = values[i];
            if (c.isNull(row) ? !expected.isEmpty() : c.compareToText(row, expected) != 0) {
                return false;
            }
        }
        return true;
    }

    // --- FilterKernel: text compared as bytes; numbers are left to the generic loops ---

    @Override
    public boolean compareToConstant(ColumnVector column, CompareOp op, double constant,
                                     int from, int to, boolean[] out, NullBitmap nulls) {
        return Kernels.genericFilter()
                .compareToConstant(column, op, constant, from, to, out, nulls);
    }

    @Override
    public boolean compareColumns(ColumnVector left, CompareOp op, ColumnVector right,
                                  int from, int to, boolean[] out, NullBitmap nulls) {
        return Kernels.genericFilter().compareColumns(left, op, right, from, to, out, nulls);
    }

    @Override
    public boolean compareToText(ColumnVector column, CompareOp op, String constant,
                                 int from, int to, boolean[] out, NullBitmap nulls) {
        if (column instanceof LineColumn c) {
            // Bytes against the constant's characters: no String is built per row.
            for (int i = from; i < to; i++) {
                if (c.isNull(i)) {
                    nulls.setNull(i);
                    continue;
                }
                out[i] = op.matches(c.compareToText(i, constant));
            }
            return true;
        }
        return Kernels.genericFilter().compareToText(column, op, constant, from, to, out, nulls);
    }
}
