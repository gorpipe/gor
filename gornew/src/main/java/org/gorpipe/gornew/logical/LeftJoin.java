package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record LeftJoin(LogicalPlan left, LogicalPlan right, String emptyValue) implements LogicalPlan {

    public LeftJoin(LogicalPlan left, LogicalPlan right) {
        this(left, right, "");
    }

    @Override
    public Schema schema() {
        Schema ls = left.schema();
        Schema rs = right.schema();
        if (!ls.genomicOrdered())
            throw new IllegalArgumentException("LEFTJOIN left input must be genomically ordered");
        if (!rs.genomicOrdered())
            throw new IllegalArgumentException("LEFTJOIN right input must be genomically ordered");
        return LogicalPlanRewriter.joinSchema(ls, rs);
    }

    @Override
    public List<LogicalPlan> children() { return List.of(left, right); }

    @Override
    public String toString() { return "LeftJoin(empty=" + emptyValue + ")"; }


    /**
     * LEFTJOIN -snpsnp: each left row paired with the right rows at its position, or none. The left columns go on whole, then the
     * right side's columns after its Chrom and Pos.
     */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        return Joins.flow("leftjoin", toString(), inputs, false);
    }
}
