package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.physical.PhysicalExpr;

import java.util.Arrays;

public record LiteralExpr(Object value, DataType type) implements PhysicalExpr {

    @Override
    public ColumnVector evaluate(RecordBatch batch) {
        int n = batch.rowCount();
        return switch (type) {
            case STRING -> {
                String[] arr = new String[n];
                Arrays.fill(arr, (String) value);
                yield new StringColumn(arr);
            }
            case INT -> {
                int[] arr = new int[n];
                Arrays.fill(arr, ((Number) value).intValue());
                yield new IntColumn(arr);
            }
            case LONG, DOUBLE -> {
                double[] arr = new double[n];
                Arrays.fill(arr, ((Number) value).doubleValue());
                yield new DoubleColumn(arr);
            }
            case BOOLEAN -> {
                boolean[] arr = new boolean[n];
                Arrays.fill(arr, (Boolean) value);
                yield new BooleanColumn(arr);
            }
        };
    }
}
