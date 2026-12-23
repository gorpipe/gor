package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;

import java.util.ArrayList;
import java.util.List;

/**
 * The rows of another batch that survived a predicate, as a view rather than a copy.
 *
 * Filtering used to gather the surviving values into a fresh batch, which for a wide input means
 * copying every column of every surviving row — forty columns of fifty thousand rows on the
 * benchmark's wide shape, where the only thing that changed is which rows are wanted. A columnar
 * engine does not have to: the batch keeps the parent's columns and an array of the row indexes
 * that passed, and every accessor reads through it.
 *
 * The view owns the parent, so closing it closes the parent — the values are still the parent's.
 * Nothing here is model-specific: an Arrow column read through a selection is still read from its
 * buffer.
 */
public final class SelectionVectorBatch implements RecordBatch {

    private final RecordBatch parent;
    private final int[] selection;
    private final Schema schema;
    private final List<ColumnVector> columns;
    private final int rowCount;
    private boolean closed;

    private SelectionVectorBatch(RecordBatch parent, int[] selection, int rowCount) {
        this.parent = parent;
        this.selection = selection;
        this.schema = parent.schema();
        this.rowCount = rowCount;
        List<ColumnVector> views = new ArrayList<>(schema.size());
        for (ColumnVector column : parent.columns()) {
            views.add(new Selected(column, selection, rowCount));
        }
        this.columns = List.copyOf(views);
    }

    /**
     * A view of {@code parent} holding the first {@code rowCount} entries of {@code selection}.
     *
     * The selection array is kept, not copied, so the caller must not reuse it.
     */
    public static RecordBatch of(RecordBatch parent, int[] selection, int rowCount) {
        return new SelectionVectorBatch(parent, selection, rowCount);
    }

    @Override
    public Schema schema() {
        return schema;
    }

    /** The batch the rows are selected from. */
    public RecordBatch parent() {
        return parent;
    }

    /** Which row of {@link #parent} row {@code i} of this batch is. */
    public int parentRow(int i) {
        return selection[i];
    }

    @Override
    public List<ColumnVector> columns() {
        return columns;
    }

    @Override
    public int rowCount() {
        return rowCount;
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        parent.close();
    }

    /** One column seen through the selection. */
    private static final class Selected implements ColumnVector, org.gorpipe.gornew.api.NumericArrays {

        private final ColumnVector delegate;
        private final int[] selection;
        private final int size;

        Selected(ColumnVector delegate, int[] selection, int size) {
            this.delegate = delegate;
            this.selection = selection;
            this.size = size;
        }

        /** The parent's array, gathered to the selected rows. */
        @Override
        public long[] longValues() {
            if (!(delegate instanceof org.gorpipe.gornew.api.NumericArrays na)) return null;
            long[] all = na.longValues();
            if (all == null) return null;
            long[] out = new long[size];
            for (int i = 0; i < size; i++) out[i] = all[selection[i]];
            return out;
        }

        @Override
        public double[] doubleValues() {
            if (!(delegate instanceof org.gorpipe.gornew.api.NumericArrays na)) return null;
            double[] all = na.doubleValues();
            if (all == null) return null;
            double[] out = new double[size];
            for (int i = 0; i < size; i++) out[i] = all[selection[i]];
            return out;
        }

        /** The parent's answer: a selection of it can only have fewer nulls. */
        @Override
        public boolean mayHaveNulls() {
            return delegate.mayHaveNulls();
        }

        // Still the text it was read as, if the parent is: without these a filtered column looked
        // like a typed one, and copying or buffering it parsed the value and lost its spelling.

        @Override
        public boolean holdsText() {
            return delegate.holdsText();
        }

        @Override
        public int byteLength(int i) {
            return delegate.byteLength(selection[i]);
        }

        @Override
        public int copyBytes(int i, byte[] dst, int at) {
            return delegate.copyBytes(selection[i], dst, at);
        }

        @Override
        public DataType type() {
            return delegate.type();
        }

        @Override
        public int size() {
            return size;
        }

        @Override
        public boolean isNull(int i) {
            return delegate.isNull(selection[i]);
        }

        @Override
        public String getString(int i) {
            return delegate.getString(selection[i]);
        }

        @Override
        public void appendTo(StringBuilder sb, int i) {
            delegate.appendTo(sb, selection[i]);
        }

        @Override
        public void appendRangeTo(StringBuilder sb, int i, int from, int to) {
            delegate.appendRangeTo(sb, selection[i], from, to);
        }

        @Override
        public int charLength(int i) {
            return delegate.charLength(selection[i]);
        }

        @Override
        public int compareString(int i, ColumnVector other, int otherRow) {
            // Unwrap the other side too, so two selected Arrow columns still compare buffer to
            // buffer instead of falling back to building Strings.
            if (other instanceof Selected o) {
                return delegate.compareString(selection[i], o.delegate, o.selection[otherRow]);
            }
            return delegate.compareString(selection[i], other, otherRow);
        }

        @Override
        public int getInt(int i) {
            return delegate.getInt(selection[i]);
        }

        @Override
        public long getLong(int i) {
            return delegate.getLong(selection[i]);
        }

        @Override
        public double getDouble(int i) {
            return delegate.getDouble(selection[i]);
        }

        @Override
        public boolean getBoolean(int i) {
            return delegate.getBoolean(selection[i]);
        }
    }
}
