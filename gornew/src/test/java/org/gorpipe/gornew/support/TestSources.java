package org.gorpipe.gornew.support;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.DoubleColumn;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.sources.MemoryDataSource;

import java.util.ArrayList;
import java.util.List;

public final class TestSources {

    private TestSources() {}

    public static MemoryDataSource sampleGor() {
        Schema schema = Schema.ordered(List.of(
                new Field("Chrom", DataType.STRING),
                new Field("Pos", DataType.INT),
                new Field("Ref", DataType.STRING),
                new Field("Alt", DataType.STRING)));
        String[] chrom = {"chr1", "chr1", "chr1", "chr2", "chr2"};
        int[] pos = {100, 200, 300, 50, 150};
        String[] ref = {"A", "C", "G", "T", "A"};
        String[] alt = {"G", "T", "A", "C", "G"};
        RecordBatch batch = new RecordBatch(
                schema,
                List.of(
                        (ColumnVector) new StringColumn(chrom),
                        new IntColumn(pos),
                        new StringColumn(ref),
                        new StringColumn(alt)),
                chrom.length);
        return new MemoryDataSource(schema, List.of(batch));
    }

    public static MemoryDataSource ofInts(String colName, int[] values) {
        Schema schema = Schema.of(List.of(new Field(colName, DataType.INT)));
        RecordBatch batch = new RecordBatch(schema, List.of((ColumnVector) new IntColumn(values)), values.length);
        return new MemoryDataSource(schema, List.of(batch));
    }

    public static MemoryDataSource manyBatches(Schema schema, List<RecordBatch> batches) {
        List<RecordBatch> copy = new ArrayList<>(batches);
        return new MemoryDataSource(schema, copy);
    }

    @SuppressWarnings("unused")
    private static BooleanColumn unused() {
        return new BooleanColumn(new boolean[0]);
    }

    @SuppressWarnings("unused")
    private static DoubleColumn unusedD() {
        return new DoubleColumn(new double[0]);
    }
}
