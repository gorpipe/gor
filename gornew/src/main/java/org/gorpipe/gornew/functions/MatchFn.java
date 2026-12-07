package org.gorpipe.gornew.functions;

import org.gorpipe.gornew.api.BooleanColumn;
import org.gorpipe.gornew.api.ColumnVector;
import org.gorpipe.gornew.api.DataType;

import java.util.List;
import java.util.regex.Pattern;

/**
 * {@code text LIKE 'pattern'}, {@code text RLIKE 'regex'} and {@code text ~ 'pattern'}, as old
 * gorpipe has them: the whole text matched against a Java regular expression. RLIKE takes the
 * pattern as it is; LIKE turns {@code *} into {@code .*} and {@code ?} into {@code .} and leaves
 * every other character as the regular expression reads it; {@code ~} does so after upper-casing
 * the pattern, and matches the text upper-cased.
 */
public final class MatchFn implements GorFunction {

    public static final String LIKE = "@like";
    public static final String RLIKE = "@rlike";
    public static final String TILDE = "@tilde";

    private final String name;

    private MatchFn(String name) {
        this.name = name;
    }

    public static MatchFn like() {
        return new MatchFn(LIKE);
    }

    public static MatchFn rlike() {
        return new MatchFn(RLIKE);
    }

    public static MatchFn tilde() {
        return new MatchFn(TILDE);
    }

    @Override
    public String name() {
        return name;
    }

    /** The regular expression old gorpipe matches with, for this function's pattern. */
    public static String regex(String fn, String pattern) {
        return switch (fn) {
            case RLIKE -> pattern;
            case TILDE -> pattern.toUpperCase().replace("*", ".*").replace("?", ".");
            default -> pattern.replace("*", ".*").replace("?", ".");
        };
    }

    @Override
    public DataType returnType(List<DataType> argTypes) {
        UpperFn.require(argTypes.size() == 2, "a match takes text and a pattern");
        UpperFn.require(argTypes.get(1) == DataType.STRING, "a match's pattern must be text");
        return DataType.BOOLEAN;
    }

    @Override
    public ColumnVector evaluate(List<ColumnVector> args, int rowCount) {
        ColumnVector x = args.get(0);
        boolean[] out = new boolean[rowCount];
        if (rowCount == 0) return new BooleanColumn(out);
        boolean upper = name.equals(TILDE);
        Pattern p = Pattern.compile(regex(name, args.get(1).getString(0)));
        for (int i = 0; i < rowCount; i++) {
            String s = x.isNull(i) ? "" : x.getString(i);
            out[i] = p.matcher(upper ? s.toUpperCase() : s).matches();
        }
        return new BooleanColumn(out);
    }
}
