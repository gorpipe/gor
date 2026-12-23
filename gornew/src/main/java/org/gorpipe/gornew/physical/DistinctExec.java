package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.CloseableBatchIterator;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.ExecutionContext;
import org.gorpipe.gornew.api.RecordBatch;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.Utf8Bytes;
import org.gorpipe.gornew.api.kernels.Kernels;
import org.gorpipe.gornew.api.kernels.RenderKernel;

import java.util.Arrays;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * DISTINCT: drops each row whose text has already been seen at its position.
 *
 * Old gorpipe compares rows by their whole text — the line it would write — and keeps the distinct
 * ones of a chromosome and position in the order first seen. That is the input with its repeats
 * left out, so this is a filter: the rows that stay are passed on as a selection over their batch,
 * untouched, and only the text of the current position is remembered. A position usually holds a
 * row or two, so its rows are compared one by one until there are enough of them to be worth a
 * hash table.
 *
 * Input that is not ordered by position — NOR — is one position throughout, as it is in old
 * gorpipe, so a repeat anywhere is dropped, and every distinct row is remembered.
 */
public final class DistinctExec implements PhysicalPlan {
    private final PhysicalPlan input;
    private final AtomicLong rowsOut = new AtomicLong();

    public DistinctExec(PhysicalPlan input) {
        this.input = input;
    }

    @Override
    public Schema schema() {
        return input.schema();
    }

    @Override
    public CloseableBatchIterator execute(ExecutionContext ctx) {
        CloseableBatchIterator inner = input.execute(ctx);
        RenderKernel render = ctx.rowModel().kernel(RenderKernel.class).orElseGet(Kernels::genericRender);
        boolean byPosition = input.schema().genomicOrdered() && input.schema().size() >= 2;
        return new CloseableBatchIterator() {
            final RowText text = new RowText(render);
            final RunSet seen = new RunSet();
            byte[] runChrom = new byte[0];
            int runChromLength = -1;
            int runPos;
            RecordBatch pending;

            @Override
            public boolean hasNext() {
                while (pending == null && inner.hasNext()) pending = filter(inner.next());
                return pending != null;
            }

            @Override
            public RecordBatch next() {
                if (!hasNext()) throw new NoSuchElementException();
                RecordBatch b = pending;
                pending = null;
                rowsOut.addAndGet(b.rowCount());
                return b;
            }

            /** The batch's rows not seen before, or null when there are none. */
            private RecordBatch filter(RecordBatch b) {
                int n = b.rowCount();
                int[] keep = new int[n];
                int kept = 0;
                for (int r = 0; r < n; r++) {
                    text.of(b, r);
                    if (byPosition) startRunIfMoved(text.bytes(), text.from(), text.length());
                    if (seen.add(text.bytes(), text.from(), text.length())) keep[kept++] = r;
                }
                if (kept == n) return b;
                if (kept == 0) {
                    b.close();
                    return null;
                }
                return SelectionVectorBatch.of(b, keep, kept);
            }

            /**
             * Forgets the rows seen when the row's chromosome or position differs from the run's.
             * The position is compared as a number, as old gorpipe compares it.
             */
            private void startRunIfMoved(byte[] row, int from, int length) {
                int end = from + length;
                int tab = from;
                while (tab < end && row[tab] != '\t') tab++;
                int pos = 0;
                for (int i = tab + 1; i < end && row[i] != '\t'; i++) {
                    int digit = row[i] - '0';
                    if (digit < 0 || digit > 9) break;
                    pos = pos * 10 + digit;
                }
                int chromLength = tab - from;
                if (chromLength == runChromLength && pos == runPos
                        && Arrays.equals(row, from, tab, runChrom, 0, chromLength)) {
                    return;
                }
                seen.clear();
                if (runChrom.length < chromLength) runChrom = new byte[Math.max(16, chromLength)];
                System.arraycopy(row, from, runChrom, 0, chromLength);
                runChromLength = chromLength;
                runPos = pos;
            }

            @Override
            public void close() {
                if (pending != null) {
                    pending.close();
                    pending = null;
                }
                inner.close();
            }
        };
    }

    /**
     * A row's text, as the sink would write it without the newline: the line itself where the
     * batch keeps lines, otherwise its cells rendered and tab-joined.
     */
    static final class RowText {
        private final RenderKernel render;
        private final StringBuilder scratch = new StringBuilder();
        private byte[] buf = new byte[256];
        private byte[] bytes;
        private int from;
        private int length;

