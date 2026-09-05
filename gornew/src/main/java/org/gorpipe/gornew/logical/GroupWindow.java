package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;

public record GroupWindow(LogicalPlan input, BinMode mode, int binSize, List<AggSpec> aggs) implements LogicalPlan {

    public GroupWindow {
        aggs = List.copyOf(aggs);
        if (mode == null) throw new IllegalArgumentException("Bin mode must be non-null");
        if (mode == BinMode.NUMERIC && binSize <= 0) {
            throw new IllegalArgumentException("Bin size must be positive");
        }
    }

    public GroupWindow(LogicalPlan input, int binSize, List<AggSpec> aggs) {
        this(input, BinMode.NUMERIC, binSize, aggs);
    }

    @Override
    public Schema schema() {
        Schema in = input.schema();
        if (!in.genomicOrdered()) {
            throw new IllegalArgumentException("GROUP requires a genomic-ordered input (Chrom,Pos)");
        }
        List<Field> out = new ArrayList<>();
        out.add(new Field("Chrom", DataType.STRING));
        out.add(new Field("bpStart", DataType.INT));
        out.add(new Field("bpStop", DataType.INT));
        for (AggSpec a : aggs) {
            DataType t = switch (a.fn()) {
                case COUNT -> DataType.INT;
                case SUM, MIN, MAX -> sourceNumericType(in, a.sourceCol());
            };
            out.add(new Field(a.outCol(), t));
        }
        return Schema.ordered(out);
    }

    private static DataType sourceNumericType(Schema in, String col) {
        int i = in.indexOf(col);
        if (i < 0) throw new IllegalArgumentException("Unknown column '" + col + "'");
        DataType t = in.field(i).type();
        if (!t.isNumeric()) throw new IllegalArgumentException("Column '" + col + "' is not numeric");
        return t == DataType.INT ? DataType.LONG : DataType.DOUBLE;
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("GroupWindow(");
        switch (mode) {
            case NUMERIC -> sb.append("bin=").append(binSize);
            case CHROM -> sb.append("bin=chrom");
            case GENOME -> sb.append("bin=genome");
        }
        for (AggSpec a : aggs) sb.append(", ").append(a.fn()).append("(").append(a.sourceCol() == null ? "*" : a.sourceCol()).append(")");
        return sb.append(')').toString();
    }
}
