package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;

import java.util.List;

public interface GorFunction {
    String name();

    DataType returnType(List<DataType> argTypes);

    ColumnVector evaluate(List<ColumnVector> args, int rowCount);
}
