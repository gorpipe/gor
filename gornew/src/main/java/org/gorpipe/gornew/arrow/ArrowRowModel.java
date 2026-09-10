package org.gorpipe.gornew.arrow;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VarCharVector;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.RowModel;
import org.gorpipe.gornew.api.Schema;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Row model backed by Apache Arrow.
 *
 * Every buffer comes from this model's own {@link RootAllocator}, which is created per query and
 * closed with it. Arrow's allocator refuses to close while anything it handed out is still
 * outstanding, so a missed release surfaces as a failure at the end of the query rather than as a
 * slow leak — which makes it a second, independent check on the ownership contract that
 * {@code BatchOwnershipTest} asserts.
 *
 * Vectors this model did not create are copied in when they arrive, so a batch never mixes Arrow
 * columns with heap ones.
 */
public final class ArrowRowModel implements RowModel {

    private final BufferAllocator allocator;

    public ArrowRowModel() {
        this(new RootAllocator(Long.MAX_VALUE));
    }

    ArrowRowModel(BufferAllocator allocator) {
        this.allocator = allocator;
    }

    @Override
    public String name() {
        return "arrow";
    }

    /** Bytes this model currently has allocated. Zero once every batch has been released. */
    public long allocatedBytes() {
        return allocator.getAllocatedMemory();
    }

    /** High-water mark of off-heap bytes held by this model, for benchmarking. */
    public long peakAllocatedBytes() {
        return allocator.getPeakMemoryAllocation();
    }

    @Override
    public BatchBuilder newBuilder(Schema schema, int capacity) {
        return new ArrowBuilder(schema, capacity);
    }

    @Override
    public RecordBatch wrap(Schema schema, List<ColumnVector> columns, int rowCount) {
        // wrap() means "these are mine now": Arrow vectors are adopted, anything else is copied.
        List<FieldVector> owned = new ArrayList<>(columns.size());
        List<ColumnVector> views = new ArrayList<>(columns.size());
        try {
            for (int c = 0; c < columns.size(); c++) {
                FieldVector v = toArrow(schema, c, columns.get(c), rowCount);
                owned.add(v);
                views.add(ArrowColumns.of(schema.field(c).type(), v));
            }
        } catch (RuntimeException e) {
            for (FieldVector v : owned) v.close();
            throw e;
        }
        return new ArrowRecordBatch(schema, views, rowCount, owned, null);
    }

    @Override
    public RecordBatch derive(Schema schema, List<ColumnVector> columns, int rowCount, RecordBatch parent) {
        // Columns already in Arrow belong to the parent and are borrowed; anything else — an
        // expression result, say — is converted and owned by the batch we return.
        List<FieldVector> owned = new ArrayList<>();
        List<ColumnVector> views = new ArrayList<>(columns.size());
        try {
            for (int c = 0; c < columns.size(); c++) {
                ColumnVector col = columns.get(c);
                if (isArrowBacked(col)) {
                    views.add(col);
                } else {
                    FieldVector v = toArrow(schema, c, col, rowCount);
                    owned.add(v);
                    views.add(ArrowColumns.of(schema.field(c).type(), v));
                }
            }
        } catch (RuntimeException e) {
            for (FieldVector v : owned) v.close();
            throw e;
        }
        return new ArrowRecordBatch(schema, views, rowCount, owned, parent);
    }

    /** The allocator every buffer of this query comes from. */
    public BufferAllocator allocator() {
        return allocator;
    }

    /**
     * Takes ownership of vectors that already hold this batch's data.
     *
     * This is the zero-copy entry point: an Arrow file's own vectors, transferred into this
     * query's allocator, become a batch without their values being touched. Closing the batch
     * closes the vectors.
     */
    public RecordBatch adopt(Schema schema, List<FieldVector> vectors, int rowCount) {
        List<ColumnVector> views = new ArrayList<>(vectors.size());
        for (int c = 0; c < vectors.size(); c++) {
            views.add(ArrowColumns.of(schema.field(c).type(), vectors.get(c)));
        }
        return new ArrowRecordBatch(schema, views, rowCount, vectors, null);
    }

    @Override
    public void close() {
        // Throws if any batch is still open, which is exactly the signal wanted.
        allocator.close();
    }

    private static boolean isArrowBacked(ColumnVector col) {
        return col.getClass().getEnclosingClass() == ArrowColumns.class;
    }

