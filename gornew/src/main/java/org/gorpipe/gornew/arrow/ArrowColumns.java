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
        if (column instanceof Str c) return c.vector();
        if (column instanceof TextTyped c) return c.vector();
        if (column instanceof Int c) return c.vector();
        if (column instanceof Long c) return c.vector();
        if (column instanceof Dbl c) return c.vector();
        if (column instanceof Bool c) return c.vector();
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

        FieldVector vector() { return v; }

        @Override public DataType type() { return DataType.STRING; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return v.isNull(i); }

        @Override
        public String getString(int i) {
            byte[] bytes = v.get(i);
            return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        }

        /** The value is held as its UTF-8 bytes, which can be copied out as they are. */
        @Override public boolean holdsText() { return true; }

        @Override
        public int byteLength(int i) {
            return v.isNull(i) ? 0 : v.getEndOffset(i) - v.getStartOffset(i);
        }

        @Override
        public int copyBytes(int i, byte[] dst, int at) {
            if (v.isNull(i)) return 0;
            int start = v.getStartOffset(i);
            int len = v.getEndOffset(i) - start;
            v.getDataBuffer().getBytes(start, dst, at, len);
            return len;
        }

        /**
         * Copies one value's bytes into {@link #scratch}, returning how many there are.
         *
         * VarCharVector.get(i) would do the same thing but hand back a fresh byte[] for every
         * value, which only trades a String allocation for an array one.
         */
        private int load(int i) {
            int start = v.getStartOffset(i);
            int len = v.getEndOffset(i) - start;
            if (scratch.length < len) {
                scratch = new byte[Integer.highestOneBit(Math.max(64, len)) * 2];
            }
            v.getDataBuffer().getBytes(start, scratch, 0, len);
            return len;
        }

        @Override
        public void appendTo(StringBuilder sb, int i) {
            if (v.isNull(i)) return;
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
            if (other instanceof Str o) {
                // Both sides are Arrow buffers: order them byte for byte, no Strings involved.
                // The pointers are reused, so the comparison itself allocates nothing.
                return v.getDataPointer(i, mine).compareTo(o.v.getDataPointer(otherRow, theirs));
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
            if (v.isNull(i)) return 0;
            int len = load(i);
            if (!Utf8Bytes.isAscii(scratch, 0, len)) return Utf8Bytes.charLength(scratch, 0, len);
            return len;
        }

        /** Appends a character range straight from the buffer, ASCII permitting. */
        @Override
        public void appendRangeTo(StringBuilder sb, int i, int from, int to) {
            if (v.isNull(i)) return;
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
     * The parse is not cached. A column read once — which is the common case, and the reason this
     * exists — pays exactly what the eager path paid, only later and only if asked; a column read
     * repeatedly by an operator pays per read. Nothing in the engine reads the same cell twice
     * except the sort comparator, which compares chromosomes as text.
     */
    private static final class TextTyped implements ColumnVector {

        private final DataType declaredType;
        private final Str text;
        private final VarCharVector v;

        @Override public boolean mayHaveNulls() { return v.getNullCount() > 0; }
        /** Reused when a parse needs characters rather than bytes. */
        private char[] scratch = new char[32];

        TextTyped(DataType declaredType, VarCharVector v) {
            this.declaredType = declaredType;
            this.text = new Str(v);
            this.v = v;
        }

        FieldVector vector() { return v; }

        @Override public DataType type() { return declaredType; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return v.isNull(i); }

        /** The value is still the text it was read as, which is what this column is for. */
        @Override public boolean holdsText() { return true; }

        @Override
        public int byteLength(int i) {
            return v.isNull(i) ? 0 : v.getEndOffset(i) - v.getStartOffset(i);
        }

        @Override
        public int copyBytes(int i, byte[] dst, int at) {
            if (v.isNull(i)) return 0;
            int start = v.getStartOffset(i);
            int len = v.getEndOffset(i) - start;
            v.getDataBuffer().getBytes(start, dst, at, len);
            return len;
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

        FieldVector vector() { return v; }

        @Override public DataType type() { return DataType.INT; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return v.isNull(i); }
        @Override public String getString(int i) { return v.isNull(i) ? null : Integer.toString(v.get(i)); }
        // A null renders as nothing. Arrow throws on reading a null value, so the check is not
        // optional here the way it is for a column that would just hand back a null reference.
        @Override public void appendTo(StringBuilder sb, int i) { if (!v.isNull(i)) sb.append(v.get(i)); }
        @Override public int getInt(int i) { return v.get(i); }
        @Override public long getLong(int i) { return v.get(i); }
        @Override public double getDouble(int i) { return v.get(i); }
        @Override public boolean getBoolean(int i) { return v.get(i) != 0; }
    }

    private static final class Long implements ColumnVector {
        private final BigIntVector v;

        @Override public boolean mayHaveNulls() { return v.getNullCount() > 0; }

        Long(BigIntVector v) { this.v = v; }

        FieldVector vector() { return v; }

        @Override public DataType type() { return DataType.LONG; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return v.isNull(i); }
        @Override public String getString(int i) { return v.isNull(i) ? null : java.lang.Long.toString(v.get(i)); }
        @Override public void appendTo(StringBuilder sb, int i) { if (!v.isNull(i)) sb.append(v.get(i)); }
        @Override public int getInt(int i) { return (int) v.get(i); }
        @Override public long getLong(int i) { return v.get(i); }
        @Override public double getDouble(int i) { return v.get(i); }
        @Override public boolean getBoolean(int i) { return v.get(i) != 0; }
    }

    private static final class Dbl implements ColumnVector {
        private final Float8Vector v;

        @Override public boolean mayHaveNulls() { return v.getNullCount() > 0; }

        Dbl(Float8Vector v) { this.v = v; }

        FieldVector vector() { return v; }

        @Override public DataType type() { return DataType.DOUBLE; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return v.isNull(i); }
        @Override public String getString(int i) { return v.isNull(i) ? null : java.lang.Double.toString(v.get(i)); }
        @Override public void appendTo(StringBuilder sb, int i) { if (!v.isNull(i)) sb.append(v.get(i)); }
        @Override public int getInt(int i) { return (int) v.get(i); }
        @Override public long getLong(int i) { return (long) v.get(i); }
        @Override public double getDouble(int i) { return v.get(i); }
        @Override public boolean getBoolean(int i) { return v.get(i) != 0; }
    }

    private static final class Bool implements ColumnVector {
        private final BitVector v;

        @Override public boolean mayHaveNulls() { return v.getNullCount() > 0; }

        Bool(BitVector v) { this.v = v; }

        FieldVector vector() { return v; }

        @Override public DataType type() { return DataType.BOOLEAN; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return v.isNull(i); }
        @Override public String getString(int i) { return v.isNull(i) ? null : java.lang.Boolean.toString(v.get(i) != 0); }
        @Override public void appendTo(StringBuilder sb, int i) { if (!v.isNull(i)) sb.append(v.get(i) != 0); }
        @Override public int getInt(int i) { return v.get(i); }
        @Override public long getLong(int i) { return v.get(i); }
        @Override public double getDouble(int i) { return v.get(i); }
        @Override public boolean getBoolean(int i) { return v.get(i) != 0; }
    }
}
