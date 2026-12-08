package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.util.ArrowBufPointer;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VarCharVector;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Utf8Bytes;

import java.nio.charset.StandardCharsets;

/**
 * {@link ColumnVector} views over Arrow vectors.
 *
 * These read the Arrow buffers in place; none of them owns its vector, so none of them closes it —
 * the batch holding the vector does that. A view is only valid while its batch is open.
 */
public final class ArrowColumns {

    /** Where a text cell's bytes are put to be parsed as a number, without a String per cell. */
    private static final ThreadLocal<byte[]> NUMBER_SCRATCH = ThreadLocal.withInitial(() -> new byte[64]);

    /** Whether text standing in for a number is parsed once a column ({@link TextTyped}). */
    static final boolean PARSE_ONCE = !"text".equals(System.getProperty("gornew.arrow.parse", "once"));

    /** A text column's values as numbers, with the cells that did not parse marked. */
    private record Parsed(long[] longs, double[] doubles, long[] bad) {
        boolean isBad(int i) {
            return bad != null && (bad[i >>> 6] & (1L << i)) != 0;
        }
    }

    private ArrowColumns() {}

    /**
     * A column whose declared type is numeric but whose values are still the text they were read
     * as, parsed only if something asks for a typed value.
     *
     * Most columns of most queries are never computed on: they are read and handed back out as
     * text. Parsing them at read time and formatting them again at write time is work for nothing
     * — and it also loses the value's own spelling, since a double read as "0.3010" renders back
     * as "0.301".
     */
    /**
     * The Arrow vector behind a column view, or null when the column is not one of ours.
     *
     * Lets a kernel read the vector directly, which is the point of having kernels: the per-cell
     * interface call is what it is trying to avoid.
     */
    static FieldVector vectorOf(ColumnVector column) {
        if (column instanceof Lines l) column = l.arrow();
        if (column instanceof Str c) return c.vector();
        if (column instanceof TextTyped c) return c.vector();
        if (column instanceof Int c) return c.vector();
        if (column instanceof Long c) return c.vector();
        if (column instanceof Dbl c) return c.vector();
        if (column instanceof Bool c) return c.vector();
        return null;
    }

    /**
     * {@link #vectorOf} for a kernel that only has a loop for typed vectors and leaves text to the
     * generic one: null for a column kept as lines, which is text, rather than laying it out only
     * for the kernel to decline it.
     */
    static FieldVector typedVectorOf(ColumnVector column) {
        return column instanceof Lines ? null : vectorOf(column);
    }

    /** The buffer views of an Arrow column, or null for a column that is not one. */
    static Raw rawOf(ColumnVector column) {
        if (column instanceof Lines l) column = l.arrow();
        if (column instanceof Str c) return c.raw();
        if (column instanceof TextTyped c) return c.text.raw();
        if (column instanceof Int c) return c.raw();
        if (column instanceof Long c) return c.raw();
        if (column instanceof Dbl c) return c.raw();
        return null;
    }

    public static ColumnVector text(DataType declaredType, VarCharVector vector) {
        return new TextTyped(declaredType, vector);
    }

    public static ColumnVector of(DataType type, FieldVector vector) {
        return switch (type) {
            case STRING -> new Str((VarCharVector) vector);
            case INT -> new Int((IntVector) vector);
            case LONG -> new Long((BigIntVector) vector);
            case DOUBLE -> new Dbl((Float8Vector) vector);
            case BOOLEAN -> new Bool((BitVector) vector);
        };
    }

    /**
     * A column of a batch kept as the lines it was read as (see {@link LineLayout}).
     *
     * Read a cell at a time, it reads the cell where it lies, as the heap model's columns do. Only
     * something that wants it as an Arrow vector — a kernel, through {@link #vectorOf} or
     * {@link #rawOf} — has it laid out, and from then on gets the vector.
     */
    static final class Lines implements ColumnVector, org.gorpipe.gornew.api.NumericArrays {
        private final org.gorpipe.gornew.api.TextColumn cells;
        private final LineLayout layout;
        private final int col;
        private volatile ColumnVector arrow;

        Lines(org.gorpipe.gornew.api.TextColumn cells, LineLayout layout, int col) {
            this.cells = cells;
            this.layout = layout;
            this.col = col;
        }

