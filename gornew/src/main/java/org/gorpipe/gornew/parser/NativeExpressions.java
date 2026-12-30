package org.gorpipe.gornew.parser;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Schema;
import org.gorpipe.gornew.functions.FormFn;
import org.gorpipe.gornew.functions.InFn;
import org.gorpipe.gornew.functions.ListFilterFn;
import org.gorpipe.gornew.functions.MatchFn;
import org.gorpipe.gornew.logical.BinaryExpr;
import org.gorpipe.gornew.logical.Column;
import org.gorpipe.gornew.logical.FunctionCall;
import org.gorpipe.gornew.logical.Literal;
import org.gorpipe.gornew.logical.LogicalExpr;

import java.util.Locale;
import java.util.Set;

/**
 * Whether gornew evaluates an expression as old gorpipe does.
 *
 * Only what is known to answer alike is: columns and literals, AND and OR, comparisons of two
 * numbers or two strings, arithmetic on numbers, UPPER, LOWER and LEN, SUBSTR of text with a
 * start and a stop, IF with two numbers or two texts to choose from, NOT of a condition, text
 * IN a list of quoted values, FLOAT and INT of a number or text, FLOAT of text with a number for
 * a default, ISINT and ISFLOAT of text, FORM, GFORM and EFORM of a number with a width and a
 * precision written out, text LIKE, RLIKE or ~ a quoted pattern, REPLACE, CONTAINS, LISTADD and
 * LISTHASANY of text, LISTFILTER of text with a quoted filter of the item and its place, TRIM,
 * MD5 and POSOF of text, LEFT and RIGHT of text with a count written out, DECODE of text with its
 * map written out, MIN and MAX of two numbers or two texts, and ROUND of a number. SUBSTR answers alike wherever old gorpipe answers; where old
 * gorpipe fails — a start past the stop or the end of the text — gornew cuts to what there is.
 * Anything else — another function, '+' joining text, a comparison of text with a number, a
 * quoted value with a backslash, which old gorpipe reads as an escape — is old gorpipe's, which
 * runs the CALC or WHERE when it is on the classpath.
 *
 * The choice is made in two steps. While the query is parsed the types of a source without a
 * types line are not known yet, and a column of numbers is still text, so only the expression's
 * shape is looked at ({@link #shaped}); once the types have been worked out, the types are
 * ({@link #supported}).
 */
final class NativeExpressions {

    private static final Set<String> FUNCTIONS = Set.of("upper", "lower", "len", "substr", "if", "not",
            InFn.NAME, "float", "int", "isint", "isfloat", "form", "gform", "eform",
            MatchFn.LIKE, MatchFn.RLIKE, MatchFn.TILDE, "replace", "contains", "listadd", "listhasany",
            ListFilterFn.NAME, "trim", "left", "right", "posof", "md5", "decode", "min", "max", "round");

    /** Whether the function takes this many arguments, as old gorpipe has it. */
    private static boolean arity(String fn, int n) {
        return switch (fn) {
            case "substr", "if" -> n == 3;
            case InFn.NAME -> n >= 2;
            case "float" -> n == 1 || n == 2;
            case "form", "gform", "eform" -> n == 3;
            case MatchFn.LIKE, MatchFn.RLIKE, MatchFn.TILDE -> n == 2;
            case "replace" -> n == 3;
            case "listadd", ListFilterFn.NAME -> n == 2 || n == 3;
            case "contains", "listhasany" -> n >= 2;
            case "left", "right", "posof", "decode", "min", "max" -> n == 2;
            default -> n == 1;
        };
    }

    private NativeExpressions() {}

    /** Whether the expression is made only of what gornew may evaluate as old gorpipe does. */
    static boolean shaped(LogicalExpr e) {
        return switch (e) {
            case Column c -> true;
            case Literal l -> !(l.value() instanceof String text && text.indexOf('\\') >= 0);
            case FunctionCall f -> FUNCTIONS.contains(f.name().toLowerCase(Locale.ROOT))
                    && arity(f.name().toLowerCase(Locale.ROOT), f.args().size())
                    && f.args().stream().allMatch(NativeExpressions::shaped)
                    && (!f.name().equalsIgnoreCase(ListFilterFn.NAME) || itemFilter(f) != null);
            case BinaryExpr b -> shaped(b.left()) && shaped(b.right());
            default -> false;
        };
    }

