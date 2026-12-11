package org.gorpipe.gornew.sources;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataSource;
import org.gorpipe.gornew.api.Partition;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;

public final class MemoryDataSource implements DataSource {

    private final Schema schema;
    private final List<RecordBatch> batches;

    public MemoryDataSource(Schema schema, List<RecordBatch> batches) {
        this.schema = schema;
        this.batches = List.copyOf(batches);
    }

    @Override
    public Schema schema() {
        return schema;
    }

    /** Built from typed columns, so its types are what they say. */
    @Override
    public boolean declaresTypes() {
        return true;
    }

    @Override
    public List<Partition> partitions() {
        return List.of(new Partition() {
            @Override
            public Schema schema() {
                return schema;
            }

            @Override
            public CloseableBatchIterator scan(List<String> projection) {
                return scan(projection, RowModels.defaultModel());
            }

            @Override
            public CloseableBatchIterator scan(List<String> projection, RowModel model) {
                int[] indexes;
                Schema outSchema;
                if (projection.isEmpty()) {
                    indexes = null;
                    outSchema = schema;
                } else {
                    indexes = new int[projection.size()];
                    for (int i = 0; i < indexes.length; i++) {
                        indexes[i] = schema.indexOf(projection.get(i));
                    }
                    outSchema = schema.project(indexes);
                }
                int[] idxFinal = indexes;
                Schema outFinal = outSchema;
                return new CloseableBatchIterator() {
                    int i = 0;

                    @Override
                    public boolean hasNext() {
                        return i < batches.size();
                    }

                    @Override
                    public RecordBatch next() {
                        RecordBatch b = batches.get(i++);
                        if (idxFinal == null) return b;
                        List<ColumnVector> cols = new ArrayList<>(idxFinal.length);
                        for (int c : idxFinal) cols.add(b.column(c));
                        return model.wrap(outFinal, cols, b.rowCount());
                    }

                    @Override
                    public void close() {}
                };
            }
        });
    }
}