        /** The column as an Arrow column, laid out on first use. */
        ColumnVector arrow() {
            ColumnVector a = arrow;
            if (a == null) arrow = a = layout.arrow(col);
            return a;
        }

        @Override public DataType type() { return cells.type(); }
        @Override public int size() { return cells.size(); }
        @Override public boolean isNull(int i) { return cells.isNull(i); }
        @Override public String getString(int i) { return cells.getString(i); }
        @Override public void appendTo(StringBuilder sb, int i) { cells.appendTo(sb, i); }
        @Override public int charLength(int i) { return cells.charLength(i); }
        @Override public void appendRangeTo(StringBuilder sb, int i, int from, int to) { cells.appendRangeTo(sb, i, from, to); }
        @Override public boolean mayHaveNulls() { return cells.mayHaveNulls(); }
        @Override public boolean holdsText() { return true; }
        @Override public int byteLength(int i) { return cells.byteLength(i); }
        @Override public int copyBytes(int i, byte[] dst, int at) { return cells.copyBytes(i, dst, at); }
        @Override public int getInt(int i) { return cells.getInt(i); }
        @Override public long getLong(int i) { return cells.getLong(i); }
        @Override public double getDouble(int i) { return cells.getDouble(i); }
        @Override public boolean getBoolean(int i) { return cells.getBoolean(i); }
        @Override public long[] longValues() { return cells.longValues(); }
        @Override public double[] doubleValues() { return cells.doubleValues(); }

        @Override
        public int compareString(int i, ColumnVector other, int otherRow) {
            // Two columns kept as lines compare their bytes where they lie.
            return cells.compareString(i, other instanceof Lines l ? l.cells : other, otherRow);
        }
    }

    /** Whether a column is Arrow text, which {@link ColumnVector#compareString} orders where it lies. */
    public static boolean comparesInPlace(ColumnVector v) {
        return v instanceof Str || v instanceof TextTyped || v instanceof Lines;
    }

    /**
     * Writes the first {@code n} values of a column held as Arrow text, each at
     * {@code dst[pos[r]]}, moving {@code pos[r]} past it; a null writes nothing. False, having
     * written nothing, for a column that is not held as Arrow text.
     *
     * The values lie end to end in one buffer, so they are copied out of it in one go and then
     * placed from the heap — a single off-heap copy for the column rather than one per value,
     * which for a short cell was most of what writing it cost.
     */
    public static boolean writeTextCells(ColumnVector column, int n, byte[] dst, int[] pos,
                                         byte[][] scratch) {
        Str s = column instanceof Str str ? str
                : column instanceof TextTyped t ? t.text : null;
        if (s == null) return false;
        if (n == 0) return true;
        Raw r = s.raw();
        int base = r.start(0);
        int len = r.end(n - 1) - base;
        byte[] buf = scratch[0];
        if (buf.length < len) buf = scratch[0] = new byte[Integer.highestOneBit(len) * 2];
        r.copy(base, buf, 0, len);
        boolean nulls = s.mayHaveNulls();
        int start = 0;
        for (int i = 0; i < n; i++) {
            int end = r.end(i) - base;
            if (!nulls || !r.isNull(i)) {
                int cell = end - start;
                System.arraycopy(buf, start, dst, pos[i], cell);
                pos[i] += cell;
            }
            start = end;
        }
        return true;
    }

    /**
     * Adds to {@code len[r]} the bytes each of the first {@code n} values of a column held as
     * Arrow text takes, read from its offsets alone; false, having added nothing, for a column
     * that is not. A null may count bytes it will not write — this is for sizing, where too much
     * is harmless.
     */
    public static boolean addTextLengths(ColumnVector column, int n, int[] len) {
        Str s = column instanceof Str str ? str
                : column instanceof TextTyped t ? t.text : null;
        if (s == null) return false;
        if (n == 0) return true;
        Raw r = s.raw();
        int start = r.start(0);
        for (int i = 0; i < n; i++) {
            int end = r.end(i);
            len[i] += end - start;
            start = end;
        }
        return true;
    }

    private static final class Str implements ColumnVector {
        private final VarCharVector v;

