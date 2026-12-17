package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.functions.FunctionRegistry;
import org.gorpipe.gornew.functions.GorFunction;

import java.util.ArrayList;
import java.util.List;

public record FunctionCall(String name, List<LogicalExpr> args) implements LogicalExpr {

    public FunctionCall {
        args = List.copyOf(args);
    }

    @Override
    public DataType resolveType(Schema input) {
        GorFunction fn = FunctionRegistry.get(name);
        if (fn == null) throw new IllegalArgumentException("Unknown function: " + name);
        List<DataType> argTypes = new ArrayList<>(args.size());
        for (LogicalExpr a : args) argTypes.add(a.resolveType(input));
        return fn.returnType(argTypes);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder(name).append('(');
        for (int i = 0; i < args.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(args.get(i));
        }
        return sb.append(')').toString();
    }
}
