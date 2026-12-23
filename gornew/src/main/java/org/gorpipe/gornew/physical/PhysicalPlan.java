package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

public interface PhysicalPlan {
    Schema schema();

    CloseableBatchIterator execute(ExecutionContext ctx);

    /**
     * This plan's rows on {@code chrom} from position {@code start} on, read from there rather
     * than from the start — what a step that jumps ahead in an input, as VARJOIN does to each
     * chromosome its left side reaches, reads instead of everything before it. Null when the plan
     * cannot begin part-way; the caller then reads forward from where it is.
     */
    default CloseableBatchIterator executeFrom(ExecutionContext ctx, String chrom, int start) {
        return null;
    }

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