    /**
     * Copies a foreign column into a fresh Arrow vector of the schema's declared type.
     *
     * Text is read through {@link ColumnVector#appendTo} into a reused builder and written as
     * ASCII bytes through a reused buffer. Asking each value for a String and then for its UTF-8
     * bytes allocated two objects per value on the way into a buffer that holds neither — and this
     * is the path every expression result takes under the Arrow model, since expressions produce
     * heap columns.
     */
    private FieldVector toArrow(Schema schema, int col, ColumnVector src, int rowCount) {
        DataType type = schema.field(col).type();
        String name = schema.field(col).name();
        FieldVector out = newVector(type, name);
        StringBuilder text = type == DataType.STRING ? new StringBuilder() : null;
        byte[] ascii = type == DataType.STRING ? new byte[64] : null;
        try {
            out.setInitialCapacity(rowCount);
            out.allocateNew();
            for (int r = 0; r < rowCount; r++) {
                if (src.isNull(r)) {
                    setNull(out, type, r);
                    continue;
                }
                switch (type) {
                    case STRING -> {
                        text.setLength(0);
                        src.appendTo(text, r);
                        int len = text.length();
                        if (ascii.length < len) ascii = new byte[Integer.highestOneBit(len) * 2];
                        boolean isAscii = true;
                        for (int i = 0; i < len; i++) {
                            char ch = text.charAt(i);
                            if (ch > 0x7f) {
                                isAscii = false;
                                break;
                            }
                            ascii[i] = (byte) ch;
                        }
                        if (isAscii) {
                            ((VarCharVector) out).setSafe(r, ascii, 0, len);
                        } else {
                            int max = Utf8.maxEncodedLength(len);
                            if (ascii.length < max) ascii = new byte[max];
                            int bytes = Utf8.encode(text, 0, len, ascii);
                            ((VarCharVector) out).setSafe(r, ascii, 0, bytes);
                        }
                    }
                    case INT -> ((IntVector) out).setSafe(r, src.getInt(r));
                    case LONG -> ((BigIntVector) out).setSafe(r, src.getLong(r));
                    case DOUBLE -> ((Float8Vector) out).setSafe(r, src.getDouble(r));
                    case BOOLEAN -> ((BitVector) out).setSafe(r, src.getBoolean(r) ? 1 : 0);
                }
            }
            out.setValueCount(rowCount);
            return out;
        } catch (RuntimeException e) {
            out.close();
            throw e;
        }
    }

    private FieldVector newVector(DataType type, String name) {
        return switch (type) {
            case STRING -> new VarCharVector(name, allocator);
            case INT -> new IntVector(name, allocator);
            case LONG -> new BigIntVector(name, allocator);
            case DOUBLE -> new Float8Vector(name, allocator);
            case BOOLEAN -> new BitVector(name, allocator);
        };
    }

    private static void setNull(FieldVector v, DataType type, int row) {
        switch (type) {
            case STRING -> ((VarCharVector) v).setNull(row);
            case INT -> ((IntVector) v).setNull(row);
            case LONG -> ((BigIntVector) v).setNull(row);
            case DOUBLE -> ((Float8Vector) v).setNull(row);
            case BOOLEAN -> ((BitVector) v).setNull(row);
        }
    }

    /** Builds one batch straight into Arrow vectors. */
    private final class ArrowBuilder implements BatchBuilder {
        private final Schema schema;
        private final List<FieldVector> vectors;
        private byte[] ascii;
        private boolean built;

        ArrowBuilder(Schema schema, int capacity) {
            this.schema = schema;
            this.vectors = new ArrayList<>(schema.size());
            try {
                for (int c = 0; c < schema.size(); c++) {
                    FieldVector v = newVector(schema.field(c).type(), schema.field(c).name());
                    v.setInitialCapacity(capacity);
                    v.allocateNew();
                    vectors.add(v);
                }
            } catch (RuntimeException e) {
                for (FieldVector v : vectors) v.close();
                throw e;
            }
        }

        @Override
        public void setString(int col, int row, String value) {
            if (value == null) {
                setNull(col, row);
                return;
            }
            // Encoded through the reused buffer: String.getBytes would allocate an array per value.
            byte[] buf = asciiBuffer(Utf8.maxEncodedLength(value.length()));
            int bytes = Utf8.encode(value, 0, value.length(), buf);
            ((VarCharVector) vectors.get(col)).setSafe(row, buf, 0, bytes);
        }

        @Override
        public void setInt(int col, int row, int value) {
            ((IntVector) vectors.get(col)).setSafe(row, value);
        }

        @Override
        public void setLong(int col, int row, long value) {
            ((BigIntVector) vectors.get(col)).setSafe(row, value);
        }

        @Override
        public void setDouble(int col, int row, double value) {
            ((Float8Vector) vectors.get(col)).setSafe(row, value);
        }

