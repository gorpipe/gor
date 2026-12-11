package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.kernels.CopyKernel;
import org.gorpipe.gornew.api.Schema;

/**
 * Moves values from a batch into a {@link RowModel.BatchBuilder} without going through text or an
 * intermediate heap array.
 *
 * Operators used to assemble heap column arrays and hand them to {@code model.wrap}, which costs a
 * second full copy of the batch under any model that is not heap-backed. Writing into the model's
 * own builder is one pass for every model.
 *
 * Where an operator copies whole columns it should hoist the type switch out of the row loop
 * itself; {@link #copyCell} is for the row-at-a-time cases, such as a merge interleaving two
 * inputs, where the source changes from row to row.
 */
final class BatchCopy {

    private BatchCopy() {}

    /** A schema's column types as an array, for the loops that would otherwise ask per cell. */
    static DataType[] typesOf(Schema schema) {
        DataType[] types = new DataType[schema.size()];
        for (int c = 0; c < types.length; c++) types[c] = schema.field(c).type();
        return types;
    }

    /**
     * Copies one cell, preserving nulls, letting the model move it whole where it can.
     *
     * The typed path parses a column that is still holding its text and renders it again on the
     * other side, which costs twice and loses the spelling the file had. A model whose values are
     * bytes hands them across instead; {@code copy} being null, or declining, falls back.
     */
    static void copyCell(RowModel.BatchBuilder builder, int col, int dstRow,
                         ColumnVector src, int srcRow, DataType type, CopyKernel copy) {
        if (copy != null && copy.copyCell(src, srcRow, builder, col, dstRow)) return;
        if (src.holdsText() && !src.isNull(srcRow)) {
            // A column no model kernel recognises — a selection over one, say — that still holds
            // the text it was read as moves as that text, so its spelling survives the copy.
            int len = src.byteLength(srcRow);
            byte[] buf = TEXT_SCRATCH.get();
            if (buf.length < len) {
                buf = new byte[Integer.highestOneBit(Math.max(64, len)) * 2];
                TEXT_SCRATCH.set(buf);
            }
            src.copyBytes(srcRow, buf, 0);
            builder.setFromText(col, dstRow, buf, 0, len);
            return;
        }
        copyCell(builder, col, dstRow, src, srcRow, type);
    }

    private static final ThreadLocal<byte[]> TEXT_SCRATCH = ThreadLocal.withInitial(() -> new byte[64]);

    /** Copies one cell, preserving nulls. */
    static void copyCell(RowModel.BatchBuilder builder, int col, int dstRow,
                         ColumnVector src, int srcRow, DataType type) {
        if (src.isNull(srcRow)) {
            builder.setNull(col, dstRow);
            return;
        }
        switch (type) {
            case STRING -> builder.setString(col, dstRow, src.getString(srcRow));
            case INT -> builder.setInt(col, dstRow, src.getInt(srcRow));
            case LONG -> builder.setLong(col, dstRow, src.getLong(srcRow));
            case DOUBLE -> builder.setDouble(col, dstRow, src.getDouble(srcRow));
            case BOOLEAN -> builder.setBoolean(col, dstRow, src.getBoolean(srcRow));
        }
    }

    /** Copies a whole row across, column for column. */
    static void copyRow(RowModel.BatchBuilder builder, Schema schema,
                        RecordBatch src, int srcRow, int dstRow) {
        for (int c = 0; c < schema.size(); c++) {
            copyCell(builder, c, dstRow, src.column(c), srcRow, schema.field(c).type());
        }
    }

