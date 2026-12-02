package org.gorpipe.gornew.logical;

import java.util.Collection;

/** Questions asked of an expression tree by more than one part of the planner. */
public final class Expressions {

    private Expressions() {}

    /**
     * Collects every column an expression reads, including the ones that only appear as function
     * arguments — {@code where len(Ref) = 1} needs Ref just as much as {@code where Ref = 'A'}.
     */
    public static void collectColumns(LogicalExpr e, Collection<String> into) {
        if (e instanceof Column c) into.add(c.name());
        else if (e instanceof BinaryExpr b) {
            collectColumns(b.left(), into);
            collectColumns(b.right(), into);
        } else if (e instanceof FunctionCall fc) {
            for (LogicalExpr a : fc.args()) collectColumns(a, into);
        }
    }
}
