package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Schema;

public record BinaryExpr(LogicalExpr left, BinaryOp op, LogicalExpr right) implements LogicalExpr {

    @Override
    public DataType resolveType(Schema input) {
        DataType lt = left.resolveType(input);
        DataType rt = right.resolveType(input);
        if (op.isLogical()) {
            if (lt != DataType.BOOLEAN || rt != DataType.BOOLEAN) {
                throw new IllegalArgumentException(op + " requires boolean operands, got " + lt + " and " + rt);
            }
            return DataType.BOOLEAN;
        }
        if (op.isArithmetic()) {
            if (!coercible(lt) || !coercible(rt)) {
                throw new IllegalArgumentException(op + " requires numeric operands, got " + lt + " and " + rt);
            }
            // GOR convention: division always produces a floating-point result.
            if (op == BinaryOp.DIV) return DataType.DOUBLE;
            // A text operand is a column of numbers from a source that carries no types — a GORZ
            // file, or a .gor without a ##types pragma. Old gorpipe computes with it, so refusing
            // would leave every such query unable to do arithmetic at all. The result is a double:
            // coercion cannot tell integral text from fractional, where old gorpipe can because it
            // infers the column's type from the data first.
            if (lt == DataType.STRING || rt == DataType.STRING) return DataType.DOUBLE;
            return promoteNumeric(lt, rt);
        }
        if (!compatible(lt, rt)) {
            throw new IllegalArgumentException("Type mismatch for " + op + ": " + lt + " vs " + rt);
        }
        return DataType.BOOLEAN;
    }

    /** Numeric, or text that can be read as a number at evaluation time. */
    private static boolean coercible(DataType type) {
        return type.isNumeric() || type == DataType.STRING;
    }

    private static boolean compatible(DataType a, DataType b) {
        if (a == b) return true;
        // Text against a number is a column of numbers from a source with no types, as for
        // arithmetic: the comparison parses the text side (see CompareExpr).
        return (a.isNumeric() || a == DataType.STRING) && (b.isNumeric() || b == DataType.STRING);
    }

    private static DataType promoteNumeric(DataType a, DataType b) {
        if (a == DataType.DOUBLE || b == DataType.DOUBLE) return DataType.DOUBLE;
        if (a == DataType.LONG || b == DataType.LONG) return DataType.LONG;
        return DataType.INT;
    }

    @Override
    public String toString() {
        return "(" + left + " " + op.symbol() + " " + right + ")";
    }
}
