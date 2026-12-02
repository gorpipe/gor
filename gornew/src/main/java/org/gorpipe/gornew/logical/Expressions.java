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

    /**
     * The expression as old gorpipe's WHERE would write it, or null if it uses something that
     * cannot be written that way — a function call, say.
     *
     * Used wherever an expression gornew parsed has to be handed to the old engine: a filter
     * pushed into an old-engine source, or a step run through an old command.
     */
    public static String toGorWhere(LogicalExpr e) {
        if (e instanceof Column c) return c.name();
        if (e instanceof Literal l) {
            return l.type() == org.gorpipe.gornew.api.DataType.STRING
                    ? "'" + l.value() + "'"
                    : String.valueOf(l.value());
        }
        if (e instanceof BinaryExpr b) {
            String left = toGorWhere(b.left());
            String right = toGorWhere(b.right());
            if (left == null || right == null) return null;
            return "(" + left + " " + b.op().symbol() + " " + right + ")";
        }
        return null;
    }
}