    private static boolean isWhole(DataType t) {
        return t == DataType.INT || t == DataType.LONG;
    }

    private static boolean formats(String pattern) {
        try {
            String.format(Locale.ROOT, pattern, 1.0);
            return true;
        } catch (java.util.IllegalFormatException e) {
            return false;
        }
    }

    private static boolean compiles(String regex) {
        try {
            java.util.regex.Pattern.compile(regex);
            return true;
        } catch (java.util.regex.PatternSyntaxException e) {
            return false;
        }
    }

    private static boolean numberOrText(DataType t) {
        return t.isNumeric() || t == DataType.STRING;
    }

    /** Whether a function's arguments have the types old gorpipe takes it with, as gornew does. */
    private static boolean typedAlike(FunctionCall f, Schema in) {
        String fn = f.name().toLowerCase(Locale.ROOT);
        return switch (fn) {
            case "len" -> true;
            case "not" -> f.args().get(0).resolveType(in) == DataType.BOOLEAN;
            // Two numbers or two texts to choose from; old gorpipe refuses a number and text.
            case "if" -> {
                DataType a = f.args().get(1).resolveType(in);
                DataType b = f.args().get(2).resolveType(in);
                yield f.args().get(0).resolveType(in) == DataType.BOOLEAN
                        && (a == DataType.STRING ? b == DataType.STRING : b != DataType.STRING && a.isNumeric() && b.isNumeric());
            }
            // Only text is compared: gornew holds a column of numbers as the number, not the text
            // old gorpipe compares.
            case InFn.NAME -> f.args().get(0).resolveType(in) == DataType.STRING
                    && f.args().stream().skip(1).allMatch(a -> a instanceof Literal);
            // A number or text; with a default, text and a number: old gorpipe reads the first
            // argument as text then, which gornew holds only for a column of text.
            case "float" -> f.args().size() == 1
                    ? numberOrText(f.args().get(0).resolveType(in))
                    : f.args().get(0).resolveType(in) == DataType.STRING && f.args().get(1).resolveType(in).isNumeric();
            case "int" -> numberOrText(f.args().get(0).resolveType(in));
            // Old gorpipe tests the text as written, which gornew holds only for text.
            case "isint", "isfloat" -> f.args().get(0).resolveType(in) == DataType.STRING;
            // A number with a width and a precision written as whole numbers that make a format.
            case "form", "gform", "eform" -> f.args().get(0).resolveType(in).isNumeric()
                    && f.args().get(1) instanceof Literal w && w.type() == DataType.INT
                    && f.args().get(2) instanceof Literal p && p.type() == DataType.INT
                    && formats(FormFn.pattern((Integer) w.value(), (Integer) p.value(), FormFn.conversionOf(fn)));
            // Text against a quoted pattern that makes a regular expression; old gorpipe matches a
            // column of numbers as the text written, which gornew does not hold.
            case MatchFn.LIKE, MatchFn.RLIKE, MatchFn.TILDE -> f.args().get(0).resolveType(in) == DataType.STRING
                    && f.args().get(1) instanceof Literal l && l.value() instanceof String pattern
                    && compiles(MatchFn.regex(fn, pattern));
            // Text only: old gorpipe reads a column of numbers as the text written, which gornew
            // does not hold. Past two arguments, the items are quoted, as old gorpipe has them.
            case "replace", "listadd" -> f.args().stream().allMatch(a -> a.resolveType(in) == DataType.STRING);
            case "contains", "listhasany" -> f.args().stream().allMatch(a -> a.resolveType(in) == DataType.STRING)
                    && (f.args().size() == 2 || f.args().stream().skip(1).allMatch(a -> a instanceof Literal));
            // Text, with a filter that sees only the item and its place, as gornew evaluates it as
            // old gorpipe does and cannot fail on an item. A column named as either is left to old
            // gorpipe, which the filter's x or i could mean.
            case ListFilterFn.NAME -> {
                LogicalExpr filter = itemFilter(f);
                yield f.args().stream().allMatch(a -> a.resolveType(in) == DataType.STRING)
                        && in.indexOf("x") < 0 && in.indexOf("i") < 0
                        && filter != null && supported(filter, ListFilterFn.ITEMS)
                        && filter.resolveType(ListFilterFn.ITEMS) == DataType.BOOLEAN
                        && !has(filter, x -> mayFail(x, ListFilterFn.ITEMS));
            }
            // Text, as old gorpipe reads a column of numbers as the text written. LEFT and RIGHT
            // with a count written out, which old gorpipe fails on when it is negative; DECODE with
            // its map written out, of at least two items, which old gorpipe refuses otherwise.
            case "trim", "md5", "posof" -> f.args().stream().allMatch(a -> a.resolveType(in) == DataType.STRING);
            case "left", "right" -> f.args().get(0).resolveType(in) == DataType.STRING
                    && f.args().get(1) instanceof Literal n && n.value() instanceof Integer count && count >= 0;
            case "decode" -> f.args().get(0).resolveType(in) == DataType.STRING
                    && f.args().get(1) instanceof Literal m && m.value() instanceof String map
                    && map.split(",", -1).length >= 2;
            // Two texts or two numbers; old gorpipe refuses a number and text.
            case "min", "max" -> {
                DataType a = f.args().get(0).resolveType(in);
                DataType b = f.args().get(1).resolveType(in);
                yield a == DataType.STRING ? b == DataType.STRING : a.isNumeric() && b.isNumeric();
            }
            case "round" -> f.args().get(0).resolveType(in).isNumeric();
            default -> f.args().get(0).resolveType(in) == DataType.STRING
                    && f.args().stream().skip(1).allMatch(a -> isWhole(a.resolveType(in)));
        };
    }

