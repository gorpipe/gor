package org.gorpipe.gornew.parser;

import org.gorpipe.gornew.api.DataType;
import org.gorpipe.gornew.api.Schema;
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
 * numbers or two strings, arithmetic on numbers, UPPER, LOWER and LEN, and SUBSTR of text with
 * a start and a stop. SUBSTR answers alike wherever old gorpipe answers; where old gorpipe fails —
 * a start past the stop or the end of the text — gornew cuts to what there is. Anything else —
 * another function, '+' joining text, a comparison of text with a number — is old gorpipe's,
 * which runs the CALC or WHERE when it is on the classpath.
 *
 * The choice is made in two steps. While the query is parsed the types of a source without a
 * types line are not known yet, and a column of numbers is still text, so only the expression's
 * shape is looked at ({@link #shaped}); once the types have been worked out, the types are
 * ({@link #supported}).
 */
final class NativeExpressions {

    private static final Set<String> FUNCTIONS = Set.of("upper", "lower", "len", "substr");

    /** The number of arguments each function takes, as old gorpipe has it. */
    private static int arity(String fn) {
        return fn.equals("substr") ? 3 : 1;
    }

    private NativeExpressions() {}

    /** Whether the expression is made only of what gornew may evaluate as old gorpipe does. */
    static boolean shaped(LogicalExpr e) {
        return switch (e) {
            case Column c -> true;
            case Literal l -> true;
            case FunctionCall f -> FUNCTIONS.contains(f.name().toLowerCase(Locale.ROOT))
                    && f.args().size() == arity(f.name().toLowerCase(Locale.ROOT))
                    && f.args().stream().allMatch(NativeExpressions::shaped);
            case BinaryExpr b -> shaped(b.left()) && shaped(b.right());
            default -> false;
        };
    }

    private static boolean isWhole(DataType t) {
        return t == DataType.INT || t == DataType.LONG;
    }

    /** Whether gornew evaluates the expression as old gorpipe does, given the columns' types. */
    static boolean supported(LogicalExpr e, Schema in) {
        try {
            return switch (e) {
                case Column c -> in.indexOf(c.name()) >= 0;
                case Literal l -> true;
                case FunctionCall f -> shaped(f) && f.args().stream().allMatch(a -> supported(a, in))
                        && (f.name().equalsIgnoreCase("len") || f.args().get(0).resolveType(in) == DataType.STRING)
                        && f.args().stream().skip(1).allMatch(a -> isWhole(a.resolveType(in)));
                case BinaryExpr b -> supported(b.left(), in) && supported(b.right(), in) && switch (b.op()) {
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