        @Override public boolean mayHaveNulls() { return v.getNullCount() > 0; }
        // Reused by compareString; a batch is consumed by one thread at a time.
        private final ArrowBufPointer mine = new ArrowBufPointer();
        private final ArrowBufPointer theirs = new ArrowBufPointer();
        /**
         * Landing space for one value's bytes, reused like the pointers above.
         *
         * Reading the buffer a byte at a time costs a bounds-checked off-heap access per
         * character, and rendering a value looked at each of them twice — once to decide whether
         * the value was ASCII and once to write it. Copied to the heap in one call, both passes
         * run over an ordinary array.
         */
        private byte[] scratch = new byte[64];

        Str(VarCharVector v) { this.v = v; }

        /** Views onto the vector's buffers, made on first read; see {@link Raw}. */
        private Raw raw;

        Raw raw() {
            Raw r = raw;
            if (r == null) raw = r = new Raw(v);
            return r;
        }

        FieldVector vector() { return v; }

        @Override public DataType type() { return DataType.STRING; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return raw().isNull(i); }

        @Override
        public String getString(int i) {
            byte[] bytes = v.get(i);
            return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        }

        /** The value is held as its UTF-8 bytes, which can be copied out as they are. */
        @Override public boolean holdsText() { return true; }

        @Override
        public int byteLength(int i) {
            Raw r = raw();
            return r.isNull(i) ? 0 : r.end(i) - r.start(i);
        }

        @Override
        public int copyBytes(int i, byte[] dst, int at) {
            Raw r = raw();
            if (r.isNull(i)) return 0;
            int start = r.start(i);
            int len = r.end(i) - start;
            r.copy(start, dst, at, len);
            return len;
        }

        /**
         * Copies one value's bytes into {@link #scratch}, returning how many there are.
         *
         * VarCharVector.get(i) would do the same thing but hand back a fresh byte[] for every
         * value, which only trades a String allocation for an array one.
         */
        private int load(int i) {
            Raw r = raw();
            int start = r.start(i);
            int len = r.end(i) - start;
            if (scratch.length < len) {
                scratch = new byte[Integer.highestOneBit(Math.max(64, len)) * 2];
            }
            r.copy(start, scratch, 0, len);
            return len;
        }

        @Override
        public void appendTo(StringBuilder sb, int i) {
            if (raw().isNull(i)) return;
            int len = load(i);
            // Check the whole field before writing any of it: appending as ASCII and only then
            // discovering a multi-byte character would leave the ASCII prefix behind twice.
            if (!Utf8Bytes.isAscii(scratch, 0, len)) {
                Utf8Bytes.append(scratch, 0, len, sb);
                return;
            }
            for (int p = 0; p < len; p++) {
                sb.append((char) scratch[p]);
            }
        }

        @Override
        public int compareString(int i, ColumnVector other, int otherRow) {
            Str o = other instanceof Str str ? str : other instanceof TextTyped typed ? typed.text : null;
            if (o != null) {
                // Both sides are Arrow buffers: order them byte for byte where they lie.
                Raw a = raw();
                Raw b = o.raw();
                boolean an = a.isNull(i);
                boolean bn = b.isNull(otherRow);
                if (an || bn) return an == bn ? 0 : (an ? -1 : 1);
                return a.compare(a.start(i), a.end(i), b, b.start(otherRow), b.end(otherRow));
            }
            return ColumnVector.super.compareString(i, other, otherRow);
        }

        /**
         * The character count, read from the offsets when the value is ASCII.
         *
         * A UTF-8 byte count is a character count exactly when every byte is ASCII, which genomic
         * text is; anything else has to be decoded to be counted, and only then is a String built.
         */
        @Override
        public int charLength(int i) {
            if (raw().isNull(i)) return 0;
            int len = load(i);
            if (!Utf8Bytes.isAscii(scratch, 0, len)) return Utf8Bytes.charLength(scratch, 0, len);
            return len;
        }

