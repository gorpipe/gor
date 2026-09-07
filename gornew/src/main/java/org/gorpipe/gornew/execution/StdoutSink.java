package org.gorpipe.gornew.execution;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;

import java.io.PrintStream;
import java.util.List;

public final class StdoutSink {
    private final PrintStream out;
    private char[] chars = new char[8192];

    public StdoutSink(PrintStream out) {
        this.out = out;
    }

    public StdoutSink() {
        this(System.out);
    }

    public void drain(Schema schema, CloseableBatchIterator it) {
        drainCounting(schema, it);
    }

    /** Same as {@link #drain}, reporting how many rows were written. */
    public long drainCounting(Schema schema, CloseableBatchIterator it) {
        writeHeader(schema);
        long rows = 0;
        try (it) {
            while (it.hasNext()) {
                try (RecordBatch b = it.next()) {
                    writeBatch(b);
                    rows += b.rowCount();
                }
            }
        }
        return rows;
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
        // One reused row builder, and values appended in place: a column that stores bytes or
        // numbers never builds a String just to have it copied in here.
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < n; r++) {
            sb.setLength(0);
            for (int c = 0; c < cols; c++) {
                if (c > 0) sb.append('\t');
                ColumnVector v = batch.column(c);
                if (!v.isNull(r)) v.appendTo(sb, r);
            }
            sb.append('\n');
            writeChars(sb);
        }
    }

    /** Writes the builder's characters without turning it into a String first. */
    private void writeChars(StringBuilder sb) {
        int len = sb.length();
        if (chars.length < len) chars = new char[Integer.highestOneBit(len) << 1];
        sb.getChars(0, len, chars, 0);
        out.print(java.nio.CharBuffer.wrap(chars, 0, len));
    }
}
