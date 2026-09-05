package org.gorpipe.gornew.physical.expr;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.functions.GorFunction;
import org.gorpipe.gornew.physical.PhysicalExpr;

import java.util.ArrayList;
import java.util.List;

public record FunctionCallExpr(GorFunction fn, List<PhysicalExpr> args, DataType type) implements PhysicalExpr {

    public FunctionCallExpr {
        args = List.copyOf(args);
    }

    @Override
    public ColumnVector evaluate(RecordBatch batch) {
        List<ColumnVector> evaluated = new ArrayList<>(args.size());
        for (PhysicalExpr a : args) evaluated.add(a.evaluate(batch));
        return fn.evaluate(evaluated, batch.rowCount());
    }
}
