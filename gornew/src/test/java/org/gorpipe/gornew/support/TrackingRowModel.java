package org.gorpipe.gornew.support;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.RowModels;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Wraps a row model and records every batch it hands out and every one that comes back closed.
 *
 * Under the heap model {@code close()} does nothing, so a missed release is invisible — right up
 * until Arrow, where it is a leak. This makes the ownership contract testable now: run a query,
 * then assert nothing is still open.
 */
public final class TrackingRowModel implements RowModel {

    private final RowModel delegate;
    private final Map<Long, String> open = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();
    private final AtomicLong opened = new AtomicLong();
    private final AtomicLong closed = new AtomicLong();

    public TrackingRowModel() {
        this(RowModels.defaultModel());
    }

    public TrackingRowModel(RowModel delegate) {
        this.delegate = delegate;
    }

    @Override
    public String name() {
        return "tracking(" + delegate.name() + ")";
    }

    @Override
    public RecordBatch wrap(Schema schema, List<ColumnVector> columns, int rowCount) {
        return track(delegate.wrap(schema, columns, rowCount));
    }

    @Override
    public RecordBatch derive(Schema schema, List<ColumnVector> columns, int rowCount, RecordBatch parent) {
        return track(delegate.derive(schema, columns, rowCount, parent));
    }

    @Override
    public BatchBuilder newBuilder(Schema schema, int capacity) {
        BatchBuilder inner = delegate.newBuilder(schema, capacity);
        return new BatchBuilder() {
            @Override public void setString(int col, int row, String v) { inner.setString(col, row, v); }
            @Override public void setInt(int col, int row, int v) { inner.setInt(col, row, v); }
            @Override public void setLong(int col, int row, long v) { inner.setLong(col, row, v); }
            @Override public void setDouble(int col, int row, double v) { inner.setDouble(col, row, v); }
            @Override public void setBoolean(int col, int row, boolean v) { inner.setBoolean(col, row, v); }
            @Override public void setNull(int col, int row) { inner.setNull(col, row); }
            @Override public void setFromText(int col, int row, String t) { inner.setFromText(col, row, t); }
            @Override public RecordBatch build(int rowCount) { return track(inner.build(rowCount)); }
            @Override public void close() { inner.close(); }
        };
    }

    public long openCount() {
        return open.size();
    }

    public long openedTotal() {
        return opened.get();
    }

    public long closedTotal() {
        return closed.get();
    }

    /** Where each still-open batch was created, for a failure message worth reading. */
    public List<String> openSites() {
        return Collections.unmodifiableList(new ArrayList<>(open.values()));
    }

    private RecordBatch track(RecordBatch inner) {
        long id = ids.incrementAndGet();
        opened.incrementAndGet();
        open.put(id, callSite());
        return new RecordBatch() {
            private boolean done;

            @Override public Schema schema() { return inner.schema(); }
            @Override public List<ColumnVector> columns() { return inner.columns(); }
            @Override public int rowCount() { return inner.rowCount(); }
            @Override public ColumnVector column(int i) { return inner.column(i); }
            @Override public ColumnVector column(String name) { return inner.column(name); }

            @Override
            public void close() {
                if (!done) {
                    done = true;
                    open.remove(id);
                    closed.incrementAndGet();
                }
                inner.close();
            }
        };
    }

    /** First engine frame above this model — where the batch was really created. */
    private static String callSite() {
        for (StackTraceElement e : Thread.currentThread().getStackTrace()) {
            String cn = e.getClassName();
            if (cn.startsWith("org.gorpipe.gornew.")
                    && !cn.contains("TrackingRowModel")
                    && !cn.startsWith("org.gorpipe.gornew.api.")) {
                return e.toString();
            }
        }
        return "unknown";
    }
}
