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

import java.nio.charset.StandardCharsets;

/**
 * {@link ColumnVector} views over Arrow vectors.
 *
 * These read the Arrow buffers in place; none of them owns its vector, so none of them closes it —
 * the batch holding the vector does that. A view is only valid while its batch is open.
 */
public final class ArrowColumns {

    private ArrowColumns() {}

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
        // Reused by compareString; a batch is consumed by one thread at a time.
        private final ArrowBufPointer mine = new ArrowBufPointer();
        private final ArrowBufPointer theirs = new ArrowBufPointer();

        Str(VarCharVector v) { this.v = v; }

        @Override public DataType type() { return DataType.STRING; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return v.isNull(i); }

        @Override
        public String getString(int i) {
            byte[] bytes = v.get(i);
            return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        }

        @Override
        public void appendTo(StringBuilder sb, int i) {
            if (v.isNull(i)) return;
            // Read straight out of the data buffer. VarCharVector.get(i) would hand back a fresh
            // byte[] for every value, which only trades a String allocation for an array one.
            int start = v.getStartOffset(i);
            int end = v.getEndOffset(i);
            ArrowBuf data = v.getDataBuffer();
            // Check the whole field before writing any of it: appending as ASCII and only then
            // discovering a multi-byte character would leave the ASCII prefix behind twice.
            for (int p = start; p < end; p++) {
                if (data.getByte(p) < 0) {
                    sb.append(new String(v.get(i), StandardCharsets.UTF_8));
                    return;
                }
            }
            for (int p = start; p < end; p++) {
                sb.append((char) data.getByte(p));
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
            int start = v.getStartOffset(i);
            int end = v.getEndOffset(i);
            ArrowBuf data = v.getDataBuffer();
            for (int p = start; p < end; p++) {
                if (data.getByte(p) < 0) return getString(i).length();
            }
            return end - start;
        }

        /** Appends a character range straight from the buffer, ASCII permitting. */
        @Override
        public void appendRangeTo(StringBuilder sb, int i, int from, int to) {
            if (v.isNull(i)) return;
            int start = v.getStartOffset(i);
            int end = v.getEndOffset(i);
            ArrowBuf data = v.getDataBuffer();
            for (int p = start; p < end; p++) {
                if (data.getByte(p) < 0) {
                    String s = getString(i);
                    sb.append(s, Math.max(0, from), Math.min(s.length(), to));
                    return;
                }
            }
            int len = end - start;
            int lo = Math.max(0, from);
            int hi = Math.min(len, to);
            for (int p = lo; p < hi; p++) {
                sb.append((char) data.getByte(start + p));
            }
        }

        @Override public int getInt(int i) { return Integer.parseInt(getString(i)); }
        @Override public long getLong(int i) { return java.lang.Long.parseLong(getString(i)); }
        @Override public double getDouble(int i) { return java.lang.Double.parseDouble(getString(i)); }
        @Override public boolean getBoolean(int i) { return java.lang.Boolean.parseBoolean(getString(i)); }
    }

    private static final class Int implements ColumnVector {
        private final IntVector v;

        Int(IntVector v) { this.v = v; }

        @Override public DataType type() { return DataType.INT; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return v.isNull(i); }
        @Override public String getString(int i) { return Integer.toString(v.get(i)); }
        @Override public void appendTo(StringBuilder sb, int i) { sb.append(v.get(i)); }
        @Override public int getInt(int i) { return v.get(i); }
        @Override public long getLong(int i) { return v.get(i); }
        @Override public double getDouble(int i) { return v.get(i); }
        @Override public boolean getBoolean(int i) { return v.get(i) != 0; }
    }

    private static final class Long implements ColumnVector {
        private final BigIntVector v;

        Long(BigIntVector v) { this.v = v; }

        @Override public DataType type() { return DataType.LONG; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return v.isNull(i); }
        @Override public String getString(int i) { return java.lang.Long.toString(v.get(i)); }
        @Override public void appendTo(StringBuilder sb, int i) { sb.append(v.get(i)); }
        @Override public int getInt(int i) { return (int) v.get(i); }
        @Override public long getLong(int i) { return v.get(i); }
        @Override public double getDouble(int i) { return v.get(i); }
        @Override public boolean getBoolean(int i) { return v.get(i) != 0; }
    }

    private static final class Dbl implements ColumnVector {
        private final Float8Vector v;

        Dbl(Float8Vector v) { this.v = v; }

        @Override public DataType type() { return DataType.DOUBLE; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return v.isNull(i); }
        @Override public String getString(int i) { return java.lang.Double.toString(v.get(i)); }
        @Override public void appendTo(StringBuilder sb, int i) { sb.append(v.get(i)); }
        @Override public int getInt(int i) { return (int) v.get(i); }
        @Override public long getLong(int i) { return (long) v.get(i); }
        @Override public double getDouble(int i) { return v.get(i); }
        @Override public boolean getBoolean(int i) { return v.get(i) != 0; }
    }

    private static final class Bool implements ColumnVector {
        private final BitVector v;

        Bool(BitVector v) { this.v = v; }

        @Override public DataType type() { return DataType.BOOLEAN; }
        @Override public int size() { return v.getValueCount(); }
        @Override public boolean isNull(int i) { return v.isNull(i); }
        @Override public String getString(int i) { return java.lang.Boolean.toString(v.get(i) != 0); }
        @Override public void appendTo(StringBuilder sb, int i) { sb.append(v.get(i) != 0); }
        @Override public int getInt(int i) { return v.get(i); }
        @Override public long getLong(int i) { return v.get(i); }
        @Override public double getDouble(int i) { return v.get(i); }
        @Override public boolean getBoolean(int i) { return v.get(i) != 0; }
    }
}
