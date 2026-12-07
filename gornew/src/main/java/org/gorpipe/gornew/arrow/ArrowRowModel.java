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
import org.gorpipe.gornew.api.NullBitmap;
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
        this(ArrowMemory.newRoot());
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
    @SuppressWarnings("unchecked")
    public <K> java.util.Optional<K> kernel(Class<K> type) {
        if (type == org.gorpipe.gornew.api.kernels.AggregateKernel.class
                || type == org.gorpipe.gornew.api.kernels.RunKernel.class
                || type == org.gorpipe.gornew.api.kernels.FilterKernel.class
                || type == org.gorpipe.gornew.api.kernels.PositionKernel.class
                || type == org.gorpipe.gornew.api.kernels.KeyKernel.class
                || type == org.gorpipe.gornew.api.kernels.RenderKernel.class
                || type == org.gorpipe.gornew.api.kernels.CopyKernel.class) {
            return java.util.Optional.of((K) ArrowKernels.INSTANCE);
        }
        return java.util.Optional.empty();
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
                ColumnVector col = columns.get(c);
                if (keepsText(schema, c, col)) {
                    VarCharVector v = textVector(schema.field(c).name(), col, rowCount);
                    owned.add(v);
                    views.add(ArrowColumns.text(schema.field(c).type(), v));
                    continue;
                }
                FieldVector v = toArrow(schema, c, col, rowCount);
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
                } else if (col instanceof org.gorpipe.gornew.api.RetypedColumn r
                        && ArrowColumns.vectorOf(r.text()) instanceof VarCharVector text) {
                    // A text column given a type: the parent's text vector, seen as that type.
                    views.add(ArrowColumns.text(schema.field(c).type(), text));
                } else if (keepsText(schema, c, col)) {
                    VarCharVector v = textVector(schema.field(c).name(), col, rowCount);
                    owned.add(v);
                    views.add(ArrowColumns.text(schema.field(c).type(), v));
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
    /**
     * Whether a column from elsewhere should come into Arrow as text rather than as its type.
     *
     * A numeric column that is still the text it was read as keeps that text here as in the other
     * models: converting it to a typed vector would parse it and render it again, and a value's
     * own spelling — "1.00", "007" — would be lost.
     */
    private static boolean keepsText(Schema schema, int c, ColumnVector col) {
        return col.holdsText() && schema.field(c).type() != DataType.STRING;
    }

    /** A column's text, byte for byte, in a vector of its own. */
    private VarCharVector textVector(String name, ColumnVector col, int rowCount) {
        VarCharVector v = new VarCharVector(name, allocator);
        try {
            v.setInitialCapacity(rowCount);
            v.allocateNew();
            byte[] buf = new byte[64];
            for (int r = 0; r < rowCount; r++) {
                if (col.isNull(r)) {
                    v.setNull(r);
                    continue;
                }
                int len = col.byteLength(r);
                if (buf.length < len) buf = new byte[Integer.highestOneBit(len) * 2];
                col.copyBytes(r, buf, 0);
                v.setSafe(r, buf, 0, len);
            }
            v.setValueCount(rowCount);
        } catch (RuntimeException e) {
            v.close();
            throw e;
        }
        return v;
    }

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
    /**
     * Builds one batch, deciding each column's representation from the first value written to it.
     *
     * A reader hands over text, and a numeric column filled that way stays text: its bytes go
     * into a VarChar vector and are parsed only if something asks for a number. Most columns of
     * most queries are never computed on — they are read and written back out — so parsing them
     * on the way in and formatting them again on the way out is work for nothing. An operator
     * writing a computed value uses a typed setter and gets a typed vector, as before.
     */
    /** The arrays a builder holds a reader's lines in, reused batch after batch on a thread. */
    private static final class LineScratch {
        byte[] block;
        int[] start;
        int[] ends;
        byte[] col;
        int[] offsets;
        byte[] bits;
    }

    private static final ThreadLocal<LineScratch> FREE_SCRATCH = new ThreadLocal<>();

    /** Larger line arrays than this are let go after their batch rather than kept for the next. */
    private static final int MAX_KEPT_LINE_BYTES = 1 << 24;

    final class ArrowBuilder implements BatchBuilder {
        private final Schema schema;
        private final int capacity;
        /** Null until the column's first value says how it should be held. */
        private final List<FieldVector> vectors;
        /** Which columns hold their values as text despite a numeric declared type. */
        private final boolean[] asText;
        /** Nulls written before the representation was decided. */
        private final NullBitmap[] pendingNulls;
        /** How many rows of each column have been written, which a conversion has to carry over. */
        private final int[] filled;
        private byte[] ascii;
        private boolean built;

        /*
         * Whole lines handed over by a reader, held until build lays them out a column at a time
         * (see appendLine). Row r's cells lie in lineBlock from lineStart[r], cell c ending at
         * lineEnds[c * capacity + r] with a tab between.
         */
        private byte[] lineBlock;
        /** Where lineBlock and the arrays around it came from, and go back to once laid out. */
        private LineScratch scratch;
        private int lineUsed;
        private int[] lineStart;
        private int[] lineEnds;
        private int lineRows;
        /** Set by the first value written a cell at a time; whole lines are declined after it. */
        private boolean cellWrites;

        ArrowBuilder(Schema schema, int capacity) {
            this.schema = schema;
            this.capacity = capacity;
            this.vectors = new ArrayList<>(schema.size());
            this.asText = new boolean[schema.size()];
            this.pendingNulls = new NullBitmap[schema.size()];
            this.filled = new int[schema.size()];
            for (int c = 0; c < schema.size(); c++) vectors.add(null);
        }

        /**
         * The vector for a column, created on first use.
         *
         * @param text whether the value being written is text, which for a numeric column means
         *             holding it as text rather than parsing it
         */
        private FieldVector vector(int col, boolean text) {
            if (!cellWrites) startCellWrites();
            FieldVector existing = vectors.get(col);
            if (existing != null) {
                // A value of the other kind than the column settled on: the two sides of a merge
                // need not hold a value the same way. Text wins, because it is the only one of
                // the two that can carry the other — a number renders into text exactly, while
                // parsing text would lose the spelling the file had.
                if (text && !asText[col] && schema.field(col).type() != DataType.STRING) {
                    return convertToText(col, existing);
                }
                return existing;
            }
            DataType declared = schema.field(col).type();
            boolean keepAsText = text && declared != DataType.STRING;
            FieldVector v = newVector(keepAsText ? DataType.STRING : declared,
                    schema.field(col).name());
            try {
                v.setInitialCapacity(capacity);
                v.allocateNew();
            } catch (RuntimeException e) {
                v.close();
                throw e;
            }
            asText[col] = keepAsText;
            vectors.set(col, v);
            // Nulls written before the representation was known belong to this vector now.
            NullBitmap pending = pendingNulls[col];
            if (pending != null) {
                for (int r = 0; r < pending.size(); r++) {
                    if (pending.isNull(r)) {
                        ArrowRowModel.setNull(v, keepAsText ? DataType.STRING : declared, r);
                    }
                }
                pendingNulls[col] = null;
            }
            return v;
        }

        /**
         * Replaces a column's typed vector with a text one, carrying over what it holds.
         *
         * Reached when a value arrives as text after the column settled on numbers. The rows
         * already written are rendered into the new vector and the old one is released.
         */
        private VarCharVector convertToText(int col, FieldVector typed) {
            DataType declared = schema.field(col).type();
            VarCharVector text = (VarCharVector) newVector(DataType.STRING,
                    schema.field(col).name());
            try {
                text.setInitialCapacity(capacity);
                text.allocateNew();
                for (int r = 0; r < filled[col]; r++) {
                    if (typed.isNull(r)) {
                        text.setNull(r);
                        continue;
                    }
                    String rendered = switch (declared) {
                        case INT -> Integer.toString(((IntVector) typed).get(r));
                        case LONG -> java.lang.Long.toString(((BigIntVector) typed).get(r));
                        case DOUBLE -> java.lang.Double.toString(((Float8Vector) typed).get(r));
                        case BOOLEAN -> java.lang.Boolean.toString(((BitVector) typed).get(r) != 0);
                        case STRING -> ((VarCharVector) typed).getObject(r).toString();
                    };
                    byte[] bytes = rendered.getBytes(StandardCharsets.UTF_8);
                    text.setSafe(r, bytes, 0, bytes.length);
                }
            } catch (RuntimeException e) {
                text.close();
                throw e;
            }
            typed.close();
            asText[col] = true;
            vectors.set(col, text);
            return text;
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
            ((VarCharVector) vector(col, true)).setSafe(row, buf, 0, bytes);
            fill(col, row);
        }

        @Override
        public void setInt(int col, int row, int value) {
            FieldVector v = vector(col, false);
            if (asText[col]) setRendered(col, row, Integer.toString(value));
            else ((IntVector) v).setSafe(row, value);
            fill(col, row);
        }

        @Override
        public void setLong(int col, int row, long value) {
            FieldVector v = vector(col, false);
            if (asText[col]) setRendered(col, row, java.lang.Long.toString(value));
            else ((BigIntVector) v).setSafe(row, value);
            fill(col, row);
        }

        @Override
        public void setDouble(int col, int row, double value) {
            FieldVector v = vector(col, false);
            if (asText[col]) setRendered(col, row, java.lang.Double.toString(value));
            else ((Float8Vector) v).setSafe(row, value);
            fill(col, row);
        }

        @Override
        public void setBoolean(int col, int row, boolean value) {
            FieldVector v = vector(col, false);
            if (asText[col]) setRendered(col, row, java.lang.Boolean.toString(value));
            else ((BitVector) v).setSafe(row, value ? 1 : 0);
            fill(col, row);
        }

        /**
         * Writes a number into a column that settled on text.
         *
         * The reverse of keeping a reader's text: this column holds text already, so the value
         * is rendered to match rather than stored in a vector of the wrong type.
         */
        private void setRendered(int col, int row, String rendered) {
            byte[] buf = asciiBuffer(Utf8.maxEncodedLength(rendered.length()));
            int bytes = Utf8.encode(rendered, 0, rendered.length(), buf);
            ((VarCharVector) vectors.get(col)).setSafe(row, buf, 0, bytes);
        }

        /** Records how far a column has been written, for a conversion that has to redo it. */
        /**
         * Copies a text cell from another Arrow vector, vector to vector, in one copy. False when
         * the column does not hold text, and the caller copies it some other way.
         */
        boolean copyText(int col, int row, VarCharVector from, int fromRow) {
            if (!cellWrites) startCellWrites();
            if (schema.field(col).type() != DataType.STRING && vectors.get(col) != null && !asText[col]) {
                return false;
            }
            VarCharVector target = (VarCharVector) vector(col, true);
            target.copyFromSafe(fromRow, row, from);
            fill(col, row);
            return true;
        }

        @Override
        public boolean copyPickedColumn(int col, ColumnVector a, ColumnVector b, int[] picks,
                                        int from, int count, int dstFrom) {
            if (from >= count) return true;
            if (!cellWrites) startCellWrites();
            FieldVector va = ArrowColumns.vectorOf(a);
            FieldVector vb = ArrowColumns.vectorOf(b);
            ArrowColumns.Raw ra = ArrowColumns.rawOf(a);
            ArrowColumns.Raw rb = ArrowColumns.rawOf(b);
            if (va == null || vb == null || ra == null || rb == null
                    || va.getMinorType() != vb.getMinorType()) {
                return false;
            }
            boolean text = va instanceof VarCharVector;
            if (!text && !(va instanceof IntVector || va instanceof BigIntVector || va instanceof Float8Vector)) {
                return false;
            }
            FieldVector existing = vectors.get(col);
            if (existing != null && existing.getMinorType() != va.getMinorType()) return false;
            if (existing == null && !text && va.getMinorType() != newVectorType(col)) return false;
            FieldVector target = vector(col, text);
            if (target.getMinorType() != va.getMinorType()) return false;
            if (text) copyPickedText((VarCharVector) target, ra, rb, picks, from, count, dstFrom);
            else copyPickedFixed(target, ra, rb, picks, from, count, dstFrom,
                    va instanceof IntVector ? 4 : 8);
            int last = dstFrom + count - 1;
            if (last >= filled[col]) filled[col] = last + 1;
            return true;
        }

        /** The Arrow type a column gets when its first value is a number of its declared type. */
        private org.apache.arrow.vector.types.Types.MinorType newVectorType(int col) {
            return switch (schema.field(col).type()) {
                case INT -> org.apache.arrow.vector.types.Types.MinorType.INT;
                case LONG -> org.apache.arrow.vector.types.Types.MinorType.BIGINT;
                case DOUBLE -> org.apache.arrow.vector.types.Types.MinorType.FLOAT8;
                case BOOLEAN -> org.apache.arrow.vector.types.Types.MinorType.BIT;
                case STRING -> org.apache.arrow.vector.types.Types.MinorType.VARCHAR;
            };
        }

        /** Fixed-width values, {@code width} bytes each, and their null bits, a pick at a time. */
        private void copyPickedFixed(FieldVector target, ArrowColumns.Raw ra, ArrowColumns.Raw rb,
                                     int[] picks, int from, int count, int dstFrom, int width) {
            if (ArrowColumns.Raw.UNCHECKED) {
                // By address, a run of consecutive rows of one side in one copy; see
                // copyPickedTextUnchecked.
                long validity = target.getValidityBuffer().memoryAddress();
                long data = target.getDataBuffer().memoryAddress();
                int i = from;
                while (i < count) {
                    int pick = picks[i];
                    ArrowColumns.Raw src = pick < 0 ? rb : ra;
                    int row = pick & Integer.MAX_VALUE;
                    if (src.isNull(row)) {
                        putBit(validity, dstFrom + i, false);
                        i++;
                        continue;
                    }
                    int j = i;
                    while (j + 1 < count && picks[j + 1] == picks[j] + 1
                            && !src.isNull(picks[j + 1] & Integer.MAX_VALUE)) {
                        j++;
                    }
                    src.copyTo(row * width, data + (long) (dstFrom + i) * width, (j - i + 1) * width);
                    for (int k = i; k <= j; k++) putBit(validity, dstFrom + k, true);
                    i = j + 1;
                }
                return;
            }
            java.lang.foreign.MemorySegment validity = ArrowColumns.Raw.view(target.getValidityBuffer());
            java.lang.foreign.MemorySegment data = ArrowColumns.Raw.view(target.getDataBuffer());
            for (int i = from; i < count; i++) {
                int pick = picks[i];
                ArrowColumns.Raw src = pick < 0 ? rb : ra;
                int row = pick & Integer.MAX_VALUE;
                int dst = dstFrom + i;
                if (src.isNull(row)) {
                    clearBit(validity, dst);
                    continue;
                }
                setBit(validity, dst);
                java.lang.foreign.MemorySegment.copy(src.data, (long) row * width, data, (long) dst * width, width);
            }
        }

        /** Text values: their bytes laid end to end after what the column holds, and offsets. */
        private void copyPickedText(VarCharVector target, ArrowColumns.Raw ra, ArrowColumns.Raw rb,
                                    int[] picks, int from, int count, int dstFrom) {
            int first = dstFrom + from;
            // Rows before this stretch that nothing wrote are empty; their offsets are filled in.
            target.fillEmpties(first);
            int start = target.getStartOffset(first);
            boolean nullFree = ra.nullFree && rb.nullFree;
            long total = 0;
            for (int i = from; i < count; i++) {
                int pick = picks[i];
                ArrowColumns.Raw src = pick < 0 ? rb : ra;
                int row = pick & Integer.MAX_VALUE;
                // A null's offsets enclose nothing, so it adds nothing either way.
                if (nullFree || !src.isNull(row)) total += src.end(row) - src.start(row);
            }
            while (target.getDataBuffer().capacity() < start + total) target.reallocDataBuffer();
            if (ArrowColumns.Raw.UNCHECKED && nullFree) {
                copyPickedTextNullFree(target, ra, rb, picks, from, count, dstFrom, start);
                return;
            }
            if (ArrowColumns.Raw.UNCHECKED) {
                copyPickedTextUnchecked(target, ra, rb, picks, from, count, dstFrom, start);
                return;
            }
            java.lang.foreign.MemorySegment validity = ArrowColumns.Raw.view(target.getValidityBuffer());
            java.lang.foreign.MemorySegment offsets = ArrowColumns.Raw.view(target.getOffsetBuffer());
            java.lang.foreign.MemorySegment data = ArrowColumns.Raw.view(target.getDataBuffer());
            int at = start;
            for (int i = from; i < count; i++) {
                int pick = picks[i];
                ArrowColumns.Raw src = pick < 0 ? rb : ra;
                int row = pick & Integer.MAX_VALUE;
                int dst = dstFrom + i;
                if (src.isNull(row)) {
                    clearBit(validity, dst);
                } else {
                    int s = src.start(row);
                    int len = src.end(row) - s;
                    java.lang.foreign.MemorySegment.copy(src.data, s, data, at, len);
                    at += len;
                    setBit(validity, dst);
                }
                offsets.set(OFFSET, 4L * (dst + 1), at);
            }
            target.setLastSet(dstFrom + count - 1);
        }

        /**
         * {@link #copyPickedText} by address, when Arrow's own bounds checks are off
         * ({@link ArrowColumns.Raw#UNCHECKED}) — the data buffer has already been grown to hold
         * the stretch. A checked segment copy per value cost a check per byte, which for short
         * cells was most of the copy. Picks that are consecutive rows of one side, none of them
         * null, lie end to end in its buffer and are copied in one go: the whole of a stretch
         * where one input is ahead of the other.
         */
        private void copyPickedTextUnchecked(VarCharVector target, ArrowColumns.Raw ra,
                                             ArrowColumns.Raw rb, int[] picks, int from, int count,
                                             int dstFrom, int start) {
            long validity = target.getValidityBuffer().memoryAddress();
            long offsets = target.getOffsetBuffer().memoryAddress();
            long data = target.getDataBuffer().memoryAddress();
            int at = start;
            int i = from;
            while (i < count) {
                int pick = picks[i];
                ArrowColumns.Raw src = pick < 0 ? rb : ra;
                int row = pick & Integer.MAX_VALUE;
                if (src.isNull(row)) {
                    int dst = dstFrom + i;
                    putBit(validity, dst, false);
                    org.apache.arrow.memory.util.MemoryUtil.putInt(offsets + 4L * (dst + 1), at);
                    i++;
                    continue;
                }
                int j = i;
                while (j + 1 < count && picks[j + 1] == picks[j] + 1
                        && !src.isNull((picks[j + 1]) & Integer.MAX_VALUE)) {
                    j++;
                }
                int s = src.start(row);
                int lastRow = picks[j] & Integer.MAX_VALUE;
                src.copyTo(s, data + at, src.end(lastRow) - s);
                for (int k = i; k <= j; k++) {
                    int dst = dstFrom + k;
                    putBit(validity, dst, true);
                    int end = at + src.end(picks[k] & Integer.MAX_VALUE) - s;
                    org.apache.arrow.memory.util.MemoryUtil.putInt(offsets + 4L * (dst + 1), end);
                }
                at += src.end(lastRow) - s;
                i = j + 1;
            }
            target.setLastSet(dstFrom + count - 1);
        }

        /**
         * {@link #copyPickedTextUnchecked} when neither side has a null: nothing to look up per
         * value, and the stretch's null bits are set together at the end. Picks that alternate
         * between the sides — every row of a merge tying with the other input's — are a copy and
         * an offset each.
         */
        private void copyPickedTextNullFree(VarCharVector target, ArrowColumns.Raw ra,
                                            ArrowColumns.Raw rb, int[] picks, int from, int count,
                                            int dstFrom, int start) {
            long offsets = target.getOffsetBuffer().memoryAddress() + 4L * (dstFrom + 1);
            long data = target.getDataBuffer().memoryAddress();
            int at = start;
            int i = from;
            while (i < count) {
                int pick = picks[i];
                ArrowColumns.Raw src = pick < 0 ? rb : ra;
                int s = src.start(pick & Integer.MAX_VALUE);
                // A run of consecutive rows of one side lies end to end: one copy for the run.
                int j = i;
                while (j + 1 < count && picks[j + 1] == picks[j] + 1) {
                    j++;
                    org.apache.arrow.memory.util.MemoryUtil.putInt(offsets + 4L * (j - 1),
                            at + src.start(picks[j] & Integer.MAX_VALUE) - s);
                }
                int e = src.end(picks[j] & Integer.MAX_VALUE);
                src.copyTo(s, data + at, e - s);
                at += e - s;
                org.apache.arrow.memory.util.MemoryUtil.putInt(offsets + 4L * j, at);
                i = j + 1;
            }
            setBits(target.getValidityBuffer().memoryAddress(), dstFrom + from, dstFrom + count);
            target.setLastSet(dstFrom + count - 1);
        }

        /** Sets bits {@code [from, to)}: whole bytes at once, the ragged ends a bit at a time. */
        private static void setBits(long bits, int from, int to) {
            int i = from;
            while (i < to && (i & 7) != 0) putBit(bits, i++, true);
            while (i + 8 <= to) {
                org.apache.arrow.memory.util.MemoryUtil.putByte(bits + (i >>> 3), (byte) 0xff);
                i += 8;
            }
            while (i < to) putBit(bits, i++, true);
        }

        private static void putBit(long bits, int i, boolean set) {
            long a = bits + (i >>> 3);
            byte b = org.apache.arrow.memory.util.MemoryUtil.getByte(a);
            int mask = 1 << (i & 7);
            org.apache.arrow.memory.util.MemoryUtil.putByte(a, (byte) (set ? b | mask : b & ~mask));
        }

        private static final java.lang.foreign.ValueLayout.OfInt OFFSET =
                java.lang.foreign.ValueLayout.JAVA_INT_UNALIGNED.withOrder(java.nio.ByteOrder.LITTLE_ENDIAN);

        private static void setBit(java.lang.foreign.MemorySegment bits, int i) {
            long at = i >>> 3;
            byte b = bits.get(java.lang.foreign.ValueLayout.JAVA_BYTE, at);
            bits.set(java.lang.foreign.ValueLayout.JAVA_BYTE, at, (byte) (b | (1 << (i & 7))));
        }

        private static void clearBit(java.lang.foreign.MemorySegment bits, int i) {
            long at = i >>> 3;
            byte b = bits.get(java.lang.foreign.ValueLayout.JAVA_BYTE, at);
            bits.set(java.lang.foreign.ValueLayout.JAVA_BYTE, at, (byte) (b & ~(1 << (i & 7))));
        }

        private void fill(int col, int row) {
            if (row >= filled[col]) filled[col] = row + 1;
        }

        @Override
        public void setNull(int col, int row) {
            if (!cellWrites) startCellWrites();
            FieldVector v = vectors.get(col);
            if (v == null) {
                // A null says nothing about how the column should be held, so it waits for a value
                // that does. A column of nothing but nulls settles on its declared type at build.
                NullBitmap pending = pendingNulls[col];
                if (pending == null) {
                    pending = new NullBitmap(capacity);
                    pendingNulls[col] = pending;
                }
                pending.setNull(row);
                return;
            }
            ArrowRowModel.setNull(v, asText[col] ? DataType.STRING : schema.field(col).type(), row);
            fill(col, row);
        }

        /**
         * Text goes in as text, whatever the column's declared type: that is what makes the parse
         * lazy. A value that cannot be parsed is therefore only rejected if something reads it as
         * a number.
         */
        @Override
        public void setFromText(int col, int row, String text) {
            if (text == null || text.isEmpty()) {
                setNull(col, row);
                return;
            }
            setString(col, row, text);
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
            // Every type takes the same route: the field's characters, as they were read.
            setAscii(col, row, line, from, to);
        }

        /**
         * Sets a value from a range of bytes. Arrow holds text as UTF-8, which is what the reader
         * already has, so the field goes to the vector as it stands — no decode, no scratch
         * buffer, and nothing examined byte by byte.
         */
        @Override
        public void setFromText(int col, int row, byte[] line, int from, int to) {
            if (from >= to) {
                setNull(col, row);
                return;
            }
            VarCharVector target = (VarCharVector) vector(col, true);
            target.setSafe(row, line, from, to - from);
            fill(col, row);
        }

        private void setAscii(int col, int row, CharSequence line, int from, int to) {
            VarCharVector target = (VarCharVector) vector(col, true);
            int len = to - from;
            byte[] buf = asciiBuffer(len);
            for (int i = 0; i < len; i++) {
                char ch = line.charAt(from + i);
                if (ch > 0x7f) {
                    // Not ASCII: encode the range in place rather than materializing it.
                    buf = asciiBuffer(Utf8.maxEncodedLength(len));
                    int bytes = Utf8.encode(line, from, to, buf);
                    target.setSafe(row, buf, 0, bytes);
                    return;
                }
                buf[i] = (byte) ch;
            }
            target.setSafe(row, buf, 0, len);
            fill(col, row);
        }

        private byte[] asciiBuffer(int len) {
            if (ascii == null || ascii.length < len) {
                ascii = new byte[Math.max(64, Integer.highestOneBit(len) << 1)];
            }
            return ascii;
        }

        /**
         * Takes a reader's line whole and lays it out at {@link #build}, a column at a time.
         *
         * Every cell of a line goes into a VarChar vector as it stands, which is what
         * {@link #setFromText(int, int, byte[], int, int)} does with it too; doing it a column at
         * a time instead of a cell at a time means each vector is sized once and filled with one
         * copy per buffer, rather than a capacity check, an offset write and a null bit per cell.
         * Only while every row so far came the same way; once a value is written a cell at a time
         * the lines held are laid out and later lines are declined.
         */
        @Override
        public boolean appendLine(int row, byte[] src, int from, int[] srcEnds, int endsAt) {
            int width = schema.size();
            if (cellWrites || row != lineRows || width == 0) return false;
            if (lineBlock == null) borrowScratch(width);
            int len = srcEnds[endsAt + width - 1] - from;
            if (lineUsed + len > lineBlock.length) {
                // Grown to what the rows so far project for the batch, as the heap model does.
                long projected = (long) (lineUsed + len) * capacity / Math.max(1, lineRows);
                long grown = Math.max(Math.max((long) lineBlock.length * 2, projected + projected / 8),
                        (long) lineUsed + len);
                lineBlock = java.util.Arrays.copyOf(lineBlock, (int) Math.min(grown, Integer.MAX_VALUE - 8));
            }
            System.arraycopy(src, from, lineBlock, lineUsed, len);
            int shift = lineUsed - from;
            // Column-major, so laying a column out reads its ends, and its starts, in order.
            for (int c = 0, at = row; c < width; c++, at += capacity) {
                lineEnds[at] = srcEnds[endsAt + c] + shift;
            }
            lineStart[row] = lineUsed;
            lineUsed += len;
            lineRows++;
            return true;
        }

        /** Called before the first value written a cell at a time: lays out any lines held. */
        private void startCellWrites() {
            cellWrites = true;
            if (lineRows > 0) layOutLines();
        }

        /**
         * Moves the lines held into vectors, a column at a time: the column's bytes, offsets and
         * null bits are gathered on the heap and copied into a vector sized for exactly them.
         * An empty cell is null, as a reader writing it a cell at a time has it; a column with
         * nothing but nulls waits for a value, as it would have then too.
         */
        private void layOutLines() {
            if (ArrowColumns.Raw.UNCHECKED) {
                layOutLinesUnchecked();
                return;
            }
            int width = schema.size();
            int rows = lineRows;
            // offsets[0] is never written, so stays 0.
            if (scratch.offsets == null || scratch.offsets.length < rows + 1) scratch.offsets = new int[capacity + 1];
            int[] offsets = scratch.offsets;
            int bitBytes = (rows + 7) >>> 3;
            if (scratch.bits == null || scratch.bits.length < bitBytes) scratch.bits = new byte[(capacity + 7) >>> 3];
            byte[] bits = scratch.bits;
            // No column holds more than the lines do.
            if (scratch.col == null || scratch.col.length < lineUsed) {
                scratch.col = new byte[Math.max(1 << 12, Math.max(lineUsed, lineBlock.length))];
            }
            byte[] data = scratch.col;
            for (int c = 0; c < width; c++) {
                java.util.Arrays.fill(bits, 0, bitBytes, (byte) 0);
                int ends = c * capacity;
                int prev = ends - capacity;
                int at = 0;
                int present = 0;
                for (int r = 0; r < rows; r++) {
                    int start = c == 0 ? lineStart[r] : lineEnds[prev + r] + 1;
                    int len = lineEnds[ends + r] - start;
                    if (len > 0) {
                        System.arraycopy(lineBlock, start, data, at, len);
                        at += len;
                        bits[r >>> 3] |= (byte) (1 << (r & 7));
                        present++;
                    }
                    offsets[r + 1] = at;
                }
                if (present == 0) {
                    NullBitmap pending = new NullBitmap(capacity);
                    for (int r = 0; r < rows; r++) pending.setNull(r);
                    pendingNulls[c] = pending;
                    continue;
                }
                DataType declared = schema.field(c).type();
                VarCharVector v = (VarCharVector) newVector(DataType.STRING, schema.field(c).name());
                try {
                    v.allocateNew(at, Math.max(capacity, rows));
                    java.lang.foreign.MemorySegment.copy(data, 0,
                            ArrowColumns.Raw.view(v.getDataBuffer()), java.lang.foreign.ValueLayout.JAVA_BYTE, 0, at);
                    java.lang.foreign.MemorySegment.copy(offsets, 0,
                            ArrowColumns.Raw.view(v.getOffsetBuffer()), OFFSET, 0, rows + 1);
                    java.lang.foreign.MemorySegment.copy(bits, 0,
                            ArrowColumns.Raw.view(v.getValidityBuffer()), java.lang.foreign.ValueLayout.JAVA_BYTE, 0,
                            bitBytes);
                    v.setLastSet(rows - 1);
                } catch (RuntimeException e) {
                    v.close();
                    throw e;
                }
                asText[c] = declared != DataType.STRING;
                vectors.set(c, v);
                filled[c] = rows;
            }
            lineRows = 0;
            lineUsed = 0;
            returnScratch();
        }

        /**
         * {@link #layOutLines} straight into the vectors, when Arrow's own bounds checks are off
         * ({@link ArrowColumns.Raw#UNCHECKED}). A first pass over a column's cell ends sizes it;
         * the second writes each cell, its offset and its null bit where they go. Gathering the
         * column on the heap first cost a second copy of every byte, and a call to
         * {@code System.arraycopy} per cell, which for a cell of a few bytes was most of the copy;
         * here a cell is moved eight bytes at a time.
         */
        private void layOutLinesUnchecked() {
            int width = schema.size();
            int rows = lineRows;
            byte[] block = lineBlock;
            for (int c = 0; c < width; c++) {
                int ends = c * capacity;
                int prev = ends - capacity;
                long total = 0;
                int present = 0;
                for (int r = 0; r < rows; r++) {
                    int start = c == 0 ? lineStart[r] : lineEnds[prev + r] + 1;
                    int len = lineEnds[ends + r] - start;
                    total += len;
                    if (len > 0) present++;
                }
                if (present == 0) {
                    NullBitmap pending = new NullBitmap(capacity);
                    for (int r = 0; r < rows; r++) pending.setNull(r);
                    pendingNulls[c] = pending;
                    continue;
                }
                DataType declared = schema.field(c).type();
                VarCharVector v = (VarCharVector) newVector(DataType.STRING, schema.field(c).name());
                try {
                    // Eight bytes over, for the last cell's word copy to run into.
                    v.allocateNew(total + WORD_BYTES, Math.max(capacity, rows));
                    long data = v.getDataBuffer().memoryAddress();
                    long offsets = v.getOffsetBuffer().memoryAddress();
                    long validity = v.getValidityBuffer().memoryAddress();
                    int at = 0;
                    int bits = 0;
                    for (int r = 0; r < rows; r++) {
                        int start = c == 0 ? lineStart[r] : lineEnds[prev + r] + 1;
                        int len = lineEnds[ends + r] - start;
                        if (len > 0) {
                            copyCell(block, start, len, data + at);
                            at += len;
                            bits |= 1 << (r & 7);
                        }
                        org.apache.arrow.memory.util.MemoryUtil.putInt(offsets + 4L * (r + 1), at);
                        if ((r & 7) == 7) {
                            org.apache.arrow.memory.util.MemoryUtil.putByte(validity + (r >>> 3), (byte) bits);
                            bits = 0;
                        }
                    }
                    if ((rows & 7) != 0) {
                        org.apache.arrow.memory.util.MemoryUtil.putByte(validity + (rows >>> 3), (byte) bits);
                    }
                    v.setLastSet(rows - 1);
                } catch (RuntimeException e) {
                    v.close();
                    throw e;
                }
                asText[c] = declared != DataType.STRING;
                vectors.set(c, v);
                filled[c] = rows;
            }
            lineRows = 0;
            lineUsed = 0;
            returnScratch();
        }

        /**
         * Takes the line arrays from this thread's free set, sized for this batch. A builder is
         * filled and built within one call of a reader, so a thread rarely has two at once; when
         * it does, the second gets new arrays.
         */
        private void borrowScratch(int width) {
            LineScratch s = FREE_SCRATCH.get();
            if (s != null) FREE_SCRATCH.remove();
            else s = new LineScratch();
            if (s.block == null || s.block.length < capacity * 16) s.block = new byte[Math.max(1 << 12, capacity * 16)];
            if (s.start == null || s.start.length < capacity) s.start = new int[capacity];
            if (s.ends == null || s.ends.length < capacity * width) s.ends = new int[capacity * width];
            scratch = s;
            lineBlock = s.block;
            lineStart = s.start;
            lineEnds = s.ends;
        }

        /** Gives the line arrays back once the lines are laid out, or the builder is dropped. */
        private void returnScratch() {
            if (scratch == null) return;
            // A block grown for one batch of very long lines is not kept for every batch after.
            scratch.block = lineBlock.length <= MAX_KEPT_LINE_BYTES ? lineBlock : null;
            if (scratch.col != null && scratch.col.length > MAX_KEPT_LINE_BYTES) scratch.col = null;
            FREE_SCRATCH.set(scratch);
            scratch = null;
            lineBlock = null;
            lineStart = null;
            lineEnds = null;
        }

        @Override
        public RecordBatch build(int rowCount) {
            if (!cellWrites) startCellWrites();
            List<ColumnVector> views = new ArrayList<>(vectors.size());
            for (int c = 0; c < vectors.size(); c++) {
                // A column nobody wrote to — all nulls — settles on its declared type here.
                FieldVector v = vector(c, false);
                v.setValueCount(rowCount);
                DataType declared = schema.field(c).type();
                views.add(asText[c]
                        ? ArrowColumns.text(declared, (VarCharVector) v)
                        : ArrowColumns.of(declared, v));
            }
            built = true;
            return new ArrowRecordBatch(schema, List.copyOf(views), rowCount,
                    List.copyOf(vectors), null);
        }

        @Override
        public void close() {
            returnScratch();
            // build() handed the buffers to the batch; only an abandoned builder frees them here.
            if (built) return;
            // A column nothing was written to has no vector yet.
            for (FieldVector v : vectors) if (v != null) v.close();
        }
    }

    /**
     * Copies {@code src[from, from + len)} to an address eight bytes at a time. The last word
     * may run past the cell: into where the next cell goes, which overwrites it, or into the
     * eight bytes kept spare past the column's end. Only reading past the end of {@code src}
     * is avoided, a byte at a time.
     */
    static void copyCell(byte[] src, int from, int len, long dst) {
        int k = 0;
        for (; k + WORD_BYTES <= len; k += WORD_BYTES) {
            org.apache.arrow.memory.util.MemoryUtil.putLong(dst + k, (long) WORD.get(src, from + k));
        }
        if (k == len) return;
        if (from + k + WORD_BYTES <= src.length) {
            org.apache.arrow.memory.util.MemoryUtil.putLong(dst + k, (long) WORD.get(src, from + k));
            return;
        }
        for (; k < len; k++) org.apache.arrow.memory.util.MemoryUtil.putByte(dst + k, src[from + k]);
    }

    private static final int WORD_BYTES = 8;

    private static final java.lang.invoke.VarHandle WORD = java.lang.invoke.MethodHandles
            .byteArrayViewVarHandle(long[].class, java.nio.ByteOrder.nativeOrder());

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
