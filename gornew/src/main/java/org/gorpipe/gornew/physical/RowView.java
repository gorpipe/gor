package org.gorpipe.gornew.physical;

import org.gorpipe.gor.model.Row;
import org.gorpipe.gor.model.RowBase;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.model.gor.RowObj;

import java.io.IOException;
import java.io.OutputStream;
import java.io.Writer;

/**
 * One row of a batch, seen as an old gorpipe {@link Row}, without the batch being turned into text.
 *
 * This is how an old command runs over data that stays columnar: it is handed a view, and every
 * value it asks for is read from the batch's own columns at the moment it is asked. The view shows
 * only the columns the step reads — Chrom and Pos first, as every old row has them, then the
 * columns the step's adapter declared — followed by the row's id as the last column. A command
 * that passes rows on, as WHERE, TOP and SORT do, hands back these same objects, and the id tells
 * which row of which batch each one is.
 *
 * Text is made only if a command asks for the row as text — SORT writing rows to disk when it
 * spills, say. Then the shown columns are rendered once, the id with them, so a row read back from
 * disk can still be traced to where it came from.
 *
 * Reading is safe from several threads at once, since old SORT compares in parallel: every value
 * comes either from a typed array or from a fresh String, never from a column's shared scratch.
 * The view cannot be changed; a command that tries is not one this view is for, and fails loudly.
 */
public final class RowView extends Row {

    private final RecordBatch batch;
    /** The row within its batch. */
    public final int row;
    /** Which of the retained batches it came from. */
    public final int batchIndex;
    /** Its id, shown as the last column. */
    public final long id;
    /** The batch columns shown, in the order shown. */
    private final int[] cols;
    private volatile RowBase rendered;

    public RowView(RecordBatch batch, int batchIndex, int row, long id, int[] cols) {
        super(text(batch.column(0), row), (int) batch.column(1).getLong(row));
        this.batch = batch;
        this.batchIndex = batchIndex;
        this.row = row;
        this.id = id;
        this.cols = cols;
    }

    private static String text(ColumnVector v, int row) {
        if (v.isNull(row)) return "";
        String s = v.getString(row);
        return s == null ? "" : s;
    }

    /** A shown column's batch column, or -1 for the id; anything else is a column the step never declared. */
    private int batchColumn(int col) {
        if (col >= 0 && col < cols.length) return cols[col];
        if (col == cols.length) return -1;
        throw new IndexOutOfBoundsException("Column " + col + " is not shown to this step; "
                + "it shows " + cols.length + " columns and the row id");
    }

    // --- values ---

    @Override
    public CharSequence colAsString(int colNum) {
        int c = batchColumn(colNum);
        return c < 0 ? Long.toString(id) : text(batch.column(c), row);
    }

    @Override
    public int colAsInt(int colNum) {
        int c = batchColumn(colNum);
        if (c < 0) return (int) id;
        ColumnVector v = batch.column(c);
        if (!v.isNull(row) && !v.holdsText() && integral(v)) return v.getInt(row);
        String s = text(v, row);
        return RowObj.colInt(0, s, new int[]{s.length()});
    }

    @Override
    public long colAsLong(int colNum) {
        int c = batchColumn(colNum);
        if (c < 0) return id;
        ColumnVector v = batch.column(c);
        if (!v.isNull(row) && !v.holdsText() && integral(v)) return v.getLong(row);
        String s = text(v, row);
        return RowObj.colLong(0, s, new int[]{s.length()});
    }

    @Override
    public double colAsDouble(int colNum) {
        int c = batchColumn(colNum);
        if (c < 0) return id;
        ColumnVector v = batch.column(c);
        if (!v.isNull(row) && !v.holdsText() && numeric(v)) return v.getDouble(row);
        String s = text(v, row);
        return RowObj.colDouble(0, s, new int[]{s.length()});
    }

    private static boolean integral(ColumnVector v) {
        return v.type() == DataType.INT || v.type() == DataType.LONG;
    }

    private static boolean numeric(ColumnVector v) {
        return integral(v) || v.type() == DataType.DOUBLE;
    }

    @Override
    public String stringValue(int col) {
        return colAsString(col).toString();
    }

    @Override
    public int intValue(int col) {
        return colAsInt(col);
    }

    @Override
    public long longValue(int col) {
        return colAsLong(col);
    }

    @Override
    public double doubleValue(int col) {
        return colAsDouble(col);
    }

    @Override
    public boolean colStartsWith(int colNum, CharSequence colStr) {
        return colAsString(colNum).toString().startsWith(colStr.toString());
    }

    @Override
    public int numCols() {
        return cols.length + 1;
    }

    // --- the row as text, made only when asked for ---

    /** The shown columns and the id, as the old engine's own row type. */
    private RowBase asText() {
        RowBase r = rendered;
        if (r == null) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < cols.length; i++) {
                if (i > 0) sb.append('\t');
                sb.append(text(batch.column(cols[i]), row));
            }
            sb.append('\t').append(id);
            r = new RowBase(sb.toString());
            rendered = r;
        }
        return r;
    }

    @Override public CharSequence getAllCols() { return asText().getAllCols(); }
    @Override public String toString() { return asText().toString(); }
    @Override public String toColString() { return asText().toColString(); }
    @Override public String otherCols() { return asText().otherCols(); }
    @Override public CharSequence colsSlice(int startCol, int stopCol) { return asText().colsSlice(startCol, stopCol); }
    @Override public int length() { return asText().length(); }
    @Override public String selectedColumns(int[] columnIndices) { return asText().selectedColumns(columnIndices); }
    @Override public int otherColsLength() { return asText().otherColsLength(); }
    @Override public int sa(int i) { return asText().sa(i); }
    @Override public int[] getSplitArray() { return asText().getSplitArray(); }
    @Override public char peekAtColumn(int n) { return asText().peekAtColumn(n); }
    @Override public Row slicedRow(int startCol, int stopCol) { return asText().slicedRow(startCol, stopCol); }
    @Override public Row rowWithSelectedColumns(int[] columnIndices) { return asText().rowWithSelectedColumns(columnIndices); }
    @Override public void writeRow(Writer outputStream) throws IOException { asText().writeRow(outputStream); }
    @Override public void writeRowToStream(OutputStream outputStream) throws IOException { asText().writeRowToStream(outputStream); }
    @Override public void writeNorRowToStream(OutputStream outputStream) throws IOException { asText().writeNorRowToStream(outputStream); }

    @Override
    public int hashCode() {
        return asText().hashCode();
    }

    @Override
    public boolean equals(Object that) {
        return that instanceof Row r && compareTo(r) == 0;
    }

    // --- a view cannot be changed ---

    private static UnsupportedOperationException readOnly() {
        return new UnsupportedOperationException(
                "A row view over a batch cannot be changed; this command needs the text bridge");
    }

    @Override public void addSingleColumnToRow(String rowString) { throw readOnly(); }
    @Override public void resize(int newsize) { throw readOnly(); }
    @Override public void setColumn(int i, String val) { throw readOnly(); }
    @Override public void addColumns(int num) { throw readOnly(); }
    @Override public void removeColumn(int n) { throw readOnly(); }
}
