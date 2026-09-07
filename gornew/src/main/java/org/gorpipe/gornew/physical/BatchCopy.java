package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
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
     * Writes one already-materialized value, which is what the operators that buffer rows as
     * {@code Object[]} hold. A null entry becomes a null cell.
     */
    static void setValue(RowModel.BatchBuilder builder, int col, int row, Object value, DataType type) {
        if (value == null) {
            builder.setNull(col, row);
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
