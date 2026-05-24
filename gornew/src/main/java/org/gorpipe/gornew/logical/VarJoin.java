package org.gorpipe.gornew.logical;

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
}
