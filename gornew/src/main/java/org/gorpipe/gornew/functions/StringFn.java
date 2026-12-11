package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.IntColumn;
import org.gorpipe.gornew.api.NullBitmap;
import org.gorpipe.gornew.api.StringColumn;

import java.math.BigInteger;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Text functions as old gorpipe has them, an empty cell read as the empty text and an empty answer
 * written as an empty cell:
 * <ul>
 *   <li>{@code trim(s)}: {@code s} without leading or trailing white space, as
 *       {@link String#trim()} has it;</li>
 *   <li>{@code left(s, n)} and {@code right(s, n)}: the first or last {@code n} characters, or all
 *       of {@code s} when it is shorter; old gorpipe fails on a negative {@code n}, and so does
 *       this;</li>
 *   <li>{@code posof(s, a)}: where {@code a} first starts in {@code s}, from 0, or -1;</li>
 *   <li>{@code md5(s)}: the MD5 digest of {@code s}'s bytes, as a signed number's magnitude written
 *       in base 26, as old gorpipe writes it;</li>
 *   <li>{@code decode(s, 'k1,v1,k2,v2[,else]')}: the value paired with {@code s}, the last item
 *       when there is one left over and nothing matches, or else {@code s}. The items are trimmed,
 *       {@code s} is not, and a later pair for the same key wins.</li>
 * </ul>
 */
public final class StringFn implements GorFunction {

    private final String name;

    private StringFn(String name) {
        this.name = name;
    }

    public static StringFn trim() {
        return new StringFn("trim");
    }

    public static StringFn left() {
        return new StringFn("left");
    }

    public static StringFn right() {
        return new StringFn("right");
    }

    public static StringFn posOf() {
        return new StringFn("posof");
    }

    public static StringFn md5() {
        return new StringFn("md5");
    }

    public static StringFn decode() {
        return new StringFn("decode");
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        int n = argTypes.size();
        switch (name) {
            case "trim", "md5" -> UpperFn.require(n == 1 && argTypes.get(0) == DataType.STRING,
                    name + " takes text");
            case "left", "right" -> UpperFn.require(n == 2 && argTypes.get(0) == DataType.STRING
                    && argTypes.get(1) == DataType.INT, name + " takes text and a whole number");
            default -> UpperFn.require(n == 2 && argTypes.get(0) == DataType.STRING
                    && argTypes.get(1) == DataType.STRING, name + " takes two texts");
        }
        return name.equals("posof") ? DataType.INT : DataType.STRING;
    }

    @Override
    public boolean mayFail(List<DataType> argTypes) {
        return name.equals("left") || name.equals("right");
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        if (name.equals("posof")) {
            int[] out = new int[rowCount];
            for (int i = 0; i < rowCount; i++) out[i] = textOf(args.get(0), i).indexOf(textOf(args.get(1), i));
            return new IntColumn(out);
        }
        Map<String, String> map = null;
        String otherwise = null;
        if (name.equals("decode") && rowCount > 0) {
            // Old gorpipe reads the map once, from the first row.
            String[] items = textOf(args.get(1), 0).split(",", -1);
            if (items.length < 2) {
                throw new IllegalArgumentException(
                        "The map parameter needs at least two values. Example: ...|calc x DECODE(col,'a,1')");
            }
            map = new HashMap<>();
            for (int k = 0; k + 1 < items.length; k += 2) map.put(items[k].trim(), items[k + 1].trim());
            if (items.length % 2 == 1) otherwise = items[items.length - 1].trim();
        }
        MessageDigest digest = name.equals("md5") ? md5Digest() : null;
        String[] out = new String[rowCount];
        NullBitmap nulls = new NullBitmap(rowCount);
        for (int i = 0; i < rowCount; i++) {
            String s = textOf(args.get(0), i);
            String r = switch (name) {
                case "trim" -> s.trim();
                case "left" -> s.substring(0, Math.min(count(args.get(1), i), s.length()));
                case "right" -> s.substring(Math.max(0, s.length() - count(args.get(1), i)));
                case "md5" -> new BigInteger(digest.digest(s.getBytes(Charset.defaultCharset()))).abs().toString(26);
                default -> {
                    String v = map.get(s);
                    yield v != null ? v : otherwise != null ? otherwise : s;
                }
            };
            if (r.isEmpty()) nulls.setNull(i);
            else out[i] = r;
        }
        return new StringColumn(out, nulls);
    }

    /** A LEFT or RIGHT count, which old gorpipe fails on when it is negative. */
    private int count(ColumnVector v, int i) {
        int n = v.isNull(i) ? 0 : v.getInt(i);
        if (n < 0) throw new IllegalArgumentException(name + " takes a count of 0 or more, not " + n);
        return n;
    }

    private static MessageDigest md5Digest() {
        try {
            return MessageDigest.getInstance("MD5");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("MD5 is not available", e);
        }
    }

    private static String textOf(ColumnVector v, int i) {
        if (v.isNull(i)) return "";
        String s = v.getString(i);
        return s == null ? "" : s;
    }
}
