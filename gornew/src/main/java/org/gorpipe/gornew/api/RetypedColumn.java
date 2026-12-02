package org.gorpipe.gornew.api;

import org.gorpipe.model.gor.RowObj;

/**
 * A text column read as the numbers it holds, its text kept.
 *
 * A file that declares no types reads every column but Pos as text, numbers or not. Once its types
 * have been worked out, a column of numbers is wrapped in this: it answers to its new type when
 * read as a number, parsing its text the way the old engine parses it, while everything that
 * wants the text — output above all — still gets the text as written.
 */
public final class RetypedColumn implements ColumnVector, NumericArrays {

    private final ColumnVector text;
    private final DataType type;

    public RetypedColumn(ColumnVector text, DataType type) {
        this.text = text;
        this.type = type;
    }

    @Override
    public DataType type() {
        return type;
    }

    /** The text column underneath. */
    public ColumnVector text() {
        return text;
    }

    @Override
    public int size() {
        return text.size();
    }

    @Override
    public boolean isNull(int i) {
        return text.isNull(i);
    }

    @Override
    public boolean mayHaveNulls() {
        return text.mayHaveNulls();
    }

    private String raw(int i) {
        String s = text.getString(i);
        return s == null ? "" : s;
    }

    @Override
    public String getString(int i) {
        return text.isNull(i) ? null : text.getString(i);
    }

    @Override
    public void appendTo(StringBuilder sb, int i) {
        text.appendTo(sb, i);
    }

    @Override
    public int compareString(int i, ColumnVector other, int otherRow) {
        return text.compareString(i, other instanceof RetypedColumn r ? r.text : other, otherRow);
    }

    @Override
    public int charLength(int i) {
        return text.charLength(i);
    }

    @Override
    public void appendRangeTo(StringBuilder sb, int i, int from, int to) {
        text.appendRangeTo(sb, i, from, to);
    }

    @Override
    public int getInt(int i) {
        String s = raw(i);
        return RowObj.colInt(0, s, new int[]{s.length()});
    }

    @Override
    public long getLong(int i) {
        String s = raw(i);
        return RowObj.colLong(0, s, new int[]{s.length()});
    }

    @Override
    public double getDouble(int i) {
        String s = raw(i);
        return RowObj.colDouble(0, s, new int[]{s.length()});
    }

    @Override
    public boolean getBoolean(int i) {
        return Boolean.parseBoolean(raw(i));
    }

    /** Still the text it was read as, whatever it answers to as a number. */
    @Override
    public boolean holdsText() {
        return true;
    }

    /** The cell's UTF-8 length, counted from its characters rather than by encoding it. */
    @Override
    public int byteLength(int i) {
        if (text.holdsText()) return text.byteLength(i);
        if (text.isNull(i)) return 0;
        String s = raw(i);
        int n = 0;
        for (int k = 0; k < s.length(); k++) {
            char ch = s.charAt(k);
            if (ch < 0x80) n += 1;
            else if (ch < 0x800) n += 2;
            else if (Character.isHighSurrogate(ch) && k + 1 < s.length()
                    && Character.isLowSurrogate(s.charAt(k + 1))) { n += 4; k++; }
            else if (Character.isSurrogate(ch)) n += 1;   // '?', as Utf8Bytes.encode writes it
            else n += 3;
        }
        return n;
    }

    /** Encoded straight into the caller's buffer: a copy of a text column must not allocate per cell. */
    @Override
    public int copyBytes(int i, byte[] dst, int at) {
        if (text.holdsText()) return text.copyBytes(i, dst, at);
        if (text.isNull(i)) return 0;
        String s = raw(i);
        return Utf8Bytes.encode(s, 0, s.length(), dst, at);
    }

    private volatile long[] longs;
    private volatile double[] doubles;
    private volatile boolean longsBad;
    private volatile boolean doublesBad;

    /** Parsed once, the old engine's way, and kept. */
    @Override
    public long[] longValues() {
        long[] a = longs;
        if (a != null || longsBad) return a;
        int n = size();
        a = new long[n];
        for (int i = 0; i < n; i++) {
            if (text.isNull(i)) continue;
            try {
                a[i] = getLong(i);
            } catch (RuntimeException notWhole) {
                longsBad = true;
                return null;
            }
        }
        longs = a;
        return a;
    }

    @Override
    public double[] doubleValues() {
        double[] a = doubles;
        if (a != null || doublesBad) return a;
        int n = size();
        a = new double[n];
        for (int i = 0; i < n; i++) {
            if (text.isNull(i)) {
                a[i] = Double.NaN;
                continue;
            }
            try {
                a[i] = getDouble(i);
            } catch (RuntimeException notANumber) {
                doublesBad = true;
                return null;
            }
        }
        doubles = a;
        return a;
    }
}
