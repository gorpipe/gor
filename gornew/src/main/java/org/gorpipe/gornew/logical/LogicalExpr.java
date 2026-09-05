package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Schema;

public sealed interface LogicalExpr permits Column, Literal, BinaryExpr, FunctionCall {
    DataType resolveType(Schema input);
}
