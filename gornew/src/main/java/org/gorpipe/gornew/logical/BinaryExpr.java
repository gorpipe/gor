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
            if (!lt.isNumeric() || !rt.isNumeric()) {
                throw new IllegalArgumentException(op + " requires numeric operands, got " + lt + " and " + rt);
            }
            // GOR convention: division always produces a floating-point result.
            if (op == BinaryOp.DIV) return DataType.DOUBLE;
            return promoteNumeric(lt, rt);
        }
        if (!compatible(lt, rt)) {
            throw new IllegalArgumentException("Type mismatch for " + op + ": " + lt + " vs " + rt);
        }
        return DataType.BOOLEAN;
    }

    private static boolean compatible(DataType a, DataType b) {
        if (a == b) return true;
        return a.isNumeric() && b.isNumeric();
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
