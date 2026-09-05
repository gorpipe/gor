package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record Merge(LogicalPlan left, LogicalPlan right) implements LogicalPlan {

    @Override
    public Schema schema() {
        Schema ls = left.schema();
        Schema rs = right.schema();
        if (ls.size() != rs.size()) {
            throw new IllegalArgumentException("MERGE schemas differ in column count: " + ls.size() + " vs " + rs.size());
        }
        for (int i = 0; i < ls.size(); i++) {
            if (!ls.field(i).name().equalsIgnoreCase(rs.field(i).name())
                    || ls.field(i).type() != rs.field(i).type()) {
                throw new IllegalArgumentException(
                        "MERGE column mismatch at " + i + ": " + ls.field(i) + " vs " + rs.field(i));
            }
        }
        return new Schema(ls.fields(), ls.genomicOrdered() && rs.genomicOrdered());
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(left, right);
    }

    @Override
    public String toString() {
        return "Merge";
    }
}
