package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record VarJoin(LogicalPlan left, LogicalPlan right, String emptyValue) implements LogicalPlan {

    public VarJoin(LogicalPlan left, LogicalPlan right) {
        this(left, right, "");
    }

    @Override
    public Schema schema() {
        Schema ls = left.schema();
        Schema rs = right.schema();
        if (!ls.genomicOrdered())
            throw new IllegalArgumentException("VARJOIN left input must be genomically ordered");
        if (!rs.genomicOrdered())
            throw new IllegalArgumentException("VARJOIN right input must be genomically ordered");
        return LogicalPlanRewriter.joinSchema(ls, rs);
    }

    @Override
    public List<LogicalPlan> children() { return List.of(left, right); }

    @Override
    public String toString() { return "VarJoin"; }


    /**
     * VARJOIN: each left row paired with the right rows overlapping it. The left columns go on whole, then the
     * right side's columns after its Chrom and Pos. The right side's fourth column, its Alt, is read too: its length sets how far a right row reaches.
     */
    @Override
    public StepFlow flow(List<Schema> inputs) {
        return Joins.flow("varjoin", toString(), inputs, true);
    }
}