    /**
     * Copies a run of rows from one batch, a column at a time.
     *
     * Row at a time means the column is looked up and its type switched on for every cell, which
     * for a forty-column row is forty of each per row. Walking columns on the outside leaves both
     * outside the row loop, and writes the builder straight down one column instead of striding
     * across all of them for every row.
     */
    static void copyRun(RowModel.BatchBuilder builder, DataType[] types, RecordBatch src,
                        int srcFrom, int count, int dstFrom, boolean rowOrder, CopyKernel copy) {
        if (rowOrder) {
            // A model that stores rows together wants them written that way; see
            // RowModel#prefersRowOrder.
            for (int i = 0; i < count; i++) {
                if (copyWhole(builder, src, srcFrom + i, dstFrom + i)) continue;
                for (int c = 0; c < types.length; c++) {
                    copyCell(builder, c, dstFrom + i, src.column(c), srcFrom + i, types[c], copy);
                }
            }
            return;
        }
        // Rows the builder can take whole — lines into a builder still keeping lines — go a row at
        // a time; the rest, if any, column-wise.
        int done = 0;
        while (done < count && copyWhole(builder, src, srcFrom + done, dstFrom + done)) done++;
        for (int c = 0; c < types.length; c++) {
            ColumnVector v = src.column(c);
            DataType type = types[c];
            for (int i = done; i < count; i++) {
                copyCell(builder, c, dstFrom + i, v, srcFrom + i, type, copy);
            }
        }
    }

    /**
     * Copies a row whole, as the line it is, if the builder can take it that way; see
     * {@link RowModel.BatchBuilder#copyRow}. A filter's selection is looked through to the batch
     * it selects from, so rows a WHERE kept still move as lines rather than cell by cell.
     */
    static boolean copyWhole(RowModel.BatchBuilder builder, RecordBatch src, int srcRow, int dstRow) {
        while (src instanceof SelectionVectorBatch s) {
            srcRow = s.parentRow(srcRow);
            src = s.parent();
        }
        return builder.copyRow(src, srcRow, dstRow);
    }

    /** Marks a pick as coming from the second batch rather than the first. */
    static final int FROM_B = Integer.MIN_VALUE;

    /**
     * Copies rows picked from two batches, a column at a time.
     *
     * Each pick is a row number with {@link #FROM_B} set when it belongs to the second batch, so
     * an interleaving as fine as every other row costs one array read per cell and still moves
     * its data column-wise.
     */
    static void copyPicked(RowModel.BatchBuilder builder, DataType[] types,
                           RecordBatch a, RecordBatch b,
                           int[] picks, int count, int dstFrom, boolean rowOrder, CopyKernel copy) {
        if (rowOrder) {
            for (int i = 0; i < count; i++) {
                int pick = picks[i];
                RecordBatch src = pick < 0 ? b : a;
                int srcRow = pick & Integer.MAX_VALUE;
                if (copyWhole(builder, src, srcRow, dstFrom + i)) continue;
                for (int c = 0; c < types.length; c++) {
                    copyCell(builder, c, dstFrom + i, src.column(c), srcRow, types[c], copy);
                }
            }
            return;
        }
        // As in copyRun: rows the builder takes whole first, the rest column-wise.
        int done = 0;
        while (done < count) {
            int pick = picks[done];
            if (!copyWhole(builder, pick < 0 ? b : a, pick & Integer.MAX_VALUE, dstFrom + done)) break;
            done++;
        }
        for (int c = 0; c < types.length; c++) {
            ColumnVector av = a == null ? null : a.column(c);
            ColumnVector bv = b == null ? null : b.column(c);
            DataType type = types[c];
            // A model that moves a column between its own vectors takes the stretch whole.
            if (done < count && builder.copyPickedColumn(c, av, bv, picks, done, count, dstFrom)) continue;
            for (int i = done; i < count; i++) {
                int pick = picks[i];
                copyCell(builder, c, dstFrom + i, pick < 0 ? bv : av, pick & Integer.MAX_VALUE,
                        type, copy);
            }
        }
    }

    /**
     * Writes one already-materialized value, which is what the operators that buffer rows as
     * {@code Object[]} hold. A null entry becomes a null cell.
     */
    static void setValue(RowModel.BatchBuilder builder, int col, int row, Object value, DataType type) {
        if (value == null) {
            builder.setNull(col, row);
            return;
        }
        // A number kept as the text it was read as goes back in as that text.
        if (value instanceof String text && type != DataType.STRING) {
            builder.setFromText(col, row, text);
            return;
        }
        switch (type) {
            case STRING -> builder.setString(col, row, value.toString());
            case INT -> builder.setInt(col, row, ((Number) value).intValue());
            case LONG -> builder.setLong(col, row, ((Number) value).longValue());
            case DOUBLE -> builder.setDouble(col, row, ((Number) value).doubleValue());
            case BOOLEAN -> builder.setBoolean(col, row, (Boolean) value);
        }
    }
}