        /** Appends a character range straight from the buffer, ASCII permitting. */
        @Override
        public void appendRangeTo(StringBuilder sb, int i, int from, int to) {
            if (raw().isNull(i)) return;
            int len = load(i);
            if (!Utf8Bytes.isAscii(scratch, 0, len)) {
                Utf8Bytes.appendRange(scratch, 0, len, Math.max(0, from), Math.max(0, to), sb);
                return;
            }
            int lo = Math.max(0, from);
            int hi = Math.min(len, to);
            for (int p = lo; p < hi; p++) {
                sb.append((char) scratch[p]);
            }
        }

        @Override public int getInt(int i) { return Integer.parseInt(getString(i)); }
        @Override public long getLong(int i) { return java.lang.Long.parseLong(getString(i)); }
        @Override public double getDouble(int i) { return java.lang.Double.parseDouble(getString(i)); }
        @Override public boolean getBoolean(int i) { return java.lang.Boolean.parseBoolean(getString(i)); }
    }

    /**
     * Text standing in for a typed column: string access reads the bytes, typed access parses
     * them.
     *
     * The first number read parses the whole column, once, and later reads come from the values
     * kept: a column no step reads as a number is never parsed, and one that a step reads again
     * and again — a sort comparing positions, a merge breaking ties — is parsed only the once.
     * The text stays, so writing the column out gives the spelling the file had. A cell that does
     * not parse is an error only when it is itself read, as it was when each read parsed its
     * cell; {@code -Dgornew.arrow.parse=text} goes back to that, for comparison.
     */
    private static final class TextTyped implements ColumnVector {

        private final DataType declaredType;
        private final Str text;
        private final VarCharVector v;

        @Override public boolean mayHaveNulls() { return v.getNullCount() > 0; }
        /** Reused when a parse needs characters rather than bytes. */
        private char[] scratch = new char[32];

        /*
         * The column's values, parsed on the first read of each kind. Volatile because a batch
         * may be read on another thread than the one that first parsed it; the arrays are filled
         * before they are published.
         */
        private volatile Parsed longs;
        private volatile Parsed doubles;

        TextTyped(DataType declaredType, VarCharVector v) {
            this.declaredType = declaredType;
            this.text = new Str(v);
            this.v = v;
        }

        FieldVector vector() { return v; }

        @Override public DataType type() { return declaredType; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return text.isNull(i); }

        /** The value is still the text it was read as, which is what this column is for. */
        @Override public boolean holdsText() { return true; }

        @Override
        public int byteLength(int i) {
            return text.byteLength(i);
        }

        @Override
        public int copyBytes(int i, byte[] dst, int at) {
            return text.copyBytes(i, dst, at);
        }
        @Override public String getString(int i) { return text.getString(i); }
        @Override public void appendTo(StringBuilder sb, int i) { text.appendTo(sb, i); }
        @Override public int charLength(int i) { return text.charLength(i); }

        @Override
        public void appendRangeTo(StringBuilder sb, int i, int from, int to) {
            text.appendRangeTo(sb, i, from, to);
        }

        @Override
        public int compareString(int i, ColumnVector other, int otherRow) {
            return text.compareString(i, other, otherRow);
        }

        @Override
        public int getInt(int i) {
            return (int) getLong(i);
        }

        @Override
        public long getLong(int i) {
            if (!PARSE_ONCE) return parseLong(i);
            Parsed p = longs;
            if (p == null) longs = p = parseLongs();
            return p.isBad(i) ? parseIntegralText(i) : p.longs[i];
        }

        /** Every cell as an integer, once; a cell that is not one is marked rather than thrown. */
        private Parsed parseLongs() {
            int n = size();
            long[] values = new long[n];
            long[] bad = null;
            for (int i = 0; i < n; i++) {
                // A null cell too: it is empty, which reads as 0.
                try {
                    values[i] = parseLong(i);
                } catch (NumberFormatException e) {
                    if (bad == null) bad = new long[(n + 63) >>> 6];
                    bad[i >>> 6] |= 1L << i;
                }
            }
            return new Parsed(values, null, bad);
        }

        /** Every cell as a decimal, once; see {@link #parseLongs}. */
        private Parsed parseDoubles() {
            int n = size();
            double[] values = new double[n];
            long[] bad = null;
            for (int i = 0; i < n; i++) {
                // A null cell too: it is empty, which reads as NaN, as old gorpipe reads it.
                try {
                    values[i] = parseDouble(i);
                } catch (NumberFormatException e) {
                    if (bad == null) bad = new long[(n + 63) >>> 6];
                    bad[i >>> 6] |= 1L << i;
                }
            }
            return new Parsed(null, values, bad);
        }