    /**
     * A LISTFILTER's filter, if it is quoted and made only of what gornew may evaluate, over the
     * item and its place alone: null otherwise.
     */
    private static LogicalExpr itemFilter(FunctionCall f) {
        if (!(f.args().get(1) instanceof Literal l && l.value() instanceof String text)) return null;
        LogicalExpr filter;
        try {
            filter = QueryParser.parseItemFilter(text);
        } catch (RuntimeException notGornews) {
            return null;
        }
        if (!shaped(filter)) return null;
        if (has(filter, x -> x instanceof Column c && ListFilterFn.ITEMS.indexOf(c.name()) < 0)) return null;
        return filter;
    }

    private static boolean mayFail(LogicalExpr e, Schema in) {
        if (!(e instanceof FunctionCall f)) return false;
        org.gorpipe.gornew.functions.GorFunction fn =
                org.gorpipe.gornew.functions.FunctionRegistry.get(f.name());
        return fn == null || fn.mayFail(f.args().stream().map(a -> a.resolveType(in)).toList());
    }

    /** Whether gornew evaluates the expression as old gorpipe does, given the columns' types. */
    static boolean supported(LogicalExpr e, Schema in) {
        // Old gorpipe has no IF of longs: an expression with an IF in it is worked out as a double
        // wherever it has a long, where gornew would keep the long.
        if (has(e, x -> x instanceof FunctionCall f && f.name().equalsIgnoreCase("if"))
                && has(e, x -> typeOf(x, in) == DataType.LONG)) {
            return false;
        }
        return supportedPart(e, in);
    }

    /** Whether the expression or any part of it is such. */
    private static boolean has(LogicalExpr e, java.util.function.Predicate<LogicalExpr> such) {
        if (such.test(e)) return true;
        return switch (e) {
            case FunctionCall f -> f.args().stream().anyMatch(a -> has(a, such));
            case BinaryExpr b -> has(b.left(), such) || has(b.right(), such);
            default -> false;
        };
    }

    private static DataType typeOf(LogicalExpr e, Schema in) {
        try {
            return e.resolveType(in);
        } catch (RuntimeException unresolved) {
            return null;
        }
    }

    private static boolean supportedPart(LogicalExpr e, Schema in) {
        try {
            return switch (e) {
                case Column c -> in.indexOf(c.name()) >= 0;
                case Literal l -> shaped(l);
                case FunctionCall f -> shaped(f) && f.args().stream().allMatch(a -> supportedPart(a, in))
                        && typedAlike(f, in);
                case BinaryExpr b -> supportedPart(b.left(), in) && supportedPart(b.right(), in) && switch (b.op()) {
                    case AND, OR -> true;
                    case ADD, SUB, MUL, DIV, MOD -> b.left().resolveType(in).isNumeric() && b.right().resolveType(in).isNumeric();
                    case EQ, NE, LT, LE, GT, GE -> b.left().resolveType(in).isNumeric() == b.right().resolveType(in).isNumeric();
                };
            };
        } catch (RuntimeException unresolved) {
            return false;
        }
    }
}
