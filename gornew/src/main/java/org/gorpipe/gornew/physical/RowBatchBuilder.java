package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

/**
 * Builds a RecordBatch from rows held as string arrays, honouring every type in the schema.
 *
 * Operators that buffer rows as text (VARJOIN, ATMAX/ATMIN) need this: emitting a declared DOUBLE
 * or LONG column as a StringColumn breaks any downstream operator that trusts the schema and calls
 * getDouble, and a missing value has to come back null rather than as a non-null empty string.
 */
final class RowBatchBuilder {

    private RowBatchBuilder() {}

    static RecordBatch build(Schema schema, String[][] rows, int n) {
        return build(schema, i -> rows[i], n);
    }

    static RecordBatch build(Schema schema, List<String[]> rows, int n) {
        return build(schema, rows::get, n);
    }

    private static RecordBatch build(Schema schema, IntFunction<String[]> rowAt, int n) {
        int ncols = schema.size();
        List<ColumnVector> cols = new ArrayList<>(ncols);
        for (int c = 0; c < ncols; c++) {
            DataType t = schema.field(c).type();
            NullBitmap nulls = new NullBitmap(n);
            switch (t) {
                case STRING -> {
                    String[] vals = new String[n];
                    for (int r = 0; r < n; r++) {
                        String s = rowAt.apply(r)[c];
                        if (s == null || s.isEmpty()) {
                            nulls.setNull(r);
                            vals[r] = "";
                        } else {
                            vals[r] = s;
                        }
                    }
                    cols.add(new StringColumn(vals, nulls));
                }
                case INT -> {
                    int[] vals = new int[n];
                    for (int r = 0; r < n; r++) {
                        String s = rowAt.apply(r)[c];
                        if (s == null || s.isEmpty()) nulls.setNull(r);
                        else vals[r] = Integer.parseInt(s);
                    }
                    cols.add(new IntColumn(vals, nulls));
                }
                case LONG, DOUBLE -> {
                    double[] vals = new double[n];
                    for (int r = 0; r < n; r++) {
                        String s = rowAt.apply(r)[c];
                        if (s == null || s.isEmpty()) nulls.setNull(r);
                        else vals[r] = Double.parseDouble(s);
                    }
                    cols.add(new DoubleColumn(vals, nulls));
                }
                case BOOLEAN -> {
                    boolean[] vals = new boolean[n];
                    for (int r = 0; r < n; r++) {
                        String s = rowAt.apply(r)[c];
                        if (s == null || s.isEmpty()) nulls.setNull(r);
                        else vals[r] = Boolean.parseBoolean(s);
                    }
                    cols.add(new BooleanColumn(vals, nulls));
                }
            }
        }
        return new RecordBatch(schema, cols, n);
    }
}
