package org.gorpipe.gornew.api;

/**
 * A column whose declared type is numeric but whose values are still the text they were read as.
 *
 * Most columns of most queries are never computed on: they are read and handed back out as text.
 * Parsing them into numbers at read time and formatting them back into text at write time is work
 * for nothing, and it loses the value's own spelling — a double read as "0.3010" comes back as
 * "0.301". So the characters are kept, and a number is produced only if something asks for one.
 *
 * The cells of a column share one byte array, appended in row order, so a cell's length is the
 * distance to the next one and only one offset per cell has to be kept. Bytes rather than
 * characters, and no per-cell length, because the representation has to stay near the primitive
 * array it replaces: chars with an offset and a length each cost eighteen bytes for a five-digit
 * number against four for an int, which measured as a twenty per cent regression on a wide scan.
 *
 * The parse is not cached. A column read once — the common case, and the reason this exists — pays
 * what the eager path paid, only later and only if asked.
 */
public final class TextColumn implements ColumnVector, NumericArrays {

    private final DataType declaredType;
    private final byte[] block;
    /**
     * Cell {@code i} runs from {@code starts[i]} to {@code ends[i]}. A column that owns its block
     * lays its cells end to end, so {@code ends} is {@code starts} shifted by one; one that is a
     * view onto a batch's lines has its cells spread through them, and its own ends.
     */
    private final int[] starts;
    /** Added to {@code starts[i]}: a view whose starts are another column's ends, one tab back. */
    private final int startAdd;
    private final int[] ends;
    /** Where {@code ends[i]} is found: {@code i + 1} into {@code starts}, or {@code i} into a separate array. */
    private final int endShift;
    private final NullBitmap nulls;
    private final int size;

    public TextColumn(DataType declaredType, byte[] block, int[] starts, int size,
                      NullBitmap nulls) {
        this.declaredType = declaredType;
        this.block = block;
        this.starts = starts;
        this.startAdd = 0;
        this.ends = starts;
        this.endShift = 1;
        this.size = size;
        this.nulls = nulls;
    }

    /**
     * A column whose cells lie anywhere in {@code block} — a view onto the lines of a batch, cell
     * {@code i} running from {@code starts[i] + startAdd} to {@code ends[i]}. A column's cells start
     * one past the previous column's ends, so that column's ends serve as its starts with
     * {@code startAdd} 1, and the first column's are the rows' own starts.
     */
    public TextColumn(DataType declaredType, byte[] block, int[] starts, int startAdd, int[] ends,
                      int size, NullBitmap nulls) {
        this.declaredType = declaredType;
        this.block = block;
        this.starts = starts;
        this.startAdd = startAdd;
        this.ends = ends;
        this.endShift = 0;
        this.size = size;
        this.nulls = nulls;
    }

    /** Where cell {@code i} ends. */
    private int end(int i) {
        return ends[i + endShift];
    }

    private int start(int i) {
        return starts[i] + startAdd;
    }

    /** The bytes every value lives in, for a copy within the heap model. */
    byte[] block() {
        return block;
    }

    /** Where value {@code i} begins in {@link #block}, and ({@link #endOf}) ends. */
    int startOf(int i) {
        return starts[i] + startAdd;
    }

    int endOf(int i) {
        return end(i);
    }

    private int length(int i) {
        return end(i) - (starts[i] + startAdd);
    }

    /** The bitmap of nulls, for a kernel that can count it faster than a loop can. */
    NullBitmap nulls() {
        return nulls;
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
        return nulls.isNull(i);
    }

    /**
     * The Strings made so far, kept: a column read as text by more than one expression decodes
     * each value once, as a column of Strings would have on reading it, and one only written
     * out decodes none. Racing threads at worst decode a value twice.
     */
    private String[] decoded;

    @Override
    public String getString(int i) {
        if (nulls.isNull(i)) return null;
        String[] d = decoded;
        if (d == null) decoded = d = new String[size];
        String s = d[i];
        if (s == null) {
            s = new String(block, start(i), length(i), java.nio.charset.StandardCharsets.UTF_8);
            d[i] = s;
        }
        return s;
    }

    @Override
    public void appendTo(StringBuilder sb, int i) {
        if (nulls.isNull(i)) return;
        int from = start(i);
        int end = end(i);
        if (Utf8Bytes.isAscii(block, from, end)) {
            // Widened into a reused array and appended in one call: a character at a time costs
            // a bounds check and a capacity check per character, which on a long value is most of
            // the work.
            int len = end - from;
            char[] chars = CHARS.get();
            if (chars.length < len) {
                chars = new char[Integer.highestOneBit(Math.max(64, len)) * 2];
                CHARS.set(chars);
            }
            for (int k = 0; k < len; k++) chars[k] = (char) block[from + k];
            sb.append(chars, 0, len);
        } else {
            Utf8Bytes.append(block, from, end, sb);
        }
    }

    private static final ThreadLocal<char[]> CHARS = ThreadLocal.withInitial(() -> new char[64]);

    @Override
    public int charLength(int i) {
        if (nulls.isNull(i)) return 0;
        int from = start(i);
        int end = end(i);
        // A byte count is a character count exactly when every byte is ASCII, which a number is.
        return Utf8Bytes.isAscii(block, from, end) ? end - from
                : Utf8Bytes.charLength(block, from, end);
    }

