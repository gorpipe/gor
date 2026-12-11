package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Field;
import org.gorpipe.gornew.api.HeapRecordBatch;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.api.StringColumn;
import org.gorpipe.gornew.physical.PhysicalExpr;

import java.util.Arrays;
import java.util.List;

/**
 * {@code listfilter(l, 'filter'[, d])}: the items of the list {@code l} for which the quoted
 * filter holds, joined by the delimiter {@code d} (a comma). The filter sees each item as
 * {@code x}, text, and its place in the list as {@code i}, counting from 1.
 *
 * The list is split as old gorpipe splits it: an empty list has no items, nor does an empty
 * delimiter's end — {@code a,} is the one item {@code a} — while an empty item between two
 * delimiters is kept; an empty delimiter makes each character an item. No item kept is an empty
 * cell.
 *
 * The filter is compiled by the planner, over {@link #ITEMS}; the items of a batch's rows are
 * worked out as a batch of their own.
 */
public final class ListFilterFn implements GorFunction {

    public static final String NAME = "listfilter";

    /** The columns the filter sees: the item, and its place in the list. */
    public static final Schema ITEMS = Schema.of(List.of(
            new Field("x", DataType.STRING), new Field("i", DataType.INT)));

    private final PhysicalExpr filter;

    public ListFilterFn() {
        this(null);
    }

    private ListFilterFn(PhysicalExpr filter) {
        this.filter = filter;
    }

    /** This function with its filter compiled, over {@link #ITEMS}. */
    public ListFilterFn withFilter(PhysicalExpr filter) {
        return new ListFilterFn(filter);
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        int n = argTypes.size();
        UpperFn.require(n == 2 || n == 3, NAME + " takes 2 or 3 arguments");
        for (DataType t : argTypes) UpperFn.require(t == DataType.STRING, NAME + " takes text");
        return DataType.STRING;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        if (filter == null) throw new IllegalStateException(NAME + " has no compiled filter");
        ColumnVector list = args.get(0);
        ColumnVector delimiters = args.size() == 3 ? args.get(2) : null;

        // Every row's items, in row order: the item, its place in its list, its row.
        String[] items = new String[Math.max(16, rowCount)];
        int[] index = new int[items.length];
        int[] owner = new int[items.length];
        int total = 0;
        for (int r = 0; r < rowCount; r++) {
            String s = textOf(list, r);
            String d = delimiters == null ? "," : textOf(delimiters, r);
            int start = 0;
            int k = 0;
            while (start < s.length()) {
                int end;
                if (d.isEmpty()) {
                    end = start + 1;
                } else {
                    int at = s.indexOf(d, start);
                    end = at < 0 ? s.length() : at;
                }
                if (total == items.length) {
                    int grown = items.length * 2;
                    items = Arrays.copyOf(items, grown);
                    index = Arrays.copyOf(index, grown);
                    owner = Arrays.copyOf(owner, grown);
                }
                items[total] = s.substring(start, end);
                index[total] = ++k;
                owner[total] = r;
                total++;
                start = end + d.length();
            }
        }

        String[] out = new String[rowCount];
        NullBitmap outNulls = new NullBitmap(rowCount);
        if (total == 0) {
            for (int r = 0; r < rowCount; r++) outNulls.setNull(r);
            return new StringColumn(out, outNulls);
        }
        // An empty item is an empty cell, as an empty cell read from a file is.
        NullBitmap itemNulls = new NullBitmap(total);
        for (int j = 0; j < total; j++) if (items[j].isEmpty()) itemNulls.setNull(j);
        ColumnVector kept = filter.evaluate(new HeapRecordBatch(ITEMS, List.of(
                new StringColumn(Arrays.copyOf(items, total), itemNulls),
                new IntColumn(Arrays.copyOf(index, total))), total));

        StringBuilder sb = new StringBuilder();
        int j = 0;
        for (int r = 0; r < rowCount; r++) {
            sb.setLength(0);
            String d = delimiters == null ? "," : textOf(delimiters, r);
            boolean any = false;
            for (; j < total && owner[j] == r; j++) {
                if (kept.isNull(j) || !kept.getBoolean(j)) continue;
                if (any) sb.append(d);
                sb.append(items[j]);
                any = true;
            }
            if (sb.isEmpty()) outNulls.setNull(r);
            else out[r] = sb.toString();
        }
        return new StringColumn(out, outNulls);
    }

    private static String textOf(ColumnVector v, int i) {
        if (v.isNull(i)) return "";
        String s = v.getString(i);
        return s == null ? "" : s;
    }
}
