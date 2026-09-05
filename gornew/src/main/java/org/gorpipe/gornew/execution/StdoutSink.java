package org.gorpipe.gornew.execution;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;

import java.io.PrintStream;
import java.util.List;

public final class StdoutSink {
    private final PrintStream out;

    public StdoutSink(PrintStream out) {
        this.out = out;
    }

    public StdoutSink() {
        this(System.out);
    }

    public void drain(Schema schema, CloseableBatchIterator it) {
        writeHeader(schema);
        try (it) {
            while (it.hasNext()) {
                writeBatch(it.next());
            }
        }
    }

    private void writeHeader(Schema schema) {
        List<org.gorpipe.gornew.api.Field> fs = schema.fields();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fs.size(); i++) {
            if (i > 0) sb.append('\t');
            sb.append(fs.get(i).name());
        }
        out.println(sb);
    }

    private void writeBatch(RecordBatch batch) {
        int cols = batch.schema().size();
        int n = batch.rowCount();
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < n; r++) {
            sb.setLength(0);
            for (int c = 0; c < cols; c++) {
                if (c > 0) sb.append('\t');
                ColumnVector v = batch.column(c);
                if (!v.isNull(r)) sb.append(v.getString(r));
            }
            out.println(sb);
        }
    }
}