        private long parseLong(int i) {
            int start = v.getStartOffset(i);
            int end = v.getEndOffset(i);
            ArrowBuf data = v.getDataBuffer();
            // An empty cell reads as 0 as a number, as old gorpipe reads it.
            if (end == start) return 0;
            boolean negative = data.getByte(start) == '-';
            int p = negative || data.getByte(start) == '+' ? start + 1 : start;
            long value = 0;
            for (; p < end; p++) {
                int digit = data.getByte(p) - '0';
                // Not a plain integer — a decimal rendering of a whole number, say — so let the
                // slower route decide whether it is acceptable.
                if (digit < 0 || digit > 9) return parseIntegralText(i);
                value = value * 10 + digit;
            }
            return negative ? -value : value;
        }

        @Override
        public double getDouble(int i) {
            if (!PARSE_ONCE) return parseDouble(i);
            Parsed p = doubles;
            if (p == null) doubles = p = parseDoubles();
            return p.isBad(i) ? parseDouble(i) : p.doubles[i];
        }

        private double parseDouble(int i) {
            // An empty cell reads as NaN as a decimal, as old gorpipe reads it.
            int start = v.getStartOffset(i);
            int len = v.getEndOffset(i) - start;
            if (len == 0) return java.lang.Double.NaN;
            byte[] buf = NUMBER_SCRATCH.get();
            if (buf.length < len) {
                buf = new byte[Math.max(len, buf.length * 2)];
                NUMBER_SCRATCH.set(buf);
            }
            v.getDataBuffer().getBytes(start, buf, 0, len);
            return org.gorpipe.gornew.api.AsciiDoubles.parse(buf, 0, len);
        }

        @Override
        public boolean getBoolean(int i) {
            int start = v.getStartOffset(i);
            if (v.getEndOffset(i) - start != 4) return false;
            ArrowBuf data = v.getDataBuffer();
            return (data.getByte(start) | 0x20) == 't'
                    && (data.getByte(start + 1) | 0x20) == 'r'
                    && (data.getByte(start + 2) | 0x20) == 'u'
                    && (data.getByte(start + 3) | 0x20) == 'e';
        }

        /**
         * An integral column may be handed a decimal rendering — a value that travelled through a
         * double column arrives as "42.0" — which is accepted, while a real fraction is not. Same
         * rule as the heap model applies when it parses at read time.
         */
        private long parseIntegralText(int i) {
            String s = asString(i);
            try {
                return java.lang.Long.parseLong(s);
            } catch (NumberFormatException notAnInteger) {
                double d = java.lang.Double.parseDouble(s);
                if (d != Math.rint(d) || java.lang.Double.isInfinite(d)) {
                    throw new NumberFormatException(
                            "Not an integer value for an integral column: " + s);
                }
                return (long) d;
            }
        }

        private String asString(int i) {
            int start = v.getStartOffset(i);
            int end = v.getEndOffset(i);
            int len = end - start;
            if (scratch.length < len) scratch = new char[Integer.highestOneBit(len) * 2];
            ArrowBuf data = v.getDataBuffer();
            for (int p = 0; p < len; p++) {
                byte b = data.getByte(start + p);
                if (b < 0) return getString(i);
                scratch[p] = (char) b;
            }
            return new String(scratch, 0, len);
        }
    }

    private static final class Int implements ColumnVector {
        private final IntVector v;

        @Override public boolean mayHaveNulls() { return v.getNullCount() > 0; }

        Int(IntVector v) { this.v = v; }

        /** Views onto the vector's buffers, made on first read; see {@link Raw}. */
        private Raw raw;

        Raw raw() {
            Raw r = raw;
            if (r == null) raw = r = new Raw(v);
            return r;
        }

        FieldVector vector() { return v; }

