package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ConstantColumn;
import org.gorpipe.gornew.api.DerivedRecordBatch;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * The input laid out to a wider schema: each column taken from where it is in the input, and a
 * column the input does not have left empty, or holding a value given for it. Nothing is copied; the input's vectors are reused.
 *
 * What MERGE does to two inputs with different columns, so that both reach it in one shape.
 */
public final class AlignExec implements PhysicalPlan {

    private final PhysicalPlan input;
    private final int[] layout;
    private final Schema outSchema;
    private final String[] fill;

    /**
     * @param layout for each output column, its position in the input, or -1 for none
     */
    public AlignExec(PhysicalPlan input, int[] layout, Schema outSchema) {
        this(input, layout, outSchema, new String[layout.length]);
    }

    /**
     * @param fill for each output column the input does not have, the value it holds in every
     *             row; null for empty
     */
    public AlignExec(PhysicalPlan input, int[] layout, Schema outSchema, String[] fill) {
        this.input = input;
        this.layout = layout.clone();
        this.outSchema = outSchema;
        this.fill = fill.clone();
    }

    @Override
    public Schema schema() {
        return outSchema;
    }

    @Override
    public List<PhysicalPlan> children() {
        return List.of(input);
    }

    @Override
    public long rowsOut() {
        return input.rowsOut();
    }

    @Override
    public String toString() {
        return "AlignExec(" + outSchema.size() + " columns)";
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        CloseableBatchIterator in = input.execute(ctx);
        return new CloseableBatchIterator() {
            @Override
            public boolean hasNext() {
                return in.hasNext();
            }

            @Override
            public RecordBatch next() {
                RecordBatch b = in.next();
                int n = b.rowCount();
                List<ColumnVector> columns = new ArrayList<>(layout.length);
                for (int j = 0; j < layout.length; j++) {
                    int at = layout[j];
                    columns.add(at >= 0 ? b.column(at) : ConstantColumn.ofString(fill[j], n));
                }
                return DerivedRecordBatch.of(outSchema, columns, n, b);
            }

            @Override
            public void close() {
                in.close();
            }
        };
    }
}
