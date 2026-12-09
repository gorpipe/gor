package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.LongColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.StringColumn;

import java.util.List;

/**
 * {@code MIN(a, b)} and {@code MAX(a, b)}, as old gorpipe has them: of two texts, compared as
 * {@link String#compareTo} compares them; of two numbers, worked out as the wider of the two —
 * a double if either is, then a long, then an int. An empty cell is 0 in a whole number and NaN
 * in a double, as old gorpipe reads it (the planner compiles the arguments as the answer's type),
 * and a NaN is the answer, as {@link Math#min(double, double)} has it.
 */
public final class MinMaxFn implements GorFunction {

    private final boolean max;

    private MinMaxFn(boolean max) {
        this.max = max;
    }

    public static MinMaxFn min() {
        return new MinMaxFn(false);
    }

    public static MinMaxFn max() {
        return new MinMaxFn(true);
    }

    @Override
    public String name() {
        return max ? "max" : "min";
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() == 2, name() + " takes 2 arguments");
        DataType a = argTypes.get(0);
        DataType b = argTypes.get(1);
        if (a == DataType.STRING && b == DataType.STRING) return DataType.STRING;
        UpperFn.require(a.isNumeric() && b.isNumeric(), name() + " takes two numbers or two texts");
        if (a == DataType.DOUBLE || b == DataType.DOUBLE) return DataType.DOUBLE;
        if (a == DataType.LONG || b == DataType.LONG) return DataType.LONG;
        return DataType.INT;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector a = args.get(0);
        ColumnVector b = args.get(1);
        DataType type = returnType(List.of(a.type(), b.type()));
        switch (type) {
            case STRING -> {
                String[] out = new String[rowCount];
                NullBitmap nulls = new NullBitmap(rowCount);
                for (int i = 0; i < rowCount; i++) {
                    String x = text(a, i);
                    String y = text(b, i);
                    int c = x.compareTo(y);
                    String r = max ? (c > 0 ? x : y) : (c < 0 ? x : y);
                    if (r.isEmpty()) nulls.setNull(i);
                    else out[i] = r;
                }
                return new StringColumn(out, nulls);
            }
            case DOUBLE -> {
                double[] out = new double[rowCount];
                for (int i = 0; i < rowCount; i++) {
                    double x = a.isNull(i) ? Double.NaN : a.getDouble(i);
                    double y = b.isNull(i) ? Double.NaN : b.getDouble(i);
                    out[i] = max ? Math.max(x, y) : Math.min(x, y);
                }
                return new DoubleColumn(out);
            }
            case LONG -> {
                long[] out = new long[rowCount];
                for (int i = 0; i < rowCount; i++) {
                    long x = a.isNull(i) ? 0 : a.getLong(i);
                    long y = b.isNull(i) ? 0 : b.getLong(i);
                    out[i] = max ? Math.max(x, y) : Math.min(x, y);
                }
                return new LongColumn(out);
            }
            default -> {
                int[] out = new int[rowCount];
                for (int i = 0; i < rowCount; i++) {
                    int x = a.isNull(i) ? 0 : a.getInt(i);
                    int y = b.isNull(i) ? 0 : b.getInt(i);
                    out[i] = max ? Math.max(x, y) : Math.min(x, y);
                }
                return new IntColumn(out);
            }
        }
    }

    private static String text(ColumnVector v, int i) {
        if (v.isNull(i)) return "";
        String s = v.getString(i);
        return s == null ? "" : s;
    }
}
