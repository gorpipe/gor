package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;

import java.util.List;

public interface GorFunction {
    String name();

    DataType returnType(List<DataType> argTypes);

    ColumnVector evaluate(List<ColumnVector> args, int rowCount);

    /**
     * Whether evaluating it with arguments of these types can fail on a row, as FLOAT of text that
     * is not a number does. Old gorpipe works an IF's branches and the right side of AND and OR
     * out only for the rows that need them, so a guard such as
     * {@code if(isfloat(x), float(x), 0)} keeps it from failing; gornew does the same where a
     * function can fail, and works everything out for every row where none can.
     */
    default boolean mayFail(List<org.gorpipe.gornew.api.DataType> argTypes) {
        return false;
    }
}
