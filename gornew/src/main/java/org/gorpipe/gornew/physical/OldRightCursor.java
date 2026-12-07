package org.gorpipe.gornew.physical;

import org.gorpipe.gornew.api.*;

import java.util.*;

/**
 * The right side as old gorpipe's VARJOIN and JOIN read it: through a source that caches the row
 * after the last one taken, bounded to the chromosome last sought.
 *
 * Old gorpipe seeks its source back as well as forward; this cursor only reads forward. A
 * seek goes to a chromosome the left side has just reached, from a position that only grows,
 * so the rows it would read again are those already taken from later chromosomes — they stop
 * a read — and those taken from the same chromosome and left behind, which a second reading
 * would leave behind again. The first are kept aside and read again; the second are not.
 *
 * Moving to a position, unlike seeking, does not drop the cached row: it is read first, even
 * if it lies before the position.
 *
 * A right side that can be read from a position on is, at a seek, opened again there, as old
 * gorpipe's is, rather than read through to it; its rows then end with the chromosome, which
 * is where a read of them would stop. They are ended there here: a source need not stop
 * exactly at the end of a range, and a row of the next chromosome would stand in for the next
 * seek, which then never comes.
 */
final class OldRightCursor {
    private final PhysicalPlan rightPlan;
    private final ExecutionContext ctx;
    private CloseableBatchIterator it;
    private RecordBatch batch;
    private int row;
    private boolean itDone;
    /** Rows read from the source but to be read again, before the rest of it. */
    private final RowBuffer aside;
    private final ArrayDeque<Integer> front = new ArrayDeque<>();
    /** Rows taken from chromosomes after the left side's, which a seek reads again. */
    private final List<Integer> ahead = new ArrayList<>();
    /** The row at the head has been taken, and goes at the next move. */
    private boolean taken;
    /** The row at the head has been fetched, as old gorpipe caches it. */
    private boolean cached;
    /** False once a seek has found the next row on a later chromosome. */
    private boolean nextHasNext = true;
    /**
     * The chromosome the source was last opened again at, whose end is the end of its rows; null
     * while it is read from the start. A source may hand out a batch whole, rows of the next
     * chromosome and all, and then stop.
     */
    private String bound;
    /** In the batch, the first row past the bound chromosome. */
    private int boundEnd;

    OldRightCursor(PhysicalPlan rightPlan, CloseableBatchIterator it, ExecutionContext ctx) {
        this.rightPlan = rightPlan;
        this.aside = new RowBuffer(rightPlan.schema(), 64);
        this.it = it;
        this.ctx = ctx;
    }

    private boolean sourceHasRow() {
        while (true) {
            if (batch != null && row < boundEnd) return true;
            if (batch != null) {
                boolean past = boundEnd < batch.rowCount();
                batch.close();
                batch = null;
                if (past) { itDone = true; return false; }
            }
            if (itDone || !it.hasNext()) { itDone = true; return false; }
            batch = it.next();
            row = 0;
            boundEnd = boundEnd(batch);
        }
    }

    /** The first row of the batch on a chromosome after the bound one; its row count if none is. */
    private int boundEnd(RecordBatch b) {
        int n = b.rowCount();
        if (bound == null || n == 0 || b.column(0).getString(n - 1).compareTo(bound) <= 0) return n;
        int lo = 0;
        int hi = n - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (b.column(0).getString(mid).compareTo(bound) > 0) hi = mid;
            else lo = mid + 1;
        }
        return lo;
    }

    private boolean exists() { return !front.isEmpty() || sourceHasRow(); }

    private void pop() {
        if (!front.isEmpty()) front.pollFirst();
        else row++;
    }

    private void dropTaken() {
        if (taken) {
            pop();
            taken = false;
        }
        if (front.isEmpty() && ahead.isEmpty() && aside.size() > 0) aside.clear();
    }

    boolean hasNext() {
        if (!nextHasNext) return false;
        dropTaken();
        cached = exists();
        return cached;
    }

    /** Takes the head row, which stays readable until the cursor next moves. */
    void next() {
        taken = true;
        cached = false;
    }

    String chr() {
        return front.isEmpty() ? batch.column(0).getString(row) : aside.getString(0, front.peekFirst());
    }

    int pos() {
        return front.isEmpty() ? batch.column(1).getInt(row) : aside.getInt(1, front.peekFirst());
    }

    String text(int col) {
        if (front.isEmpty()) return text(batch.column(col), row);
        int r = front.peekFirst();
        if (aside.isNull(col, r)) return "";
        String s = aside.getString(col, r);
        return s == null ? "" : s;
    }

    /** The head row's cell read as a whole number, as old gorpipe reads a segment's stop. */
    int intAt(int col) {
        if (front.isEmpty()) {
            ColumnVector v = batch.column(col);
            if (!v.isNull(row) && v.type() == DataType.INT) return v.getInt(row);
        } else if (!aside.isNull(col, front.peekFirst()) && aside.schema().field(col).type() == DataType.INT) {
            return aside.getInt(col, front.peekFirst());
        }
        String s = text(col);
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Illegal stop position in column #" + (col + 1)
                    + " in the JOIN right-source: '" + s + "'", e);
        }
    }

    int copyInto(RowBuffer dst) {
        return front.isEmpty() ? dst.addRow(batch, row) : dst.copyRowFrom(aside, front.peekFirst());
    }

    /** Keeps the taken row, from a later chromosome than the left side's, for a seek to read again. */
    void keepAhead() {
        ahead.add(front.isEmpty() ? aside.addRow(batch, row) : front.peekFirst());
    }

    void seek(String chr, int pos) {
        CloseableBatchIterator from = rightPlan.executeFrom(ctx, chr, pos);
        if (from != null) {
            // Read again from the source, as old gorpipe's seek does: nothing read before
            // stays. A source may start a little before the position — a block's worth —
            // and those rows are skipped below, as any are.
            if (batch != null) { batch.close(); batch = null; }
            it.close();
            it = from;
            bound = chr;
            itDone = false;
            taken = false;
            front.clear();
            ahead.clear();
            aside.clear();
        } else {
            dropTaken();
            for (int k = ahead.size() - 1; k >= 0; k--) front.addFirst(ahead.get(k));
            ahead.clear();
        }
        cached = false;
        skipBefore(chr, pos);
        nextHasNext = true;
        if (!exists()) {
            nextHasNext = false;
        } else {
            cached = true;
            if (chr().compareTo(chr) > 0) nextHasNext = false;
        }
    }

    void moveToPosition(String chr, int pos) {
        dropTaken();
        if (cached && exists()) {
            int head;
            if (!front.isEmpty()) {
                head = front.pollFirst();
            } else {
                head = aside.addRow(batch, row);
                row++;
            }
            skipBefore(chr, pos);
            front.addFirst(head);
        } else {
            skipBefore(chr, pos);
        }
    }

    private void skipBefore(String chr, int pos) {
        while (exists()) {
            int c = chr().compareTo(chr);
            if (c < 0 || (c == 0 && pos() < pos)) pop();
            else break;
        }
    }

    void close() {
        if (batch != null) { batch.close(); batch = null; }
        it.close();
    }

    /** A cell's text, empty for a null. */
    static String text(ColumnVector v, int row) {
        if (v.isNull(row)) return "";
        String s = v.getString(row);
        return s == null ? "" : s;
    }
}
