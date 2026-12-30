package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.StringColumn;

import java.util.List;

/**
 * {@code IF(condition, then, else)}, as old gorpipe types it: an int if both branches are, a
 * double if both are numbers, text if both are text. Old gorpipe types an expression by the first
 * of int, long, double and string it parses as whole, and IF parses as an int, a double or a
 * string only — never a long — when both its branches do; a number and text together it refuses.
 *
 * Both branches are worked out for every row, and the condition picks; nothing in a branch can
 * fail on a row the condition does not pick it for, as division always gives a double.
 */
public final class IfFn implements GorFunction {

    @Override
    public String name() {
        return "if";
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() == 3, "if requires 3 arguments");
        UpperFn.require(argTypes.get(0) == DataType.BOOLEAN, "if arg1 must be a condition");
        return branchType(argTypes.get(1), argTypes.get(2));
    }

    /**
     * The type of an IF with branches of these types. Text against a number is taken as a column
     * of numbers from a source with no types, and the IF is a double, as arithmetic on it is; old
     * gorpipe refuses text against a number, so such an IF is old gorpipe's once the types are
     * known (see NativeExpressions).
     */
    static DataType branchType(DataType a, DataType b) {
        if (a == DataType.STRING && b == DataType.STRING) return DataType.STRING;
        UpperFn.require((isNumber(a) || a == DataType.STRING) && (isNumber(b) || b == DataType.STRING),
                "if branches must be numbers or text, got " + a + " and " + b);
        if (a == DataType.INT && b == DataType.INT) return DataType.INT;
        return DataType.DOUBLE;
    }

    private static boolean isNumber(DataType t) {
        return t == DataType.INT || t == DataType.LONG || t == DataType.DOUBLE;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector cond = args.get(0);
        ColumnVector a = args.get(1);
        ColumnVector b = args.get(2);
        DataType type = branchType(a.type(), b.type());
        NullBitmap nulls = new NullBitmap(rowCount);
        switch (type) {
            case INT -> {
                int[] out = new int[rowCount];
                for (int i = 0; i < rowCount; i++) {
                    ColumnVector v = pick(cond, i) ? a : b;
                    if (v.isNull(i)) nulls.setNull(i);
                    else out[i] = v.getInt(i);
                }
                return new IntColumn(out, nulls);
            }
            case DOUBLE -> {
                double[] out = new double[rowCount];
                for (int i = 0; i < rowCount; i++) {
                    ColumnVector v = pick(cond, i) ? a : b;
                    if (v.isNull(i)) nulls.setNull(i);
                    else out[i] = v.getDouble(i);
                }
                return new DoubleColumn(out, nulls);
            }
            default -> {
                String[] out = new String[rowCount];
                for (int i = 0; i < rowCount; i++) {
                    ColumnVector v = pick(cond, i) ? a : b;
                    if (v.isNull(i)) nulls.setNull(i);
                    else out[i] = v.getString(i);
                }
                return new StringColumn(out, nulls);
            }
        }
    }

    /** A condition with no answer, as from a comparison with nothing, picks the else branch. */
    private static boolean pick(ColumnVector cond, int i) {
        return !cond.isNull(i) && cond.getBoolean(i);
    }
}
