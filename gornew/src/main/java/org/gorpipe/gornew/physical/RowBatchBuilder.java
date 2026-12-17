package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;

import java.util.List;
import java.util.function.IntFunction;

/**
 * Builds a RecordBatch from rows held as string arrays, in whatever row model the query is using.
 *
 * Operators that buffer rows as text (VARJOIN, ATMAX/ATMIN) need this: emitting a declared DOUBLE
 * or LONG column as text breaks any downstream operator that trusts the schema and calls
 * getDouble, and a missing value has to come back null rather than as a non-null empty string.
 * Both are handled by the model's own text conversion.
 */
final class RowBatchBuilder {

    private RowBatchBuilder() {}

    static RecordBatch build(RowModel model, Schema schema, String[][] rows, int n) {
        return build(model, schema, i -> rows[i], n);
    }

    static RecordBatch build(RowModel model, Schema schema, List<String[]> rows, int n) {
        return build(model, schema, rows::get, n);
    }

    private static RecordBatch build(RowModel model, Schema schema, IntFunction<String[]> rowAt, int n) {
        int ncols = schema.size();
        try (RowModel.BatchBuilder builder = model.newBuilder(schema, n)) {
            for (int r = 0; r < n; r++) {
                String[] row = rowAt.apply(r);
                for (int c = 0; c < ncols; c++) {
                    builder.setFromText(c, r, row[c]);
                }
            }
            return builder.build(n);
        }
    }
}
