package org.gorpipe.gornew.line;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.Utf8Bytes;

/**
 * One column of a {@link LineRecordBatch}: a view onto the shared block, not a store of its own.
 *
 * The batch keeps every row as the line it was read as, so a column's cells are not next to each
 * other — they are a fixed number of fields apart. What this holds is therefore the column's
 * index and the arithmetic to find its cell in a row, which costs one extra array read per access
 * against a column that owns its values.
 *
 * That is the trade the whole model makes: a little more per cell in exchange for a row that can
 * be copied, rendered or written out in one piece.
 */
public final class LineColumn implements ColumnVector {

    private final DataType declaredType;
    final byte[] block;
    /** Where each row's bytes begin; the last entry is the end of the last row. */
    final int[] rowStart;
    /** The end of each field, laid out row by row: field {@code c} of row {@code r} at r*width+c. */
    final int[] ends;
    private final NullBitmap nulls;
    final int width;
    final int col;
    private final int size;

    LineColumn(DataType declaredType, byte[] block, int[] rowStart, int[] ends, NullBitmap nulls,
               int width, int col, int size) {
        this.declaredType = declaredType;
        this.block = block;
        this.rowStart = rowStart;
        this.ends = ends;
        this.nulls = nulls;
        this.width = width;
        this.col = col;
        this.size = size;
    }

    /** Where this column's cell starts in row {@code i}: after the previous field's tab. */
    int start(int i) {
        return col == 0 ? rowStart[i] : ends[i * width + col - 1] + 1;
    }

    /** Where it ends. */
    int end(int i) {
        return ends[i * width + col];
    }

    private int length(int i) {
        return end(i) - start(i);
    }

    @Override
    public DataType type() {
        return declaredType;
    }

    @Override
    public int size() {
        return size;
    }

    @Override
    public boolean isNull(int i) {
        return nulls.isNull(i * width + col);
    }

    /** Null-ness of this column, worked out once: the bitmap is shared with every other column. */
    private volatile Boolean anyNull;

    @Override
    public boolean mayHaveNulls() {
        Boolean known = anyNull;
        if (known == null) {
            boolean found = false;
            for (int i = 0; i < size && !found; i++) found = isNull(i);
            known = found;
            anyNull = known;
        }
        return known;
    }

    @Override
    public String getString(int i) {
        if (isNull(i)) return null;
        return new String(block, start(i), length(i), java.nio.charset.StandardCharsets.UTF_8);
    }

    @Override
    public void appendTo(StringBuilder sb, int i) {
        if (isNull(i)) return;
        int from = start(i);
        int to = end(i);
        if (Utf8Bytes.isAscii(block, from, to)) {
            // Widened into a reused array and appended in one call, rather than a bounds and
            // capacity check per character.
            int len = to - from;
            char[] chars = CHARS.get();
            if (chars.length < len) {
                chars = new char[Integer.highestOneBit(Math.max(64, len)) * 2];
                CHARS.set(chars);
            }
            for (int k = 0; k < len; k++) chars[k] = (char) block[from + k];
            sb.append(chars, 0, len);
        } else {
            Utf8Bytes.append(block, from, to, sb);
        }
    }

    private static final ThreadLocal<char[]> CHARS = ThreadLocal.withInitial(() -> new char[64]);

    @Override
    public int charLength(int i) {
        if (isNull(i)) return 0;
        int from = start(i);
        int to = end(i);
        return Utf8Bytes.isAscii(block, from, to) ? to - from : Utf8Bytes.charLength(block, from, to);
    }

    @Override
    public void appendRangeTo(StringBuilder sb, int i, int from, int to) {
        if (isNull(i)) return;
        int begin = start(i);
        int fin = end(i);
        if (Utf8Bytes.isAscii(block, begin, fin)) {
            int len = fin - begin;
            int lo = Math.max(0, from);
            int hi = Math.min(len, to);
            for (int p = lo; p < hi; p++) sb.append((char) block[begin + p]);
        } else {
            Utf8Bytes.appendRange(block, begin, fin, Math.max(0, from), Math.max(0, to), sb);
        }
    }

