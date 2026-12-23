package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.StringColumn;

import java.util.List;

/**
 * Text functions over whole values, as old gorpipe has them, an empty cell read as the empty
 * text and an empty answer written as an empty cell:
 * <ul>
 *   <li>{@code replace(s, a, b)}: every {@code a} in {@code s} replaced by {@code b}, as
 *       {@link String#replace(CharSequence, CharSequence)} does;</li>
 *   <li>{@code contains(s, a, ...)}: whether {@code s} contains each of the others, ignoring case;</li>
 *   <li>{@code listadd(l, x[, d])}: {@code x} added to the end of the list {@code l}, separated by
 *       {@code d} (a comma), or {@code x} alone when {@code l} is empty;</li>
 *   <li>{@code listhasany(l, m)}: whether any item of the comma-separated list {@code l} is an item
 *       of the list {@code m}, ignoring case; {@code listhasany(l, 'a', 'b', ...)} with the quoted
 *       items, each taken whole.</li>
 * </ul>
 * Case is ignored as old gorpipe ignores it, by upper-casing both sides in the default locale.
 */
public final class TextFn implements GorFunction {

    private final String name;
    /** Whether the arguments after the first are quoted, each an item taken whole. */
    private final boolean quoted;

    private TextFn(String name) {
        this(name, false);
    }

    private TextFn(String name, boolean quoted) {
        this.name = name;
        this.quoted = quoted;
    }

    /**
     * This function for a call whose arguments after the first are all quoted, or not. Old
     * gorpipe takes quoted items whole — a quoted 'a,b' is one item, where a column holding a,b
     * is a list of two — which only the call's own text shows, not the values.
     */
    public TextFn withQuotedItems(boolean quoted) {
        return quoted == this.quoted ? this : new TextFn(name, quoted);
    }

    public static TextFn replace() {
        return new TextFn("replace");
    }

    public static TextFn contains() {
        return new TextFn("contains");
    }

    public static TextFn listAdd() {
        return new TextFn("listadd");
    }

    public static TextFn listHasAny() {
        return new TextFn("listhasany");
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        int n = argTypes.size();
        UpperFn.require(switch (name) {
            case "replace" -> n == 3;
            case "listadd" -> n == 2 || n == 3;
            default -> n >= 2;
        }, name + " takes " + switch (name) {
            case "replace" -> "3 arguments";
            case "listadd" -> "2 or 3 arguments";
            default -> "2 or more arguments";
        });
        for (DataType t : argTypes) UpperFn.require(t == DataType.STRING, name + " takes text");
        return name.equals("replace") || name.equals("listadd") ? DataType.STRING : DataType.BOOLEAN;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        return switch (name) {
            case "replace", "listadd" -> text(args, rowCount);
            default -> test(args, rowCount);
        };
    }

    private ColumnVector text(List<ColumnVector> args, int rowCount) {
        String[] out = new String[rowCount];
        NullBitmap nulls = new NullBitmap(rowCount);
        for (int i = 0; i < rowCount; i++) {
            String s = textOf(args.get(0), i);
            String a = textOf(args.get(1), i);
            String r;
            if (name.equals("replace")) {
                r = s.replace(a, textOf(args.get(2), i));
            } else {
                r = s.isEmpty() ? a : s + (args.size() == 3 ? textOf(args.get(2), i) : ",") + a;
            }
            if (r.isEmpty()) nulls.setNull(i);
            else out[i] = r;
        }
        return new StringColumn(out, nulls);
    }

    private ColumnVector test(List<ColumnVector> args, int rowCount) {
        boolean[] out = new boolean[rowCount];
        int others = args.size() - 1;
        // Quoted items are the same on every row: upper-cased once.
        String[] given = null;
        if (quoted && rowCount > 0) {
            given = new String[others];
            for (int k = 0; k < others; k++) given[k] = textOf(args.get(k + 1), 0).toUpperCase();
        }
        for (int i = 0; i < rowCount; i++) {
            String s = textOf(args.get(0), i).toUpperCase();
            String[] items = given != null ? given
                    : name.equals("contains") ? new String[]{textOf(args.get(1), i).toUpperCase()}
                    : textOf(args.get(1), i).toUpperCase().split(",", -1);
            out[i] = name.equals("contains") ? containsAll(s, items) : hasAny(s.split(",", -1), items);
        }
        return new BooleanColumn(out);
    }

    private static boolean containsAll(String s, String[] items) {
        for (String item : items) if (!s.contains(item)) return false;
        return true;
    }

    private static boolean hasAny(String[] list, String[] items) {
        for (String x : list) {
            for (String item : items) if (x.equals(item)) return true;
        }
        return false;
    }

    private static String textOf(ColumnVector v, int i) {
        if (v.isNull(i)) return "";
        String s = v.getString(i);
        return s == null ? "" : s;
    }
}
