package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.Schema;

import java.util.List;

public record Merge(LogicalPlan left, LogicalPlan right) implements LogicalPlan {

    /**
     * The left input's columns, then the right's that the left does not have, matched by name
     * regardless of case — as old gorpipe has it. A row from either side is empty in the columns
     * its side lacks. A column both sides have keeps its type if they agree on it, and is text
     * if they do not.
     */
    @Override
    public Schema schema() {
        Schema ls = left.schema();
        Schema rs = right.schema();
        java.util.List<org.gorpipe.gornew.api.Field> fields = new java.util.ArrayList<>(ls.fields());
        for (int j = 0; j < ls.size(); j++) {
            int k = indexOfIgnoreCase(rs, ls.field(j).name());
            if (k >= 0 && j >= 2 && rs.field(k).type() != ls.field(j).type()) {
                fields.set(j, new org.gorpipe.gornew.api.Field(ls.field(j).name(),
                        org.gorpipe.gornew.api.DataType.STRING));
            }
        }
        for (int k = 2; k < rs.size(); k++) {
            if (indexOfIgnoreCase(ls, rs.field(k).name()) < 0) fields.add(rs.field(k));
        }
        return new Schema(fields, ls.genomicOrdered() && rs.genomicOrdered());
    }

    /** For each column of the merged schema, where it is in {@code side}, or -1. */
    public static int[] layout(Schema merged, Schema side) {
        int[] at = new int[merged.size()];
        for (int j = 0; j < at.length; j++) {
            at[j] = j < 2 ? j : indexOfIgnoreCase(side, merged.field(j).name());
        }
        return at;
    }

    private static int indexOfIgnoreCase(Schema s, String name) {
        for (int i = 0; i < s.size(); i++) {
            if (s.field(i).name().equalsIgnoreCase(name)) return i;
        }
        return -1;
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