        @Override
        public void setBoolean(int col, int row, boolean value) {
            ((BitVector) vectors.get(col)).setSafe(row, value ? 1 : 0);
        }

        @Override
        public void setNull(int col, int row) {
            ArrowRowModel.setNull(vectors.get(col), schema.field(col).type(), row);
        }

        @Override
        public void setFromText(int col, int row, String text) {
            if (text == null || text.isEmpty()) {
                setNull(col, row);
                return;
            }
            switch (schema.field(col).type()) {
                case STRING -> setString(col, row, text);
                case INT -> setInt(col, row, (int) parseIntegral(text));
                case LONG -> setLong(col, row, parseIntegral(text));
                case DOUBLE -> setDouble(col, row, Double.parseDouble(text));
                case BOOLEAN -> setBoolean(col, row, Boolean.parseBoolean(text));
            }
        }

        /**
         * Sets a value from a range of a longer line.
         *
         * Nothing here needs a String. Integers parse where the field lies, and a string field of
         * plain ASCII — which is what genomic columns are — is written to the vector byte for
         * byte. Only a field with characters outside ASCII falls back to materializing it so the
         * UTF-8 encoder can handle it.
         */
        @Override
        public void setFromText(int col, int row, CharSequence line, int from, int to) {
            if (from >= to) {
                setNull(col, row);
                return;
            }
            switch (schema.field(col).type()) {
                case INT -> setInt(col, row, (int) parseIntegral(line, from, to));
                case LONG -> setLong(col, row, parseIntegral(line, from, to));
                case BOOLEAN -> setBoolean(col, row, isTrue(line, from, to));
                case DOUBLE -> setDouble(col, row,
                        Double.parseDouble(line.subSequence(from, to).toString()));
                case STRING -> setAscii(col, row, line, from, to);
            }
        }

        private void setAscii(int col, int row, CharSequence line, int from, int to) {
            int len = to - from;
            byte[] buf = asciiBuffer(len);
            for (int i = 0; i < len; i++) {
                char ch = line.charAt(from + i);
                if (ch > 0x7f) {
                    // Not ASCII: encode the range in place rather than materializing it.
                    buf = asciiBuffer(Utf8.maxEncodedLength(len));
                    int bytes = Utf8.encode(line, from, to, buf);
                    ((VarCharVector) vectors.get(col)).setSafe(row, buf, 0, bytes);
                    return;
                }
                buf[i] = (byte) ch;
            }
            ((VarCharVector) vectors.get(col)).setSafe(row, buf, 0, len);
        }

        private byte[] asciiBuffer(int len) {
            if (ascii == null || ascii.length < len) {
                ascii = new byte[Math.max(64, Integer.highestOneBit(len) << 1)];
            }
            return ascii;
        }

        @Override
        public RecordBatch build(int rowCount) {
            List<ColumnVector> views = new ArrayList<>(vectors.size());
            for (int c = 0; c < vectors.size(); c++) {
                FieldVector v = vectors.get(c);
                v.setValueCount(rowCount);
                views.add(ArrowColumns.of(schema.field(c).type(), v));
            }
            built = true;
            return new ArrowRecordBatch(schema, views, rowCount, vectors, null);
        }

        @Override
        public void close() {
            // build() handed the buffers to the batch; only an abandoned builder frees them here.
            if (built) return;
            for (FieldVector v : vectors) v.close();
        }
    }

    /** True when the range spells "true", case-insensitively. */
    private static boolean isTrue(CharSequence line, int from, int to) {
        if (to - from != 4) return false;
        return (line.charAt(from) | 0x20) == 't'
                && (line.charAt(from + 1) | 0x20) == 'r'
                && (line.charAt(from + 2) | 0x20) == 'u'
                && (line.charAt(from + 3) | 0x20) == 'e';
    }

    /** Range-parsing counterpart of {@link #parseIntegral(String)}. */
    private static long parseIntegral(CharSequence line, int from, int to) {
        try {
            return Long.parseLong(line, from, to, 10);
        } catch (NumberFormatException notAnInteger) {
            return parseIntegral(line.subSequence(from, to).toString());
        }
    }

    /**
     * Parses an integer column's text, accepting a decimal rendering such as "42.0" — a LONG that
     * travelled through a double-backed column arrives in that form. Real fractions are an error.
     */
    private static long parseIntegral(String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException notAnInteger) {
            double d = Double.parseDouble(text);
            if (d != Math.rint(d) || Double.isInfinite(d)) {
                throw new NumberFormatException("Not an integer value for an integral column: " + text);
            }
            return (long) d;
        }
    }
}