    @Override
    public int compareString(int i, ColumnVector other, int otherRow) {
        if (other instanceof LineColumn o) {
            boolean mine = isNull(i);
            boolean theirs = o.isNull(otherRow);
            if (mine || theirs) return mine == theirs ? 0 : (mine ? -1 : 1);
            int a = start(i);
            int la = length(i);
            int b = o.start(otherRow);
            int lb = o.end(otherRow) - b;
            int len = Math.min(la, lb);
            for (int k = 0; k < len; k++) {
                int ca = block[a + k] & 0xff;
                int cb = o.block[b + k] & 0xff;
                if (ca != cb) return ca - cb;
            }
            return la - lb;
        }
        return ColumnVector.super.compareString(i, other, otherRow);
    }

    /** Orders this row's text against {@code other}, the way {@link String#compareTo} would. */
    public int compareToText(int i, String other) {
        int from = start(i);
        int to = end(i);
        if (!Utf8Bytes.isAscii(block, from, to)) return getString(i).compareTo(other);
        int len = to - from;
        int n = Math.min(len, other.length());
        for (int k = 0; k < n; k++) {
            int a = block[from + k] & 0xff;
            char b = other.charAt(k);
            if (a != b) return a - b;
        }
        return len - other.length();
    }

    /** The hash {@link String#hashCode} would give, computed over the stored bytes. */
    public int textHashCode(int i) {
        if (isNull(i)) return 0;
        int from = start(i);
        int to = end(i);
        if (!Utf8Bytes.isAscii(block, from, to)) return getString(i).hashCode();
        int h = 0;
        for (int p = from; p < to; p++) h = 31 * h + (block[p] & 0xff);
        return h;
    }

    /** Copies this value's bytes out, for a writer that wants bytes rather than characters. */
    @Override
    public int copyBytes(int i, byte[] dst, int at) {
        if (isNull(i)) return 0;
        int len = length(i);
        System.arraycopy(block, start(i), dst, at, len);
        return len;
    }

    @Override
    public boolean holdsText() {
        return true;
    }

    /** How many bytes this value occupies. */
    @Override
    public int byteLength(int i) {
        return isNull(i) ? 0 : length(i);
    }

    @Override
    public int getInt(int i) {
        return (int) getLong(i);
    }

    @Override
    public long getLong(int i) {
        int from = start(i);
        int len = length(i);
        if (len == 0) throw new NumberFormatException("Empty value for an integral column");
        boolean negative = block[from] == '-';
        int k = negative || block[from] == '+' ? 1 : 0;
        long value = 0;
        for (; k < len; k++) {
            int digit = block[from + k] - '0';
            // Not a plain integer — a decimal rendering of a whole number, say — so let the
            // slower route decide whether it is acceptable.
            if (digit < 0 || digit > 9) return parseIntegral(getString(i));
            value = value * 10 + digit;
        }
        return negative ? -value : value;
    }

    @Override
    public double getDouble(int i) {
        int from = start(i);
        return org.gorpipe.gornew.api.AsciiDoubles.parse(block, from, from + length(i));
    }

    @Override
    public boolean getBoolean(int i) {
        int from = start(i);
        if (length(i) != 4) return false;
        return (block[from] | 0x20) == 't'
                && (block[from + 1] | 0x20) == 'r'
                && (block[from + 2] | 0x20) == 'u'
                && (block[from + 3] | 0x20) == 'e';
    }

    /**
     * An integral column may be handed a decimal rendering — a value that travelled through a
     * double column arrives as "42.0" — which is accepted, while a real fraction is not.
     */
    private static long parseIntegral(String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException notAnInteger) {
            double d = Double.parseDouble(text);
            if (d != Math.rint(d) || Double.isInfinite(d)) {
                throw new NumberFormatException(
                        "Not an integer value for an integral column: " + text);
            }
            return (long) d;
        }
    }
}
