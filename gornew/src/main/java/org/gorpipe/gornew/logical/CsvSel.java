package org.gorpipe.gornew.logical;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.flow.Flows;
import org.gorpipe.gornew.flow.InputFlow;
import org.gorpipe.gornew.flow.OutColumn;
import org.gorpipe.gornew.flow.RowEffect;
import org.gorpipe.gornew.flow.StepFlow;
import org.gorpipe.gornew.physical.CsvSelTable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * CSVSEL, as old gorpipe's CsvSelAnalysis answers it without {@code -vcf}: the rows of a position
 * grouped by their {@code -gc} cells, each row's {@code values} cell holding the values of the
 * tags of its {@code bucket}; for each group, in the order of its cells joined by tabs as text,
 * the selected tags' values, in the selection's order, as one cell — or, with {@code -tag}, a row
 * for each tag. Without {@code -gc} every position with a row gives a row.
 *
 * @param valSize    a value's length with {@code -vs}; 0 for values split by {@code sep}
 * @param sep        the separator values are split by and joined with, with {@code -s}
 * @param unknown    the value of a tag whose bucket has no row in the group; null for an error
 * @param tagCol     with {@code -tag}, the name of the tag column, else null
 * @param hide       with {@code -hide}, the values whose rows are left out, else null
 */
public record CsvSel(LogicalPlan input, List<String> groupCols, String bucketCol, String valuesCol,
                     int valSize, char sep, String unknown, String tagCol, Set<String> hide,
                     CsvSelTable table, String bucketFile, String tagFile) implements LogicalPlan {

    public static final String VALUES = "values";
    public static final String VALUE = "value";

    public CsvSel {
        groupCols = List.copyOf(groupCols);
        hide = hide == null ? null : Set.copyOf(hide);
    }

    @Override
    public Schema schema() {
        Schema in = input.schema();
        List<Field> out = new ArrayList<>();
        out.add(in.field(0));
        out.add(in.field(1));
        for (String g : groupCols) out.add(in.field(in.indexOf(g)));
        if (tagCol != null) {
            out.add(new Field(tagCol, DataType.STRING));
            out.add(new Field(VALUE, DataType.STRING));
        } else {
            out.add(new Field(VALUES, DataType.STRING));
        }
        return Schema.ordered(out);
    }

    @Override
    public List<LogicalPlan> children() {
        return List.of(input);
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder("CsvSel(");
        if (!groupCols.isEmpty()) sb.append("gc=").append(groupCols).append(", ");
        sb.append(valSize > 0 ? "vs=" + valSize : "s='" + sep + "'");
        if (tagCol != null) sb.append(", tag=").append(tagCol);
        sb.append(", ").append(Path.of(bucketFile).getFileName()).append(", ")
                .append(Path.of(tagFile).getFileName()).append(')');
        return sb.toString();
    }

    @Override
    public StepFlow flow(List<Schema> inputs) {
        Schema in = inputs.get(0);
        List<String> used = new ArrayList<>(Flows.genomicKey(in));
        used.addAll(groupCols);
        used.add(bucketCol);
        used.add(valuesCol);
        List<OutColumn> out = new ArrayList<>();
        List<String> names = Flows.names(schema());
        int fixed = 2 + groupCols.size();
        for (int i = 0; i < names.size(); i++) {
            out.add(i < fixed ? OutColumn.produced(names.get(i)) : OutColumn.unknown(names.get(i)));
        }
        return new StepFlow("csvsel", toString(),
                List.of(new InputFlow(Flows.names(in), Flows.inInputOrder(in, used), List.of())), out,
                RowEffect.AGGREGATED);
    }
}