        RowText(RenderKernel render) {
            this.render = render;
        }

        void of(RecordBatch b, int r) {
            if (LineRows.has(b)) {
                bytes = LineRows.block(b);
                from = LineRows.rowStart(b, r);
                length = LineRows.cellEnd(b, b.schema().size() - 1, r) - from;
                return;
            }
            int p = 0;
            int cols = b.schema().size();
            for (int c = 0; c < cols; c++) {
                if (c > 0) {
                    ensure(p + 1);
                    buf[p++] = '\t';
                }
                ColumnVector v = b.column(c);
                if (v.isNull(r)) continue;
                if (v.holdsText()) {
                    ensure(p + v.byteLength(r));
                    p += v.copyBytes(r, buf, p);
                    continue;
                }
                ensure(p + render.upperBound(v, r));
                int written = render.render(v, r, buf, p);
                if (written == RenderKernel.DECLINED) {
                    scratch.setLength(0);
                    v.appendTo(scratch, r);
                    ensure(p + Utf8Bytes.maxEncodedLength(scratch.length()));
                    written = Utf8Bytes.encode(scratch, 0, scratch.length(), buf, p);
                }
                p += written;
            }
            bytes = buf;
            from = 0;
            length = p;
        }

        byte[] bytes() {
            return bytes;
        }

        int from() {
            return from;
        }

        int length() {
            return length;
        }

        private void ensure(int needed) {
            if (needed > buf.length) buf = Arrays.copyOf(buf, Math.max(needed, buf.length * 2));
        }
    }

    /**
     * The texts seen at the current position, stored end to end in one buffer that is reused from
     * one position to the next. Compared one by one while there are few; past {@link #LINEAR}, an
     * open-addressing table of their indexes is kept as well.
     */
    static final class RunSet {
        private static final int LINEAR = 16;
        private byte[] data = new byte[4096];
        private int used;
        private int[] start = new int[32];
        private int[] length = new int[32];
        private int[] hash = new int[32];
        private int count;
        /** Index + 1 of each stored text, by hash; null while there are few. */
        private int[] table;

        void clear() {
            used = 0;
            count = 0;
            table = null;
        }

        /** Remembers the text; false when it was already there. */
        boolean add(byte[] b, int from, int len) {
            int h = 1;
            for (int i = from; i < from + len; i++) h = 31 * h + b[i];
            if (table == null) {
                for (int i = 0; i < count; i++) {
                    if (hash[i] == h && same(i, b, from, len)) return false;
                }
            } else {
                int mask = table.length - 1;
                for (int slot = mix(h) & mask; table[slot] != 0; slot = (slot + 1) & mask) {
                    int i = table[slot] - 1;
                    if (hash[i] == h && same(i, b, from, len)) return false;
                }
            }
            store(b, from, len, h);
            return true;
        }

        private boolean same(int i, byte[] b, int from, int len) {
            return length[i] == len && Arrays.equals(data, start[i], start[i] + len, b, from, from + len);
        }

        private void store(byte[] b, int from, int len, int h) {
            if (used + len > data.length) data = Arrays.copyOf(data, Math.max(used + len, data.length * 2));
            if (count == start.length) {
                start = Arrays.copyOf(start, count * 2);
                length = Arrays.copyOf(length, count * 2);
                hash = Arrays.copyOf(hash, count * 2);
            }
            System.arraycopy(b, from, data, used, len);
            start[count] = used;
            length[count] = len;
            hash[count] = h;
            used += len;
            count++;
            if (table != null && count * 2 <= table.length) {
                insert(table, count - 1);
            } else if (count > LINEAR) {
                int[] grown = new int[Integer.highestOneBit(count * 4)];
                for (int i = 0; i < count; i++) insert(grown, i);
                table = grown;
            }
        }

        private void insert(int[] into, int i) {
            int mask = into.length - 1;
            int slot = mix(hash[i]) & mask;
            while (into[slot] != 0) slot = (slot + 1) & mask;
            into[slot] = i + 1;
        }

        private static int mix(int h) {
            return h ^ (h >>> 16) ^ (h >>> 7);
        }
    }

    @Override
    public List<PhysicalPlan> children() {
        return List.of(input);
    }

    @Override
    public long rowsOut() {
        return rowsOut.get();
    }

    @Override
    public String toString() {
        return "DistinctExec";
    }
}