        @Override public DataType type() { return DataType.INT; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return raw().isNull(i); }
        @Override public String getString(int i) { return raw().isNull(i) ? null : Integer.toString(raw().intAt(i)); }
        // A null renders as nothing. Arrow throws on reading a null value, so the check is not
        // optional here the way it is for a column that would just hand back a null reference.
        @Override public void appendTo(StringBuilder sb, int i) { if (!raw().isNull(i)) sb.append(raw().intAt(i)); }
        @Override public int getInt(int i) { return raw().intAt(i); }
        @Override public long getLong(int i) { return raw().intAt(i); }
        @Override public double getDouble(int i) { return raw().intAt(i); }
        @Override public boolean getBoolean(int i) { return raw().intAt(i) != 0; }
    }

    private static final class Long implements ColumnVector {
        private final BigIntVector v;

        @Override public boolean mayHaveNulls() { return v.getNullCount() > 0; }

        Long(BigIntVector v) { this.v = v; }

        /** Views onto the vector's buffers, made on first read; see {@link Raw}. */
        private Raw raw;

        Raw raw() {
            Raw r = raw;
            if (r == null) raw = r = new Raw(v);
            return r;
        }

        FieldVector vector() { return v; }

        @Override public DataType type() { return DataType.LONG; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return raw().isNull(i); }
        @Override public String getString(int i) { return raw().isNull(i) ? null : java.lang.Long.toString(raw().longAt(i)); }
        @Override public void appendTo(StringBuilder sb, int i) { if (!raw().isNull(i)) sb.append(raw().longAt(i)); }
        @Override public int getInt(int i) { return (int) raw().longAt(i); }
        @Override public long getLong(int i) { return raw().longAt(i); }
        @Override public double getDouble(int i) { return raw().longAt(i); }
        @Override public boolean getBoolean(int i) { return raw().longAt(i) != 0; }
    }

    private static final class Dbl implements ColumnVector {
        private final Float8Vector v;

        @Override public boolean mayHaveNulls() { return v.getNullCount() > 0; }

        Dbl(Float8Vector v) { this.v = v; }

        /** Views onto the vector's buffers, made on first read; see {@link Raw}. */
        private Raw raw;

        Raw raw() {
            Raw r = raw;
            if (r == null) raw = r = new Raw(v);
            return r;
        }

        FieldVector vector() { return v; }

        @Override public DataType type() { return DataType.DOUBLE; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return raw().isNull(i); }
        @Override public String getString(int i) { return raw().isNull(i) ? null : java.lang.Double.toString(raw().doubleAt(i)); }
        @Override public void appendTo(StringBuilder sb, int i) { if (!raw().isNull(i)) sb.append(raw().doubleAt(i)); }
        @Override public int getInt(int i) { return (int) raw().doubleAt(i); }
        @Override public long getLong(int i) { return (long) raw().doubleAt(i); }
        @Override public double getDouble(int i) { return raw().doubleAt(i); }
        @Override public boolean getBoolean(int i) { return raw().doubleAt(i) != 0; }
    }

    private static final class Bool implements ColumnVector {
        private final BitVector v;

        @Override public boolean mayHaveNulls() { return v.getNullCount() > 0; }

        Bool(BitVector v) { this.v = v; }

        /** Views onto the vector's buffers, made on first read; see {@link Raw}. */
        private Raw raw;

        Raw raw() {
            Raw r = raw;
            if (r == null) raw = r = new Raw(v);
            return r;
        }

        FieldVector vector() { return v; }

        @Override public DataType type() { return DataType.BOOLEAN; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return raw().isNull(i); }
        @Override public String getString(int i) { return raw().isNull(i) ? null : java.lang.Boolean.toString(raw().bitAt(i)); }
        @Override public void appendTo(StringBuilder sb, int i) { if (!raw().isNull(i)) sb.append(raw().bitAt(i)); }
        @Override public int getInt(int i) { return (raw().bitAt(i) ? 1 : 0); }
        @Override public long getLong(int i) { return (raw().bitAt(i) ? 1 : 0); }
        @Override public double getDouble(int i) { return (raw().bitAt(i) ? 1 : 0); }
        @Override public boolean getBoolean(int i) { return raw().bitAt(i); }
    }

