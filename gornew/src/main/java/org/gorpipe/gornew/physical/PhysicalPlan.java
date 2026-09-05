package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

public interface PhysicalPlan {
    Schema schema();

    CloseableBatchIterator execute(ExecutionContext ctx);

    List<PhysicalPlan> children();

    long rowsOut();

    default void explain(StringBuilder sb, int indent) {
        sb.append("  ".repeat(indent)).append(this).append(" rowsOut=").append(rowsOut()).append('\n');
        for (PhysicalPlan child : children()) {
            child.explain(sb, indent + 1);
        }
    }

    default String explainTree() {
        StringBuilder sb = new StringBuilder();
        explain(sb, 0);
        return sb.toString();
    }
}