    @Override
    public void appendRangeTo(StringBuilder sb, int i, int from, int to) {
        if (nulls.isNull(i)) return;
        int begin = start(i);
        int end = end(i);
        if (Utf8Bytes.isAscii(block, begin, end)) {
            int len = end - begin;
            int lo = Math.max(0, from);
            int hi = Math.min(len, to);
            for (int p = lo; p < hi; p++) sb.append((char) block[begin + p]);
        } else {
            Utf8Bytes.appendRange(block, begin, end, Math.max(0, from), Math.max(0, to), sb);
        }
    }

    @Override
    public int compareString(int i, ColumnVector other, int otherRow) {
        if (other instanceof TextColumn o) {
            if (nulls.isNull(i) || o.nulls.isNull(otherRow)) {
                boolean mine = nulls.isNull(i);
                boolean theirs = o.nulls.isNull(otherRow);
                return mine == theirs ? 0 : (mine ? -1 : 1);
            }
            int la = length(i);
            int lb = o.length(otherRow);
            int len = Math.min(la, lb);
            int a = start(i);
            int b = o.start(otherRow);
            for (int k = 0; k < len; k++) {
                int ca = block[a + k] & 0xff;
                int cb = o.block[b + k] & 0xff;
                if (ca != cb) return ca - cb;
            }
            return la - lb;
        }
        return ColumnVector.super.compareString(i, other, otherRow);
    }

    /**
     * Orders this row's text against {@code other}, the way {@link String#compareTo} would.
     *
     * Compares the stored bytes against the constant's characters, so a filter over a text column
     * does not build a String per row. ASCII only on the fast path; anything else falls back to
     * building the value, which is what a comparison of multi-byte text needs anyway.
     */
    public int compareToText(int i, String other) {
        int from = start(i);
        int end = end(i);
        if (!Utf8Bytes.isAscii(block, from, end)) return getString(i).compareTo(other);
        int len = end - from;
        int n = Math.min(len, other.length());
        for (int k = 0; k < n; k++) {
            int a = block[from + k] & 0xff;
            char b = other.charAt(k);
            if (a != b) return a - b;
        }
        return len - other.length();
    }

    /**
     * The hash {@link String#hashCode} would give this value, computed over the stored bytes.
     *
     * Used to look a grouping key up without building the String first. Non-ASCII falls back to
     * building it, since the characters and the bytes then differ.
     */
    public int textHashCode(int i) {
        if (nulls.isNull(i)) return 0;
        int from = start(i);
        int end = end(i);
        if (!Utf8Bytes.isAscii(block, from, end)) {
            return getString(i).hashCode();
        }
        int h = 0;
        for (int p = from; p < end; p++) {
            h = 31 * h + (block[p] & 0xff);
        }
        return h;
    }

    /** The value is still the text it was read as, which is what this column is for. */
    @Override
    public boolean holdsText() {
        return true;
    }

    /** How many bytes this value occupies, which is what a byte-oriented writer needs to know. */
    @Override
    public int byteLength(int i) {
        return nulls.isNull(i) ? 0 : length(i);
    }

    /** Copies this value's bytes out, for a writer that wants bytes rather than characters. */
    @Override
    public int copyBytes(int i, byte[] dst, int at) {
        if (nulls.isNull(i)) return 0;
        int len = length(i);
        System.arraycopy(block, start(i), dst, at, len);
        return len;
    }

    @Override
    public int getInt(int i) {
        return (int) getLong(i);
    }

    /**
     * The column parsed once into arrays, kept for every later reader. Volatile and computed
     * idempotently, so readers on several threads at most parse it twice.
     */
    private volatile long[] longs;
    private volatile double[] doubles;
    /** Set when some cell is not a number of the kind; the arrays are then never given out. */
    private volatile boolean longsBad;
    private volatile boolean doublesBad;

    @Override
    public long[] longValues() {
        long[] a = longs;
        if (a != null || longsBad) return a;
        a = new long[size];
        for (int i = 0; i < size; i++) {
            if (nulls.isNull(i)) continue;
            try {
                a[i] = parseLong(i);
            } catch (NumberFormatException notWhole) {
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
        a = new double[size];
        for (int i = 0; i < size; i++) {
            if (nulls.isNull(i)) {
                a[i] = Double.NaN;
                continue;
            }
            try {
                a[i] = parseDouble(i);
            } catch (NumberFormatException notANumber) {
                doublesBad = true;
                return null;
            }
        }
        doubles = a;
        return a;
    }

    @Override
    public long getLong(int i) {
        long[] a = longs;
        if (a != null && !nulls.isNull(i)) return a[i];
        return parseLong(i);
    }

    private long parseLong(int i) {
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
        double[] a = doubles;
        if (a != null && !nulls.isNull(i)) return a[i];
        return parseDouble(i);
    }

    private double parseDouble(int i) {
        int from = start(i);
        return AsciiDoubles.parse(block, from, from + length(i));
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

    @Override
    public boolean mayHaveNulls() {
        return nulls.anyNull();
    }
}