    /**
     * Views onto a vector's buffers, read directly.
     *
     * Every read through Arrow's own API checks the buffer's reference count and bounds and
     * looks the buffer up again; for a value a cell wide that is most of the read. A batch's
     * buffers do not change once it is built, so they are viewed once, as memory segments, and
     * read straight from: the segment checks its bounds, which the JIT hoists out of a loop.
     */
    static final class Raw {
        private static final java.lang.foreign.ValueLayout.OfInt INT =
                java.lang.foreign.ValueLayout.JAVA_INT_UNALIGNED.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN);
        private static final java.lang.foreign.ValueLayout.OfLong LONG =
                java.lang.foreign.ValueLayout.JAVA_LONG_UNALIGNED.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN);
        private static final java.lang.foreign.ValueLayout.OfDouble DOUBLE =
                java.lang.foreign.ValueLayout.JAVA_DOUBLE_UNALIGNED.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN);
        private static final java.lang.foreign.ValueLayout.OfByte BYTE = java.lang.foreign.ValueLayout.JAVA_BYTE;

        /**
         * Whether single values are read straight from their addresses. A memory segment checks
         * every read against its bounds and its session, which per cell was a third of a merge;
         * when Arrow itself has been told not to check ({@link ArrowMemory#UNSAFE_ACCESS}) gornew
         * does not either. Arrow's buffers are little-endian, so only on a little-endian machine.
         */
        static final boolean UNCHECKED = !org.apache.arrow.memory.BoundsChecking.BOUNDS_CHECKING_ENABLED
                && org.apache.arrow.memory.util.MemoryUtil.LITTLE_ENDIAN;

        final java.lang.foreign.MemorySegment validity;
        final java.lang.foreign.MemorySegment data;
        final java.lang.foreign.MemorySegment offsets;
        private final long validityAt;
        private final long dataAt;
        private final long offsetsAt;
        /** Whether no value is null, so a copy need not look at the null bits one by one. */
        final boolean nullFree;

        Raw(FieldVector v) {
            this.nullFree = v.getNullCount() == 0;
            this.validity = view(v.getValidityBuffer());
            this.data = view(v.getDataBuffer());
            boolean variable = v instanceof org.apache.arrow.vector.BaseVariableWidthVector;
            this.offsets = variable ? view(v.getOffsetBuffer()) : null;
            this.validityAt = v.getValidityBuffer().memoryAddress();
            this.dataAt = v.getDataBuffer().memoryAddress();
            this.offsetsAt = variable ? v.getOffsetBuffer().memoryAddress() : 0;
        }

        static java.lang.foreign.MemorySegment view(ArrowBuf b) {
            long capacity = b.capacity();
            return capacity == 0 ? java.lang.foreign.MemorySegment.NULL
                    : java.lang.foreign.MemorySegment.ofAddress(b.memoryAddress()).reinterpret(capacity);
        }

        boolean isNull(int i) {
            byte bits = UNCHECKED ? org.apache.arrow.memory.util.MemoryUtil.getByte(validityAt + (i >>> 3))
                    : validity.get(BYTE, i >>> 3);
            return (bits & (1 << (i & 7))) == 0;
        }

        int intAt(int i) {
            return UNCHECKED ? org.apache.arrow.memory.util.MemoryUtil.getInt(dataAt + 4L * i) : data.get(INT, 4L * i);
        }

        long longAt(int i) {
            return UNCHECKED ? org.apache.arrow.memory.util.MemoryUtil.getLong(dataAt + 8L * i) : data.get(LONG, 8L * i);
        }

        double doubleAt(int i) {
            return UNCHECKED ? java.lang.Double.longBitsToDouble(org.apache.arrow.memory.util.MemoryUtil.getLong(dataAt + 8L * i))
                    : data.get(DOUBLE, 8L * i);
        }

        boolean bitAt(int i) {
            byte bits = UNCHECKED ? org.apache.arrow.memory.util.MemoryUtil.getByte(dataAt + (i >>> 3))
                    : data.get(BYTE, i >>> 3);
            return (bits & (1 << (i & 7))) != 0;
        }

        /** Where a variable-width value begins in {@link #data}, and ({@link #end}) ends. */
        int start(int i) {
            return UNCHECKED ? org.apache.arrow.memory.util.MemoryUtil.getInt(offsetsAt + 4L * i) : offsets.get(INT, 4L * i);
        }

        int end(int i) {
            return UNCHECKED ? org.apache.arrow.memory.util.MemoryUtil.getInt(offsetsAt + 4L * (i + 1))
                    : offsets.get(INT, 4L * (i + 1));
        }

        /** Copies {@code len} bytes of {@link #data} from {@code from} to an off-heap address. */
        void copyTo(int from, long dstAddress, int len) {
            org.apache.arrow.memory.util.MemoryUtil.copyMemory(dataAt + from, dstAddress, len);
        }

        void copy(int from, byte[] dst, int at, int len) {
            if (UNCHECKED) {
                org.apache.arrow.memory.util.MemoryUtil.copyFromMemory(dataAt + from, dst, at, len);
                return;
            }
            java.lang.foreign.MemorySegment.copy(data, BYTE, from, dst, at, len);
        }

        /** Orders {@code data[aFrom, aTo)} against {@code other.data[bFrom, bTo)} byte for byte. */
        int compare(int aFrom, int aTo, Raw other, int bFrom, int bTo) {
            if (UNCHECKED) return compareUnchecked(dataAt + aFrom, aTo - aFrom, other.dataAt + bFrom, bTo - bFrom);
            long m = java.lang.foreign.MemorySegment.mismatch(data, aFrom, aTo, other.data, bFrom, bTo);
            if (m < 0) return 0;
            int aLen = aTo - aFrom;
            int bLen = bTo - bFrom;
            if (m == aLen) return -1;
            if (m == bLen) return 1;
            return (data.get(BYTE, aFrom + m) & 0xff) - (other.data.get(BYTE, bFrom + m) & 0xff);
        }

        /**
         * Unsigned byte order of two spans by address, eight bytes at a time: the first differing
         * word, read most significant byte first, orders the spans as its first differing byte
         * would.
         */
        static int compareUnchecked(long a, int aLen, long b, int bLen) {
            int n = Math.min(aLen, bLen);
            int i = 0;
            for (; i + 8 <= n; i += 8) {
                long x = org.apache.arrow.memory.util.MemoryUtil.getLong(a + i);
                long y = org.apache.arrow.memory.util.MemoryUtil.getLong(b + i);
                if (x != y) return java.lang.Long.compareUnsigned(java.lang.Long.reverseBytes(x), java.lang.Long.reverseBytes(y));
            }
            for (; i < n; i++) {
                int d = (org.apache.arrow.memory.util.MemoryUtil.getByte(a + i) & 0xff)
                        - (org.apache.arrow.memory.util.MemoryUtil.getByte(b + i) & 0xff);
                if (d != 0) return d;
            }
            return Integer.compare(aLen, bLen);
        }

        /** Cell {@code i} against {@code other}'s cell: empty or null before anything else. */
        int compareCell(int i, Raw other, int j) {
            int as = start(i);
            int al = nullFree || !isNull(i) ? end(i) - as : 0;
            int bs = other.start(j);
            int bl = other.nullFree || !other.isNull(j) ? other.end(j) - bs : 0;
            if (al == 0 || bl == 0) return Boolean.compare(al != 0, bl != 0);
            return compare(as, as + al, other, bs, bs + bl);
        }
    }

    /**
     * The buffers of a column held as Arrow text, for an operator comparing cells of it many
     * times over — a merge breaking ties — without a lookup through the column per cell.
     */
    public static final class TextCells {
        private final Raw raw;

        private TextCells(Raw raw) {
            this.raw = raw;
        }

        /**
         * Orders cell {@code row} against {@code other}'s {@code otherRow} as text, byte for byte,
         * with an empty or null cell before any other and two of them equal.
         */
        public int compareCell(int row, TextCells other, int otherRow) {
            return raw.compareCell(row, other.raw, otherRow);
        }
    }

    /** A column's {@link TextCells}, or null when it is not held as Arrow text. */
    public static TextCells textCells(ColumnVector v) {
        if (v instanceof Str c) return new TextCells(c.raw());
        if (v instanceof TextTyped c) return new TextCells(c.text.raw());
        return null;
    }
}
