package org.gorpipe.gornew.api.kernels;

/**
 * The comparison a filter applies.
 *
 * Declared here rather than reusing the parser's operator so that a kernel — which is part of the
 * model contract — does not depend on the logical plan's types.
 */
public enum CompareOp {
    EQ, NE, LT, LE, GT, GE;

    /**
     * Whether {@code a} and {@code b} satisfy this operator, compared the way the old engine
     * compares numbers: with the language's own operators, so NaN — an empty floating-point
     * cell — satisfies nothing but "not equal". {@link Double#compare} would rank NaN above every
     * number and make an empty cell pass {@code > 5}.
     */
    public boolean test(double a, double b) {
        return switch (this) {
            case EQ -> a == b;
            case NE -> a != b;
            case LT -> a < b;
            case LE -> a <= b;
            case GT -> a > b;
            case GE -> a >= b;
        };
    }

    /** Whether a comparison result of {@code cmp} satisfies this operator. */
    public boolean matches(int cmp) {
        return switch (this) {
            case EQ -> cmp == 0;
            case NE -> cmp != 0;
            case LT -> cmp < 0;
            case LE -> cmp <= 0;
            case GT -> cmp > 0;
            case GE -> cmp >= 0;
        };
    }
}
